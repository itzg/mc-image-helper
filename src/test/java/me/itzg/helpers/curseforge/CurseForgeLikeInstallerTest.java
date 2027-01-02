package me.itzg.helpers.curseforge;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.io.IOException;
import java.nio.file.Path;
import me.itzg.helpers.errors.GenericException;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.files.Manifests;
import me.itzg.helpers.http.SharedFetch.Options;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@WireMockTest
class CurseForgeLikeInstallerTest {
    @TempDir
    Path tempDir;

    @Test
    void checksModpackUpdates(WireMockRuntimeInfo wmInfo) {
        Manifests.save(tempDir, CurseForgeInstaller.CURSEFORGE_ID,
            CurseForgeManifest.builder().modId(100).fileId(1).build());
        // Resolve the modpack category and distinguish the installed pack from another pack.
        stubFor(get(urlPathEqualTo("/v1/categories"))
            .willReturn(jsonResponse("{\"data\":[{\"id\":4471,\"slug\":\"modpacks\"}]}", 200)));
        stubFor(get(urlPathEqualTo("/v1/mods/search"))
            .withQueryParam("slug", equalTo("pack"))
            .willReturn(jsonResponse("{\"data\":[{\"id\":100}]}", 200)));
        stubFor(get(urlPathEqualTo("/v1/mods/search"))
            .withQueryParam("slug", equalTo("other"))
            .willReturn(jsonResponse("{\"data\":[{\"id\":200}]}", 200)));
        // Provide the installed file and candidates newer than, older than, or missing a date.
        stubFor(get(urlPathEqualTo("/v1/mods/100/files"))
            .willReturn(jsonResponse("""
                {"data":[
                  {"id":1,"fileName":"same.zip"},
                  {"id":2,"fileName":"new.zip","fileDate":"2024-01-02T00:00:00Z"},
                  {"id":3,"fileName":"old.zip","fileDate":"2023-12-31T00:00:00Z"},
                  {"id":4,"fileName":"undated.zip"}
                ]}
                """, 200)));
        // The installed file's full metadata supplies the comparison date.
        stubFor(get(urlPathEqualTo("/v1/mods/100/files/1"))
            .willReturn(jsonResponse("{\"data\":{\"id\":1,\"fileDate\":\"2024-01-01T00:00:00Z\"}}", 200)));

        final CurseForgeInstaller installer = new CurseForgeInstaller(tempDir, tempDir.resolve("results"));
        installer.setApiBaseUrl(wmInfo.getHttpBaseUrl());
        installer.setApiKey("key");
        installer.setSharedFetchOptions(Options.builder().build());

        // The installed file needs no date comparison, even if its listing has no date.
        assertThat(installer.hasModpackUpdate("pack", "same")).isFalse();
        verify(0, getRequestedFor(urlPathEqualTo("/v1/mods/100/files/1")));

        // Different file IDs are updates only when published later.
        assertThat(installer.hasModpackUpdate("pack", "new")).isTrue();
        assertThat(installer.hasModpackUpdate("pack", "old")).isFalse();
        assertThatThrownBy(() -> installer.hasModpackUpdate("pack", "undated"))
            .isInstanceOf(GenericException.class)
            .hasMessageContaining("Could not compare publication dates");

        // A different modpack is rejected before resolving its files.
        assertThatThrownBy(() -> installer.hasModpackUpdate("other", null))
            .isInstanceOf(InvalidParameterException.class)
            .hasMessageContaining("does not match");
        verify(0, getRequestedFor(urlPathEqualTo("/v1/mods/200/files")));
    }

    /*
Scenarios to test

###
Duplicated slug for modpack and mod (hyperion)

###
Exclude/include by "gameVersions"

    "gameVersions": [
      "Client",
      "1.16.5",
      "Forge"
    ],

Reject
### Oculus mc1.16.5-1.4.5
GET https://api.curse.tools/v1/cf/mods/581495/files/4300427


Keep
    ### [Fabric] Resourceful Lib 1.2.2
GET https://api.curse.tools/v1/cf/mods/570073/files/4326308
        "gameVersions": [
      "1.19.3",
      "Fabric",
      "Client",
      "Server"
    ],

  ### Patchouli-1.19.2-77.jar
GET https://api.curse.tools/v1/cf/mods/306770/files/4031402
  "gameVersions": [
      "1.19.2",
      "Forge"
    ],

     */

    @Test
    @EnabledIfSystemProperty(named = "testEnableManualTests", matches = "true", disabledReason = "For manual recording")
    void testManual() throws IOException {
        final Path resultsFile = tempDir.resolve(".results.env");

        final CurseForgeInstaller installer = new CurseForgeInstaller(tempDir, resultsFile);
        installer.install("all-the-mods-8", "1.0.4", null);

        assertThat(tempDir)
            .isNotEmptyDirectory();
    }
}