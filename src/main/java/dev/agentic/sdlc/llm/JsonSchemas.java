package dev.agentic.sdlc.llm;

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
    /** Same schema with every nested type written in place (no {@code $defs}), for structured-output APIs. */
    private static final SchemaGenerator INLINE_GENERATOR = inlineGenerator();
    private static final Map<Class<?>, String> CACHE = new ConcurrentHashMap<>();
    private static final Map<Class<?>, String> INLINE_CACHE = new ConcurrentHashMap<>();

    /**
     * Strict structured-output APIs want every property listed as required (records always carry every field)
     * and no {@code $defs} indirection.
     */
    private static SchemaGenerator inlineGenerator() {
        SchemaGeneratorConfigBuilder b = new SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
                .with(new JacksonModule())
                .with(Option.FORBIDDEN_ADDITIONAL_PROPERTIES_BY_DEFAULT)
                .with(Option.INLINE_ALL_SCHEMAS);
        b.forFields().withRequiredCheck(f -> true);
        return new SchemaGenerator(b.build());
    }

    /** Not instantiable: static members only. */
    private JsonSchemas() {}

    /**
     * @param type artifact record class
     * @return its JSON Schema (draft 2020-12), cached per class
     */
    static String of(Class<?> type) {
        return CACHE.computeIfAbsent(type, t -> {
            var schema = GENERATOR.generateSchema(t);
            return schema.toString();
        });
    }

    /**
     * @param type artifact record class
     * @return its JSON Schema with all nested types inlined, cached per class
     */
    static String inlined(Class<?> type) {
        return INLINE_CACHE.computeIfAbsent(type, t -> INLINE_GENERATOR.generateSchema(t).toString());
    }

    /** Appended to the system prompt: the output contract. */
    static String instruction(Class<?> type) {
        return "\n\nOUTPUT FORMAT: reply with a single JSON object and nothing else (no prose, no code fences). "
                + "It must validate against this JSON Schema:\n" + of(type);
    }
}
