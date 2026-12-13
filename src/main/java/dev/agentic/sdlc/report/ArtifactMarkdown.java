package dev.agentic.sdlc.report;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentic.sdlc.graph.PipelineGraph;

import java.util.*;

/**
 * Renders a stage artifact as a readable Markdown document for reviewers.
 *
 * <p>Artifacts are stored as JSON because agents, gates and the re-planner consume them. People reviewing a
 * checkpoint read this Markdown version instead. The renderer walks the JSON generically, so it keeps working when
 * an artifact gains fields, with special layouts for the shapes that matter most to a reviewer: decisions
 * (with rationale and rejected alternatives), plan tasks, file changes (as code blocks) and lists of records
 * (as tables).
 */
public final class ArtifactMarkdown {

    private static final Map<String, String> TITLES = Map.of(
            PipelineGraph.REQUIREMENTS, "Requirements specification",
            PipelineGraph.IMPACT, "Impact analysis",
            PipelineGraph.DESIGN, "Design document",
            PipelineGraph.PLAN, "Implementation plan",
            PipelineGraph.IMPLEMENT, "Code change set",
            PipelineGraph.TEST, "Test report",
            PipelineGraph.SECURITY, "Security report",
            PipelineGraph.DOCS, "Documentation change set",
            PipelineGraph.RELEASE, "Release readiness report");

    private ArtifactMarkdown() {}

