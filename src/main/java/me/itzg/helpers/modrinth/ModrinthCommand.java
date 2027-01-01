package me.itzg.helpers.modrinth;

import static me.itzg.helpers.McImageHelper.SPLIT_COMMA_NL;
import static me.itzg.helpers.McImageHelper.SPLIT_SYNOPSIS_COMMA_NL;
import static me.itzg.helpers.singles.NormalizeOptions.normalizeOptionList;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.errors.GenericException;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.files.ChecksumAlgo;
import me.itzg.helpers.files.Checksums;
import me.itzg.helpers.files.FileHashInvalidException;
import me.itzg.helpers.files.Manifests;
import me.itzg.helpers.http.Fetch;
import me.itzg.helpers.http.SharedFetch;
import me.itzg.helpers.http.SharedFetchArgs;
import me.itzg.helpers.json.ObjectMappers;
import me.itzg.helpers.modrinth.model.DependencyType;
import me.itzg.helpers.modrinth.model.Project;
import me.itzg.helpers.modrinth.model.ProjectType;
import me.itzg.helpers.modrinth.model.Version;
import me.itzg.helpers.modrinth.model.VersionDependency;
import me.itzg.helpers.modrinth.model.VersionFile;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Option;

@Command(name = "modrinth", description = "Automates downloading of modrinth resources")
@Slf4j
public class ModrinthCommand implements Callable<Integer> {

    public static final String DATAPACKS_SUBDIR = "datapacks";
    private static final int MAX_DOWNLOAD_ATTEMPTS = 2;

    @Option(
        names = "--projects",
        description = "Project ID or Slug. Can be <project ID>|<slug>,"
            + " <loader>:<project ID>|<slug>,"
            + " <loader>:<project ID>|<slug>:<version ID|version number|release type>,"
            + " '@'<filename with ref per line (supports # comments)>"
            + "%nAppend '?' to mark a project as optional (skipped with a warning if unavailable)."
            + "%nAppend '|' to indicate dependencies should not be expanded."
            + "%nExamples: fabric-api, fabric:fabric-api, fabric:fabric-api:0.76.1+1.19.2,"
            + " datapack:terralith, pl3xmap?, @/path/to/modrinth-mods.txt"
            + "%nValid release types: release, beta, alpha"
            + "%nValid loaders: fabric, forge, paper, datapack, etc."
            + "%nEmbedded comments are allowed.",
        split = SPLIT_COMMA_NL,
        splitSynopsisLabel = SPLIT_SYNOPSIS_COMMA_NL,
        paramLabel = "[loader:]id|slug[?][:version]"
    )
    public void setProjects(List<String> projects) {
        this.projects = normalizeOptionList(projects);
    }
    private List<String> projects = Collections.emptyList();

    @Option(names = "--game-version", description = "Applicable Minecraft version", required = true)
    String gameVersion;

    @Option(names = "--loader", required = true, description = "Valid values: ${COMPLETION-CANDIDATES}")
    Loader loader;

    @Option(names = "--output-directory", defaultValue = ".", paramLabel = "DIR")
    Path outputDirectory;

    @Option(names = "--download-dependencies", defaultValue = "NONE",
        description = "Default is ${DEFAULT-VALUE}\nValid values: ${COMPLETION-CANDIDATES}")
    DownloadDependencies downloadDependencies;

    @Option(names = "--skip-existing", defaultValue = "${env:MODRINTH_SKIP_EXISTING}")
    boolean skipExisting = true;

    @Option(names = "--skip-up-to-date", defaultValue = "${env:MODRINTH_SKIP_UP_TO_DATE}")
    boolean skipUpToDate = true;

    @Option(names = "--ignore-failed-upgrades",
        description = "When resolving or downloading projects fails, such as Modrinth being unavailable or rate limiting,"
            + " log a warning and keep the previously installed files instead of failing."
            + " Only applies when a previous installation exists. Invalid project references still fail."
    )
    boolean ignoreFailedUpgrades;

    public enum DownloadDependencies {
        NONE,
        REQUIRED,
        /**
         * Implies {@link #REQUIRED}
         */
        OPTIONAL,
    }

    @Option(names = "--allowed-version-type", defaultValue = "release",
        description = VersionTypePref.OPTION_DESCRIPTION,
        converter = VersionTypePref.Converter.class
    )
    VersionTypePref defaultVersionType;

    @Option(names = "--api-base-url", defaultValue = "${env:MODRINTH_API_BASE_URL:-https://api.modrinth.com}",
        description = "Default: ${DEFAULT-VALUE}"
    )
    String baseUrl;

