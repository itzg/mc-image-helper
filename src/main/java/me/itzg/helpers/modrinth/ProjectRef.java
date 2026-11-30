package me.itzg.helpers.modrinth;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import me.itzg.helpers.errors.InvalidParameterException;
import org.jetbrains.annotations.Nullable;

@Getter
@ToString
@EqualsAndHashCode
public class ProjectRef {
    private static final Pattern VERSIONS = Pattern.compile("[a-zA-Z0-9]{8}");
    private static final Pattern MODPACK_PAGE_URL = Pattern.compile(
        "https://modrinth.com/modpack/(?<slug>.+?)(/version/(?<versionName>.+))?"
    );
    private static final Set<String> VALID_LOADERS = Arrays.stream(Loader.values())
        .map(Enum::name)
        .map(String::toLowerCase)
        .collect(Collectors.toSet());

    private final String idOrSlug;
    private final Loader loader;

    /**
     * Either a remote URI or a file URI for a locally provided file
     */
    private final URI projectUri;
    private final VersionTypePref versionType;
    private final String versionId;
    private final String versionNumber;

    /**
     * When true, this project is optional and version-resolution failures
     * should be logged as warnings instead of causing a hard error.
     * Marked by appending {@code ?} to the project slug/ID in the input,
     * e.g. {@code pl3xmap?} or {@code fabric:pl3xmap?:beta}.
     */
    private final boolean optional;

    public static ProjectRef parse(String projectRef) {
        final String[] parts = projectRef.split(":", 3);
        
        // Handle cases with no colon
        if (parts.length == 1) {
            final OptionalStrip stripped = stripOptionalMarker(parts[0]);
            return new ProjectRef(stripped.value, null, null, stripped.optional);
        }
        
        // Check if first part is a valid loader
        Loader loader = null;
        if (VALID_LOADERS.contains(parts[0].toLowerCase())) {
            loader = Loader.valueOf(parts[0].toLowerCase());
        }
        
        // Handle remaining parts
        if (parts.length == 2) {
            // Either loader:id or id:version
            if (loader != null) {
                final OptionalStrip stripped = stripOptionalMarker(parts[1]);
                return new ProjectRef(stripped.value, null, loader, stripped.optional);
            } else {
                // id:version — the ? goes on the id part
                final OptionalStrip stripped = stripOptionalMarker(parts[0]);
                return new ProjectRef(stripped.value, parts[1], null, stripped.optional);
            }
        }
        else if (parts.length == 3) {
            // Must be loader:id:version
            if (loader == null) {
                throw new InvalidParameterException("Invalid loader in project reference: " + parts[0]);
            }
            final OptionalStrip stripped = stripOptionalMarker(parts[1]);
            return new ProjectRef(stripped.value, parts[2], loader, stripped.optional);
        }
        
        throw new InvalidParameterException("Invalid project reference: " + projectRef);
    }

    /**
     * Strips a trailing {@code ?} from a project slug or ID and returns
     * both the cleaned value and whether the marker was present.
     */
    private static OptionalStrip stripOptionalMarker(String value) {
        if (value.endsWith("?")) {
            return new OptionalStrip(value.substring(0, value.length() - 1), true);
        }
        return new OptionalStrip(value, false);
    }

    private static class OptionalStrip {
        final String value;
        final boolean optional;

        OptionalStrip(String value, boolean optional) {
            this.value = value;
            this.optional = optional;
        }
    }

    /**
     *
     * @param version can be a {@link VersionTypePref}, ID, or name/number
     */
    public ProjectRef(String projectSlug, String version) {
        this(projectSlug, version, null, false);
    }

    /**
     * @param version  can be a {@link VersionTypePref}, ID, or name/number
     */
    public ProjectRef(String projectSlug, @Nullable String version, Loader loader) {
        this(projectSlug, version, loader, false);
    }

