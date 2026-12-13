package dev.agentic.sdlc.engine;

import dev.agentic.sdlc.agents.StageContext;
import dev.agentic.sdlc.agents.StageOutput;
import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.policy.PolicyEngine;

import java.util.*;

/**
 * Exit gates: pure, deterministic checks over a stage's typed output. A gate
 * failure carries machine-readable reasons, which become the feedback for the
 * retry (self-correction) or the escalation message for a human.
 */
public final class Gates {

    private final PolicyEngine policy = new PolicyEngine();

    /**
     * Applies the stage's exit gate to an output.
     *
     * @param stage stage id
     * @param out   the stage's output
     * @param ctx   stage context
     * @return PASS, FAIL with reasons, or NEEDS_INPUT with open questions
     */
    public GateResult exit(String stage, StageOutput out, StageContext ctx) {
        Object a = out.artifact();
        // a gate applies only when the stage produced the artifact type it knows; otherwise fall back to self-checks
        if (stage.equals(PipelineGraph.REQUIREMENTS) && a instanceof RequirementSpec r) return requirements(r, ctx.clarifications());
        if (stage.equals(PipelineGraph.IMPACT) && a instanceof ImpactReport r) return impact(r, ctx);
        if (stage.equals(PipelineGraph.DESIGN) && a instanceof DesignDoc r) return design(r);
        if (stage.equals(PipelineGraph.PLAN) && a instanceof Plan r) return plan(r);
        if (stage.equals(PipelineGraph.IMPLEMENT) && a instanceof ChangeSet r) return implement(r, ctx);
        if (stage.equals(PipelineGraph.TEST) && a instanceof TestReport r) return test(r);
        if (stage.equals(PipelineGraph.SECURITY) && a instanceof SecurityReport r) return security(r);
        if (stage.equals(PipelineGraph.DOCS) && a instanceof ChangeSet r) return docs(r);
        if (stage.equals(PipelineGraph.RELEASE) && a instanceof ReleaseReport r) return release(r);
        return a instanceof SelfChecking sc && !sc.gateFailures().isEmpty() ? GateResult.fail(sc.gateFailures()) : GateResult.pass();
    }

    /** Extension point for custom stages: an artifact that reports its own exit-gate failures. */
    public interface SelfChecking {
        /** @return reasons the artifact fails its own checks; empty if it passes */
        List<String> gateFailures();
    }

    /**
     * Requires functional requirements and acceptance criteria; unanswered BLOCKING ambiguities pause the run.
     *
     * @param spec     requirement spec
     * @param answered human answers so far
     * @return the gate result
     */
    GateResult requirements(RequirementSpec spec, Map<String, String> answered) {
        List<String> r = new ArrayList<>();
        if (spec.functional() == null || spec.functional().isEmpty()) r.add("no functional requirements extracted");
        if (spec.acceptanceCriteria() == null || spec.acceptanceCriteria().isEmpty()) r.add("no acceptance criteria");
        if (!r.isEmpty()) return GateResult.fail(r);
        List<String> open = spec.ambiguities() == null ? List.of() : spec.ambiguities().stream()
                .filter(a -> a.severity() == Severity.BLOCKING && !answered.containsKey(a.id()))
                .map(a -> a.id() + ": " + a.question()).toList();
        return open.isEmpty() ? GateResult.pass() : GateResult.needsInput(open);
    }

    /**
     * Requires at least one impacted module, and every MODIFY path must exist in the workspace.
     *
     * @param report impact report
     * @param ctx    stage context
     * @return the gate result
     */
    GateResult impact(ImpactReport report, StageContext ctx) {
        List<String> r = new ArrayList<>();
        if (report.impactedModules() == null || report.impactedModules().isEmpty()) r.add("no impacted modules identified");
        else for (ImpactedModule m : report.impactedModules()) {
            if ("MODIFY".equalsIgnoreCase(m.changeType()) && !ctx.workspace().exists(m.path())) {
                r.add("impacted module does not exist: " + m.path());
            }
        }
        return r.isEmpty() ? GateResult.pass() : GateResult.fail(r);
    }

    /**
     * @param d design document
     * @return FAIL if there are no components or no recorded decisions
     */
    GateResult design(DesignDoc d) {
        List<String> r = new ArrayList<>();
        if (d.components() == null || d.components().isEmpty()) r.add("design has no components");
        if (d.decisions() == null || d.decisions().isEmpty()) r.add("design records no decisions");
        return r.isEmpty() ? GateResult.pass() : GateResult.fail(r);
    }

