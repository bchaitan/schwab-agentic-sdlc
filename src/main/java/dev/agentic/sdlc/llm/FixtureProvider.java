package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.agentic.sdlc.util.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

/**
 * Deterministic replay provider. Returns recorded, human-reviewed model outputs
 * from {@code scenarios/<name>/fixtures/<key>.json}, trying the request's
 * fixture keys from most to least specific. Used for reproducible demos and CI
 * without credentials, and as the last link of the fallback chain. Reports and
 * the audit log always label output from this provider as non-live.
 *
 * <p>A JSON object field {@code "contentFrom": "relative/path"} is replaced by
 * {@code "content": <file text>} so recorded code changes are kept as real files.
 */
public final class FixtureProvider implements LlmProvider {

    private final Path dir;

    /** @param dir the scenario's fixtures directory */
    public FixtureProvider(Path dir) {
        this.dir = dir;
    }

    /** @return always {@code fixture} */
    @Override
    public String name() {
        return "fixture";
    }

    /**
     * Returns the first recorded output whose key matches, trying the request's fixture keys from most to least specific.
     *
     * @throws LlmException UNAVAILABLE if no fixture exists for any key, INVALID_OUTPUT if the file does not parse
     */
    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        long start = System.currentTimeMillis();
        for (String key : req.fixtureKeys()) {
            Path f = dir.resolve(key + ".json");
            if (Files.isRegularFile(f)) {
                try {
                    JsonNode tree = Json.mapper().readTree(f.toFile());
                    inlineContent(tree);
                    T value = Json.mapper().treeToValue(tree, type);
                    return new LlmResult<>(value, name() + ":" + key, "replay", 0, 0, System.currentTimeMillis() - start);
                } catch (IOException e) {
                    throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "bad fixture " + f + ": " + e.getMessage(), e);
                }
            }
        }
        throw new LlmException(LlmException.Kind.UNAVAILABLE, "no fixture for keys " + req.fixtureKeys() + " in " + dir);
    }

    /**
     * Replaces every {@code "contentFrom": path} field with the file's text, refusing paths outside the fixture directory.
     *
     * @param node JSON tree to rewrite in place
     */
    private void inlineContent(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            JsonNode from = obj.get("contentFrom");
            if (from != null && from.isTextual()) {
                Path p = dir.resolve(from.asText()).normalize();
                if (!p.startsWith(dir.normalize())) throw new SecurityException("fixture path escapes fixture dir: " + from);
                try {
                    obj.put("content", Files.readString(p));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                obj.remove("contentFrom");
            }
            Iterator<JsonNode> it = obj.elements();
            while (it.hasNext()) inlineContent(it.next());
        } else if (node instanceof ArrayNode arr) {
            arr.forEach(this::inlineContent);
        }
    }
}
