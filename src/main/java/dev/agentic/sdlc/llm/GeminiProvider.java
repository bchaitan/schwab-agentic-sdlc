package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Google Gemini through the Gemini API generateContent endpoint (plain HTTPS, no SDK).
 * JSON output mode plus the artifact's JSON Schema in the system instruction.
 */
public final class GeminiProvider implements LlmProvider {

    private static final Set<String> BLOCKED = Set.of("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII");

    private final String model;
    private final String baseUrl;

    /** @param model Gemini model id, e.g. {@code gemini-4-carbon} */
    public GeminiProvider(String model) {
        this.model = model;
        this.baseUrl = baseUrl();
    }

    /**
     * @return the API base URL: system property {@code sdlc.gemini.baseUrl}, else {@code GEMINI_BASE_URL}, else the public endpoint
     */
    static String baseUrl() {
        String b = System.getProperty("sdlc.gemini.baseUrl", System.getenv("GEMINI_BASE_URL"));
        return b == null || b.isBlank() ? "https://generativelanguage.googleapis.com/v1beta" : b.replaceAll("/+$", "");
    }

    /** @return {@code gemini:<model>} */
    @Override
    public String name() {
        return "gemini:" + model;
    }

    /**
     * Calls generateContent in JSON mode with the artifact schema in the system instruction.
     * A blocked prompt or a SAFETY-type finish reason maps to REFUSAL; MAX_TOKENS maps to INVALID_OUTPUT.
     */
    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        String key = ProviderKeys.get("gemini")
                .orElseThrow(() -> new LlmException(LlmException.Kind.UNAVAILABLE, "no Gemini API key (enter one in the console or set GEMINI_API_KEY)"));
        long start = System.currentTimeMillis();
        Map<String, Object> body = Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", req.system() + JsonSchemas.instruction(type)))),
                "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", req.user())))),
                "generationConfig", Map.of("responseMimeType", "application/json", "maxOutputTokens", req.maxTokens()));
        String url = baseUrl + "/models/" + URLEncoder.encode(model, StandardCharsets.UTF_8) + ":generateContent";
        JsonNode r = HttpJson.call("POST", url, Map.of("x-goog-api-key", key), body, Duration.ofMinutes(10), "Gemini");

        String blocked = r.path("promptFeedback").path("blockReason").asText("");
        if (!blocked.isBlank()) throw new LlmException(LlmException.Kind.REFUSAL, "Gemini blocked the prompt (" + blocked + ")");
        JsonNode cand = r.path("candidates").path(0);
        String finish = cand.path("finishReason").asText("");
        if (BLOCKED.contains(finish)) throw new LlmException(LlmException.Kind.REFUSAL, "Gemini stopped the response (" + finish + ")");
        if (finish.equals("MAX_TOKENS")) throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "output truncated at maxOutputTokens=" + req.maxTokens());
        StringBuilder text = new StringBuilder();
        for (JsonNode p : cand.path("content").path("parts")) {
            if (p.path("thought").asBoolean(false)) continue;
            text.append(p.path("text").asText(""));
        }
        if (text.isEmpty()) throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "no text in Gemini response (finishReason=" + finish + ")");
        T value = OpenAiProvider.parse(text.toString(), type);
        JsonNode u = r.path("usageMetadata");
        return new LlmResult<>(value, name(), r.path("modelVersion").asText(model), u.path("promptTokenCount").asLong(),
                u.path("candidatesTokenCount").asLong(), System.currentTimeMillis() - start);
    }
}