    @Option(names = "--world-directory", defaultValue = "${env:LEVEL:-world}",
        description = "Used for datapacks, a path relative to the output directory or an absolute path\nDefault: ${DEFAULT-VALUE}"
    )
    Path worldDirectory;

    @ArgGroup(exclusive = false)
    SharedFetchArgs sharedFetchArgs = new SharedFetchArgs();

    final Set<String/*projectId*/> projectsProcessed = Collections.synchronizedSet(new HashSet<>());

    private final Set<String/*projectId*/> explicitProjectIds = new HashSet<>();
    private final Set<String/*projectId*/> dependencyProjectsWithVersion = new HashSet<>();

    private final Map<Object, VersionTypePref> allowedVersionTypesByProject = new HashMap<>();

    /**
     * Files that did not exist before this run, so they can be removed if the run fails part way
     */
    private final Set<Path> createdFiles = Collections.synchronizedSet(new HashSet<>());

    @Override
    public Integer call() throws Exception {
        Files.createDirectories(outputDirectory);

        final List<Path> outputFiles;
        try {
            outputFiles = processProjects(projects);
        } catch (InvalidParameterException e) {
            throw e;
        } catch (RuntimeException e) {
            if (ignoreFailedUpgrades && keepPreviousInstallation()) {
                log.warn("Failed to resolve or download Modrinth projects, so keeping the previously installed files."
                    + " The server might be incomplete or incompatible with clients. Cause: {}", e.getMessage());
                log.debug("Details of ignored failure", e);
                return ExitCode.OK;
            }
            throw e;
        }

        final ModrinthManifest newManifest = ModrinthManifest.builder()
            .files(Manifests.relativizeAll(outputDirectory, outputFiles))
            .projects(projects)
            .build();

        final ModrinthManifest prevManifest = loadManifest();
        Manifests.cleanup(outputDirectory, prevManifest, newManifest, log);
        Manifests.apply(outputDirectory, ModrinthManifest.ID, newManifest);

        return ExitCode.OK;
    }

    private List<Path> processProjects(List<String> projects) {
        if (projects == null || projects.isEmpty()) {
            return Collections.emptyList();
        }

        final List<ProjectRef> allRefs = expandProjectListings(projects).stream()
            .map(ProjectRef::parse)
            .toList();

        log.debug("Processing input project refs: {}", allRefs);

        try (
            final SharedFetch sharedFetch = new SharedFetch("modrinth", sharedFetchArgs.options());
            ModrinthApiClient modrinthApiClient = new ModrinthApiClient(baseUrl, sharedFetch)) {
            final List<ResolvedProject> resolvedProjects =
                modrinthApiClient.bulkGetProjects(
                    allRefs.stream(),
                    allRefs.stream()
                        .filter(ProjectRef::isOptional)
                        .map(ProjectRef::getIdOrSlug)
                        .collect(Collectors.toSet())
                )
                .defaultIfEmpty(Collections.emptyList())
                .block();
            if (resolvedProjects == null) {
                throw new GenericException("Unable to resolve projects");
            }
            log.trace("Resolved projects: {}", resolvedProjects);

            explicitProjectIds.addAll(
                resolvedProjects.stream()
                    .map(resolvedProject -> resolvedProject.getProject().getId())
                    .collect(Collectors.toSet())
            );

            // tracking any user declared, per-project version type
            resolvedProjects.stream()
                .filter(resolvedProject -> resolvedProject.getProjectRef().hasVersionType())
                .forEach(resolvedProject ->
                    allowedVersionTypesByProject.put(
                        resolvedProject.getProject().getId(),
                        resolvedProject.getProjectRef().getVersionType()
                    )
                );

            return resolvedProjects.stream()
                .flatMap(resolvedProject ->
                    processProject(
                        modrinthApiClient,
                        sharedFetch, resolvedProject.getProjectRef(),
                        resolvedProject.getProject()
                    )
                )
                .collect(Collectors.toList());
        }
    }

    /**
     * Removes the files created by the failed run and retains the previous manifest, if any.
     * @return true if there was a previous installation to keep
     */
    private boolean keepPreviousInstallation() throws IOException {
        final ModrinthManifest prevManifest = loadManifest();
        if (prevManifest == null) {
            return false;
        }

        synchronized (createdFiles) {
            for (final Path createdFile : createdFiles) {
                log.debug("Removing {} created by the failed run", createdFile);
                Files.deleteIfExists(createdFile);
            }
        }
        // re-apply since loading a legacy manifest removes it
        Manifests.apply(outputDirectory, ModrinthManifest.ID, prevManifest);
        return true;
    }

