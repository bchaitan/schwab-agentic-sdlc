package dev.agentic.sdlc;

import dev.agentic.sdlc.server.ApiServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Smoke tests for the web console API: read endpoints, input validation and the static UI fallback. */
class ApiServerTest {

    @TempDir Path home;
    ApiServer server;
    int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        Files.createDirectories(home.resolve("scenarios/demo"));
        Files.writeString(home.resolve("scenarios/demo/scenario.yaml"),
                "name: demo\ntype: GREENFIELD\ndescription: test\nrequirement: Build something\n");
        Path ui = Files.createDirectories(home.resolve("ui"));
        Files.writeString(ui.resolve("index.html"), "<html>console</html>");
        try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
        server = new ApiServer(home, port, ui);
        server.start();
    }

    @AfterEach
    void stop() { server.stop(); }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void readEndpointsWork() throws Exception {
        assertThat(get("/api/health").body()).contains("\"status\":\"UP\"");
        assertThat(get("/api/graph").body()).contains("release_review").contains("feedbackTarget");
        assertThat(get("/api/scenarios").body()).contains("\"name\":\"demo\"");
        assertThat(get("/api/runs").body()).isEqualTo("[]");
        assertThat(get("/api/audit/verify").body()).contains("\"intact\":true");
    }

    @Test
    void errorsAreJsonWithProperStatus() throws Exception {
        assertThat(get("/api/runs/nope").statusCode()).isEqualTo(404);
        assertThat(get("/api/runs/nope/download").statusCode()).isEqualTo(404);
        assertThat(get("/api/does-not-exist").statusCode()).isEqualTo(404);
        HttpResponse<String> bad = post("/api/runs", "{\"scenario\":\"../etc\"}");
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(bad.body()).contains("error");
        HttpResponse<String> noKey = post("/api/runs", "{\"scenario\":\"demo\",\"mode\":\"claude\"}");
        // without an API key in the environment live mode is refused; with one it would start
        if (System.getenv("ANTHROPIC_API_KEY") == null && System.getenv("ANTHROPIC_AUTH_TOKEN") == null) {
            assertThat(noKey.statusCode()).isEqualTo(400);
        }
    }

    @Test
    void servesTheUiWithSpaFallbackAndBlocksTraversal() throws Exception {
        assertThat(get("/").body()).contains("console");
        assertThat(get("/some/client/route").body()).contains("console");
        assertThat(get("/..%2f..%2fetc/passwd").body()).doesNotContain("root:");
    }
}
