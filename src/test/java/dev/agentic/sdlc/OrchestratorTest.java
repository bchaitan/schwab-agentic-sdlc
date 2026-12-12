package dev.agentic.sdlc;

import dev.agentic.sdlc.agents.Agent;
import dev.agentic.sdlc.agents.StageContext;
import dev.agentic.sdlc.agents.StageOutput;
import dev.agentic.sdlc.engine.*;
import dev.agentic.sdlc.graph.*;
import dev.agentic.sdlc.llm.FixtureProvider;
import dev.agentic.sdlc.llm.LlmGateway;
import dev.agentic.sdlc.model.Artifacts.ChangeSet;
import dev.agentic.sdlc.model.Artifacts.FileChange;
import dev.agentic.sdlc.report.Metrics;
import dev.agentic.sdlc.store.RunStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the control plane with deterministic fake agents on a small graph:
 * requirements → (left ‖ right) → build (mutating) → verify (feedback → build) → release.
 */
class OrchestratorTest {

    @TempDir Path tmp;
    RunStore store;
    final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    final Map<String, Function<StageContext, Object>> behavior = new ConcurrentHashMap<>();

    record Out(String value) {}

    record Verdict(List<String> gateFailures) implements Gates.SelfChecking {}

    final class FakeAgent implements Agent {
        final String stage;

        FakeAgent(String stage) {
            this.stage = stage;
        }

        public String stage() {
            return stage;
        }

        public StageOutput run(StageContext ctx) {
            calls.computeIfAbsent(stage, k -> new AtomicInteger()).incrementAndGet();
            Object artifact = behavior.getOrDefault(stage, c -> new Out(stage + ":" + c.requirement())).apply(ctx);
            return StageOutput.of(artifact, List.of(), "fake");
        }
    }

    PipelineGraph graph(ApprovalPolicy releasePolicy) {
        return new PipelineGraph(List.of(
                StageSpec.of("requirements", List.of(), false, 2, ApprovalPolicy.NONE),
                StageSpec.of("left", List.of("requirements"), false, 2, ApprovalPolicy.NONE),
                StageSpec.of("right", List.of("requirements"), false, 2, ApprovalPolicy.NONE),
                StageSpec.of("build", List.of("left", "right"), true, 3, ApprovalPolicy.NONE),
                StageSpec.of("verify", List.of("build"), false, 1, ApprovalPolicy.NONE).withFeedbackTarget("build"),
                StageSpec.of("release", List.of("verify"), false, 1, releasePolicy)));
    }

    Orchestrator orchestrator(PipelineGraph g) {
        Map<String, Agent> agents = new LinkedHashMap<>();
        g.topologicalOrder().forEach(s -> agents.put(s, new FakeAgent(s)));
        OrchestratorConfig cfg = new OrchestratorConfig(tmp, List.of("mvn"), 4000, 400, 50, Duration.ofMinutes(5), Duration.ofMinutes(1), 4);
        return new Orchestrator(store, g, agents, cfg, new LlmGateway(List.of(new FixtureProvider(tmp)), store, 50),
                new ApprovalBroker(false), s -> {});
    }

    String start(Orchestrator o, String autoApprove) {
        String id = Orchestrator.newRunId("t");
        o.createRun(id, new Scenario("t", "TEST", "", "build a thing", null, null), null, tmp.resolve(id), "fixture", autoApprove);
        return id;
    }

    StageStatus status(String id, String stage) {
        return store.stage(id, stage).status();
    }

    /** Default behavior for the mutating stage: write a file into the workspace. */
    Object writeFile(StageContext c, String name, String content) {
        ChangeSet cs = new ChangeSet("write " + name, List.of(new FileChange(name, "CREATE", content)), List.of());
        c.workspace().apply(cs, null);
        return cs;
    }