    private List<String> expandProjectListings(List<String> projects) {
        return projects.stream()
            .distinct()
            // handle @-file containing refs
            .flatMap(ref -> {
                if (ref.startsWith("@")) {
                    try {
                        return Files.readAllLines(Paths.get(ref.substring(1))).stream()
                            .map(s -> s
                                .replaceFirst("#.*", "")
                                .trim()
                            )
                            .filter(s -> !s.isEmpty())
                            .flatMap(ModrinthCommand::splitWhitespace);
                    } catch (IOException e) {
                        throw new GenericException("Reading project refs from file: " + ref.substring(1), e);
                    }
                }
                else {
                    return splitWhitespace(ref);
                }
            })
            .collect(Collectors.toList());
    }

    private static Stream<String> splitWhitespace(String ref) {
        return Arrays.stream(ref.split("\\s+"))
            .filter(s -> !s.isEmpty());
    }

    private ModrinthManifest loadManifest() throws IOException {
        final Path legacyManifestPath = outputDirectory.resolve(LegacyModrinthManifest.FILENAME);

        if (Files.exists(legacyManifestPath)) {
            final ObjectMapper objectMapper = ObjectMappers.defaultMapper();

            final LegacyModrinthManifest legacyManifest = objectMapper.readValue(
                    legacyManifestPath.toFile(),
                    LegacyModrinthManifest.class
                );

            Files.delete(legacyManifestPath);

            return ModrinthManifest.builder()
                .timestamp(legacyManifest.getTimestamp())
                .files(new ArrayList<>(legacyManifest.getFiles()))
                .build();
        }

        return Manifests.load(outputDirectory, ModrinthManifest.ID, ModrinthManifest.class);
    }

    private Stream<Version> expandDependencies(
        ModrinthApiClient modrinthApiClient,
        Loader loader,
        String gameVersion,
        Project project,
        Version version
    ) {
        log.debug("Expanding dependencies of version={}", version);
        return version.getDependencies().stream()
            .filter(this::filterDependency)
            .filter(this::trackDependencyProjectProcessed)
            .flatMap(dep -> {
                final Version depVersion;
                try {
                    if (dep.getVersionId() == null) {
                        log.debug("Fetching versions of dep={} and picking", dep);
                        depVersion = pickVersion(
                            dep.getProjectId(),
                            getVersionsForProject(modrinthApiClient, dep.getProjectId(), loader, gameVersion)
                        );
                    }
                    else {
                        log.debug("Fetching version for dep={}", dep);
                        depVersion = modrinthApiClient.getVersionFromId(dep.getVersionId())
                            .block();
                    }
                } catch (GenericException e) {
                    throw new GenericException(String.format("Failed to expand %s of project '%s'",
                        dep, project.getTitle()), e);
                } catch (NoFilesAvailableException e) {
                    throw new InvalidParameterException(
                        String.format("No matching files for %s of project '%s': %s",
                            dep, project.getTitle(), e.getMessage()
                        ), e
                    );
                }

                if (depVersion != null) {
                    log.debug("Resolved version={} for dep={}", depVersion.getVersionNumber(), dep);
                    log.info("Including {} dependency '{}' of {}",
                        dep.getDependencyType(), depVersion.getName(), describeDependent(project, version)
                    );
                    return Stream.concat(
                            Stream.of(depVersion),
                            // expand unconditionally since we're already resolving transitive dependencies
                            expandDependencies(modrinthApiClient, loader, gameVersion, project, depVersion)
                        )
                        .peek(expandedVer -> log.debug("Expanded dependency={} into version={}", dep, expandedVer));
                }
                else {
                    return Stream.empty();
                }
            });
    }

    /**
     * @param project the explicitly requested project
     * @param version the version declaring the dependency, which may itself be a dependency of the project
     */
    private static String describeDependent(Project project, Version version) {
        if (Objects.equals(version.getProjectId(), project.getId())) {
            return String.format("project '%s'", project.getTitle());
        }
        return String.format("'%s' (via project '%s')", version.getName(), project.getTitle());
    }

    /**
     * @return true if the project was not previously processed
     */
    private boolean trackProjectProcessed(String projectId) {
        final boolean absent = projectsProcessed.add(projectId);
        log.debug("Project {} was {} processed", projectId, absent ? "not" : "already");
        return absent;
    }

