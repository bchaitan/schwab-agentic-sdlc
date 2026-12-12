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

    public String runId() { return runId; }
    public String stage() { return stage; }
    public int attempt() { return attempt; }
    public String requirement() { return run.requirement(); }
    public int requirementRevision() { return run.requirementRev(); }
    public Map<String, String> clarifications() { return run.clarifications(); }
    public Optional<String> feedback() { return Optional.ofNullable(feedback).filter(f -> !f.isBlank()); }
    public Workspace workspace() { return workspace; }
    public LlmGateway llm() { return llm; }
    public OrchestratorConfig config() { return config; }
    public String baseCommit() { return run.baseCommit(); }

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

    public LlmRequest request(String system, String user, String fixtureSuffix, long maxTokens) {
        return new LlmRequest(runId, stage, system, user, fixtureKeys(fixtureSuffix), maxTokens);
    }

    /** Safe point: agents call this between steps so a stop request is honored promptly. */
    public void checkpointSafeStop() {
        if (store.requireRun(runId).stopRequested()) throw new HaltException("safe-stop requested during " + stage);
    }

    public void event(String type, Map<String, ?> payload) {
        store.event(runId, type, stage, payload);
    }
}
