package me.itzg.helpers.sync;

import static me.itzg.helpers.McImageHelper.SPLIT_COMMA_NL;
import static me.itzg.helpers.McImageHelper.SPLIT_SYNOPSIS_COMMA_NL;
import static me.itzg.helpers.singles.NormalizeOptions.normalizeOptionList;

import java.io.IOException;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.errors.GenericException;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.files.Manifests;
import me.itzg.helpers.files.ReactiveFileUtils;
import me.itzg.helpers.files.archive.Archive;
import me.itzg.helpers.files.archive.Archive.ExtractedFiles;
import me.itzg.helpers.files.archive.ArchiveFactory;
import me.itzg.helpers.files.archive.ArchiveUtils;
import me.itzg.helpers.http.FailedRequestException;
import me.itzg.helpers.http.Fetch;
import me.itzg.helpers.http.FileDownloadStatus;
import me.itzg.helpers.http.SharedFetch;
import me.itzg.helpers.http.SharedFetchArgs;
import me.itzg.helpers.http.Uris;
import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.compress.archivers.ArchiveException;
import org.jetbrains.annotations.Blocking;
import org.reactivestreams.Publisher;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Command(name = MultiCopyCommand.COMMAND_NAME, description = "Multi-source file copy operation with with managed cleanup. "
    + "Supports auto-detected sourcing from file list, directories, and URLs")
@Slf4j
public class MultiCopyCommand implements Callable<Integer> {

    public static final String COMMAND_NAME = "mcopy";
    @SuppressWarnings("unused")
    @Option(names = {"--help", "-h"}, usageHelp = true)
    boolean showHelp;

    @Option(names = {"--manifest-id", "--scope"},
        description = "If managed cleanup is required, this is the identifier used for qualifying manifest filename in destination"
    )
    String manifestId;

    @Option(names = {"--to", "--output-directory"}, required = true)
    Path dest;

    @Option(names = "--glob", defaultValue = "*", paramLabel = "GLOB",
        description = "When a source is a directory, this filename glob will be applied to select files."
    )
    String fileGlob;

    @Option(names = "--file-is-listing",
        description = "Source files or URLs are processed as a line delimited list of sources.\n" +
            "For remote listing files, the contents must all be file URLs."
    )
    boolean fileIsListingOption;

    @Option(names = {"--skip-up-to-date", "-z"}, defaultValue = "true",
        description = "Skips a download when the destination file is already up to date."
            + "%nThe remote server is queried with If-Modified-Since request header"
            + "%nand checks Last-Modified response header."
    )
    boolean skipUpToDate;

    @Option(names = "--skip-existing", defaultValue = "false",
        description = "Skips a download when the destination file already exists."
            + "%nIf enabled, then --skip-up-to-date is ignored."
    )
    boolean skipExisting;

    @Option(names = "--quiet-when-skipped", description = "Don't log when file exists or is up to date")
    boolean quietWhenSkipped;

    @Option(names = "--ignore-missing-sources", description = "Don't log or fail exit code when any or all sources are missing")
    boolean ignoreMissingSources;

    @Option(names = "--ignore-failed-downloads",
        description = "When downloading a remote source fails, such as the host being unreachable or returning a server error,"
            + " log a warning and keep the previously copied files instead of failing."
            + "%nOnly applies when a previous manifest exists."
    )
    boolean ignoreFailedDownloads;

    @ArgGroup(exclusive = false)
    SharedFetchArgs sharedFetchArgs = new SharedFetchArgs();

    @Parameters(split = SPLIT_COMMA_NL, splitSynopsisLabel = SPLIT_SYNOPSIS_COMMA_NL,
        paramLabel = "SRC",
        description = "Any mix of source file, directory, or URLs delimited by commas or newlines"
            + "%nPer-file destinations can be assigned by destination<source"
            + "%nArchives (ZIP, TAR, TAR.GZ, TAR.BZ2, TAR.ZST) are extracted by destination<<archive"
            + "%nor, for directories within the archive, destination<<archive{path;path}"
            + "%nExisting files are replaced as for other sources, following --skip-existing and --skip-up-to-date."
            + "%n--glob doesn't apply to archive entries."
            + "%nRemote archives are kept in .tmp/mcopy-archives within --to and re-fetched with If-Modified-Since."
            + "%nDestinations must not contain '..'."
            + "%nEmbedded comments are allowed."
    )
    public void setSources(List<String> sources) {
        this.sources = normalizeOptionList(sources);
    }