    /**
     * Enforces precedence rules for dependencies:
     * <ul>
     *     <li>Explicitly requested projects take precedence over dependencies.</li>
     *     <li>A dependency with version_id takes precedence over one without version_id.</li>
     * </ul>
     */
    private boolean trackDependencyProjectProcessed(VersionDependency dep) {
        final String projectId = dep.getProjectId();

        if (explicitProjectIds.contains(projectId)) {
            log.debug("Skipping dependency={} because project={} was explicitly requested", dep, projectId);
            return false;
        }

        if (dep.getVersionId() != null) {
            final boolean firstVersionedDependency = dependencyProjectsWithVersion.add(projectId);
            if (firstVersionedDependency && projectsProcessed.contains(projectId)) {
                // Prefer the version-pinned dependency over previously seen unpinned dep.
                log.debug("Replacing previously processed unpinned dependency for project={}", projectId);
                projectsProcessed.remove(projectId);
            }
            return trackProjectProcessed(projectId);
        }

        if (dependencyProjectsWithVersion.contains(projectId)) {
            log.debug("Skipping dependency={} because a versioned dependency already exists for project={}", dep, projectId);
            return false;
        }

        return trackProjectProcessed(projectId);
    }

    private boolean filterDependency(VersionDependency dep) {
        if (downloadDependencies == null) {
            return false;
        }

        return (downloadDependencies == DownloadDependencies.REQUIRED && dep.getDependencyType() == DependencyType.required)
            || (
            downloadDependencies == DownloadDependencies.OPTIONAL
                && (dep.getDependencyType() == DependencyType.required || dep.getDependencyType() == DependencyType.optional)
        );
    }

    private Version pickVersion(String projectId, List<Version> versions) {
        return this.pickVersion(projectId, versions,
            allowedVersionTypesByProject.getOrDefault(projectId, defaultVersionType)
            );
    }

    private Version pickVersion(String projectId, List<Version> versions, VersionTypePref versionType) {
        return VersionEvaluator.pickVersion(new Project().setId(projectId).setTitle(projectId), versions, versionType);
    }

