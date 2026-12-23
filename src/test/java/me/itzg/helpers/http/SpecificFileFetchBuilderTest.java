package me.itzg.helpers.http;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static me.itzg.helpers.http.Fetch.fetch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import me.itzg.helpers.errors.GenericException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@WireMockTest
class SpecificFileFetchBuilderTest {

    @Test
    void retriesInterruptedDownload(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path output = Files.writeString(tempDir.resolve("downloaded"), "original");
        stubFor(get("/file").inScenario("interrupted-file")
            .whenScenarioStateIs("Started")
            .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
            .willSetStateTo("recovered"));
        stubFor(get("/file").inScenario("interrupted-file")
            .whenScenarioStateIs("recovered")
            .willReturn(ok("complete content")));

        fetch(URI.create(wm.getHttpBaseUrl() + "/file")).toFile(output).execute();

        assertThat(output).hasContent("complete content");
        assertThat(tempDir.resolve("downloaded.download")).doesNotExist();
        verify(2, getRequestedFor(urlEqualTo("/file")));
    }

    @Test
    void exhaustedDownloadPreservesPreviousFile(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path output = Files.writeString(tempDir.resolve("downloaded"), "original");
        stubFor(get("/file").willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK)));

        assertThatThrownBy(() -> fetch(URI.create(wm.getHttpBaseUrl() + "/file")).toFile(output).execute())
            .hasRootCauseInstanceOf(reactor.netty.http.client.PrematureCloseException.class);

        assertThat(output).hasContent("original");
        assertThat(tempDir.resolve("downloaded.download")).doesNotExist();
        verify(4, getRequestedFor(urlEqualTo("/file")));
    }

    @Test
    void reportsCleanupFailure(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        // A non-empty directory cannot be opened as a download file or deleted during cleanup.
        final Path tempDownload = Files.createDirectory(tempDir.resolve("downloaded.download"));
        Files.writeString(tempDownload.resolve("keep"), "content");
        stubFor(get("/file").willReturn(ok("content")));

        assertThatThrownBy(() -> fetch(URI.create(wm.getHttpBaseUrl() + "/file"))
            .toFile(tempDir.resolve("downloaded")).execute())
            .isInstanceOf(GenericException.class)
            .hasMessageContaining("Unable to remove incomplete download")
            .satisfies(error -> assertThat(error.getSuppressed()).anyMatch(IOException.class::isInstance));
        verify(1, getRequestedFor(urlEqualTo("/file")));
    }

    @Test
    void handlesNotFound(WireMockRuntimeInfo wm, @TempDir Path tempDir) {
        stubFor(
            get(anyUrl())
                .willReturn(
                    notFound()
                )
        );

        final Path requestedOutputFile = tempDir.resolve("downloaded");

        assertThatThrownBy(
            fetch(URI.create(wm.getHttpBaseUrl() + "/file"))
            .toFile(requestedOutputFile)::execute
        )
            .isInstanceOf(FailedRequestException.class)
            .hasMessageContaining("404");

        assertThat(requestedOutputFile)
            .doesNotExist();
    }

    @Test
    void overwritesWhenNoConstraints(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path requestedOutputFile = tempDir.resolve("downloaded.txt");

        Files.write(requestedOutputFile, Collections.singletonList("original content"));

        stubFor(
            get("/requested.txt")
                .willReturn(
                    ok("new content")
                )
        );

        final Path result = fetch(URI.create(wm.getHttpBaseUrl() + "/requested.txt"))
            .toFile(requestedOutputFile)
            .execute();

        assertThat(result).isEqualTo(requestedOutputFile);

        assertThat(result)
            .exists()
            .hasContent("new content");
    }

    @Test
    void whenRequestSkipNotExists_butExists(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path requestedOutputFile = tempDir.resolve("downloaded.txt");

        Files.write(requestedOutputFile, Collections.singletonList("original content"));

        stubFor(
            get("/requested.txt")
                .willReturn(
                    ok("new content")
                )
        );

        final Path result = fetch(URI.create(wm.getHttpBaseUrl() + "/requested.txt"))
            .toFile(requestedOutputFile)
            .skipExisting(true)
            .execute();

        assertThat(result).isEqualTo(requestedOutputFile);

        assertThat(result)
            .exists()
            .hasContent("original content");
    }

    @Test
    void whenRequestSkipNotExists_butDisabled(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path requestedOutputFile = tempDir.resolve("mod.jar");
        final Path disabledFile = tempDir.resolve("mod.jar.disabled");

        Files.write(disabledFile, Collections.singletonList("original content"));

        stubFor(
            get("/mod.jar")
                .willReturn(
                    ok("new content")
                )
        );

        final Path result = fetch(URI.create(wm.getHttpBaseUrl() + "/mod.jar"))
            .toFile(requestedOutputFile)
            .skipExisting(true)
            .execute();

        assertThat(result).isEqualTo(disabledFile);
        assertThat(disabledFile).hasContent("original content");
        assertThat(requestedOutputFile).doesNotExist();
        verify(0, getRequestedFor(urlEqualTo("/mod.jar")));
    }

    @Test
    void disabledFileIgnoredWithoutSkipExisting(WireMockRuntimeInfo wm, @TempDir Path tempDir) throws IOException {
        final Path requestedOutputFile = tempDir.resolve("mod.jar");
        final Path disabledFile = tempDir.resolve("mod.jar.disabled");

        Files.write(disabledFile, Collections.singletonList("original content"));

        stubFor(
            get("/mod.jar")
                .willReturn(
                    ok("new content")
                )
        );

        final Path result = fetch(URI.create(wm.getHttpBaseUrl() + "/mod.jar"))
            .toFile(requestedOutputFile)
            .execute();

        assertThat(result).isEqualTo(requestedOutputFile);
        assertThat(requestedOutputFile).hasContent("new content");
    }

}
