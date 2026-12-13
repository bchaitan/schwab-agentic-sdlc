package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentic.sdlc.util.Json;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OpenAI models through the Responses API (plain HTTPS, no SDK). The artifact's
 * JSON Schema goes into the instructions and JSON mode is on; the reply is parsed
 * into the same record the Claude provider returns, so agents cannot tell the difference.
 */
public final class OpenAiProvider implements LlmProvider {

    private final String model;
    private final String baseUrl;

    /** @param model OpenAI model id, e.g. {@code gpt-6.3-astra} */
    public OpenAiProvider(String model) {
        this.model = model;
        this.baseUrl = baseUrl();
    }

    /**
     * @return the API base URL: system property {@code sdlc.openai.baseUrl}, else {@code OPENAI_BASE_URL}, else the public endpoint
     */
    static String baseUrl() {
        String b = System.getProperty("sdlc.openai.baseUrl", System.getenv("OPENAI_BASE_URL"));
        return b == null || b.isBlank() ? "https://api.openai.com/v1" : b.replaceAll("/+$", "");
    }

    /** @return {@code openai:<model>} */
    @Override
    public String name() {
        return "openai:" + model;
    }

    /**
     * Calls the Responses API in JSON mode with the artifact schema in the instructions.
     * An incomplete response for content_filter or a refusal item maps to REFUSAL; truncation maps to INVALID_OUTPUT.
     */
    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        String key = ProviderKeys.get("openai")
                .orElseThrow(() -> new LlmException(LlmException.Kind.UNAVAILABLE, "no OpenAI API key (enter one in the console or set OPENAI_API_KEY)"));
        long start = System.currentTimeMillis();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("instructions", req.system() + JsonSchemas.instruction(type));
        body.put("input", req.user());
        body.put("max_output_tokens", req.maxTokens());
        body.put("text", Map.of("format", Map.of("type", "json_object")));
        body.put("store", false);
        JsonNode r = HttpJson.call("POST", baseUrl + "/responses", Map.of("Authorization", "Bearer " + key), body,
                Duration.ofMinutes(10), "OpenAI");

        if ("incomplete".equals(r.path("status").asText())) {
            String reason = r.path("incomplete_details").path("reason").asText("unknown");
            if (reason.equals("content_filter")) throw new LlmException(LlmException.Kind.REFUSAL, "OpenAI content filter stopped the response");
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "response incomplete (" + reason + "), max_output_tokens=" + req.maxTokens());
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode item : r.path("output")) {
            if (!"message".equals(item.path("type").asText())) continue;
            for (JsonNode c : item.path("content")) {
                if ("refusal".equals(c.path("type").asText())) {
                    throw new LlmException(LlmException.Kind.REFUSAL, "model declined the request: " + c.path("refusal").asText());
                }
                if ("output_text".equals(c.path("type").asText())) text.append(c.path("text").asText());
            }
        }
        if (text.isEmpty()) throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "no text in OpenAI response");
        T value = parse(text.toString(), type);
        JsonNode u = r.path("usage");
        return new LlmResult<>(value, name(), r.path("model").asText(model), u.path("input_tokens").asLong(),
                u.path("output_tokens").asLong(), System.currentTimeMillis() - start);
    }

    /**
     * Parses model text into an artifact record, tolerating a surrounding code fence.
     *
     * @param text model output
     * @param type artifact record class
     * @param <T>  artifact type
     * @return the parsed record
     * @throws LlmException INVALID_OUTPUT if the text is not valid JSON for the type
     */
    static <T> T parse(String text, Class<T> type) {
        try {
            return Json.read(HttpJson.stripFences(text), type);
        } catch (RuntimeException e) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "could not parse structured output: " + e.getMessage(), e);
        }
    }
}