    private Path download(SharedFetch sharedFetch, Loader loader, VersionFile versionFile) {
        final Path outPath;
        try {
            final Loader effectiveLoader = loader != null ? loader : this.loader;
            final String outputType = effectiveLoader.getType();

            if (outputType == null) {
                // Datapack case
                if (worldDirectory.isAbsolute()) {
                    outPath = Files.createDirectories(worldDirectory
                            .resolve(DATAPACKS_SUBDIR)
                        )
                        .resolve(versionFile.getFilename());
                }
                else {
                    outPath = Files.createDirectories(outputDirectory
                            .resolve(worldDirectory)
                            .resolve(DATAPACKS_SUBDIR)
                        )
                        .resolve(versionFile.getFilename());
                }
            }
            else {
                outPath = Files.createDirectories(outputDirectory
                        .resolve(outputType)
                    )
                    .resolve(versionFile.getFilename());
            }

        } catch (IOException e) {
            throw new RuntimeException("Creating output directory", e);
        }

        if (!Files.exists(outPath)) {
            createdFiles.add(outPath);
        }

        try {
            for (int attempt = 1; attempt <= MAX_DOWNLOAD_ATTEMPTS; attempt++) {
                final Path file = fetchFile(sharedFetch, versionFile, outPath);
                if (hashMatches(versionFile, file)) {
                    return file;
                }

                Files.delete(file);
                if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                    log.warn("Checksum of {} does not match, downloading again", file);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Downloading file", e);
        }

        throw new FileHashInvalidException(
            String.format("Incorrect checksum of %s downloaded from %s", versionFile.getFilename(), versionFile.getUrl())
        );
    }

    private Path fetchFile(SharedFetch sharedFetch, VersionFile versionFile, Path outPath) throws IOException {
        return sharedFetch.fetch(URI.create(versionFile.getUrl()))
            .userAgentCommand("modrinth")
            .toFile(outPath)
            .skipExisting(skipExisting)
            .skipUpToDate(skipUpToDate)
            .handleStatus(Fetch.loggingDownloadStatusHandler(log))
            .execute();
    }

    /**
     * Verifies the file against the strongest hash declared for the version file.
     * @return true if the file matches or there are no supported hashes to verify against
     */
    private static boolean hashMatches(VersionFile versionFile, Path file) throws IOException {
        final Map<String, String> hashes = versionFile.getHashes();
        if (hashes == null) {
            log.debug("No hashes declared for {}", versionFile.getFilename());
            return true;
        }

        for (final ChecksumAlgo algo : new ChecksumAlgo[]{ChecksumAlgo.SHA512, ChecksumAlgo.SHA1}) {
            final String expected = hashes.get(algo.getPrefix());
            if (expected != null) {
                log.debug("Verifying {} of {}", algo, file);
                return Checksums.valid(file, algo, expected);
            }
        }

        log.debug("No supported hashes declared for {}: {}", versionFile.getFilename(), hashes.keySet());
        return true;
    }

    private List<Version> getVersionsForProject(ModrinthApiClient modrinthApiClient, String project, Loader loader, String gameVersion) {
        final List<Version> versions = modrinthApiClient.getVersionsForProject(
                project, loader, gameVersion
            )
            .block();
        if (versions == null) {
            throw new GenericException("Unable to retrieve versions for project " + project);
        }
        return versions;
    }


    private Stream<Path> processProject(ModrinthApiClient modrinthApiClient, SharedFetch sharedFetch, ProjectRef projectRef, Project project) {
        if (project.getProjectType() != ProjectType.mod) {
            throw new InvalidParameterException(
                String.format("Requested project '%s' is not a mod, but has type %s",
                    project.getTitle(), project.getProjectType()
                ));
        }

        log.debug("Starting with project='{}' optional={} expandDependencies={}", project, projectRef.isOptional(), projectRef.isExpandDependencies());

        if (trackProjectProcessed(project.getId())) {
            final Loader effectiveLoader = projectRef.getLoader() != null
                ? projectRef.getLoader()
                : this.loader;

            final Version version;
            try {
                version = modrinthApiClient
                    .resolveProjectVersion(
                        project,
                        projectRef,
                        effectiveLoader,
                        gameVersion,
                        defaultVersionType
                    )
                    .block();
            } catch (NoApplicableVersionsException | NoFilesAvailableException e) {
                if (projectRef.isOptional()) {
                    log.warn("Optional project '{}' has no compatible version for {}/{} — skipping",
                        project.getTitle(), gameVersion, effectiveLoader);
                    return Stream.empty();
                }
                throw new InvalidParameterException(e.getMessage(), e);
            }

            if (version != null) {
                if (version.getFiles().isEmpty()) {
                    throw new GenericException(
                        String.format(
                            "Project %s has no files declared",
                            project.getSlug()
                        )
                    );
                }

                return Stream.concat(
                    Stream.of(version),
                    projectRef.isExpandDependencies() ? expandDependencies(
                        modrinthApiClient,
                        effectiveLoader,
                        gameVersion,
                        project,
                        version
                    )
                        : Stream.empty()
                )
                    .map(ModrinthApiClient::pickVersionFile)
                    .map(versionFile -> download(sharedFetch, effectiveLoader, versionFile))
                    .flatMap(downloadedFile -> {
                        // Only expand ZIPs for non-datapack loaders
                        return effectiveLoader == Loader.datapack
                            ? Stream.of(downloadedFile)
                            : expandIfZip(downloadedFile);
                    });
            } else {
                if (projectRef.isOptional()) {
                    log.warn("Optional project '{}' has no matching versions for loader {}, game version {} — skipping",
                        projectRef, effectiveLoader, gameVersion);
                    return Stream.empty();
                }
                throw new InvalidParameterException(
                    String.format(
                        "Project %s does not have any matching versions for loader %s, game version %s",
                        projectRef,
                        effectiveLoader,
                        gameVersion
                    )
                );
            }
        }
        return Stream.empty();
    }

    /**
     * If downloadedFile ends in .zip, then expand it, return its files and given file.
     *
     * @return a stream of at least the given file along with unzipped contents
     */
    private Stream<Path> expandIfZip(Path downloadedFile) {
        if (downloadedFile.getFileName().toString().endsWith(".zip")) {
            return Stream.concat(
                Stream.of(downloadedFile),
                expandZip(downloadedFile)
            );
        }
        else {
            return Stream.of(downloadedFile);
        }
    }

    private Stream<Path> expandZip(Path zipFile) {
        log.debug("Unzipping downloaded file={}", zipFile);
        final Path outDir = zipFile.getParent();

        final ArrayList<Path> contents = new ArrayList<>();

        try (ZipInputStream zipIn = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zipIn.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    final String name = entry.getName();
                    final Path resolved = outDir.resolve(name);
                    if (!Files.exists(resolved)) {
                        log.debug("Expanding from zip to={}", resolved);
                        if (name.contains("/")) {
                            Files.createDirectories(resolved.getParent());
                        }
                        createdFiles.add(resolved);
                        Files.copy(zipIn, resolved);
                    }
                    else {
                        log.debug("File={} from zip already exists", resolved);
                    }
                    contents.add(resolved);
                }
            }
        } catch (IOException e) {
            throw new GenericException("Unable to unzip downloaded file", e);
        }

        return contents.stream();
    }
}