    /**
     * Renders one artifact.
     *
     * @param stage    stage that produced the artifact, e.g. {@code plan}
     * @param artifact the artifact as a JSON tree
     * @param hash     content hash of the artifact, or {@code null}
     * @return the Markdown document
     */
    public static String render(String stage, JsonNode artifact, String hash) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(title(stage)).append("\n\n");
        md.append("*Stage:* `").append(stage).append('`');
        if (hash != null) md.append(" · *content hash:* `").append(hash, 0, Math.min(12, hash.length())).append('`');
        md.append("\n\n");
        if (artifact == null || !artifact.isObject()) {
            md.append("```json\n").append(artifact).append("\n```\n");
            return md.toString();
        }
        // short scalar fields first, as a key/value table
        List<String[]> facts = new ArrayList<>();
        artifact.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v.isValueNode() && !isLong(v)) facts.add(new String[]{label(e.getKey()), v.isNull() ? "" : v.asText()});
        });
        if (!facts.isEmpty()) {
            md.append("| Field | Value |\n|---|---|\n");
            facts.forEach(f -> md.append("| ").append(cell(f[0])).append(" | ").append(cell(f[1])).append(" |\n"));
            md.append('\n');
        }
        artifact.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v.isValueNode() && !isLong(v)) return;
            section(md, "## ", e.getKey(), v);
        });
        return md.toString();
    }

    /** Title shown for a stage's artifact. */
    private static String title(String stage) {
        return TITLES.getOrDefault(stage, label(stage));
    }

    /** Writes one field as a section with the given heading level. */
    private static void section(StringBuilder md, String level, String key, JsonNode v) {
        md.append(level).append(label(key)).append("\n\n");
        if (v.isValueNode()) {
            String s = v.asText();
            if (key.toLowerCase(Locale.ROOT).contains("output") || key.equals("diffStat")) md.append("```\n").append(s.strip()).append("\n```\n\n");
            else md.append(s.strip()).append("\n\n");
        } else if (v.isArray() && v.isEmpty()) {
            md.append("*None.*\n\n");
        } else if (v.isArray() && allValues(v)) {
            v.forEach(x -> md.append("- ").append(oneLine(x.asText())).append('\n'));
            md.append('\n');
        } else if (v.isArray() && key.equals("decisions")) {
            v.forEach(d -> decision(md, d));
        } else if (v.isArray() && key.equals("files") && hasField(v, "content")) {
            v.forEach(f -> fileChange(md, f));
        } else if (v.isArray() && key.equals("tasks")) {
            v.forEach(t -> task(md, t));
        } else if (v.isArray() && allFlatObjects(v)) {
            table(md, v);
        } else if (v.isArray()) {
            String sub = deeper(level);
            int i = 1;
            for (JsonNode x : v) {
                md.append(sub).append(label(key)).append(' ').append(i++).append("\n\n");
                object(md, x, deeper(sub));
            }
        } else {
            object(md, v, deeper(level));
        }
    }

    /** The next heading level down, capped at level 6. */
    private static String deeper(String level) {
        String h = level.trim();
        return (h.length() < 6 ? h + "#" : h) + " ";
    }

    /** Writes the fields of a nested object. */
    private static void object(StringBuilder md, JsonNode o, String level) {
        if (!o.isObject()) { md.append(oneLine(o.asText())).append("\n\n"); return; }
        o.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v.isValueNode() && !isLong(v)) md.append("- **").append(label(e.getKey())).append(":** ").append(oneLine(v.asText())).append('\n');
        });
        md.append('\n');
        o.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (!(v.isValueNode() && !isLong(v))) section(md, level, e.getKey(), v);
        });
    }

    /** A decision: statement, rationale, rejected alternatives. */
    private static void decision(StringBuilder md, JsonNode d) {
        md.append("### ").append(text(d, "id")).append(": ").append(oneLine(text(d, "statement"))).append("\n\n");
        if (!text(d, "rationale").isBlank()) md.append("**Why:** ").append(text(d, "rationale").strip()).append("\n\n");
        JsonNode alts = d.path("alternatives");
        if (alts.isArray() && !alts.isEmpty()) {
            md.append("**Alternatives considered:**\n\n");
            alts.forEach(a -> md.append("- ").append(oneLine(a.asText())).append('\n'));
            md.append('\n');
        }
        d.fields().forEachRemaining(e -> {
            if (List.of("id", "statement", "rationale", "alternatives").contains(e.getKey())) return;
            if (e.getValue().isValueNode()) md.append("- **").append(label(e.getKey())).append(":** ").append(oneLine(e.getValue().asText())).append('\n');
        });
        md.append('\n');
    }

    /** A plan task: title, description, dependencies, files, acceptance criteria and risk. */
    private static void task(StringBuilder md, JsonNode t) {
        md.append("### ").append(text(t, "id")).append(": ").append(oneLine(text(t, "title"))).append("\n\n");
        if (!text(t, "description").isBlank()) md.append(text(t, "description").strip()).append("\n\n");
        if (t.hasNonNull("risk")) md.append("- **Risk:** ").append(text(t, "risk")).append('\n');
        md.append("- **Depends on:** ").append(join(t.path("dependsOn"), "none")).append('\n');
        md.append("- **Files:** ").append(join(t.path("files"), "none")).append("\n\n");
        JsonNode ac = t.path("acceptanceCriteria");
        if (ac.isArray() && !ac.isEmpty()) {
            md.append("**Acceptance criteria:**\n\n");
            ac.forEach(a -> md.append("- ").append(oneLine(a.asText())).append('\n'));
            md.append('\n');
        }
        JsonNode pr = t.path("provides");
        if (pr.isArray() && !pr.isEmpty()) {
            md.append("**Provides (contract):**\n\n");
            pr.forEach(a -> md.append("- `").append(oneLine(a.asText()).replace("`", "'")).append("`\n"));
            md.append('\n');
        }
    }

    /** A file change: path, action and the full content as a fenced code block. */
    private static void fileChange(StringBuilder md, JsonNode f) {
        String path = text(f, "path");
        md.append("### `").append(path).append("` (").append(text(f, "action")).append(")\n\n");
        String content = text(f, "content");
        if (content.isEmpty()) { md.append("*No content (deleted).*\n\n"); return; }
        String fence = content.contains("```") ? "~~~~" : "```";
        md.append(fence).append(language(path)).append('\n').append(content);
        if (!content.endsWith("\n")) md.append('\n');
        md.append(fence).append("\n\n");
    }

    /** A list of flat records as a table. */
    private static void table(StringBuilder md, JsonNode rows) {
        LinkedHashSet<String> cols = new LinkedHashSet<>();
        rows.forEach(r -> r.fieldNames().forEachRemaining(cols::add));
        md.append('|');
        cols.forEach(c -> md.append(' ').append(cell(label(c))).append(" |"));
        md.append("\n|");
        cols.forEach(c -> md.append("---|"));
        md.append('\n');
        rows.forEach(r -> {
            md.append('|');
            cols.forEach(c -> {
                JsonNode v = r.path(c);
                String s = v.isArray() ? join(v, "") : v.isMissingNode() || v.isNull() ? "" : v.asText();
                md.append(' ').append(cell(s)).append(" |");
            });
            md.append('\n');
        });
        md.append('\n');
    }

    /** Code-fence language for a file path. */
    private static String language(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        int dot = p.lastIndexOf('.');
        String ext = dot < 0 ? "" : p.substring(dot + 1);
        return switch (ext) {
            case "java" -> "java";
            case "md" -> "markdown";
            case "xml" -> "xml";
            case "yml", "yaml" -> "yaml";
            case "json" -> "json";
            case "properties" -> "properties";
            case "py" -> "python";
            case "ts" -> "typescript";
            case "js" -> "javascript";
            case "sh" -> "bash";
            case "sql" -> "sql";
            case "html" -> "html";
            default -> "";
        };
    }

    /** True for text that should get its own section instead of a table cell. */
    private static boolean isLong(JsonNode v) {
        return v.isTextual() && (v.asText().length() > 120 || v.asText().contains("\n"));
    }

    private static boolean allValues(JsonNode arr) {
        for (JsonNode x : arr) if (!x.isValueNode()) return false;
        return true;
    }

    private static boolean allFlatObjects(JsonNode arr) {
        for (JsonNode x : arr) {
            if (!x.isObject()) return false;
            for (Iterator<JsonNode> it = x.elements(); it.hasNext(); ) {
                JsonNode v = it.next();
                if (!(v.isValueNode() || (v.isArray() && allValues(v)))) return false;
                if (v.isTextual() && v.asText().contains("\n")) return false;
            }
        }
        return true;
    }

    private static boolean hasField(JsonNode arr, String field) {
        for (JsonNode x : arr) if (x.has(field)) return true;
        return false;
    }

    private static String text(JsonNode o, String field) {
        JsonNode v = o.path(field);
        return v.isMissingNode() || v.isNull() ? "" : v.asText();
    }

    private static String join(JsonNode arr, String empty) {
        if (!arr.isArray() || arr.isEmpty()) return empty;
        StringJoiner j = new StringJoiner(", ");
        arr.forEach(x -> j.add(x.asText()));
        return j.toString();
    }

    private static String oneLine(String s) {
        return s.strip().replace("\r", "").replace("\n", " ");
    }

    private static String cell(String s) {
        return oneLine(s).replace("|", "\\|");
    }

    /**
     * Turns a JSON field name into a heading: {@code nonFunctional} becomes "Non-functional",
     * {@code outOfScope} becomes "Out of scope".
     *
     * @param key field name
     * @return human-readable label
     */
    static String label(String key) {
        if (key.equals("nonFunctional")) return "Non-functional requirements";
        if (key.equals("functional")) return "Functional requirements";
        if (key.equals("impactedApis")) return "Impacted APIs";
        String spaced = key.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ').toLowerCase(Locale.ROOT);
        return spaced.isEmpty() ? key : Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }
}
