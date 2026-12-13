package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.llm.LlmResult;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.util.Json;

import java.util.*;

/**
 * Executes the plan task by task, in dependency order. Each task is one model
 * call that sees the design, the task, and the current contents of the files it
 * owns (including files written by earlier tasks), and returns complete file
 * contents. Changes are applied to the workspace immediately so later tasks build
 * on them; the engine commits or rolls back the whole stage.
 */
public final class ImplementationAgent implements Agent {

    /** @return {@code implement} */
    @Override
    public String stage() {
        return PipelineGraph.IMPLEMENT;
    }

    /**
     * Runs every task and merges the results.
     *
     * @param ctx stage context
     * @return one change set covering all tasks, with the changed paths as metadata
     */
    @Override
    public StageOutput run(StageContext ctx) {
        Plan plan = ctx.upstream(PipelineGraph.PLAN, Plan.class).orElseThrow();
        DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
        RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();

        List<FileChange> all = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        List<String> summaries = new ArrayList<>();
        Set<String> providers = new LinkedHashSet<>();

        for (Task task : orderTasks(plan.tasks())) {
            ctx.checkpointSafeStop();
            StringBuilder files = new StringBuilder();
            for (String f : task.files() == null ? List.<String>of() : task.files()) {
                if (ctx.workspace().exists(f)) files.append("### ").append(f).append("\n```\n").append(ctx.workspace().read(f)).append("\n```\n");
                else files.append("### ").append(f).append(" (new file)\n");
            }
            String user = LlmAgents.section("TASK", Json.pretty(task))
                    + LlmAgents.section("DESIGN", Json.pretty(design))
                    + LlmAgents.section("ACCEPTANCE CRITERIA (whole change)", String.join("\n", spec.acceptanceCriteria()))
                    + LlmAgents.section("CURRENT FILES OWNED BY THIS TASK", files.toString())
                    + LlmAgents.section("ALL WORKSPACE FILES", String.join("\n", ctx.workspace().listFiles()))
                    + LlmAgents.feedbackSection(ctx);
            LlmResult<ChangeSet> r = ctx.llm().generate(ctx.request(Prompts.IMPLEMENT, user, task.id(), 32000), ChangeSet.class);
            ctx.workspace().apply(r.value(), null);
            all.addAll(r.value().files());
            if (r.value().decisions() != null) decisions.addAll(r.value().decisions());
            summaries.add(task.id() + ": " + r.value().summary());
            providers.add(r.provider().replaceAll("\\..*$", ""));
            ctx.event("TASK_COMPLETED", Map.of("task", task.id(), "files", r.value().files().stream().map(FileChange::path).toList(),
                    "provider", r.provider()));
        }
        ChangeSet merged = new ChangeSet(String.join("\n", summaries), dedupe(all), decisions);
        return StageOutput.of(merged, decisions, String.join(",", providers))
                .withMetadata(Map.of("changedPaths", merged.files().stream().map(FileChange::path).toList()));
    }

    /** Last write wins per path, preserving first-seen order. */
    private static List<FileChange> dedupe(List<FileChange> changes) {
        LinkedHashMap<String, FileChange> m = new LinkedHashMap<>();
        for (FileChange c : changes) m.put(c.path(), c);
        return List.copyOf(m.values());
    }

    /** Kahn's algorithm over task dependencies (the plan gate already guarantees acyclicity). */
    static List<Task> orderTasks(List<Task> tasks) {
        Map<String, Task> byId = new LinkedHashMap<>();
        tasks.forEach(t -> byId.put(t.id(), t));
        Map<String, Integer> indeg = new LinkedHashMap<>();
        for (Task t : tasks) indeg.put(t.id(), (int) safe(t.dependsOn()).stream().filter(byId::containsKey).count());
        Deque<String> ready = new ArrayDeque<>();
        indeg.forEach((k, v) -> { if (v == 0) ready.add(k); });
        List<Task> out = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            out.add(byId.get(id));
            for (Task t : tasks) {
                if (safe(t.dependsOn()).contains(id) && indeg.merge(t.id(), -1, Integer::sum) == 0) ready.add(t.id());
            }
        }
        if (out.size() != tasks.size()) throw new IllegalStateException("task graph has a cycle");
        return out;
    }

    /**
     * @param l list, may be {@code null}
     * @return the list, or an empty list
     */
    private static List<String> safe(List<String> l) {
        return l == null ? List.of() : l;
    }
}
