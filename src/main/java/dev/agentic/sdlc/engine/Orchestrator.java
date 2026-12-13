package dev.agentic.sdlc.engine;

import dev.agentic.sdlc.agents.Agent;
import dev.agentic.sdlc.agents.StageContext;
import dev.agentic.sdlc.agents.StageOutput;
import dev.agentic.sdlc.graph.*;
import dev.agentic.sdlc.llm.LlmException;
import dev.agentic.sdlc.llm.LlmGateway;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.policy.PolicyEngine;
import dev.agentic.sdlc.policy.RiskAssessor;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.util.Hashing;
import dev.agentic.sdlc.util.Json;
import dev.agentic.sdlc.workspace.Workspace;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * The control plane. A completion-driven scheduler over the stage DAG:
 * whenever a stage finishes, every stage whose dependencies are now satisfied
 * is started, so independent branches run in parallel and joins wait for all
 * predecessors. All transitions are persisted before they take effect.
 *
 * <p>Implements: entry/exit gates, bounded retries with feedback, the explicit
 * test→implement feedback edge, checkpoint/rollback, risk-based human approval,
 * clarification requests, hash-based re-planning, budgets and safe-stop.
 */
public final class Orchestrator {

    /** Overall run state after {@link #execute} returns. */
    public enum RunStatus { RUNNING, AWAITING_HUMAN, COMPLETED, FAILED, HALTED }

    /**
     * What a stage worker reports back to the scheduler: outcome (SUCCEEDED, FEEDBACK, AWAITING_*, HALTED, FAILED...) and reasons.
     */
    private record StageResult(String stage, String outcome, List<String> reasons) {}

    private final RunStore store;
    private final PipelineGraph graph;
    private final Map<String, Agent> agents;
    private final OrchestratorConfig config;
    private final LlmGateway llm;
    private final ApprovalBroker approvals;
    private final Gates gates = new Gates();
    private final RiskAssessor riskAssessor = new RiskAssessor();
    private final PolicyEngine policy = new PolicyEngine();
    private final Consumer<String> log;

    /**
     * @param store     durable run state and audit log
     * @param graph     the stage DAG
     * @param agents    one agent per stage id
     * @param config    guardrails and budgets
     * @param llm       model gateway shared by the agents
     * @param approvals decides whether a human must sign off (interactive, auto-policy or pause)
     * @param log       receives one-line progress messages for the console
     * @throws IllegalArgumentException if a stage has no agent
     */
    public Orchestrator(RunStore store, PipelineGraph graph, Map<String, Agent> agents, OrchestratorConfig config,
                        LlmGateway llm, ApprovalBroker approvals, Consumer<String> log) {
        this.store = store;
        this.graph = graph;
        this.agents = agents;
        this.config = config;
        this.llm = llm;
        this.approvals = approvals;
        this.log = log;
        for (String s : graph.topologicalOrder()) {
            if (!agents.containsKey(s)) throw new IllegalArgumentException("no agent registered for stage " + s);
        }
    }

    // ===================================================================== lifecycle