    List<String> sources = Collections.emptyList();

    private final static String destinationDelimiter = "<";

    private final static String archiveDelimiter = "<<";

    /**
     * Within {@link #dest}, where remote archives are kept so later runs can use If-Modified-Since
     */
    private final static String archiveCacheDirectory = ".tmp/mcopy-archives";

    private final static int PREFETCH = 1;

    /**
     * Remote archives by URL, so each is retrieved once per run even when several entries use it
     */
    private final Map<String, Mono<Path>> remoteArchives = new ConcurrentHashMap<>();

    /**
     * Either the path of a copied file or the remote source that failed to download
     * and was ignored due to --ignore-failed-downloads
     */
    record CopyResult(Path path, String failedSource) {}

    @Option(names = "--max-concurrent-sources", defaultValue = "10", description = "Maximum number of sources to process concurrently")
    int maxConccurentSources;


    @Override
    public Integer call() throws Exception {

        if (maxConccurentSources <= 0) {
            throw new InvalidParameterException("Max Concurrent sources must be greater than 0");
        }

        try (SharedFetch sharedFetch = Fetch.sharedFetch("mcopy", sharedFetchArgs.options())) {

            final List<CopyResult> results = Flux.fromIterable(sources)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .flatMapDelayError(
                    source -> processSource(sharedFetch, source, fileIsListingOption, dest),
                    maxConccurentSources,
                    PREFETCH
                )
                .doOnError(error -> log.error("Failed to process source: {}", error.getMessage()))
                .collectList()
                .block();

            final List<Path> paths = results.stream()
                .map(CopyResult::path)
                .filter(Objects::nonNull)
                .toList();
            final List<String> failedSources = results.stream()
                .map(CopyResult::failedSource)
                .filter(Objects::nonNull)
                .toList();

            if (!failedSources.isEmpty()) {
                keepPreviousFiles(paths, failedSources);
            }
            else {
                cleanupAndSaveManifest(paths);
            }
        }

        return ExitCode.OK;
    }

    private void cleanupAndSaveManifest(List<Path> paths) {
        if (manifestId != null) {
            final MultiCopyManifest prevManifest = Manifests.load(dest, manifestId, MultiCopyManifest.class);

            final MultiCopyManifest newManifest = MultiCopyManifest.builder()
                .files(Manifests.relativizeAll(dest, paths))
                .build();

            try {
                Manifests.cleanup(dest, prevManifest, newManifest, log);
            } catch (IOException e) {
                log.warn("Failed to cleanup from previous manifest");
            }

            Manifests.apply(dest, manifestId, newManifest);
        }
    }

    /**
     * Used when some remote sources failed and were ignored: keeps all files from the previous manifest,
     * adds the files that were copied in this run, and skips the cleanup.
     */
    private void keepPreviousFiles(List<Path> paths, List<String> failedSources) {
        final MultiCopyManifest prevManifest = manifestId != null ?
            Manifests.load(dest, manifestId, MultiCopyManifest.class) : null;
        if (prevManifest == null) {
            throw new GenericException("Failed to download " + failedSources
                + " and there is no previous installation to keep");
        }

        final Set<String> files = new LinkedHashSet<>(prevManifest.getFiles());
        files.addAll(Manifests.relativizeAll(dest, paths));
        Manifests.apply(dest, manifestId, MultiCopyManifest.builder()
            .files(files)
            .build());

        log.warn("Some sources could not be downloaded, so the previously copied files were kept."
            + " The server might be incomplete or out of date.");
    }

