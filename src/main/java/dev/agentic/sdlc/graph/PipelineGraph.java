package dev.agentic.sdlc.graph;

import java.util.*;

/** Immutable, validated DAG of stages. */
public final class PipelineGraph {

    public static final String REQUIREMENTS = "requirements";
    public static final String IMPACT = "impact_analysis";
    public static final String DESIGN = "design";
    public static final String PLAN = "plan";
    public static final String IMPLEMENT = "implement";
    public static final String TEST = "test";
    public static final String SECURITY = "security_review";
    public static final String DOCS = "docs";
    public static final String RELEASE = "release_review";

    private final LinkedHashMap<String, StageSpec> stages = new LinkedHashMap<>();
    private final List<String> topoOrder;

    /**
     * Builds and validates the graph.
     *
     * @param specs stage definitions
     * @throws IllegalArgumentException on duplicate stages, unknown dependencies, a cycle, or a feedback target that is not an ancestor
     */
    public PipelineGraph(List<StageSpec> specs) {
        for (StageSpec s : specs) {
            if (stages.put(s.name(), s) != null) throw new IllegalArgumentException("duplicate stage " + s.name());
        }
        for (StageSpec s : specs) {
            for (String d : s.dependsOn()) {
                if (!stages.containsKey(d)) throw new IllegalArgumentException(s.name() + " depends on unknown " + d);
            }
            if (s.feedbackTarget() != null && !ancestors(s.name()).contains(s.feedbackTarget())) {
                throw new IllegalArgumentException("feedback target of " + s.name() + " must be an ancestor");
            }
        }
        this.topoOrder = List.copyOf(computeTopo());
    }

    /** The default SDLC pipeline (docs/ARCHITECTURE.md §2.1). */
    public static PipelineGraph defaultSdlc() {
        return new PipelineGraph(List.of(
                StageSpec.of(REQUIREMENTS, List.of(), false, 2, ApprovalPolicy.NONE),
                StageSpec.of(IMPACT, List.of(REQUIREMENTS), false, 2, ApprovalPolicy.NONE),
                StageSpec.of(DESIGN, List.of(REQUIREMENTS), false, 2, ApprovalPolicy.NONE),
                StageSpec.of(PLAN, List.of(DESIGN, IMPACT), false, 2, ApprovalPolicy.MEDIUM_OR_HIGHER),
                StageSpec.of(IMPLEMENT, List.of(PLAN), true, 3, ApprovalPolicy.HIGH_ONLY),
                StageSpec.of(TEST, List.of(IMPLEMENT), false, 1, ApprovalPolicy.NONE).withFeedbackTarget(IMPLEMENT),
                StageSpec.of(SECURITY, List.of(IMPLEMENT), false, 1, ApprovalPolicy.NONE).withFeedbackTarget(IMPLEMENT),
                StageSpec.of(DOCS, List.of(IMPLEMENT), true, 2, ApprovalPolicy.NONE),
                StageSpec.of(RELEASE, List.of(TEST, SECURITY, DOCS), false, 1, ApprovalPolicy.ALWAYS)));
    }

    /**
     * @param name stage id
     * @return its definition
     * @throws IllegalArgumentException for an unknown stage
     */
    public StageSpec get(String name) {
        StageSpec s = stages.get(name);
        if (s == null) throw new IllegalArgumentException("unknown stage " + name);
        return s;
    }

    /** @return stage ids ordered so that every stage comes after its dependencies */
    public List<String> topologicalOrder() {
        return topoOrder;
    }

    /**
     * @param stage stage id
     * @return its position in topological order, or -1
     */
    public int indexOf(String stage) {
        return topoOrder.indexOf(stage);
    }

    /** All transitive dependents of a stage (excluding itself), in topological order. */
    public List<String> descendants(String stage) {
        Set<String> out = new HashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(stage));
        while (!q.isEmpty()) {
            String cur = q.poll();
            for (StageSpec s : stages.values()) {
                if (s.dependsOn().contains(cur) && out.add(s.name())) q.add(s.name());
            }
        }
        return topoOrder.stream().filter(out::contains).toList();
    }

    /**
     * @param stage stage id
     * @return all transitive dependencies of the stage (excluding itself)
     */
    public Set<String> ancestors(String stage) {
        Set<String> out = new HashSet<>();
        Deque<String> q = new ArrayDeque<>(stages.get(stage).dependsOn());
        while (!q.isEmpty()) {
            String cur = q.poll();
            if (out.add(cur)) q.addAll(stages.get(cur).dependsOn());
        }
        return out;
    }

    /**
     * Kahn's algorithm.
     *
     * @return a topological order
     * @throws IllegalArgumentException if the graph has a cycle
     */
    private List<String> computeTopo() {
        Map<String, Integer> indeg = new LinkedHashMap<>();
        stages.values().forEach(s -> indeg.put(s.name(), s.dependsOn().size()));
        Deque<String> ready = new ArrayDeque<>();
        indeg.forEach((k, v) -> { if (v == 0) ready.add(k); });
        List<String> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String n = ready.poll();
            order.add(n);
            for (StageSpec s : stages.values()) {
                if (s.dependsOn().contains(n) && indeg.merge(s.name(), -1, Integer::sum) == 0) ready.add(s.name());
            }
        }
        if (order.size() != stages.size()) throw new IllegalArgumentException("stage graph contains a cycle");
        return order;
    }

    /** Mermaid rendering for docs and run reports. */
    public String toMermaid() {
        StringBuilder sb = new StringBuilder("flowchart TD\n");
        for (String n : topoOrder) {
            for (String d : stages.get(n).dependsOn()) sb.append("  ").append(d).append(" --> ").append(n).append('\n');
            String fb = stages.get(n).feedbackTarget();
            if (fb != null) sb.append("  ").append(n).append(" -. on gate failure .-> ").append(fb).append('\n');
        }
        return sb.toString();
    }
}
