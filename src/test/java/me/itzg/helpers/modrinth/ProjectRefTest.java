package me.itzg.helpers.modrinth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Paths;
import java.util.stream.Stream;
import me.itzg.helpers.modrinth.model.VersionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

public class ProjectRefTest {
    private final String expectedSlug = "test_project1";
    private final String expectedVersionName = "test_version1";
    private ProjectRef projectRefUT;

    @Test
    void testProjectRefHasProjectSlug() {
        projectRefUT = new ProjectRef(this.expectedSlug, null);

        assertThat(projectRefUT.getIdOrSlug()).isEqualTo(expectedSlug);
        assertThat(projectRefUT.isExpandDependencies()).isTrue();
    }

    @Test
    void versionPattern() {
        projectRefUT = new ProjectRef(this.expectedSlug, "1.*");
        assertThat(projectRefUT.hasVersionName()).isTrue();
        assertThat(projectRefUT.hasVersionPattern()).isTrue();
        assertThat(projectRefUT.matchesVersionName("1.0")).isTrue();
        assertThat(projectRefUT.matchesVersionName("1.12.3")).isTrue();
        assertThat(projectRefUT.matchesVersionName("2.0")).isFalse();
        assertThat(projectRefUT.matchesVersionName("11.0")).isFalse();
        assertThat(projectRefUT.matchesVersionName(null)).isFalse();

        projectRefUT = new ProjectRef(this.expectedSlug, "v*-fabric");
        assertThat(projectRefUT.matchesVersionName("v2.1-fabric")).isTrue();
        assertThat(projectRefUT.matchesVersionName("v2.1-forge")).isFalse();
    }

    @Test
    void versionWithoutPatternMatchesExactly() {
        projectRefUT = new ProjectRef(this.expectedSlug, "1.2.0");
        assertThat(projectRefUT.hasVersionPattern()).isFalse();
        assertThat(projectRefUT.matchesVersionName("1.2.0")).isTrue();
        assertThat(projectRefUT.matchesVersionName("1.2.0.1")).isFalse();
    }

    @Test
    void testProjectRefHasVersionTypeWhenVersionIsType() {
        projectRefUT = new ProjectRef(this.expectedSlug, "release");
        assertThat(projectRefUT.getVersionType())
            .isEqualTo(VersionTypePref.of(VersionType.release));
        assertThat(projectRefUT.hasVersionId()).isFalse();
        assertThat(projectRefUT.hasVersionName()).isFalse();

        projectRefUT = new ProjectRef(this.expectedSlug, "beta");
        assertThat(projectRefUT.getVersionType())
            .isEqualTo(VersionTypePref.of(VersionType.beta));
        assertThat(projectRefUT.hasVersionId()).isFalse();
        assertThat(projectRefUT.hasVersionName()).isFalse();

        projectRefUT = new ProjectRef(this.expectedSlug, "alpha");
        assertThat(projectRefUT.getVersionType())
            .isEqualTo(VersionTypePref.of(VersionType.alpha));
        assertThat(projectRefUT.hasVersionId()).isFalse();
        assertThat(projectRefUT.hasVersionName()).isFalse();
    }

    @Test
    void testProjectRefHasVersionIDWhenVersionIs8CharAlphaNum() {
        String expectedVersionId = "abcdEF12";
        projectRefUT = new ProjectRef(this.expectedSlug, expectedVersionId);
        assertThat(projectRefUT.getVersionId()).isEqualTo(expectedVersionId);
        assertThat(projectRefUT.hasVersionType()).isFalse();
        assertThat(projectRefUT.hasVersionName()).isFalse();
    }

    @Test
    void testProjectRefHasVersionNameForOtherValues() {
        projectRefUT = new ProjectRef(
            this.expectedSlug, this.expectedVersionName);

        assertThat(projectRefUT.getVersionNumber())
            .isEqualTo(expectedVersionName);
        assertThat(projectRefUT.hasVersionId()).isFalse();
        assertThat(projectRefUT.hasVersionType()).isFalse();
    }

    @Test
    void fromPossibleUrlDefaultsToGeneratingRefWithPassedValues() {
        projectRefUT = ProjectRef.fromPossibleUrl(
            this.expectedSlug, this.expectedVersionName);

        assertThat(projectRefUT.getIdOrSlug())
            .isEqualTo(this.expectedSlug);
        assertThat(projectRefUT.getVersionNumber())
            .isEqualTo(expectedVersionName);
    }