    private Publisher<CopyResult> processSource(SharedFetch sharedFetch, String source, boolean fileIsListing, Path parentDestination) {
        final Path destination;
        final String resolvedSource;

        final int archiveDelimiterPos = source.indexOf(archiveDelimiter);
        if (archiveDelimiterPos >= 0) {
            if (fileIsListing) {
                throw new InvalidParameterException(
                    String.format("Archive source '%s' can't be used with --file-is-listing", source));
            }
            return processArchiveSource(
                sharedFetch,
                source.substring(0, archiveDelimiterPos),
                source.substring(archiveDelimiterPos + archiveDelimiter.length()),
                parentDestination
            ).map(file -> new CopyResult(file, null));
        }

        final int delimiterPos = source.indexOf(destinationDelimiter);
        if (delimiterPos > 0) {
            destination = ArchiveUtils.safePathResolve(parentDestination, source.substring(0, delimiterPos));
            resolvedSource = source.substring(delimiterPos + 1);
        }
        else {
            destination = parentDestination;
            resolvedSource = source;
        }

        if (fileIsListing) {
            if (Uris.isUri(resolvedSource)) {
                return processRemoteListingFile(resolvedSource, destination, sharedFetch);
            }
            else {
                final Path path = Paths.get(resolvedSource);
                if (Files.isDirectory(path)) {
                    throw new GenericException(String.format("Specified listing file '%s' is a directory", resolvedSource));
                }
                if (!Files.exists(path)) {
                    throw new GenericException(String.format("Source file '%s' does not exist", resolvedSource));
                }
                return processListingFile(sharedFetch, path, destination);
            }
        }

        return ReactiveFileUtils.createDirectories(destination)
            .flatMapMany(ignored -> {
                if (Uris.isUri(resolvedSource)) {
                    return processRemoteSource(resolvedSource, destination);
                }
                else {
                    final Path path = Paths.get(resolvedSource);
                    if (!Files.exists(path)) {
                        return Mono.error(
                            new InvalidParameterException(String.format("Source file '%s' does not exist", resolvedSource)));
                    }

                    if (Files.isDirectory(path)) {
                        return processDirectory(path, destination).map(file -> new CopyResult(file, null));
                    }
                    else {
                        return processFile(path, destination).map(file -> new CopyResult(file, null));
                    }
                }
            });
    }

    private Flux<CopyResult> processListingFile(SharedFetch sharedFetch, Path listingFile, Path destination) {
        return Mono.just(listingFile)
            .publishOn(Schedulers.boundedElastic())
            .flatMapMany(path -> {
                try {
                    @SuppressWarnings("BlockingMethodInNonBlockingContext") // false warning from IntelliJ
                    final List<String> lines = Files.readAllLines(path);
                    return Flux.fromIterable(lines)
                        .filter(this::isListingLine)
                        .flatMapDelayError(
                            src -> processSource(sharedFetch, src, false, destination),
                            maxConccurentSources,
                            PREFETCH
                        )
                        .doOnError(error -> log.error("Failed to process source: {}", error.getMessage()));
                } catch (IOException e) {
                    return Mono.error(new GenericException("Failed to read file listing from " + path));
                }
            });
    }

    private Mono<Path> processFile(Path source, Path destination) {

        return Mono.just(source)
            .publishOn(Schedulers.boundedElastic())
            .map(path -> processFileImmediate(source, destination));
    }

