package dev.agentic.sdlc.cli;

import dev.agentic.sdlc.agents.*;
import dev.agentic.sdlc.engine.*;
import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.graph.StageStatus;
import dev.agentic.sdlc.llm.*;
import dev.agentic.sdlc.report.Metrics;
import dev.agentic.sdlc.report.RunReport;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.util.Hashing;
import dev.agentic.sdlc.util.Json;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "sdlc", mixinStandardHelpOptions = true, version = "sdlc 1.0.0",
        description = "Governed agentic SDLC orchestrator: requirement -> reviewable engineering outcome.",
        subcommands = {SdlcCli.Run.class, SdlcCli.Resume.class, SdlcCli.Status.class, SdlcCli.Approve.class,
                SdlcCli.Reject.class, SdlcCli.Retry.class, SdlcCli.Clarify.class, SdlcCli.Amend.class, SdlcCli.SwitchModel.class, SdlcCli.Stop.class,
                SdlcCli.Report.class, SdlcCli.Audit.class, SdlcCli.Lineage.class, SdlcCli.MetricsCmd.class,
                SdlcCli.Graph.class, ServeCommand.class})
/**
 * Command-line entry point ({@code ./sdlc}). Wires the store, agents, providers and orchestrator,
 * and defines one subcommand per human action (run, approve, reject, clarify, amend, stop, resume...).
 */
public final class SdlcCli implements Callable<Integer> {

    /** Project root option; see {@link #home()}. */
    @Option(names = "--home", description = "Project root containing scenarios/ and runs/ (default: current dir or $SDLC_HOME)")
    Path home;

    /** @param args command-line arguments */
    public static void main(String[] args) {
        System.exit(new CommandLine(new SdlcCli()).setCaseInsensitiveEnumValuesAllowed(true).execute(args));
    }

    /**
     * Prints usage when no subcommand is given.
     *
     * @return 0
     */
    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    // ------------------------------------------------------------------ wiring

    /** @return the project root: {@code --home}, else {@code $SDLC_HOME}, else the current directory */
    Path home() {
        if (home != null) return home.toAbsolutePath().normalize();
        String env = System.getenv("SDLC_HOME");
        return Path.of(env != null ? env : ".").toAbsolutePath().normalize();
    }

    /** @return the run store at {@code runs/sdlc.db} */
    RunStore store() {
        return new RunStore(home().resolve("runs").resolve("sdlc.db"));
    }

    /** @return the nine agents keyed by stage id (shared by the CLI and the web console) */
    public static Map<String, Agent> agents() {
        Map<String, Agent> m = new LinkedHashMap<>();
        for (Agent a : List.of(new LlmAgents.RequirementsAgent(), new LlmAgents.ImpactAnalysisAgent(), new LlmAgents.DesignAgent(),
                new LlmAgents.PlannerAgent(), new ImplementationAgent(), new DeterministicAgents.TestAgent(),
                new DeterministicAgents.SecurityAgent(), new LlmAgents.DocsAgent(), new DeterministicAgents.ReleaseAgent())) {
            m.put(a.stage(), a);
        }
        return m;
    }

    /**
     * @param mode     run mode
     * @param fixtures fixtures directory for replay
     * @param store    run store for the call log
     * @param maxCalls model-call budget
     * @return the gateway for the mode, with any stage-specific chains (e.g. Sonnet for implementation)
     */
    public static LlmGateway gateway(String mode, Path fixtures, RunStore store, int maxCalls) {
        return new LlmGateway(providers(mode, fixtures), store, maxCalls)
                .withStageChains(ProviderCatalog.stageChains(ProviderCatalog.validateMode(mode)));
    }

    /**
     * The gateway for an existing run. Once an operator has switched the run's model, that model serves every
     * stage, so the per-stage default (Sonnet for implementation) is not re-applied on resume.
     *
     * @param run      the run
     * @param fixtures fixtures directory for replay
     * @param store    run store
     * @param maxCalls model-call budget
     * @return the gateway
     */
    public static LlmGateway gateway(RunStore.RunRow run, Path fixtures, RunStore store, int maxCalls) {
        boolean switched = store.events(run.id()).stream().anyMatch(e -> e.type().equals("MODEL_SWITCHED"));
        return switched ? new LlmGateway(providers(run.mode(), fixtures), store, maxCalls)
                : gateway(run.mode(), fixtures, store, maxCalls);
    }

