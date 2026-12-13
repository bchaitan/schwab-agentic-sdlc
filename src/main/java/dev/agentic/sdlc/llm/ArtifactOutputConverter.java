package dev.agentic.sdlc.llm;

import org.springframework.ai.converter.StructuredOutputConverter;

/**
 * Spring AI output converter for the pipeline's artifact records.
 *
 * <p>It gives Spring AI the artifact's JSON Schema with nested types inlined (the native structured-output APIs
 * reject {@code $defs} references in some request shapes), and parses the reply with the same Jackson mapper the rest
 * of the orchestrator uses, so artifacts produced through Spring AI hash and validate exactly like before.
 *
 * @param <T> artifact record type
 */
final class ArtifactOutputConverter<T> implements StructuredOutputConverter<T> {

    private final Class<T> type;

    /** @param type artifact record class */
    ArtifactOutputConverter(Class<T> type) {
        this.type = type;
    }

    /** @return the artifact's JSON Schema, used by Spring AI for native structured output */
    @Override
    public String getJsonSchema() {
        return JsonSchemas.inlined(type);
    }

    /** @return format instructions, used only by models without native structured output */
    @Override
    public String getFormat() {
        return "Reply with a single JSON object and nothing else (no prose, no code fences). It must validate against"
                + " this JSON Schema:\n" + getJsonSchema();
    }

    /**
     * @param text the model's reply
     * @return the parsed artifact
     * @throws LlmException INVALID_OUTPUT if the text is not valid JSON for the type
     */
    @Override
    public T convert(String text) {
        return OpenAiProvider.parse(text, type);
    }
}
