package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.engine.HaltException;
import dev.agentic.sdlc.engine.OrchestratorConfig;
import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.llm.LlmGateway;
import dev.agentic.sdlc.llm.LlmRequest;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.workspace.Workspace;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Everything an agent may see for one stage attempt. Agents read upstream
 * artifacts only through {@link #upstream}, so the cross-stage hand-off is typed
 * and least-privilege.
 */
public final class StageContext {

    private final String runId;
    private final String stage;
    private final int attempt;
    private final RunStore.RunRow run;
    private final String feedback;
    private final RunStore store;
    private final LlmGateway llm;
    private final Workspace workspace;
    private final PipelineGraph graph;
    private final OrchestratorConfig config;

    /**
     * Created by the orchestrator for each attempt of a stage.
     *
     * @param stage    stage id
     * @param attempt  attempt number, from 1
     * @param run      the run row (requirement, clarifications, mode)
     * @param feedback failure report from the previous attempt or a downstream gate, may be {@code null}
     * @param store    run store
     * @param llm      model gateway for this run
     * @param workspace the run's git workspace
     * @param graph    pipeline graph
     * @param config   guardrails and budgets
     */
    public StageContext(String stage, int attempt, RunStore.RunRow run, String feedback, RunStore store, LlmGateway llm,
                        Workspace workspace, PipelineGraph graph, OrchestratorConfig config) {
        this.runId = run.id();
        this.stage = stage;
        this.attempt = attempt;
        this.run = run;
        this.feedback = feedback;
        this.store = store;
        this.llm = llm;
        this.workspace = workspace;
        this.graph = graph;
        this.config = config;
    }

    /** @return the run id */
    public String runId() { return runId; }
    /** @return the stage id this attempt is for */
    public String stage() { return stage; }
    /** @return the attempt number, from 1 */
    public int attempt() { return attempt; }
    /** @return the current requirement text, including any mid-run amendment */
    public String requirement() { return run.requirement(); }
    /** @return requirement revision; it goes up with every amendment and every set of clarification answers */
    public int requirementRevision() { return run.requirementRev(); }
    /** @return human answers to clarifying questions, keyed by question id */
    public Map<String, String> clarifications() { return run.clarifications(); }
    /** @return why the previous attempt failed or was rejected, if any */
    public Optional<String> feedback() { return Optional.ofNullable(feedback).filter(f -> !f.isBlank()); }
    /** @return the run's git workspace */
    public Workspace workspace() { return workspace; }
    /** @return the model gateway (the only way agents call an AI model) */
    public LlmGateway llm() { return llm; }
    /** @return guardrails and budgets */
    public OrchestratorConfig config() { return config; }
    /** @return the workspace commit the run started from */
    public String baseCommit() { return run.baseCommit(); }

    /** @return the run's model mode, e.g. {@code fixture} or {@code claude:claude-opus-5-5} */
    public String mode() { return run.mode(); }

    /** Typed artifact of a completed upstream stage. */
    public <T> Optional<T> upstream(String upstreamStage, Class<T> type) {
        if (!graph.ancestors(stage).contains(upstreamStage)) {
            throw new IllegalStateException(stage + " may not read " + upstreamStage + " (not an ancestor)");
        }
        RunStore.StageRow row = store.stage(runId, upstreamStage);
        return row == null ? Optional.empty() : store.artifact(runId, row.artifactHash(), type);
    }

    /** Fixture lookup keys, most specific first: stage.task.revN.attemptM ... stage. */
    public List<String> fixtureKeys(String suffix) {
        String base = suffix == null ? stage : stage + "." + suffix;
        List<String> keys = new ArrayList<>();
        int rev = requirementRevision();
        for (int r = rev; r >= 1; r--) {
            for (int a = attempt; a >= 2; a--) keys.add(base + ".rev" + r + ".attempt" + a);
            keys.add(base + ".rev" + r);
        }
        for (int a = attempt; a >= 2; a--) keys.add(base + ".attempt" + a);
        keys.add(base);
        return keys;
    }

    /**
     * Builds a model request for this stage with the right fixture keys.
     *
     * @param system        system prompt
     * @param user          user message
     * @param fixtureSuffix extra fixture key part (e.g. a task id), may be {@code null}
     * @param maxTokens     output token limit
     * @return the request
     */
    public LlmRequest request(String system, String user, String fixtureSuffix, long maxTokens) {
        return new LlmRequest(runId, stage, system, user, fixtureKeys(fixtureSuffix), maxTokens);
    }

    /**
     * This stage's own last accepted output, if it was built from the same upstream artifacts as now. Used on a
     * feedback retry to repair the previous output instead of regenerating it.
     *
     * @param type artifact record class
     * @param <T>  artifact type
     * @return the previous output, or empty if there is none or its inputs have changed since
     */
    public <T> Optional<T> previousOutput(Class<T> type) {
        RunStore.StageRow row = store.stage(runId, stage);
        if (row == null || row.artifactHash() == null) return Optional.empty();
        List<String> now = graph.get(stage).dependsOn().stream()
                .map(d -> d + ":" + store.stage(runId, d).artifactHash()).toList();
        boolean sameInputs = store.artifactHistory(runId).stream()
                .filter(a -> a.hash().equals(row.artifactHash()))
                .anyMatch(a -> dev.agentic.sdlc.util.Json.write(now).equals(a.derivedFrom()));
        return sameInputs ? store.artifact(runId, row.artifactHash(), type) : Optional.empty();
    }

    /** Safe point: agents call this between steps so a stop request is honored promptly. */
    public void checkpointSafeStop() {
        if (store.requireRun(runId).stopRequested()) throw new HaltException("safe-stop requested during " + stage);
    }

    /**
     * Appends an event to the run's audit log, attributed to this stage.
     *
     * @param type    event type
     * @param payload event details
     */
    public void event(String type, Map<String, ?> payload) {
        store.event(runId, type, stage, payload);
    }
}