    /**
     * Requires tasks with unique ids, acceptance criteria and owned files, known dependencies and no cycles.
     *
     * @param p plan
     * @return the gate result
     */
    GateResult plan(Plan p) {
        List<String> r = new ArrayList<>();
        if (p.tasks() == null || p.tasks().isEmpty()) return GateResult.fail(List.of("plan has no tasks"));
        Set<String> ids = new HashSet<>();
        for (Task t : p.tasks()) {
            if (!ids.add(t.id())) r.add("duplicate task id " + t.id());
            if (t.acceptanceCriteria() == null || t.acceptanceCriteria().isEmpty()) r.add(t.id() + " has no acceptance criteria");
            if (t.files() == null || t.files().isEmpty()) r.add(t.id() + " owns no files");
        }
        for (Task t : p.tasks()) {
            for (String d : t.dependsOn() == null ? List.<String>of() : t.dependsOn()) {
                if (!ids.contains(d)) r.add(t.id() + " depends on unknown task " + d);
            }
        }
        if (r.isEmpty() && hasCycle(p.tasks())) r.add("task dependency graph has a cycle");
        return r.isEmpty() ? GateResult.pass() : GateResult.fail(r);
    }

    /**
     * @param tasks tasks
     * @return true if the task dependencies contain a cycle
     */
    private static boolean hasCycle(List<Task> tasks) {
        Map<String, List<String>> g = new HashMap<>();
        tasks.forEach(t -> g.put(t.id(), t.dependsOn() == null ? List.of() : t.dependsOn()));
        Map<String, Integer> state = new HashMap<>();
        for (String n : g.keySet()) if (dfs(n, g, state)) return true;
        return false;
    }

    /**
     * Depth-first search with colouring (1 = on the stack, 2 = done).
     *
     * @return true if a back edge (cycle) is reachable from {@code n}
     */
    private static boolean dfs(String n, Map<String, List<String>> g, Map<String, Integer> state) {
        Integer s = state.get(n);
        if (s != null) return s == 1;
        state.put(n, 1);
        for (String m : g.getOrDefault(n, List.of())) if (dfs(m, g, state)) return true;
        state.put(n, 2);
        return false;
    }

    /**
     * Requires at least one changed file and no HIGH policy findings (secrets, injection, protected paths...) in it.
     *
     * @param cs  change set
     * @param ctx stage context
     * @return the gate result
     */
    GateResult implement(ChangeSet cs, StageContext ctx) {
        if (cs.files() == null || cs.files().isEmpty()) return GateResult.fail(List.of("implementation changed no files"));
        List<String> paths = cs.files().stream().map(FileChange::path).toList();
        List<Finding> findings = new ArrayList<>(policy.scan(ctx.workspace(), paths));
        findings.addAll(policy.changeControl(paths, 0, Integer.MAX_VALUE));
        List<String> blocking = findings.stream().filter(f -> PolicyEngine.HIGH.equals(f.severity()))
                .map(f -> f.rule() + " " + f.path() + ":" + f.line() + " " + f.message()).toList();
        return blocking.isEmpty() ? GateResult.pass() : GateResult.fail(blocking);
    }

    /**
     * @param t test report
     * @return FAIL with the failing tests and build output tail if tests did not run or any failed
     */
    GateResult test(TestReport t) {
        List<String> r = new ArrayList<>();
        if (!t.executed()) r.add("tests did not execute");
        if (t.failed() + t.errors() > 0) r.add((t.failed() + t.errors()) + " test(s) failed");
        r.addAll(t.failures());
        if (r.isEmpty()) return GateResult.pass();
        if (!t.outputTail().isBlank()) r.add("build output tail:\n" + t.outputTail());
        return GateResult.fail(r);
    }

    /**
     * @param s security report
     * @return FAIL with every HIGH finding
     */
    GateResult security(SecurityReport s) {
        List<String> blocking = s.findings().stream().filter(f -> PolicyEngine.HIGH.equals(f.severity()))
                .map(f -> f.rule() + " " + f.path() + ":" + f.line() + " " + f.message()).toList();
        return blocking.isEmpty() ? GateResult.pass() : GateResult.fail(blocking);
    }

    /**
     * @param cs docs change set
     * @return FAIL unless README.md was updated
     */
    GateResult docs(ChangeSet cs) {
        boolean readme = cs.files() != null && cs.files().stream().anyMatch(f -> f.path().equals("README.md"));
        return readme ? GateResult.pass() : GateResult.fail(List.of("README.md was not updated"));
    }

    /**
     * @param r release report
     * @return FAIL with every unchecked checklist item
     */
    GateResult release(ReleaseReport r) {
        List<String> failed = r.checklist().stream().filter(c -> !c.ok()).map(c -> "checklist: " + c.item() + " (" + c.evidence() + ")").toList();
        return failed.isEmpty() ? GateResult.pass() : GateResult.fail(failed);
    }
}
