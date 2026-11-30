package me.itzg.helpers.modrinth;

import static me.itzg.helpers.http.Uris.QueryParameters.queryParameters;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.errors.GenericException;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.http.FailedRequestException;
import me.itzg.helpers.http.Fetch;
import me.itzg.helpers.http.SharedFetch;
import me.itzg.helpers.http.SharedFetch.Options;
import me.itzg.helpers.http.UriBuilder;
import me.itzg.helpers.http.Uris.QueryParameters;
import me.itzg.helpers.modrinth.model.Project;
import me.itzg.helpers.modrinth.model.Version;
import me.itzg.helpers.modrinth.model.VersionFile;
import me.itzg.helpers.modrinth.model.VersionType;
import org.jetbrains.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Provides a client for <a href="https://docs.modrinth.com/api/">Modrinth Labrinth API</a>
 */
@Slf4j
public class ModrinthApiClient implements AutoCloseable {

    private final UriBuilder uriBuilder;
    private final SharedFetch sharedFetch;

    public ModrinthApiClient(String baseUrl, String command, Options options) {
        uriBuilder = UriBuilder.withBaseUrl(baseUrl);
        sharedFetch = Fetch.sharedFetch(command, options);
    }

    public ModrinthApiClient(String baseUrl, SharedFetch sharedFetch) {
        uriBuilder = UriBuilder.withBaseUrl(baseUrl);
        this.sharedFetch = sharedFetch;
    }

    public static VersionFile pickVersionFile(Version version) {
        if (version.getFiles().size() == 1) {
            return version.getFiles().get(0);
        }
        else {
            return version.getFiles().stream()
                .filter(VersionFile::isPrimary)
                .findFirst()
                // fall back to first one for cases like
                // https://modrinth.com/plugin/vane/version/v1.10.3
                .orElse(version.getFiles().get(0));
        }
    }

    public Mono<Project> getProject(String projectIdOrSlug) {
        return
            sharedFetch
                .fetch(
                    uriBuilder.resolve("/v2/project/{id|slug}", projectIdOrSlug)
                )
                .toObject(Project.class)
                .assemble();
    }

    /**
     * Backward-compatible overload: all projects are required.
     */
    public Mono<List<ResolvedProject>> bulkGetProjects(Stream<ProjectRef> projectRefs) {
        return bulkGetProjects(projectRefs, Collections.emptySet());
    }

    /**
     * Bulk-fetches projects from Modrinth. Projects whose slug/ID is in
     * {@code optionalSlugs} will be silently skipped if not found, rather
     * than causing an error.
     *
     * @param projectRefs     all project references to look up
     * @param optionalSlugs   slugs/IDs that are allowed to be missing
     */
    public Mono<List<ResolvedProject>> bulkGetProjects(Stream<ProjectRef> projectRefs, Set<String> optionalSlugs) {
        final Map<String, ProjectRef> indexed = projectRefs
            .collect(Collectors.toMap(
                ProjectRef::getIdOrSlug,
                Function.identity()
            ));

        return sharedFetch.fetch(
                uriBuilder.resolve("/v2/projects", QueryParameters.queryParameters()
                    .addStringArray("ids", indexed.keySet())
                )
            )
            .toObjectList(Project.class)
            .assemble()
            .flatMap(projects -> {
                // Unknown project ID/slug will simply be absent from response
                if (indexed.size() > projects.size()) {
                    final HashSet<String> notFound = new HashSet<>(indexed.keySet());
                    for (final Project project : projects) {
                        // we knew it by either slug or ID
                        if (!notFound.remove(project.getSlug())) {
                            notFound.remove(project.getId());
                        }
                    }

                    // Separate truly missing from optionally missing
                    final HashSet<String> requiredNotFound = new HashSet<>();
                    for (final String slug : notFound) {
                        if (optionalSlugs.contains(slug)) {
                            log.warn("Optional project '{}' could not be found on Modrinth — skipping", slug);
                        } else {
                            requiredNotFound.add(slug);
                        }
                    }

                    if (!requiredNotFound.isEmpty()) {
                        return Mono.error(new InvalidParameterException(
                            "Project(s) could not be located: " + requiredNotFound));
                    }
                }

                return Mono.just(
                    projects.stream()
                        .map(project -> {
                            final ProjectRef bySlug = indexed.get(project.getSlug());
                            if (bySlug != null) {
                                return new ResolvedProject(bySlug, project);
                            }
                            final ProjectRef byId = indexed.get(project.getId());
                            if (byId != null) {
                                return new ResolvedProject(byId, project);
                            }
                            throw new GenericException("Project came back that wasn't expected: " + project.getSlug());
                        })
                        .collect(Collectors.toList())
                );
            });
    }

