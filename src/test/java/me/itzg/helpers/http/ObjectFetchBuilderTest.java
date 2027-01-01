package me.itzg.helpers.http;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static me.itzg.helpers.http.Fetch.fetch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.Data;
import org.junit.jupiter.api.Test;

@WireMockTest
class ObjectFetchBuilderTest {

    @Data
    static class Content {
        private String name;
        private int count;
    }

    /**
     * WireMock's malformed-chunk fault does not preserve the JSON content type, so use a socket
     * to send valid JSON headers followed by a truncated response body.
     */
    @Test
    void retriesInterruptedJsonResponse() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(10000);
            // Serve the initial request and its retry while the client runs on the test thread.
            final CompletableFuture<Void> responses = CompletableFuture.runAsync(() -> {
                try {
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try (Socket socket = server.accept()) {
                            socket.setSoTimeout(10000);
                            final BufferedReader input = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                            String line;
                            while ((line = input.readLine()) != null && !line.isEmpty()) {
                                // Consume the request headers.
                            }
                            final byte[] body = (attempt == 0 ? "{\"name\":" : "{\"name\":\"recovered\",\"count\":1}")
                                .getBytes(StandardCharsets.UTF_8);
                            // The first response advertises more bytes than it sends before closing.
                            final String headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Connection: close\r\nContent-Length: " + (attempt == 0 ? body.length + 20 : body.length)
                                + "\r\n\r\n";
                            final OutputStream output = socket.getOutputStream();
                            output.write(headers.getBytes(StandardCharsets.US_ASCII));
                            output.write(body);
                            output.flush();
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            final Content result = fetch(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/interrupted"))
                .toObject(Content.class).assemble().block(Duration.ofSeconds(15));
            assertThat(result.getName()).isEqualTo("recovered");
            // Surface server-side failures and confirm both requests were handled.
            responses.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void retriesInterruptedStringResponse(WireMockRuntimeInfo wm) {
        stubFor(get("/interrupted-string").inScenario("interrupted-string")
            .whenScenarioStateIs("Started")
            .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
            .willSetStateTo("recovered"));
        stubFor(get("/interrupted-string").inScenario("interrupted-string")
            .whenScenarioStateIs("recovered")
            .willReturn(ok("recovered")));

        assertThat(fetch(URI.create(wm.getHttpBaseUrl() + "/interrupted-string")).asString().assemble().block())
            .isEqualTo("recovered");
        verify(2, getRequestedFor(urlEqualTo("/interrupted-string")));
    }

    @Test
    void doesNotRetryFormPost(WireMockRuntimeInfo wm) {
        stubFor(post("/interrupted").willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK)));

        assertThatThrownBy(() -> fetch(URI.create(wm.getHttpBaseUrl() + "/interrupted"))
            .sendForm(form -> form.attr("name", "value"))
            .toObject(Content.class).acceptContentTypes(Collections.emptyList()).assemble().block())
            .hasRootCauseInstanceOf(reactor.netty.http.client.PrematureCloseException.class);

        verify(1, postRequestedFor(urlEqualTo("/interrupted")));
    }

    @Test
    void basicScenario(WireMockRuntimeInfo wm) throws IOException {
        stubFor(
            get("/content")
                .withHeader("accept", WireMock.equalTo("application/json"))
                .willReturn(
                    jsonResponse(
                        "{\n"
                            + "  \"name\": \"alpha\",\n"
                            + "  \"count\": 5\n"
                            + "}",
                        200)
                )
        );

        final Content result = fetch(URI.create(wm.getHttpBaseUrl() + "/content"))
            .toObject(Content.class)
            .assemble()
            .block();

        assertThat(result)
            .extracting("name", "count")
            .contains("alpha", 5);
    }

    @Test
    void responseHasContentTypeWithCharset(WireMockRuntimeInfo wm) throws IOException {
        stubFor(
            get("/content")
                .withHeader("accept", WireMock.equalTo("application/json"))
                .willReturn(
                    okForContentType("application/json; charset=utf-8", "{}")
                )
        );

        final Content result = fetch(URI.create(wm.getHttpBaseUrl() + "/content"))
            .toObject(Content.class)
            .assemble()
            .block();

        assertThat(result)
            .isNotNull();
    }

    @Test
    void handlesNotFound(WireMockRuntimeInfo wm) {
        stubFor(get(anyUrl())
            .willReturn(notFound())
        );

        assertThatThrownBy(() ->
            fetch(URI.create(wm.getHttpBaseUrl()))
            .toObject(String.class)
            .assemble()
            .block()
        )
            .isInstanceOf(FailedRequestException.class)
            .hasMessageContaining("404");
        verify(1, getRequestedFor(anyUrl()));
    }

    @Test
    void verifyAllExpectedHeaders(WireMockRuntimeInfo wm) throws IOException {
        stubFor(get(anyUrl())
            .willReturn(jsonResponse("{}", 200))
        );

        final Content result = fetch(URI.create(wm.getHttpBaseUrl() + "/"))
            .header("x-custom", "customValue")
            .toObject(Content.class)
            .execute();

        assertThat(result).isNotNull();

        verify(
            getRequestedFor(urlEqualTo("/"))
                .withHeader("accept", WireMock.equalTo("application/json"))
                .withHeader("x-custom", WireMock.equalTo("customValue"))
                .withHeader("user-agent", WireMock.matching(
                    "mc-image-helper/[!#$%&'*+.^_`|~0-9A-Za-z-]+ \\(https://github\\.com/itzg/mc-image-helper; cmd=unspecified\\)"))
                .withHeader("x-fetch-session", WireMock.matching("[a-z0-9-]+"))
        );
    }
}