    /**
     * @param scenario scenario name
     * @return a unique run id such as {@code greenfield-mxl5hhem-46c3}
     */
    public static String newRunId(String scenario) {
        return scenario + "-" + Long.toString(System.currentTimeMillis(), 36) + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    /**
     * Registers a run, seeds its git workspace and logs {@code RUN_CREATED} (including the requirement).
     *
     * @param runId        run id
     * @param scenario     scenario (its requirement may already be overridden)
     * @param seed         seed code to copy in, or {@code null} for an empty workspace
     * @param workspaceDir where to create the workspace
     * @param mode         run mode (provider and model, or replay)
     * @param autoApprove  highest risk approved without a human
     * @return the run id
     */
    public String createRun(String runId, Scenario scenario, java.nio.file.Path seed, java.nio.file.Path workspaceDir,
                            String mode, String autoApprove) {
        store.createRun(runId, scenario.name(), scenario.requirement().trim(), mode, workspaceDir.toString(), autoApprove,
                graph.topologicalOrder());
        Workspace ws = new Workspace(workspaceDir);
        String base = ws.initialize(seed);
        store.setBaseCommit(runId, base);
        store.event(runId, "RUN_CREATED", null, Map.of("scenario", scenario.name(), "type", scenario.type(), "mode", mode,
                "autoApprove", autoApprove, "baseCommit", base, "providers", llm.providerNames(),
                "stageProviders", llm.stageProviderNames(), "graph", graph.topologicalOrder(), "requirement", scenario.requirement().trim()));
        return runId;
    }

    /**
     * Runs every ready stage until the graph completes, a human is needed, a stage fails, or a safe-stop is requested.
     * Independent stages run in parallel; a stage starts as soon as all its dependencies are satisfied. Can be called
     * again after a human acts to resume from the persisted state.
     *
     * @param runId run id
     * @return how the run ended this time
     */
    public RunStatus execute(String runId) {
        RunStore.RunRow run = store.requireRun(runId);
        Workspace ws = new Workspace(java.nio.file.Path.of(run.workspace()));
        store.setRunStatus(runId, RunStatus.RUNNING.name());
        store.event(runId, "RUN_EXECUTING", null, Map.of());
        long deadline = System.currentTimeMillis() + config.maxRunDuration().toMillis();

        ExecutorService pool = Executors.newFixedThreadPool(config.parallelism());
        CompletionService<StageResult> done = new ExecutorCompletionService<>(pool);
        Set<String> running = new HashSet<>();
        StageResult pendingFeedback = null;
        boolean stopping = false;
        try {
            while (true) {
                RunStore.RunRow cur = store.requireRun(runId);
                if (!stopping && (cur.stopRequested() || System.currentTimeMillis() > deadline)) {
                    stopping = true;
                    if (!cur.stopRequested()) {
                        store.setStopRequested(runId, true);
                        store.event(runId, "BUDGET_EXCEEDED", null, Map.of("budget", "wall-clock " + config.maxRunDuration()));
                    }
                    log.accept("⏹  safe-stop: waiting for " + running + " to reach a safe point");
                }
                if (!stopping && pendingFeedback == null) {
                    for (String s : readyStages(runId, running)) {
                        running.add(s);
                        log.accept("▶  " + s + " started" + (running.size() > 1 ? "   (parallel: " + running + ")" : ""));
                        done.submit(() -> runStage(runId, s, ws));
                    }
                }
                if (running.isEmpty()) {
                    if (pendingFeedback != null) {
                        applyFeedback(runId, pendingFeedback, ws);
                        pendingFeedback = null;
                        continue;
                    }
                    break;
                }
                StageResult r = done.take().get();
                running.remove(r.stage());
                log.accept(icon(r.outcome()) + "  " + r.stage() + " → " + r.outcome()
                        + (r.reasons().isEmpty() ? "" : "  " + abbreviate(r.reasons())));
                if (r.outcome().equals("FEEDBACK")) pendingFeedback = r;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            store.setStopRequested(runId, true);
            stopping = true;
        } catch (ExecutionException e) {
            store.event(runId, "ORCHESTRATOR_ERROR", null, Map.of("error", String.valueOf(e.getCause())));
            store.setRunStatus(runId, RunStatus.FAILED.name());
            return RunStatus.FAILED;
        } finally {
            pool.shutdownNow();
        }
        RunStatus status = finalStatus(runId, stopping);
        store.setRunStatus(runId, status.name());
        store.event(runId, "RUN_" + status.name(), null, Map.of());
        return status;
    }

    /**
     * @param runId    run id
     * @param stopping whether a safe-stop was in progress
     * @return HALTED, COMPLETED, FAILED or AWAITING_HUMAN from the stage states
     */
    private RunStatus finalStatus(String runId, boolean stopping) {
        Map<String, RunStore.StageRow> st = store.stages(runId);
        if (stopping) return RunStatus.HALTED;
        if (st.values().stream().allMatch(s -> s.status().satisfiesDependency())) return RunStatus.COMPLETED;
        if (st.values().stream().anyMatch(s -> s.status() == StageStatus.FAILED)) return RunStatus.FAILED;
        if (st.values().stream().anyMatch(s -> s.status().blockedOnHuman())) return RunStatus.AWAITING_HUMAN;
        return RunStatus.FAILED;
    }

    /**
     * @param runId   run id
     * @param running stages already running
     * @return schedulable stages whose dependencies are all satisfied, in topological order
     */
    List<String> readyStages(String runId, Set<String> running) {
        Map<String, RunStore.StageRow> st = store.stages(runId);
        List<String> ready = new ArrayList<>();
        for (String s : graph.topologicalOrder()) {
            if (running.contains(s) || !st.get(s).status().schedulable()) continue;
            // entry gate: all predecessors satisfied
            if (graph.get(s).dependsOn().stream().allMatch(d -> st.get(d).status().satisfiesDependency())) ready.add(s);
        }
        return ready;
    }

    // ===================================================================== stage worker

    /**
     * Runs one stage with its retry budget: calls the agent, applies the exit gate, retries with feedback on failure,
     * rolls back mutating stages, and pauses for input or approval when needed.
     *
     * @param runId run id
     * @param stage stage id
     * @param ws    workspace
     * @return the stage's outcome
     */
    private StageResult runStage(String runId, String stage, Workspace ws) {
        StageSpec spec = graph.get(stage);
        Agent agent = agents.get(stage);
        RunStore.StageRow row = store.stage(runId, stage);
        String pre = spec.mutating() ? ws.head() : null;
        store.setCheckpoints(runId, stage, pre, null);
        String feedback = row.feedback();
        List<String> lastReasons = List.of();

        while (store.stage(runId, stage).attempts() < spec.maxAttempts()) {
            store.addAttempts(runId, stage, 1);
            int attempt = store.stage(runId, stage).attempts();
            store.setStageStatus(runId, stage, StageStatus.RUNNING);
            store.event(runId, "STAGE_STARTED", stage, Map.of("attempt", attempt, "feedback", feedback != null));
            StageContext ctx = new StageContext(stage, attempt, store.requireRun(runId), feedback, store, llm, ws, graph, config);
            long t0 = System.currentTimeMillis();
            StageOutput out;
            try {
                out = agent.run(ctx);
            } catch (HaltException e) {
                return halt(runId, stage, spec, pre, ws, t0, attempt, e.getMessage());
            } catch (LlmException e) {
                if (e.kind() == LlmException.Kind.BUDGET_EXCEEDED) {
                    store.setStopRequested(runId, true);
                    store.event(runId, "BUDGET_EXCEEDED", stage, Map.of("budget", e.getMessage()));
                    return halt(runId, stage, spec, pre, ws, t0, attempt, e.getMessage());
                }
                feedback = "Previous attempt failed: " + e.kind() + ": " + e.getMessage();
                lastReasons = List.of(feedback);
                onAttemptError(runId, stage, spec, pre, ws, t0, attempt, feedback);
                continue;
            } catch (Exception e) {
                feedback = "Previous attempt raised " + e.getClass().getSimpleName() + ": " + e.getMessage();
                lastReasons = List.of(feedback);
                onAttemptError(runId, stage, spec, pre, ws, t0, attempt, feedback);
                continue;
            }

            if (out.skipped()) {
                String hash = store.saveArtifact(runId, stage, out.artifact(), List.of());
                store.setStageOutput(runId, stage, hash, Risk.LOW.name());
                store.setStageStatus(runId, stage, StageStatus.SKIPPED);
                store.recordAttempt(runId, stage, attempt, "SKIPPED", Json.write(out.artifact()), t0, System.currentTimeMillis());
                store.event(runId, "STAGE_SKIPPED", stage, Map.of("reason", out.artifact()));
                return new StageResult(stage, "SKIPPED", List.of(String.valueOf(((Map<?, ?>) out.artifact()).get("skipped"))));
            }

            GateResult gate;
            try {
                gate = gates.exit(stage, out, ctx);
            } catch (RuntimeException e) {
                gate = GateResult.fail(List.of("gate evaluation error: " + e));
            }
            if (gate.outcome() == GateResult.Outcome.NEEDS_INPUT) {
                String hash = store.saveArtifact(runId, stage, out.artifact(), upstreamHashes(runId, stage));
                store.setStageOutput(runId, stage, hash, Risk.MEDIUM.name());
                persistDecisions(runId, stage, hash, out);
                store.addAttempts(runId, stage, -1); // waiting on a human is not a failed attempt
                store.setStageStatus(runId, stage, StageStatus.AWAITING_INPUT);
                store.recordAttempt(runId, stage, attempt, "NEEDS_INPUT", Json.write(gate.reasons()), t0, System.currentTimeMillis());
                store.event(runId, "CLARIFICATION_REQUESTED", stage, Map.of("questions", gate.reasons()));
                return new StageResult(stage, "AWAITING_INPUT", gate.reasons());
            }
            if (gate.outcome() == GateResult.Outcome.FAIL) {
                lastReasons = gate.reasons();
                store.recordAttempt(runId, stage, attempt, "GATE_FAILED", Json.write(gate.reasons()), t0, System.currentTimeMillis());
                store.event(runId, "GATE_FAILED", stage, Map.of("attempt", attempt, "reasons", gate.reasons(), "provenance", out.provenance()));
                if (spec.feedbackTarget() != null) {
                    String hash = store.saveArtifact(runId, stage, out.artifact(), upstreamHashes(runId, stage));
                    store.setStageOutput(runId, stage, hash, null);
                    store.addAttempts(runId, stage, -1); // budget is charged to the feedback target, not this checker
                    store.setStageStatus(runId, stage, StageStatus.PENDING);
                    return new StageResult(stage, "FEEDBACK", gate.reasons());
                }
                feedback = "Exit gate failed:\n- " + String.join("\n- ", gate.reasons());
                if (spec.mutating()) rollback(runId, stage, ws, pre, "gate failure");
                continue;
            }
            return succeed(runId, stage, spec, ws, pre, out, attempt, t0);
        }
        // retry budget exhausted
        if (spec.mutating()) rollback(runId, stage, ws, pre, "retry budget exhausted");
        store.setStageStatus(runId, stage, StageStatus.FAILED);
        store.setLastError(runId, stage, String.join("\n", lastReasons));
        store.event(runId, "STAGE_FAILED", stage, Map.of("reasons", lastReasons, "escalation", "human intervention required"));
        return new StageResult(stage, "FAILED", lastReasons);
    }

    /**
     * Accepts a gated output: stores the artifact and decisions, checkpoints the workspace, assesses risk, re-plans
     * downstream stages if the artifact changed, and requests approval when the stage's policy requires it.
     *
     * @return SUCCEEDED, REJECTED or AWAITING_APPROVAL
     */
    private StageResult succeed(String runId, String stage, StageSpec spec, Workspace ws, String pre, StageOutput out,
                                int attempt, long t0) {
        String previousHash = store.stage(runId, stage).artifactHash();
        String hash = store.saveArtifact(runId, stage, out.artifact(), upstreamHashes(runId, stage));
        persistDecisions(runId, stage, hash, out);
        String post = null;
        if (spec.mutating()) {
            post = ws.checkpoint(stage + " (run " + runId + ", attempt " + attempt + ")\n\nartifact " + Hashing.short12(hash));
            store.setCheckpoints(runId, stage, pre, post);
        }
        RiskAssessor.Assessment risk = assess(stage, out, ws, pre, post);
        store.setStageOutput(runId, stage, hash, risk.risk().name());
        store.setFeedback(runId, stage, null);
        store.recordAttempt(runId, stage, attempt, "OK", out.provenance(), t0, System.currentTimeMillis());
        store.event(runId, "STAGE_OUTPUT", stage, Map.of("attempt", attempt, "artifact", hash, "provenance", out.provenance(),
                "risk", risk.risk().name(), "riskReasons", risk.reasons(), "checkpoint", post == null ? "" : post));

        if (previousHash != null && !previousHash.equals(hash)) replan(runId, stage, previousHash, hash, ws);

        if (spec.approval().requiresApproval(risk.risk())) {
            RunStore.RunRow run = store.requireRun(runId);
            store.requestApproval(runId, stage, hash, risk.risk().name(), risk.reasons());
            store.event(runId, "APPROVAL_REQUESTED", stage, Map.of("risk", risk.risk().name(), "reasons", risk.reasons()));
            ApprovalBroker.Outcome o = approvals.decide(runId, stage, spec.approval(), risk.risk(), risk.reasons(),
                    run.autoApprove(), summarize(out));
            switch (o.verdict()) {
                case APPROVED -> {
                    approve(runId, stage, o.approver(), o.note());
                    return new StageResult(stage, "SUCCEEDED (approved by " + o.approver() + ")", List.of());
                }
                case REJECTED -> {
                    reject(runId, stage, o.approver(), o.note());
                    return new StageResult(stage, "REJECTED", List.of(o.note()));
                }
                default -> {
                    store.setStageStatus(runId, stage, StageStatus.AWAITING_APPROVAL);
                    return new StageResult(stage, "AWAITING_APPROVAL", risk.reasons());
                }
            }
        }
        store.setStageStatus(runId, stage, StageStatus.SUCCEEDED);
        return new StageResult(stage, "SUCCEEDED", List.of());
    }

    /**
     * Stops a stage at a safe point: rolls back a mutating stage, refunds the attempt and marks it HALTED.
     *
     * @return a HALTED result
     */
    private StageResult halt(String runId, String stage, StageSpec spec, String pre, Workspace ws, long t0, int attempt, String why) {
        if (spec.mutating()) rollback(runId, stage, ws, pre, "safe-stop");
        store.addAttempts(runId, stage, -1);
        store.setStageStatus(runId, stage, StageStatus.HALTED);
        store.recordAttempt(runId, stage, attempt, "HALTED", why, t0, System.currentTimeMillis());
        store.event(runId, "STAGE_HALTED", stage, Map.of("reason", why));
        return new StageResult(stage, "HALTED", List.of(why));
    }

    /**
     * Records a failed attempt, rolls back a mutating stage and waits with bounded exponential backoff before the retry.
     */
    private void onAttemptError(String runId, String stage, StageSpec spec, String pre, Workspace ws, long t0, int attempt, String error) {
        store.recordAttempt(runId, stage, attempt, "ERROR", error, t0, System.currentTimeMillis());
        store.event(runId, "STAGE_ERROR", stage, Map.of("attempt", attempt, "error", error));
        if (spec.mutating()) rollback(runId, stage, ws, pre, "attempt error");
        try {
            Thread.sleep(Math.min(4000L, 250L << Math.min(attempt, 4))); // bounded exponential backoff
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ===================================================================== governance

    /**
     * @return the risk of a stage's output: plan and implementation are assessed, release takes the report's risk, others are LOW
     */
    private RiskAssessor.Assessment assess(String stage, StageOutput out, Workspace ws, String pre, String post) {
        return switch (stage) {
            case PipelineGraph.PLAN -> riskAssessor.assessPlan((Plan) out.artifact());
            case PipelineGraph.IMPLEMENT -> {
                Map<String, Integer> numstat = ws.numstat(pre, post);
                boolean medium = policy.scan(ws, numstat.keySet()).stream().anyMatch(f -> PolicyEngine.MEDIUM.equals(f.severity()));
                yield riskAssessor.assessChange(numstat, config.highRiskLines(), medium);
            }
            case PipelineGraph.RELEASE -> new RiskAssessor.Assessment(Risk.parse(((ReleaseReport) out.artifact()).overallRisk()),
                    List.of("release always requires human sign-off", ((ReleaseReport) out.artifact()).recommendation()));
            default -> new RiskAssessor.Assessment(Risk.LOW, List.of());
        };
    }

    /** Human (or recorded auto-policy) approval of a stage awaiting approval. */
    public void approve(String runId, String stage, String approver, String note) {
        store.decideApproval(runId, stage, "APPROVED", approver, note);
        store.setStageStatus(runId, stage, StageStatus.SUCCEEDED);
        store.event(runId, "APPROVAL_GRANTED", stage, Map.of("approver", approver, "note", note == null ? "" : note));
        if (stage.equals(PipelineGraph.RELEASE)) {
            Workspace ws = new Workspace(java.nio.file.Path.of(store.requireRun(runId).workspace()));
            String tag = "release/" + runId;
            ws.tag(tag, "Released by " + approver + " via run " + runId);
            store.event(runId, "RELEASE_TAGGED", stage, Map.of("tag", tag, "commit", ws.head()));
        }
    }

    /** Rejection = human feedback: the stage re-runs with the reviewer's note, and its retry budget resets. */
    public void reject(String runId, String stage, String approver, String note) {
        store.decideApproval(runId, stage, "REJECTED", approver, note);
        StageSpec spec = graph.get(stage);
        if (spec.mutating()) {
            Workspace ws = new Workspace(java.nio.file.Path.of(store.requireRun(runId).workspace()));
            rollback(runId, stage, ws, store.stage(runId, stage).preCheckpoint(), "rejected by " + approver);
        }
        store.resetAttempts(runId, stage);
        store.setFeedback(runId, stage, "Human reviewer (" + approver + ") rejected the previous output: " + note);
        store.setStageStatus(runId, stage, StageStatus.RETRYING);
        store.event(runId, "APPROVAL_REJECTED", stage, Map.of("approver", approver, "note", note == null ? "" : note));
    }

    /** Human answers to blocking ambiguities; requirements re-run and re-planning follows from the hash diff. */
    public void clarify(String runId, Map<String, String> answers) {
        store.addClarifications(runId, answers);
        markForRerun(runId, PipelineGraph.REQUIREMENTS);
        store.event(runId, "CLARIFICATION_ANSWERED", PipelineGraph.REQUIREMENTS, Map.of("answers", answers));
    }

    /** Requirement change mid-flight: dynamic re-planning. */
    public void amend(String runId, String newRequirement) {
        store.amendRequirement(runId, newRequirement.trim());
        markForRerun(runId, PipelineGraph.REQUIREMENTS);
        store.event(runId, "REQUIREMENT_AMENDED", PipelineGraph.REQUIREMENTS, Map.of("requirement", newRequirement.trim()));
    }

    /** Escalation path: after a human fixed the cause of a FAILED stage, give it a fresh retry budget. */
    public void retryFailed(String runId, String stage, String by, String note) {
        if (store.stage(runId, stage).status() != StageStatus.FAILED) {
            throw new IllegalStateException(stage + " is not FAILED");
        }
        store.resetAttempts(runId, stage);
        store.setFeedback(runId, stage, note == null || note.isBlank() ? null : "Human operator note: " + note);
        store.setStageStatus(runId, stage, StageStatus.PENDING);
        store.event(runId, "HUMAN_RETRY", stage, Map.of("by", by, "note", note == null ? "" : note));
    }

    /**
     * Asks a running run to stop at its next safe point; nothing half-finished is left in the workspace.
     *
     * @param runId  run id
     * @param reason why (logged)
     */
    public void requestStop(String runId, String reason) {
        store.setStopRequested(runId, true);
        store.event(runId, "SAFE_STOP_REQUESTED", null, Map.of("reason", reason));
    }

    /** @param runId run id whose stop flag is cleared before resuming */
    public void clearStop(String runId) {
        store.setStopRequested(runId, false);
    }

    /**
     * Marks a stage STALE with a fresh retry budget and voids its approvals.
     *
     * @param runId run id
     * @param stage stage id
     */
    private void markForRerun(String runId, String stage) {
        store.resetAttempts(runId, stage);
        store.setStageStatus(runId, stage, StageStatus.STALE);
        store.voidApprovals(runId, stage);
    }

    /**
     * Dynamic re-planning: an upstream artifact changed, so every downstream stage
     * that already produced output is invalidated (only that subgraph), its
     * approvals are voided, and the workspace is rolled back to before the
     * earliest invalidated mutating stage.
     */
    private void replan(String runId, String stage, String oldHash, String newHash, Workspace ws) {
        Map<String, RunStore.StageRow> st = store.stages(runId);
        List<String> invalidated = new ArrayList<>();
        String rollbackTo = null;
        for (String d : graph.descendants(stage)) {
            RunStore.StageRow row = st.get(d);
            if (row.status() == StageStatus.PENDING || row.status() == StageStatus.STALE) continue;
            invalidated.add(d);
            if (rollbackTo == null && graph.get(d).mutating() && row.preCheckpoint() != null) rollbackTo = row.preCheckpoint();
            store.resetAttempts(runId, d);
            store.setFeedback(runId, d, null);
            store.voidApprovals(runId, d);
            store.setStageStatus(runId, d, StageStatus.STALE);
        }
        if (invalidated.isEmpty()) return;
        if (rollbackTo != null) rollback(runId, stage, ws, rollbackTo, "re-plan after " + stage + " changed");
        store.event(runId, "REPLANNED", stage, Map.of("oldArtifact", oldHash, "newArtifact", newHash, "invalidated", invalidated));
        log.accept("↻  re-plan: " + stage + " output changed → invalidated " + invalidated);
    }

    /** The test→implement back-edge: bounded, explicit, and rolled back to the last good checkpoint. */
    private void applyFeedback(String runId, StageResult fb, Workspace ws) {
        String target = graph.get(fb.stage()).feedbackTarget();
        StageSpec targetSpec = graph.get(target);
        RunStore.StageRow t = store.stage(runId, target);
        rollback(runId, target, ws, t.preCheckpoint(), fb.stage() + " gate failed");
        if (t.attempts() >= targetSpec.maxAttempts()) {
            store.setStageStatus(runId, fb.stage(), StageStatus.FAILED);
            store.setLastError(runId, fb.stage(), String.join("\n", fb.reasons()));
            store.setStageStatus(runId, target, StageStatus.FAILED);
            store.event(runId, "STAGE_FAILED", target, Map.of("reason", "retry budget exhausted after " + fb.stage() + " failures",
                    "escalation", "human intervention required"));
            log.accept("✖  " + target + " retry budget exhausted; workspace rolled back to last good checkpoint");
            return;
        }
        store.voidApprovals(runId, target);
        store.setFeedback(runId, target, fb.stage() + " gate failed:\n- " + String.join("\n- ", fb.reasons()));
        store.setStageStatus(runId, target, StageStatus.RETRYING);
        for (String d : graph.descendants(target)) {
            store.voidApprovals(runId, d);
            store.resetAttempts(runId, d); // downstream checks get a fresh budget for the new implementation
            store.setFeedback(runId, d, null);
            store.setStageStatus(runId, d, StageStatus.PENDING);
        }
        store.event(runId, "FEEDBACK_LOOP", target, Map.of("from", fb.stage(), "reasons", fb.reasons()));
        log.accept("↺  feedback: " + fb.stage() + " → " + target + " (attempt " + (t.attempts() + 1) + "/" + targetSpec.maxAttempts() + ")");
    }

    /**
     * Resets the workspace to a checkpoint and logs {@code ROLLBACK}; does nothing if {@code commit} is null.
     *
     * @param runId  run id
     * @param stage  stage the rollback is attributed to
     * @param ws     workspace
     * @param commit checkpoint commit
     * @param why    reason (logged)
     */
    private void rollback(String runId, String stage, Workspace ws, String commit, String why) {
        if (commit == null) return;
        String from = ws.head();
        ws.rollbackTo(commit);
        store.event(runId, "ROLLBACK", stage, Map.of("from", from, "to", commit, "reason", why));
    }

    /** @return {@code stage:hash} for each dependency, recorded as the artifact's lineage */
    private List<String> upstreamHashes(String runId, String stage) {
        Map<String, RunStore.StageRow> st = store.stages(runId);
        return graph.get(stage).dependsOn().stream().map(d -> d + ":" + st.get(d).artifactHash()).toList();
    }

    /** Stores each decision of an output against its artifact hash. */
    private void persistDecisions(String runId, String stage, String hash, StageOutput out) {
        for (Decision d : out.decisions()) store.saveDecision(runId, stage, hash, d.id(), d);
    }

    /**
     * @param out stage output
     * @return a short text summary shown to the approver (tasks, files or release checklist)
     */
    private static String summarize(StageOutput out) {
        if (out.artifact() instanceof Plan p) {
            StringBuilder sb = new StringBuilder();
            p.tasks().forEach(t -> sb.append(t.id()).append(" [").append(t.risk()).append("] ").append(t.title())
                    .append(t.dependsOn() == null || t.dependsOn().isEmpty() ? "" : "  (after " + String.join(",", t.dependsOn()) + ")").append('\n'));
            return sb.toString();
        }
        if (out.artifact() instanceof ChangeSet c) {
            StringBuilder sb = new StringBuilder();
            c.files().forEach(f -> sb.append(f.action()).append(' ').append(f.path()).append('\n'));
            return sb.toString();
        }
        if (out.artifact() instanceof ReleaseReport r) {
            StringBuilder sb = new StringBuilder(r.recommendation()).append(" · overall risk ").append(r.overallRisk()).append('\n');
            r.checklist().forEach(c -> sb.append(c.ok() ? "[x] " : "[ ] ").append(c.item()).append(" — ").append(c.evidence()).append('\n'));
            return sb.toString();
        }
        return "";
    }

    /**
     * @param outcome stage outcome
     * @return the console symbol for it
     */
    private static String icon(String outcome) {
        if (outcome.startsWith("SUCCEEDED")) return "✔";
        return switch (outcome) {
            case "SKIPPED" -> "⤼";
            case "AWAITING_APPROVAL", "AWAITING_INPUT" -> "⏸";
            case "FEEDBACK", "REJECTED" -> "↺";
            case "HALTED" -> "⏹";
            default -> "✖";
        };
    }

    /**
     * @param reasons reasons
     * @return them joined on one line and capped at 160 characters
     */
    private static String abbreviate(List<String> reasons) {
        String s = String.join("; ", reasons).replace('\n', ' ');
        return s.length() > 160 ? s.substring(0, 157) + "..." : s;
    }
}