    @Test
    void fromPossibleUrlExtractsProjectSlugFromUrl() {
        String projectUrl = "https://modrinth.com/modpack/" +
            this.expectedSlug;

        projectRefUT = ProjectRef.fromPossibleUrl(
            projectUrl, this.expectedVersionName);

        assertThat(projectRefUT.getIdOrSlug())
            .isEqualTo(this.expectedSlug);
        assertThat(projectRefUT.getVersionNumber())
            .isEqualTo(expectedVersionName);
    }

    @Test
    void fromPossibleUrlExtractsProjectVersionFromUrlWhenPresent() {
        String projectUrl = "https://modrinth.com/modpack/" +
            this.expectedSlug + "/version/" + this.expectedVersionName;

        projectRefUT = ProjectRef.fromPossibleUrl(
            projectUrl, "release");

        assertThat(projectRefUT.getIdOrSlug())
            .isEqualTo(this.expectedSlug);
        assertThat(projectRefUT.getVersionNumber())
            .isEqualTo(expectedVersionName);
    }

    @Test
    void fromPossibleUrlCreatesProjectRefWithProjectUrlWhenUrlIsNotModrinthProject() {
        String projectUri = "https://files.example.test/modpack/testpack.mrpack";

        projectRefUT = ProjectRef.fromPossibleUrl(
            projectUri, null);

        assertThat(projectRefUT.getProjectUri().toString())
            .isEqualTo(projectUri);
    }

    @Test
    void constructorPullsProjectSlugFromURI()
        throws URISyntaxException
    {
        URI projectUri = new URI(
            "https://files.example.test/modpack/" + expectedSlug + ".mrpack");

        projectRefUT = new ProjectRef(projectUri, null);
        assertThat(projectRefUT.getIdOrSlug()).isEqualTo(expectedSlug);
        assertThat(projectRefUT.isExpandDependencies()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"slug.mrpack", "/slug.mrpack", "/abs/slug.mrpack", "rel/slug.mrpack", "slug"})
    void constructorPullsProjectSlugFromFileURI(String input) {
        URI projectUri = Paths.get(input).toUri();

        assertThat(new ProjectRef(projectUri, null).getIdOrSlug())
            .isEqualTo("slug");
    }

    @ParameterizedTest
    @MethodSource("parseProjectRef_parameters")
    void parseProjectRef(String input, String slugId, VersionTypePref versionTypePref, String versionId, String versionName, Loader loader) {
        final ProjectRef result = ProjectRef.parse(input);
        assertThat(result.getIdOrSlug()).isEqualTo(slugId);
        assertThat(result.getVersionType()).isEqualTo(versionTypePref);
        assertThat(result.getVersionId()).isEqualTo(versionId);
        assertThat(result.getVersionNumber()).isEqualTo(versionName);
        assertThat(result.getLoader()).isEqualTo(loader);
        assertThat(result.isExpandDependencies()).isTrue();
    }

    public static Stream<Arguments> parseProjectRef_parameters() {
        return Stream.of(
            argumentSet("just slugId","terralith", "terralith", null, null, null, null),
            argumentSet("with loader prefix","fabric:terralith", "terralith", null, null, null, Loader.fabric),
            argumentSet("with loader and version ID","paper:terralith:rEF3UnUI", "terralith", null, "rEF3UnUI", null, Loader.paper),
            argumentSet("with loader and version type","datapack:terralith:release", "terralith", VersionTypePref.of(VersionType.release), null, null, Loader.datapack),
            argumentSet("with version type preference","c2me-fabric:alpha+", "c2me-fabric", VersionTypePref.of(VersionType.alpha, true), null, null, null),
            argumentSet("with loader and version name","forge:terralith:2.5.5", "terralith", null, null, "2.5.5", Loader.forge)
        );
    }

    @ParameterizedTest
    @MethodSource("parseProjectRef_markers_parameters")
    void parseProjectRefMarkers(String input, boolean optional, boolean expandDependencies) {
        final ProjectRef result = ProjectRef.parse(input);

        assertThat(result.getIdOrSlug()).isEqualTo("terralith");
        assertThat(result.isOptional()).isEqualTo(optional);
        assertThat(result.isExpandDependencies()).isEqualTo(expandDependencies);
    }

    public static Stream<Arguments> parseProjectRef_markers_parameters() {
        return Stream.of(
            argumentSet("no markers", "terralith", false, true),
            argumentSet("optional", "terralith?", true, true),
            argumentSet("not expand", "terralith|", false, false),
            argumentSet("both", "terralith?|", true, false),
            argumentSet("both reversed", "terralith|?", true, false)
        );
    }
}