    /**
     * @param mode     run mode
     * @param fixtures fixtures directory for replay
     * @return the provider chain for the mode
     * @throws ParameterException for an invalid mode
     */
    public static List<LlmProvider> providers(String mode, Path fixtures) {
        try {
            return ProviderCatalog.chain(ProviderCatalog.validateMode(mode), fixtures);
        } catch (IllegalArgumentException e) {
            throw new ParameterException(new CommandLine(new SdlcCli()), e.getMessage());
        }
    }

    /**
     * @param store       run store
     * @param runId       existing run
     * @param interactive whether approvals prompt in the terminal
     * @return an orchestrator configured for the run's mode and scenario
     */
    Orchestrator orchestrator(RunStore store, String runId, boolean interactive) {
        RunStore.RunRow run = store.requireRun(runId);
        Path fixtures = Scenario.load(home().resolve("scenarios").resolve(run.scenario()))
                .fixturesDir(home().resolve("scenarios").resolve(run.scenario()));
        OrchestratorConfig cfg = OrchestratorConfig.defaults(home());
        LlmGateway llm = gateway(run, fixtures, store, cfg.maxLlmCalls());
        return new Orchestrator(store, PipelineGraph.defaultSdlc(), agents(), cfg, llm, new ApprovalBroker(interactive),
                System.out::println);
    }