    @BeforeEach
    void setUp() {
        store = new RunStore(tmp.resolve("runs.db"));
        behavior.put("build", c -> writeFile(c, "app.txt", "v" + c.attempt()));
        behavior.put("verify", c -> new Verdict(List.of()));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void runsIndependentBranchesInParallelAndJoins() {
        CountDownLatch bothRunning = new CountDownLatch(2);
        Function<StageContext, Object> rendezvous = c -> {
            bothRunning.countDown();
            try {
                // only completes if the sibling branch is running at the same time
                if (!bothRunning.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("branches did not overlap");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return new Out(c.stage());
        };
        behavior.put("left", rendezvous);
        behavior.put("right", rendezvous);
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.COMPLETED);
        assertThat(calls.get("left").get()).isEqualTo(1);
        assertThat(calls.get("build").get()).isEqualTo(1);
    }

    @Test
    void retriesTransientErrorsWithinBudget() {
        AtomicInteger n = new AtomicInteger();
        behavior.put("left", c -> {
            if (n.incrementAndGet() == 1) throw new IllegalStateException("flaky dependency");
            assertThat(c.feedback()).hasValueSatisfying(f -> assertThat(f).contains("flaky dependency"));
            return new Out("ok");
        });
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.COMPLETED);
        assertThat(store.stage(id, "left").attempts()).isEqualTo(2);
        Metrics.RunMetrics m = Metrics.compute(store, id);
        assertThat(m.retries()).isEqualTo(1);
        assertThat(m.mttrMs()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void failedVerificationFeedsBackRollsBackAndReRunsTheMutatingStage() throws Exception {
        behavior.put("verify", c -> {
            String content = readQuietly(c.workspace().root().resolve("app.txt"));
            return new Verdict(content.equals("v1") ? List.of("expected v2 but found v1") : List.of());
        });
        behavior.put("build", c -> {
            if (c.attempt() == 2) assertThat(c.feedback()).hasValueSatisfying(f -> assertThat(f).contains("expected v2"));
            return writeFile(c, "app.txt", "v" + c.attempt());
        });
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.COMPLETED);
        assertThat(calls.get("build").get()).isEqualTo(2);
        assertThat(Files.readString(tmp.resolve(id).resolve("app.txt"))).isEqualTo("v2");
        assertThat(store.events(id)).extracting(RunStore.EventRow::type).contains("FEEDBACK_LOOP", "ROLLBACK");
    }

    @Test
    void exhaustedFeedbackBudgetFailsAndRestoresLastGoodWorkspace() {
        behavior.put("verify", c -> new Verdict(List.of("always broken")));
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.FAILED);
        assertThat(calls.get("build").get()).isEqualTo(3); // bounded by maxAttempts
        assertThat(tmp.resolve(id).resolve("app.txt")).doesNotExist(); // rolled back to pre-build checkpoint
        assertThat(status(id, "release")).isEqualTo(StageStatus.PENDING);
    }

    @Test
    void highImpactStagePausesForApprovalAndAutoApprovalCannotCoverAlwaysPolicy() {
        Orchestrator o = orchestrator(graph(ApprovalPolicy.ALWAYS));
        String id = start(o, "high");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.AWAITING_HUMAN);
        assertThat(status(id, "release")).isEqualTo(StageStatus.AWAITING_APPROVAL);

        o.approve(id, "release", "reviewer", "lgtm");
        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.COMPLETED);
        assertThat(store.approvals(id)).singleElement().satisfies(a -> {
            assertThat(a.status()).isEqualTo("APPROVED");
            assertThat(a.approver()).isEqualTo("reviewer");
        });
    }

    @Test
    void rejectionReRunsTheStageWithTheReviewersFeedback() {
        Orchestrator o = orchestrator(graph(ApprovalPolicy.ALWAYS));
        String id = start(o, "none");
        o.execute(id);
        behavior.put("release", c -> new Out("release with " + c.feedback().orElse("")));

        o.reject(id, "release", "reviewer", "add rollback notes");
        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.AWAITING_HUMAN);
        assertThat(store.stage(id, "release").feedback()).isNull();
        assertThat(store.approvals(id)).extracting(RunStore.ApprovalRow::status).containsExactly("REJECTED", "PENDING");
    }

    @Test
    void amendingTheRequirementReplansOnlyTheAffectedSubgraphAndVoidsApprovals() {
        Orchestrator o = orchestrator(graph(ApprovalPolicy.ALWAYS));
        String id = start(o, "none");
        o.execute(id); // paused at release approval
        int buildsBefore = calls.get("build").get();

        o.amend(id, "build a better thing");
        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.AWAITING_HUMAN);

        assertThat(calls.get("requirements").get()).isEqualTo(2);
        assertThat(calls.get("build").get()).isEqualTo(buildsBefore + 1);
        assertThat(store.events(id)).extracting(RunStore.EventRow::type).contains("REPLANNED");
        assertThat(store.approvals(id)).extracting(RunStore.ApprovalRow::status).containsExactly("VOID", "PENDING");
    }

    @Test
    void unchangedUpstreamOutputDoesNotReplan() {
        behavior.put("requirements", c -> new Out("normalized requirement")); // insensitive to wording
        Orchestrator o = orchestrator(graph(ApprovalPolicy.ALWAYS));
        String id = start(o, "none");
        o.execute(id);
        o.amend(id, "build a thing (reworded)");
        o.execute(id);

        assertThat(calls.get("left").get()).isEqualTo(1);
        assertThat(store.events(id)).extracting(RunStore.EventRow::type).doesNotContain("REPLANNED");
    }

    @Test
    void safeStopHaltsAtASafePointRollsBackAndResumes() {
        AtomicInteger n = new AtomicInteger();
        behavior.put("build", c -> {
            writeFile(c, "half.txt", "partial");
            if (n.incrementAndGet() == 1) {
                store.setStopRequested(c.runId(), true);
                c.checkpointSafeStop();
            }
            return writeFile(c, "app.txt", "done");
        });
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.HALTED);
        assertThat(status(id, "build")).isEqualTo(StageStatus.HALTED);
        assertThat(tmp.resolve(id).resolve("half.txt")).doesNotExist();

        o.clearStop(id);
        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.COMPLETED);
        assertThat(store.stage(id, "build").attempts()).isEqualTo(1); // a halt is not a failed attempt
    }

    @Test
    void auditChainDetectsTampering() throws Exception {
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");
        o.execute(id);
        assertThat(store.verifyAuditChain()).isEqualTo(-1);

        try (var c = DriverManager.getConnection("jdbc:sqlite:" + tmp.resolve("runs.db"))) {
            c.createStatement().executeUpdate("UPDATE events SET payload='{\"forged\":true}' WHERE seq=3");
        }
        assertThat(store.verifyAuditChain()).isEqualTo(3);
    }

    @Test
    void agentsCannotWriteOutsideTheWorkspace() {
        behavior.put("build", c -> writeFile(c, "../escape.txt", "x"));
        Orchestrator o = orchestrator(graph(ApprovalPolicy.NONE));
        String id = start(o, "none");

        assertThat(o.execute(id)).isEqualTo(Orchestrator.RunStatus.FAILED);
        assertThat(tmp.resolve("escape.txt")).doesNotExist();
        assertThat(store.stage(id, "build").lastError()).contains("escapes workspace");
    }

    private static String readQuietly(Path p) {
        try {
            return Files.exists(p) ? Files.readString(p) : "";
        } catch (Exception e) {
            return "";
        }
    }
}