    /**
     * @param loader can be null for any
     * @param gameVersion can be null for any
     */
    public Mono<Version> resolveProjectVersion(Project project, ProjectRef projectRef,
                                               @Nullable Loader loader, String gameVersion,
                                               VersionTypePref defaultVersionType) {

        if (projectRef.hasVersionPattern()) {
            // newest matching version of the requested type, versions are listed newest first
            return getVersionsForProject(project.getId(), loader, gameVersion)
                .mapNotNull(versions -> pickVersion(project,
                    versions.stream()
                        .filter(version -> projectRef.matchesVersionName(version.getVersionNumber())
                            || projectRef.matchesVersionName(version.getName())
                        )
                        .collect(Collectors.toList()),
                    defaultVersionType
                ));
        }
        if (projectRef.hasVersionName()) {
            return getVersionsForProject(project.getId(), loader, gameVersion)
                .flatMap(versions ->
                    Mono.justOrEmpty(versions.stream()
                        .filter(version ->
                            version.getVersionNumber().equals(projectRef.getVersionNumber())
                            || version.getName().equals(projectRef.getVersionNumber())
                        )
                        .findFirst()
                    ));
        }
        if (projectRef.hasVersionType()) {
            return getVersionsForProject(project.getId(), loader, gameVersion)
                .mapNotNull(versions -> pickVersion(project, versions, projectRef.getVersionType()));
        } else if (projectRef.hasVersionId()) {
            return getVersionFromId(projectRef.getVersionId())
                .onErrorMap(FailedRequestException::isNotFound, throwable ->
                    new InvalidParameterException(String.format("Version %s does not exist, requested for project %s",
                        projectRef.getVersionId(), project.getSlug()))
                );
        } else {
            return getVersionsForProject(project.getId(), loader, gameVersion)
                    .mapNotNull(versions -> pickVersion(project, versions, defaultVersionType));
        }
    }

    public Mono<List<String>> resolveProjectGameVersions(ProjectRef projectRef,
                                                        @Nullable Loader loader,
                                                        @Nullable String gameVersion,
                                                        VersionType allowedVersionType) {

        return getVersionsForProject(projectRef.getIdOrSlug(), loader, gameVersion)
            .map(versions -> versions.stream()
                .sorted(Comparator.comparing(Version::getDatePublished))
                .filter(v -> v.getVersionType().sufficientFor(allowedVersionType))
                .filter(v -> projectRef.getVersionNumber() == null
                    || projectRef.matchesVersionName(v.getVersionNumber())
                    || projectRef.matchesVersionName(v.getName()))
                .flatMap(v -> v.getGameVersions().stream())
                .distinct()
                .collect(Collectors.toList())
            )
            .doOnNext(versions -> log.debug("Resolved game versions for {}: {}", projectRef, versions));
    }

    public Mono<Path> downloadMrPack(VersionFile versionFile) {
        return Mono.just(versionFile)
            .publishOn(Schedulers.boundedElastic())
            .<Path>handle((unused, sink) -> {
                try {
                    sink.next(Files.createTempFile("pack-", ".mrpack"));
                } catch (IOException e) {
                    sink.error(new GenericException("Failed to create temp file mrpack", e));
                }
            })
            .flatMap(outfile ->
                sharedFetch.fetch(URI.create(versionFile.getUrl()))
                    .acceptContentTypes(Collections.singletonList("application/x-modrinth-modpack+zip"))
                    .toFile(outfile)
                    .assemble()
            );
    }

    /**
     * @param loader can be null for any
     * @param gameVersion can be null for any
     */
    public Mono<List<Version>> getVersionsForProject(String projectIdOrSlug,
                                                     @Nullable Loader loader, String gameVersion
    ) {
        return getJustVersionsForProject(projectIdOrSlug, gameVersion,
            loader != null ? Collections.singletonList(loader.toString()) : null,
            false
        )
            .switchIfEmpty(
                getJustVersionsForProject(projectIdOrSlug, gameVersion,
                    expandCompatibleLoaders(loader),
                    true
                )
            )
            .switchIfEmpty(
                getProject(projectIdOrSlug)
                    .flatMap(project -> Mono.error(new NoFilesAvailableException(project, loader, gameVersion)))
            );
    }

    /**
     * @return the non-empty list of versions or an empty mono
     */
    private Mono<List<Version>> getJustVersionsForProject(
        String projectIdOrSlug, String gameVersion,
        Collection<String> loaderNames,
        boolean skipEmptyLoaders
    ) {
        return
            skipEmptyLoaders && (loaderNames == null || loaderNames.isEmpty()) ?
                Mono.empty() :
                sharedFetch.fetch(
                        uriBuilder.resolve("/v2/project/{id|slug}/version",
                            queryParameters()
                                .addStringArray("loaders", loaderNames)
                                .addStringArray("game_versions", gameVersion),
                            projectIdOrSlug
                        )
                    )
                    .toObjectList(Version.class)
                    .assemble()
                    .filter(versions -> !versions.isEmpty());
    }

    /**
     * @param loader the target loader
     * @return a list of the compatible loaders
     */
    private List<String> expandCompatibleLoaders(@Nullable Loader loader) {
        if (loader == null) {
            return null;
        }

        final ArrayList<String> expanded = new ArrayList<>();
        Loader compatibleWith = loader;
        while ((compatibleWith = compatibleWith.getCompatibleWith()) != null) {
            expanded.add(compatibleWith.toString());
        }

        return expanded;
    }

    public Mono<Version> getVersionFromId(String versionId) {
        return sharedFetch.fetch(
                uriBuilder.resolve("/v2/version/{id}",
                    versionId
                ))
            .toObject(Version.class)
            .assemble();
    }

    private Version pickVersion(Project project, List<Version> versions, VersionTypePref versionTypePref) {
        return VersionEvaluator.pickVersion(project, versions, versionTypePref);
    }

    @Override
    public void close() {
        sharedFetch.close();
    }

    public Mono<Path> downloadFileFromUrl(Path outputFile, URI uri) {
        return sharedFetch.fetch(uri)
            .toFile(outputFile)
            .handleStatus(Fetch.loggingDownloadStatusHandler(log))
            .skipExisting(true)
            .assemble();
    }
}
