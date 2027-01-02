package me.itzg.helpers.forge;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.nio.file.Path;
import me.itzg.helpers.errors.GenericException;
import me.itzg.helpers.http.Fetch;
import me.itzg.helpers.http.SharedFetch;
import me.itzg.helpers.http.SharedFetch.Options;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@WireMockTest
class ForgeInstallerResolverTest {

    @Test
    void reportsTriedUrlsWhenInstallerNotFound(WireMockRuntimeInfo wmInfo, @TempDir Path tempDir) {
        final String minecraftVersion = "1.20.1";
        final String forgeVersion = "47.2.0";
        final String baseUrl = wmInfo.getHttpBaseUrl();

        try (SharedFetch sharedFetch = Fetch.sharedFetch("install-forge", Options.builder().build())) {
            final ForgeInstallerResolver resolver = new ForgeInstallerResolver(
                sharedFetch, minecraftVersion, forgeVersion,
                baseUrl + "/promotions_slim.json",
                baseUrl
            );

            assertThatThrownBy(() -> resolver.download(minecraftVersion, forgeVersion, tempDir))
                .isInstanceOf(GenericException.class)
                .hasMessage("Failed to locate forge installer for Minecraft 1.20.1 Forge 47.2.0; tried: "
                    + baseUrl + "/net/minecraftforge/forge/1.20.1-47.2.0/forge-1.20.1-47.2.0-installer.jar, "
                    + baseUrl + "/net/minecraftforge/forge/1.20.1-47.2.0-1.20.1/forge-1.20.1-47.2.0-1.20.1-installer.jar, "
                    + baseUrl + "/net/minecraftforge/forge/1.20.1-47.2.0-mc172/forge-1.20.1-47.2.0-mc172-installer.jar");

            verify(3, getRequestedFor(urlPathMatching("/net/minecraftforge/forge/.*-installer.jar")));
        }
    }
}
