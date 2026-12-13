package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.workspace.Workspace;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic static analysis of a Java codebase used for brownfield reasoning:
 * classes, HTTP routes, public methods, and the internal dependency graph
 * (who uses whom). The LLM reasons over this map instead of guessing from raw
 * files, and the impact gate checks the LLM's answer against it.
 */
public final class RepoMap {

    /**
     * Facts about one Java type.
     *
     * @param path          workspace-relative file
     * @param pkg           package name
     * @param name          type name
     * @param kind          class, interface, record or enum
     * @param routes        HTTP routes it serves (Spring mapping annotations)
     * @param publicMethods names of its public methods
     * @param uses          other project types it references
     */
    public record ClassInfo(String path, String pkg, String name, String kind, List<String> routes,
                            List<String> publicMethods, Set<String> uses) {}

    private static final Pattern PKG = Pattern.compile("^package\\s+([\\w.]+);", Pattern.MULTILINE);
    private static final Pattern TYPE = Pattern.compile("(?:public\\s+)?(?:final\\s+|abstract\\s+|sealed\\s+)*(class|interface|record|enum)\\s+(\\w+)");
    private static final Pattern ROUTE = Pattern.compile("@(Get|Post|Put|Delete|Patch|Request)Mapping\\s*\\(\\s*(?:value\\s*=\\s*|path\\s*=\\s*)?\"([^\"]*)\"");
    private static final Pattern CLASS_ROUTE = Pattern.compile("@RequestMapping\\s*\\(\\s*(?:value\\s*=\\s*|path\\s*=\\s*)?\"([^\"]*)\"\\s*\\)\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*public\\s+(?:final\\s+)?class");
    private static final Pattern METHOD = Pattern.compile("public\\s+(?:static\\s+)?(?:<[^>]+>\\s+)?([\\w<>,.?\\[\\] ]+)\\s+(\\w+)\\s*\\(");
    private static final Pattern IDENT = Pattern.compile("\\b([A-Z]\\w+)\\b");

    private final Map<String, ClassInfo> classes = new TreeMap<>();

    /**
     * Scans every {@code .java} file under {@code src/main/java} with regular expressions (no compilation needed).
     *
     * @param ws the workspace to scan
     * @return the map; empty for a greenfield workspace
     */
    public static RepoMap build(Workspace ws) {
        RepoMap map = new RepoMap();
        Map<String, String> raw = new HashMap<>();
        for (String path : ws.listFiles()) {
            if (!path.endsWith(".java")) continue;
            raw.put(path, ws.read(path));
        }
        Map<String, String> nameToPath = new HashMap<>();
        Map<String, String[]> parsedHeader = new HashMap<>();
        for (var e : raw.entrySet()) {
            Matcher tm = TYPE.matcher(e.getValue());
            if (!tm.find()) continue;
            nameToPath.put(tm.group(2), e.getKey());
            Matcher pm = PKG.matcher(e.getValue());
            parsedHeader.put(e.getKey(), new String[] {pm.find() ? pm.group(1) : "", tm.group(2), tm.group(1)});
        }
        for (var e : raw.entrySet()) {
            String[] h = parsedHeader.get(e.getKey());
            if (h == null) continue;
            String src = e.getValue();
            String prefix = "";
            Matcher cr = CLASS_ROUTE.matcher(src);
            if (cr.find()) prefix = cr.group(1);
            List<String> routes = new ArrayList<>();
            Matcher rm = ROUTE.matcher(src);
            while (rm.find()) {
                if (rm.group(1).equals("Request") && prefix.equals(rm.group(2))) continue;
                String verb = rm.group(1).equals("Request") ? "ANY" : rm.group(1).toUpperCase(Locale.ROOT);
                routes.add(verb + " " + prefix + rm.group(2));
            }
            List<String> methods = new ArrayList<>();
            Matcher mm = METHOD.matcher(src);
            while (mm.find()) {
                if (!mm.group(2).equals(h[1])) methods.add(mm.group(2));
            }
            Set<String> uses = new TreeSet<>();
            Matcher im = IDENT.matcher(stripComments(src));
            while (im.find()) {
                String id = im.group(1);
                if (!id.equals(h[1]) && nameToPath.containsKey(id)) uses.add(id);
            }
            map.classes.put(h[1], new ClassInfo(e.getKey(), h[0], h[1], h[2], routes, methods, uses));
        }
        return map;
    }

    /**
     * @param s Java source
     * @return the source without block and line comments
     */
    private static String stripComments(String s) {
        return s.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    }

    /** @return all scanned types, sorted by name */
    public Collection<ClassInfo> classes() {
        return classes.values();
    }

    /** @return true if no Java types were found */
    public boolean isEmpty() {
        return classes.isEmpty();
    }

    /** Classes that (transitively) depend on the given class: the blast radius of changing it. */
    public Set<String> dependentsOf(String className) {
        Set<String> out = new TreeSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(className));
        while (!q.isEmpty()) {
            String cur = q.poll();
            for (ClassInfo c : classes.values()) {
                if (c.uses().contains(cur) && out.add(c.name())) q.add(c.name());
            }
        }
        return out;
    }

    /** Deterministic first-pass candidates: classes whose names/routes/methods match requirement keywords, plus their dependents. */
    public Map<String, String> candidates(Collection<String> keywords) {
        Map<String, String> out = new TreeMap<>();
        for (ClassInfo c : classes.values()) {
            String hay = (c.name() + " " + String.join(" ", c.routes()) + " " + String.join(" ", c.publicMethods())).toLowerCase(Locale.ROOT);
            for (String k : keywords) {
                if (k.length() >= 4 && hay.contains(k.toLowerCase(Locale.ROOT))) {
                    out.putIfAbsent(c.path(), "matches requirement keyword '" + k + "'");
                }
            }
        }
        for (String path : List.copyOf(out.keySet())) {
            classes.values().stream().filter(c -> c.path().equals(path)).findFirst().ifPresent(c ->
                    dependentsOf(c.name()).forEach(d -> out.putIfAbsent(classes.get(d).path(), "depends on " + c.name())));
        }
        return out;
    }

    /** @return a compact text rendering of the map for the model prompt */
    public String render() {
        StringBuilder sb = new StringBuilder();
        for (ClassInfo c : classes.values()) {
            sb.append("- ").append(c.path()).append(" [").append(c.kind()).append(' ').append(c.name()).append("]\n");
            if (!c.routes().isEmpty()) sb.append("    routes: ").append(String.join(", ", c.routes())).append('\n');
            if (!c.publicMethods().isEmpty()) sb.append("    public: ").append(String.join(", ", c.publicMethods())).append('\n');
            if (!c.uses().isEmpty()) sb.append("    uses: ").append(String.join(", ", c.uses())).append('\n');
        }
        return sb.toString();
    }
}