    /**
     * @param version  can be a {@link VersionTypePref}, ID, or name/number
     * @param optional whether the project is optional (skip on failure)
     */
    public ProjectRef(String projectSlug, @Nullable String version, Loader loader, boolean optional) {
        this.idOrSlug = projectSlug;
        this.loader = loader;
        this.projectUri = null;
        this.optional = optional;
        this.versionType = parseVersionType(version);
        if (this.versionType == null) {
            if (isVersionId(version)) {
                this.versionId = version;
                this.versionNumber = null;
            }
            else {
                this.versionId = null;
                this.versionNumber = version;
            }
        }
        else {
            this.versionId = null;
            this.versionNumber = null;
        }
    }

    public ProjectRef(URI projectUri, String versionId) {
        this.loader = null;
        this.projectUri = projectUri;
        this.optional = false;

        final String filename = extractFilename(projectUri);
        this.idOrSlug = filename.endsWith(".mrpack") ?
            filename.substring(0, filename.length() - ".mrpack".length()) : filename;

        this.versionNumber = null;
        this.versionType = null;
        this.versionId = versionId;
    }

    private String extractFilename(URI uri) {
        final String path = uri.getPath();
        final int pos = path.lastIndexOf('/');
        return path.substring( pos >= 0 ? pos + 1 : 0);
    }

    public static ProjectRef fromPossibleUrl(
            String possibleUrl, String defaultVersion)
    {
        // First, see if it is a modrinth page URL
        try {
            final Matcher m = MODPACK_PAGE_URL.matcher(possibleUrl);
            if(m.matches()) {
                String projectSlug = m.group("slug");
                String projectVersion = m.group("versionName") != null ?
                    m.group("versionName") : defaultVersion;
                return new ProjectRef(projectSlug, projectVersion);
            } else {
                try {
                    // Might be custom URL, local file, or slug
                    // ...try as a (remote or file) URL first
                    return new ProjectRef(
                        new URL(possibleUrl).toURI(), defaultVersion
                    );
                } catch(MalformedURLException | URISyntaxException e) {
                    // Not a valid URL, so
                    // narrow down if it is a file path by looking at suffix
                    if (possibleUrl.endsWith(".mrpack")) {
                        final Path path = Paths.get(possibleUrl);
                        if (!Files.exists(path)) {
                            throw new InvalidParameterException("Given modrinth project looks like a file, but doesn't exist");
                        }

                        return new ProjectRef(
                            path.toUri(),
                            defaultVersion
                        );
                    }

                    return new ProjectRef(possibleUrl, defaultVersion);
                }
            }
        } catch (Exception e) {
            throw new InvalidParameterException("Invalid project reference: " + possibleUrl, e);
        }
    }

    public boolean hasVersionName() {
        return versionNumber != null;
    }

    /**
     * @return true if the requested version name/number contains a {@code *} wildcard, such as {@code 1.*}
     */
    public boolean hasVersionPattern() {
        return versionNumber != null && versionNumber.contains("*");
    }

    /**
     * @param candidate a version number or name of a project version
     * @return true if the candidate is the requested version name/number, where {@code *} matches
     * any sequence of characters
     */
    public boolean matchesVersionName(@Nullable String candidate) {
        if (versionNumber == null || candidate == null) {
            return false;
        }
        if (!hasVersionPattern()) {
            return versionNumber.equals(candidate);
        }
        final String regex = Arrays.stream(versionNumber.split("\\*", -1))
            .map(part -> part.isEmpty() ? "" : Pattern.quote(part))
            .collect(Collectors.joining(".*"));
        return Pattern.matches(regex, candidate);
    }

    public boolean hasVersionType() {
        return versionType != null;
    }

    public boolean hasVersionId() {
        return versionId != null;
    }

    public boolean hasProjectUri() {
        return projectUri != null;
    }

    public boolean isFileUri() {
        return projectUri != null && projectUri.getScheme().equals("file");
    }

    private boolean isVersionId(String version) {
        return version != null && VERSIONS.matcher(version).matches();
    }

    private VersionTypePref parseVersionType(String version) {
        if (version == null) {
            return null;
        }
        try {
            return VersionTypePref.parse(version);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
