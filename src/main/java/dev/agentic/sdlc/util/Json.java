package dev.agentic.sdlc.util;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;

import java.io.IOException;
import java.nio.file.Path;

/** JSON/YAML helpers. Canonical form (sorted keys) is used for content hashing. */
public final class Json {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .addModule(new Jdk8Module())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final ObjectMapper CANONICAL = JsonMapper.builder()
            .addModule(new Jdk8Module())
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
    private static final ObjectMapper PRETTY = MAPPER.copy().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** Not instantiable: static members only. */
    private Json() {}

    /**
     * @param o value to serialize
     * @return compact JSON
     */
    public static String write(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param o value to serialize
     * @return indented JSON
     */
    public static String pretty(Object o) {
        try {
            return PRETTY.writeValueAsString(o);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Serializes with sorted keys so equal content always yields the same text (used for content hashing).
     *
     * @param o value to serialize
     * @return canonical JSON
     */
    public static String writeCanonical(Object o) {
        try {
            // round-trip through a tree so records and maps get identical key ordering
            return CANONICAL.writeValueAsString(CANONICAL.readTree(MAPPER.writeValueAsString(o)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param json JSON text
     * @param type target type
     * @param <T>  target type
     * @return the parsed value
     * @throws IllegalArgumentException if the JSON is invalid for the type
     */
    public static <T> T read(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid JSON for " + type.getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * @param file JSON file
     * @param type target type
     * @param <T>  target type
     * @return the parsed value
     */
    public static <T> T read(Path file, Class<T> type) {
        try {
            return MAPPER.readValue(file.toFile(), type);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid JSON in " + file + ": " + e.getMessage(), e);
        }
    }

    /**
     * @param file YAML file
     * @param type target type
     * @param <T>  target type
     * @return the parsed value
     */
    public static <T> T readYaml(Path file, Class<T> type) {
        try {
            return YAML.readValue(file.toFile(), type);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid YAML in " + file + ": " + e.getMessage(), e);
        }
    }

    /**
     * @param json JSON text, may be {@code null}
     * @return the parsed tree, or a null node
     */
    public static com.fasterxml.jackson.databind.JsonNode readTree(String json) {
        try {
            return json == null ? MAPPER.nullNode() : MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid JSON: " + e.getMessage(), e);
        }
    }

    /** @return the shared lenient mapper (unknown properties ignored) */
    public static ObjectMapper mapper() {
        return MAPPER;
    }
}
