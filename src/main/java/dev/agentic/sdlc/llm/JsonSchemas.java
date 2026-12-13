package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.victools.jsonschema.generator.Option;
import com.github.victools.jsonschema.generator.OptionPreset;
import com.github.victools.jsonschema.generator.SchemaGenerator;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import com.github.victools.jsonschema.generator.SchemaVersion;
import com.github.victools.jsonschema.module.jackson.JacksonModule;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** JSON Schema for an artifact record, for providers that take the schema in the prompt. */
final class JsonSchemas {
    private static final SchemaGenerator GENERATOR = new SchemaGenerator(
            new SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
                    .with(new JacksonModule())
                    .with(Option.FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT)
                    .build());
    private static final Map<Class<?>, String> CACHE = new ConcurrentHashMap<>();

    /** Not instantiable: static members only. */
    private JsonSchemas() {}

    /**
     * @param type artifact record class
     * @return its JSON Schema (draft 2020-12), cached per class
     */
    static String of(Class<?> type) {
        return CACHE.computeIfAbsent(type, t -> {
            ObjectNode schema = GENERATOR.generateSchema(t);
            return schema.toString();
        });
    }

    /** Appended to the system prompt: the output contract. */
    static String instruction(Class<?> type) {
        return "\n\nOUTPUT FORMAT: reply with a single JSON object and nothing else (no prose, no code fences). "
                + "It must validate against this JSON Schema:\n" + of(type);
    }
}