    /**
     * Non-mono version of {@link #processFile(Path, Path)}
     *
     * @param scopedDest allows for sub-directory destinations
     */
    @Blocking
    private Path processFileImmediate(Path source, Path scopedDest) {
        if (!Files.exists(source)) {
            throw new InvalidParameterException("Source file does not exist: " + source);
        }

        final Path destFile = scopedDest.resolve(source.getFileName());

        if (Files.exists(destFile)) {
            try {
                if (Files.size(source) != Files.size(destFile)) {
                    if (Files.getLastModifiedTime(source).compareTo(Files.getLastModifiedTime(destFile)) > 0) {
                        log.info("Copying over existing file {} since {} is newer",
                            destFile, source
                        );

                        Files.copy(source, destFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                    else {
                        forSkipped().log("Skipping existing={} since it is newer than source={}", destFile, source);
                    }
                }
                else {
                    forSkipped().log("Skipping existing={} since it has same size as source={}", destFile, source);
                }
            } catch (IOException e) {
                throw new GenericException("Failed to evaluate/copy existing file", e);
            }
        }
        else {
            try {
                log.info("Copying new file from {} to {}", source, destFile);

                Files.copy(source, destFile);
            } catch (IOException e) {
                throw new GenericException("Failed to copy new file", e);
            }
        }

        return destFile;
    }

    private Flux<Path> processDirectory(Path srcDir, Path destination) {
        return Mono.just(srcDir)
            .publishOn(Schedulers.boundedElastic())
            .flatMapMany(path -> {
                if (!Files.exists(srcDir)) {
                    return Mono.error(new InvalidParameterException("Source directory does not exist: " + srcDir));
                }
                if (!Files.isDirectory(srcDir)) {
                    return Mono.error(new InvalidParameterException("Source is not a directory: " + srcDir));
                }

                try {
                    final ArrayList<Path> results = new ArrayList<>();
                    //noinspection BlockingMethodInNonBlockingContext because IntelliJ is confused
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(srcDir, fileGlob)) {
                        for (final Path file : files) {
                            if (Files.isDirectory(file)) {
                                Path subDest = destination.resolve(file.getFileName());

                                Files.createDirectories(subDest);

                                processDirectory(file, subDest)
                                    .toIterable()
                                    .forEach(results::add);
                            }
                            else {
                                results.add(processFileImmediate(file, destination));
                            }
                        }
                    }
                    return Flux.fromIterable(results);
                } catch (IOException e) {
                    throw new GenericException("Failed to process directory source", e);
                }
            });
    }

    private Mono<CopyResult> processRemoteSource(String source, Path destination) {
        return Fetch.fetch(URI.create(source))
            .userAgentCommand(COMMAND_NAME)
            .toDirectory(destination)
            .skipUpToDate(skipUpToDate)
            .skipExisting(skipExisting)
            .handleDownloaded((downloaded, uri, size) ->
                log.debug("Downloaded {} from {} ({} bytes)", downloaded, uri, size)
            )
            .handleStatus((status, uri, file) -> {
                switch (status) {
                    case DOWNLOADING:
                        break;
                    case SKIP_FILE_UP_TO_DATE:
                        forSkipped().log("The file {} is already up to date", file);
                        break;
                    case SKIP_FILE_EXISTS:
                        forSkipped().log("The file {} already exists", file);
                        break;
                    case DOWNLOADED:
                        log.info("Downloaded {} from {}", file, uri);
                        break;
                }
            })
            .assemble()
            .map(file -> new CopyResult(file, null))
            .onErrorResume(throwable -> ignoreMissingSources && FailedRequestException.isNotFound(throwable),
                throwable -> Mono.empty()
            )
            .onErrorResume(throwable -> ignoreFailedDownloads
                    && !(throwable instanceof InvalidParameterException)
                    && !FailedRequestException.isNotFound(throwable),
                throwable -> {
                    log.warn("Failed to download {}, keeping the previously copied file if present. Cause: {}",
                        source, throwable.getMessage());
                    return Mono.just(new CopyResult(null, source));
                }
            )
            .checkpoint("Retrieving " + source, true);
    }

    private Flux<Path> processArchiveSource(SharedFetch sharedFetch, String destinationPart, String sourcePart,
        Path parentDestination) {
        final Path destination = ArchiveUtils.safePathResolve(parentDestination, destinationPart);
        final ArchiveSource archiveSource = ArchiveSource.parse(sourcePart);

        if (Uris.isUri(archiveSource.source())) {
            return processRemoteArchive(sharedFetch, archiveSource, destination);
        }

        final Path path = Paths.get(archiveSource.source());
        if (!Files.isRegularFile(path)) {
            return Flux.error(new InvalidParameterException(
                String.format("Archive source '%s' does not exist or is not a file", archiveSource.source())));
        }
        return extractArchive(path, archiveSource, destination);
    }

    private Flux<Path> processRemoteArchive(SharedFetch sharedFetch, ArchiveSource archiveSource, Path destination) {
        return remoteArchives.computeIfAbsent(archiveSource.source(),
                source -> retrieveRemoteArchive(sharedFetch, source))
            .flatMapMany(file -> extractArchive(file, archiveSource, destination))
            .onErrorResume(throwable -> ignoreMissingSources && FailedRequestException.isNotFound(throwable),
                throwable -> Mono.empty()
            )
            .checkpoint("Retrieving archive " + archiveSource.source(), true);
    }

    /**
     * Keeps the archive in {@link #archiveCacheDirectory}, named by a hash of its URL,
     * so later runs re-fetch it with If-Modified-Since.
     */
    private Mono<Path> retrieveRemoteArchive(SharedFetch sharedFetch, String source) {
        final Path cacheDirectory = dest.resolve(archiveCacheDirectory);
        final Path file = cacheDirectory.resolve(DigestUtils.sha256Hex(source));

        return ReactiveFileUtils.createDirectories(cacheDirectory)
            .flatMap(ignored -> sharedFetch.fetch(URI.create(source))
                .toFile(file)
                .skipUpToDate(true)
                .handleStatus((status, uri, p) -> {
                    if (status == FileDownloadStatus.SKIP_FILE_UP_TO_DATE) {
                        log.debug("The archive {} from {} is already up to date", p, uri);
                    }
                })
                .handleDownloaded((uri, p, size) ->
                    log.debug("Downloaded archive from {} to {} ({} bytes)", uri, p, size)
                )
                .assemble()
            )
            .onErrorResume(throwable -> ReactiveFileUtils.removeFailedDownload(
                throwable,
                file.resolveSibling(file.getFileName() + ".download")
            ))
            .cache();
    }

    /**
     * Follows the options for other sources: {@code --skip-existing} keeps existing files, {@code --skip-up-to-date}
     * replaces an existing file the same way as copying a local file, and otherwise existing files are replaced.
     */
    private boolean replaceExisting(ArchiveEntry entry, Path existing) throws IOException {
        if (skipExisting) {
            return false;
        }
        if (!skipUpToDate) {
            return true;
        }
        // ZIP entries written with a data descriptor have an unknown size until read
        if (entry.getSize() >= 0 && entry.getSize() == Files.size(existing)) {
            return false;
        }
        final Date modified = entry.getLastModifiedDate();
        return modified != null && modified.toInstant().isAfter(Files.getLastModifiedTime(existing).toInstant());
    }

    private Flux<Path> extractArchive(Path archivePath, ArchiveSource archiveSource, Path destination) {
        return Mono.fromCallable(() -> {
                final Archive archive;
                try {
                    archive = ArchiveFactory.create(archivePath);
                } catch (IllegalArgumentException | IOException e) {
                    throw new InvalidParameterException(
                        String.format("Archive source '%s' is not a supported archive: %s",
                            archiveSource.source(), e.getMessage()), e);
                }

                try {
                    final ExtractedFiles extracted = archive.extractDirectories(
                        destination, archiveSource.directories(), this::replaceExisting);
                    log.info("Extracted {} files from {} into {}, skipped {} existing files",
                        extracted.written().size(), describe(archiveSource), destination,
                        extracted.skipped().size());
                    // like other sources, skipped files stay in the manifest
                    // and keep the same form as --to, which may be relative
                    final Path extractionRoot = destination.toAbsolutePath().normalize();
                    return Stream.concat(extracted.written().stream(), extracted.skipped().stream())
                        .map(path -> destination.resolve(extractionRoot.relativize(path)))
                        .toList();
                } catch (ArchiveException e) {
                    throw new InvalidParameterException(
                        String.format("Failed to extract %s: %s", describe(archiveSource), e.getMessage()), e);
                } catch (IOException e) {
                    throw new GenericException("Failed to extract " + describe(archiveSource), e);
                }
            })
            .subscribeOn(Schedulers.boundedElastic())
            .flatMapIterable(paths -> paths);
    }

    private static String describe(ArchiveSource archiveSource) {
        return archiveSource.directories().isEmpty() ? archiveSource.source()
            : archiveSource.source() + "{" + String.join(";", archiveSource.directories()) + "}";
    }

    private LoggingEventBuilder forSkipped() {
        return log.atLevel(quietWhenSkipped ? Level.DEBUG : Level.INFO);
    }

    private Flux<CopyResult> processRemoteListingFile(String source, Path destination, SharedFetch sharedFetch) {
        return Mono.just(source)
            .flatMapMany(s ->
                sharedFetch.fetch(URI.create(source))
                    .asString().assemble()
                    .flatMapMany(content -> Flux.just(content.split("\\r?\\n")))
                    .filter(this::isListingLine)
            )
            .flatMapDelayError(
                url -> processSource(sharedFetch, url, false, destination),
                maxConccurentSources,
                PREFETCH
            )
            .doOnError(error -> log.error("Failed to process source: {}", error.getMessage()))
            .doOnTerminate(sharedFetch::close)
            .checkpoint("Processing remote listing at " + source, true);
    }

    private boolean isListingLine(String s) {
        return !s.startsWith("#")
            && !s.isEmpty();
    }

}