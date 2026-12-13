package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentic.sdlc.util.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

/** Small JSON-over-HTTP helper with retries for the REST-based providers. */
final class HttpJson {
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private static final int MAX_ATTEMPTS = 3;

    /** Not instantiable: static members only. */
    private HttpJson() {}

    /**
     * Sends a JSON request, retrying 429, 5xx, timeouts and connection errors up to three times with backoff.
     *
     * @param method  HTTP method
     * @param url     full URL
     * @param headers extra headers (auth); never logged
     * @param body    request body serialized as JSON, or {@code null} for none
     * @param timeout per-attempt timeout
     * @param vendor  provider name used in error messages
     * @return the parsed response body
     * @throws LlmException TRANSIENT after retries, or UNAVAILABLE for other 4xx errors
     */
    static JsonNode call(String method, String url, Map<String, String> headers, Object body, Duration timeout, String vendor) {
        LlmException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                        .header("Content-Type", "application/json");
                headers.forEach(b::header);
                b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Json.write(body)));
                HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
                int sc = r.statusCode();
                if (sc / 100 == 2) return Json.readTree(r.body());
                String msg = vendor + " API error " + sc + ": " + errorMessage(r.body());
                if (sc == 429 || sc >= 500) {
                    last = new LlmException(LlmException.Kind.TRANSIENT, msg);
                } else {
                    throw new LlmException(LlmException.Kind.UNAVAILABLE, msg);
                }
            } catch (HttpTimeoutException e) {
                last = new LlmException(LlmException.Kind.TRANSIENT, vendor + " request timed out", e);
            } catch (IOException e) {
                last = new LlmException(LlmException.Kind.TRANSIENT, vendor + " connection error: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException(LlmException.Kind.UNAVAILABLE, "interrupted", e);
            }
            try {
                Thread.sleep(1000L * attempt * attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw last;
            }
        }
        throw last;
    }

    /** Pulls the human-readable message out of an error body; never echoes request headers. */
    private static String errorMessage(String body) {
        try {
            JsonNode n = Json.readTree(body);
            JsonNode e = n.path("error");
            String m = e.isTextual() ? e.asText() : e.path("message").asText("");
            if (!m.isBlank()) return m;
        } catch (RuntimeException ignored) {
            // not JSON
        }
        return body.length() > 300 ? body.substring(0, 300) + "…" : body;
    }

    /** Strips accidental ```json fences before parsing. */
    static String stripFences(String s) {
        String t = s.strip();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            int end = t.lastIndexOf("```");
            if (nl > 0 && end > nl) t = t.substring(nl + 1, end).strip();
        }
        return t;
    }
}