    /**
     * Executes the run with Ctrl+C mapped to a safe-stop, writes the report and prints next steps.
     *
     * @param store       run store
     * @param runId       run id
     * @param interactive whether approvals prompt in the terminal
     * @return 0, or 2 if the run failed
     * @throws Exception on an I/O error
     */
    int executeAndReport(RunStore store, String runId, boolean interactive) throws Exception {
        Orchestrator o = orchestrator(store, runId, interactive);
        Thread hook = new Thread(() -> {
            // Ctrl-C: request a safe-stop; workers stop at the next safe point and roll back
            o.requestStop(runId, "SIGINT");
        });
        Runtime.getRuntime().addShutdownHook(hook);
        Orchestrator.RunStatus status;
        try {
            status = o.execute(runId);
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM already shutting down
            }
        }
        Path report = RunReport.write(store, PipelineGraph.defaultSdlc(), runId, home().resolve("runs").resolve(runId));
        System.out.println();
        System.out.println("Run " + runId + " → " + status);
        printNextSteps(store, runId);
        System.out.println("Report: " + home().relativize(report));
        return status == Orchestrator.RunStatus.FAILED ? 2 : 0;
    }

    /**
     * Prints the command to run for each stage waiting on a human.
     *
     * @param store run store
     * @param runId run id
     */
    static void printNextSteps(RunStore store, String runId) {
        for (var e : store.stages(runId).entrySet()) {
            if (e.getValue().status() == StageStatus.AWAITING_APPROVAL) {
                System.out.println("  ⏸ " + e.getKey() + " awaits approval (risk " + e.getValue().risk() + "):");
                System.out.println("      sdlc approve " + runId + " " + e.getKey() + " --by <name> [--note ...]");
                System.out.println("      sdlc reject  " + runId + " " + e.getKey() + " --by <name> --note \"<feedback for the agent>\"");
            }
            if (e.getValue().status() == StageStatus.AWAITING_INPUT) {
                System.out.println("  ⏸ " + e.getKey() + " needs clarification:");
                store.events(runId).stream().filter(ev -> ev.type().equals("CLARIFICATION_REQUESTED")).reduce((a, b) -> b)
                        .ifPresent(ev -> System.out.println("      " + ev.payload()));
                System.out.println("      sdlc clarify " + runId + " <AMB-ID>=\"<answer>\" ...");
            }
            if (e.getValue().status() == StageStatus.FAILED) {
                System.out.println("  ✖ " + e.getKey() + " failed: " + Optional.ofNullable(e.getValue().lastError()).orElse("").lines().findFirst().orElse(""));
                System.out.println("      fix the cause, then: sdlc retry " + runId + " " + e.getKey() + " --by <name> [--note ...]");
            }
        }
    }

    // ------------------------------------------------------------------ commands

    /** {@code sdlc run}: Starts a new run for a scenario. */
    @Command(name = "run", description = "Start a new run for a scenario.")
    static final class Run implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", description = "Scenario name (directory under scenarios/)") String scenario;
        @Option(names = "--mode", defaultValue = "auto", description = "fixture | claude | openai | gemini | hybrid | auto. Add :model to pick a model, e.g. openai:gpt-6.2-sol. "
                + "auto = first provider with a key (ANTHROPIC_API_KEY, OPENAI_API_KEY, GEMINI_API_KEY), else fixture") String mode;
        @Option(names = "--auto-approve", defaultValue = "none", description = "none | low | medium | high | all  (risk ceiling for auto-approval; 'all' is for demos)") String autoApprove;
        @Option(names = {"-i", "--interactive"}, description = "Prompt for approvals in the terminal") boolean interactive;
        @Option(names = "--requirement", description = "Override the scenario's requirement text") String requirement;

        /**
         * Creates the run (applying {@code --requirement} if given), resolves {@code auto} mode to the first provider with a key, and executes it.
         *
         * @return 0, or 2 if the run failed
         * @throws Exception on a setup or I/O error
         */
        public Integer call() throws Exception {
            Path dir = root.home().resolve("scenarios").resolve(scenario);
            Scenario sc = Scenario.load(dir);
            if (requirement != null) sc = new Scenario(sc.name(), sc.type(), sc.description(), requirement, sc.seed(), sc.fixtures());
            String m = mode.equals("auto")
                    ? ProviderCatalog.PROVIDERS.stream().map(ProviderCatalog.Info::id).filter(ProviderCatalog::keyPresent).findFirst().orElse("fixture")
                    : ProviderCatalog.validateMode(mode);
            try (RunStore store = root.store()) {
                String runId = Orchestrator.newRunId(sc.name());
                Path ws = root.home().resolve("runs").resolve(runId).resolve("workspace");
                Path fixtures = sc.fixturesDir(dir);
                OrchestratorConfig cfg = OrchestratorConfig.defaults(root.home());
                Orchestrator o = new Orchestrator(store, PipelineGraph.defaultSdlc(), agents(), cfg,
                        gateway(m, fixtures, store, cfg.maxLlmCalls()), new ApprovalBroker(interactive), System.out::println);
                o.createRun(runId, sc, sc.seedDir(dir), ws, m, autoApprove);
                System.out.println("Run " + runId + " · scenario " + sc.name() + " (" + sc.type() + ") · mode " + m
                        + " · auto-approve " + autoApprove);
                System.out.println("Workspace: " + root.home().relativize(ws));
                System.out.println();
                return root.executeAndReport(store, runId, interactive);
            }
        }
    }

    /** {@code sdlc resume}: Resumes a paused, halted or amended run. */
    @Command(name = "resume", description = "Resume a paused, halted or amended run.")
    static final class Resume implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = {"-i", "--interactive"}) boolean interactive;

        /**
         * Clears any stop flag and continues the run from its persisted state.
         *
         * @return 0, or 2 if the run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                Orchestrator o = root.orchestrator(store, runId, interactive);
                o.clearStop(runId);
                return root.executeAndReport(store, runId, interactive);
            }
        }
    }

    /** {@code sdlc status}: Shows runs or one run's stages. */
    @Command(name = "status", description = "Show runs, or the stage table of one run.")
    static final class Status implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;

        /** @return 0 after printing all runs, or one run's stage table */
        public Integer call() {
            try (RunStore store = root.store()) {
                if (runId == null) {
                    System.out.printf("%-34s %-12s %-15s %-8s%n", "RUN", "SCENARIO", "STATUS", "MODE");
                    store.runs().forEach(r -> System.out.printf("%-34s %-12s %-15s %-8s%n", r.id(), r.scenario(), r.status(), r.mode()));
                    return 0;
                }
                RunStore.RunRow r = store.requireRun(runId);
                System.out.println(r.id() + "  " + r.status() + (r.stopRequested() ? " (stop requested)" : ""));
                System.out.printf("  %-16s %-18s %-8s %-6s %s%n", "STAGE", "STATUS", "ATTEMPTS", "RISK", "ARTIFACT");
                store.stages(runId).forEach((k, v) -> System.out.printf("  %-16s %-18s %-8d %-6s %s%n", k, v.status(), v.attempts(),
                        v.risk() == null ? "-" : v.risk(), Hashing.short12(v.artifactHash())));
                printNextSteps(store, runId);
                return 0;
            }
        }
    }

    /** {@code sdlc approve}: Approves a stage awaiting approval. */
    @Command(name = "approve", description = "Approve a stage awaiting approval (then resumes the run).")
    static final class Approve implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", defaultValue = "") String note;
        @Option(names = "--no-resume") boolean noResume;

        /**
         * Approves the stage, then resumes the run.
         *
         * @return 0 on success (or with --no-resume), 1 if the stage is not in the expected state, 2 if the resumed run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                if (store.stage(runId, stage).status() != StageStatus.AWAITING_APPROVAL) {
                    System.err.println(stage + " is not awaiting approval (" + store.stage(runId, stage).status() + ")");
                    return 1;
                }
                root.orchestrator(store, runId, false).approve(runId, stage, by, note);
                System.out.println("✔ " + stage + " approved by " + by);
                return noResume ? 0 : root.executeAndReport(store, runId, false);
            }
        }
    }

    /** {@code sdlc reject}: Rejects a stage with feedback. */
    @Command(name = "reject", description = "Reject a stage with feedback; the agent re-runs with your note.")
    static final class Reject implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", required = true) String note;
        @Option(names = "--no-resume") boolean noResume;

        /**
         * Rejects the stage with the reviewer's note as feedback, then resumes the run.
         *
         * @return 0 on success (or with --no-resume), 1 if the stage is not in the expected state, 2 if the resumed run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                if (store.stage(runId, stage).status() != StageStatus.AWAITING_APPROVAL) {
                    System.err.println(stage + " is not awaiting approval");
                    return 1;
                }
                root.orchestrator(store, runId, false).reject(runId, stage, by, note);
                System.out.println("↺ " + stage + " rejected by " + by + "; it will re-run with your feedback");
                return noResume ? 0 : root.executeAndReport(store, runId, false);
            }
        }
    }

    /** {@code sdlc retry}: Retries a FAILED stage after human intervention. */
    @Command(name = "retry", description = "After human intervention, give a FAILED stage a fresh retry budget and resume.")
    static final class Retry implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", defaultValue = "") String note;

        /**
         * Restores a FAILED stage's retry budget with guidance, then resumes the run.
         *
         * @return 0, or 2 if the run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                root.orchestrator(store, runId, false).retryFailed(runId, stage, by, note);
                System.out.println("↻ " + stage + " reset by " + by);
                return root.executeAndReport(store, runId, false);
            }
        }
    }

    /** {@code sdlc clarify}: Answers blocking ambiguities. */
    @Command(name = "clarify", description = "Answer blocking ambiguities, e.g. AMB-1=\"availability of redirects\".")
    static final class Clarify implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1..*", arity = "1..*") List<String> answers;
        @Option(names = "--no-resume") boolean noResume;

        /**
         * Records {@code ID=answer} pairs, re-runs requirements and resumes.
         *
         * @return 0 on success (or with --no-resume), 2 if the resumed run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            Map<String, String> map = new LinkedHashMap<>();
            for (String a : answers) {
                int i = a.indexOf('=');
                if (i < 1) throw new ParameterException(new CommandLine(this), "expected ID=answer, got " + a);
                map.put(a.substring(0, i).trim(), a.substring(i + 1).trim());
            }
            try (RunStore store = root.store()) {
                root.orchestrator(store, runId, false).clarify(runId, map);
                System.out.println("✔ recorded " + map.keySet() + "; requirements will be re-derived");
                return noResume ? 0 : root.executeAndReport(store, runId, false);
            }
        }
    }

    /** {@code sdlc amend}: Changes the requirement mid-run. */
    @Command(name = "amend", description = "Change the requirement mid-run (triggers re-planning of affected stages only).")
    static final class Amend implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = "--requirement", description = "Replace the requirement") String replace;
        @Option(names = "--append", description = "Append to the requirement") String append;
        @Option(names = "--no-resume") boolean noResume;

        /**
         * Replaces or appends to the requirement, triggering re-planning of affected stages, then resumes.
         *
         * @return 0 on success (or with --no-resume), 2 if the resumed run failed
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                String cur = store.requireRun(runId).requirement();
                String next = replace != null ? replace : cur + "\n" + Objects.requireNonNull(append, "--requirement or --append required");
                root.orchestrator(store, runId, false).amend(runId, next);
                System.out.println("✔ requirement amended (revision " + store.requireRun(runId).requirementRev() + ")");
                return noResume ? 0 : root.executeAndReport(store, runId, false);
            }
        }
    }

    /** {@code sdlc model}: Switches a live run to another provider and model. */
    @Command(name = "model", description = "Switch a live run to another provider/model, e.g. claude:claude-opus-5-5 (used from the next resume).")
    static final class SwitchModel implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1", description = "provider or provider:model") String mode;
        @Option(names = "--by", defaultValue = "operator") String by;

        /** @return 0 after recording the new mode, 2 if the run is a replay or the mode is not live */
        public Integer call() {
            try (RunStore store = root.store()) {
                RunStore.RunRow run = store.requireRun(runId);
                String m = ProviderCatalog.validateMode(mode);
                if (!ProviderCatalog.isLive(run.mode()) || !ProviderCatalog.isLive(m)) {
                    System.err.println("only a live run can switch, and only to claude, openai or gemini");
                    return 2;
                }
                store.setMode(runId, m);
                store.event(runId, "MODEL_SWITCHED", null, Map.of("from", run.mode(), "to", m, "by", by, "appliesTo", "next resume"));
                System.out.println("model for " + runId + ": " + run.mode() + " -> " + m + " (applies from: sdlc resume " + runId + ")");
                return 0;
            }
        }
    }

    /** {@code sdlc stop}: Requests a safe-stop. */
    @Command(name = "stop", description = "Request a safe-stop: running stages halt at the next safe point and roll back.")
    static final class Stop implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = "--reason", defaultValue = "operator request") String reason;

        /** @return 0 after recording the safe-stop request */
        public Integer call() {
            try (RunStore store = root.store()) {
                store.setStopRequested(runId, true);
                store.event(runId, "SAFE_STOP_REQUESTED", null, Map.of("reason", reason));
                if (!store.requireRun(runId).status().equals("RUNNING")) store.setRunStatus(runId, "HALTED");
                System.out.println("⏹ stop requested for " + runId + " (resume with: sdlc resume " + runId + ")");
                return 0;
            }
        }
    }

    /** {@code sdlc report}: Regenerates the run report. */
    @Command(name = "report", description = "Regenerate the Markdown run report.")
    static final class Report implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;

        /**
         * @return 0 after rewriting REPORT.md
         * @throws Exception on an I/O error
         */
        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                Path p = RunReport.write(store, PipelineGraph.defaultSdlc(), runId, root.home().resolve("runs").resolve(runId));
                System.out.println(p);
                return 0;
            }
        }
    }

    /** {@code sdlc audit}: Prints and verifies the audit trail. */
    @Command(name = "audit", description = "Print the audit trail and verify the hash chain.")
    static final class Audit implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;
        @Option(names = "--verify-only") boolean verifyOnly;

        /** @return 0 if the hash chain is intact, 3 if it is broken */
        public Integer call() {
            try (RunStore store = root.store()) {
                if (!verifyOnly) {
                    store.events(runId).forEach(e -> System.out.printf("%5d %tT %-24s %-16s %s%n", e.seq(), e.ts(), e.type(),
                            e.stage() == null ? "" : e.stage(), e.payload().length() > 140 ? e.payload().substring(0, 137) + "..." : e.payload()));
                }
                long broken = store.verifyAuditChain();
                System.out.println(broken < 0 ? "audit chain: intact" : "audit chain: BROKEN at seq " + broken);
                return broken < 0 ? 0 : 3;
            }
        }
    }

    /** {@code sdlc lineage}: Explains why each artifact exists. */
    @Command(name = "lineage", description = "Explain why things exist: decisions -> artifacts -> stages -> requirement.")
    static final class Lineage implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;

        /** @return 0 after printing the decision → artifact → stage → requirement chain */
        public Integer call() {
            try (RunStore store = root.store()) {
                Map<String, RunStore.StageRow> st = store.stages(runId);
                for (RunStore.ArtifactRow a : store.artifactHistory(runId)) {
                    boolean current = a.hash().equals(st.get(a.stage()).artifactHash());
                    System.out.printf("%s %-16s %-15s %s  <- %s%n", current ? "●" : "○", a.stage(), a.type(), Hashing.short12(a.hash()),
                            a.derivedFrom().replaceAll("([0-9a-f]{12})[0-9a-f]{52}", "$1"));
                    if (current) store.decisions(runId).stream().filter(d -> d.artifactHash().equals(a.hash())).forEach(d -> {
                        var dec = Json.read(d.body(), dev.agentic.sdlc.model.Artifacts.Decision.class);
                        System.out.println("      " + dec.id() + (dec.assumption() ? " [assumption] " : " ") + dec.statement());
                        System.out.println("         why: " + dec.rationale());
                    });
                }
                System.out.println("(● current artifact, ○ superseded by retry or re-plan)");
                return 0;
            }
        }
    }

    /** {@code sdlc metrics}: Prints reliability metrics. */
    @Command(name = "metrics", description = "Reliability metrics for one run, or aggregated across all runs.")
    static final class MetricsCmd implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;

        /** @return 0 after printing one run's metrics or the aggregate over all runs */
        public Integer call() {
            try (RunStore store = root.store()) {
                if (runId != null) {
                    System.out.println(Metrics.render(Metrics.compute(store, runId)));
                    return 0;
                }
                List<Metrics.RunMetrics> all = store.runs().stream().map(r -> Metrics.compute(store, r.id())).toList();
                long completed = all.stream().filter(m -> m.status().equals("COMPLETED")).count();
                System.out.printf("runs: %d · completed: %d (%.0f%%) · retries: %d · rollbacks: %d · feedback loops: %d · re-plans: %d%n",
                        all.size(), completed, all.isEmpty() ? 0.0 : 100.0 * completed / all.size(),
                        all.stream().mapToInt(Metrics.RunMetrics::retries).sum(), all.stream().mapToInt(Metrics.RunMetrics::rollbacks).sum(),
                        all.stream().mapToInt(Metrics.RunMetrics::feedbackLoops).sum(), all.stream().mapToInt(Metrics.RunMetrics::replans).sum());
                all.stream().filter(m -> m.mttrMs() > 0).mapToLong(Metrics.RunMetrics::mttrMs).average()
                        .ifPresent(v -> System.out.printf("mean MTTR: %.1f s%n", v / 1000));
                all.stream().filter(m -> m.status().equals("COMPLETED")).mapToLong(Metrics.RunMetrics::machineMs).average()
                        .ifPresent(v -> System.out.printf("mean agent/tool execution time per completed run: %.1f s%n", v / 1000));
                return 0;
            }
        }
    }

    /** {@code sdlc graph}: Prints the stage graph. */
    @Command(name = "graph", description = "Print the stage graph (Mermaid).")
    static final class Graph implements Callable<Integer> {
        /** @return 0 after printing the Mermaid graph */
        public Integer call() {
            System.out.print(PipelineGraph.defaultSdlc().toMermaid());
            return 0;
        }
    }
}
