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
                SdlcCli.Reject.class, SdlcCli.Retry.class, SdlcCli.Clarify.class, SdlcCli.Amend.class, SdlcCli.Stop.class,
                SdlcCli.Report.class, SdlcCli.Audit.class, SdlcCli.Lineage.class, SdlcCli.MetricsCmd.class,
                SdlcCli.Graph.class, ServeCommand.class})
public final class SdlcCli implements Callable<Integer> {

    @Option(names = "--home", description = "Project root containing scenarios/ and runs/ (default: current dir or $SDLC_HOME)")
    Path home;

    public static void main(String[] args) {
        System.exit(new CommandLine(new SdlcCli()).setCaseInsensitiveEnumValuesAllowed(true).execute(args));
    }

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    // ------------------------------------------------------------------ wiring

    Path home() {
        if (home != null) return home.toAbsolutePath().normalize();
        String env = System.getenv("SDLC_HOME");
        return Path.of(env != null ? env : ".").toAbsolutePath().normalize();
    }

    RunStore store() {
        return new RunStore(home().resolve("runs").resolve("sdlc.db"));
    }

    public static Map<String, Agent> agents() {
        Map<String, Agent> m = new LinkedHashMap<>();
        for (Agent a : List.of(new LlmAgents.RequirementsAgent(), new LlmAgents.ImpactAnalysisAgent(), new LlmAgents.DesignAgent(),
                new LlmAgents.PlannerAgent(), new ImplementationAgent(), new DeterministicAgents.TestAgent(),
                new DeterministicAgents.SecurityAgent(), new LlmAgents.DocsAgent(), new DeterministicAgents.ReleaseAgent())) {
            m.put(a.stage(), a);
        }
        return m;
    }

    public static List<LlmProvider> providers(String mode, Path fixtures) {
        try {
            return ProviderCatalog.chain(ProviderCatalog.validateMode(mode), fixtures);
        } catch (IllegalArgumentException e) {
            throw new ParameterException(new CommandLine(new SdlcCli()), e.getMessage());
        }
    }

    Orchestrator orchestrator(RunStore store, String runId, boolean interactive) {
        RunStore.RunRow run = store.requireRun(runId);
        Path fixtures = Scenario.load(home().resolve("scenarios").resolve(run.scenario()))
                .fixturesDir(home().resolve("scenarios").resolve(run.scenario()));
        OrchestratorConfig cfg = OrchestratorConfig.defaults(home());
        LlmGateway llm = new LlmGateway(providers(run.mode(), fixtures), store, cfg.maxLlmCalls());
        return new Orchestrator(store, PipelineGraph.defaultSdlc(), agents(), cfg, llm, new ApprovalBroker(interactive),
                System.out::println);
    }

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

    @Command(name = "run", description = "Start a new run for a scenario.")
    static final class Run implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", description = "Scenario name (directory under scenarios/)") String scenario;
        @Option(names = "--mode", defaultValue = "auto", description = "fixture | claude | openai | gemini | hybrid | auto. Add :model to pick a model, e.g. openai:gpt-6.2-sol. "
                + "auto = first provider with a key (ANTHROPIC_API_KEY, OPENAI_API_KEY, GEMINI_API_KEY), else fixture") String mode;
        @Option(names = "--auto-approve", defaultValue = "none", description = "none | low | medium | high | all  (risk ceiling for auto-approval; 'all' is for demos)") String autoApprove;
        @Option(names = {"-i", "--interactive"}, description = "Prompt for approvals in the terminal") boolean interactive;
        @Option(names = "--requirement", description = "Override the scenario's requirement text") String requirement;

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
                        new LlmGateway(providers(m, fixtures), store, cfg.maxLlmCalls()), new ApprovalBroker(interactive), System.out::println);
                o.createRun(runId, sc, sc.seedDir(dir), ws, m, autoApprove);
                System.out.println("Run " + runId + " · scenario " + sc.name() + " (" + sc.type() + ") · mode " + m
                        + " · auto-approve " + autoApprove);
                System.out.println("Workspace: " + root.home().relativize(ws));
                System.out.println();
                return root.executeAndReport(store, runId, interactive);
            }
        }
    }

    @Command(name = "resume", description = "Resume a paused, halted or amended run.")
    static final class Resume implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = {"-i", "--interactive"}) boolean interactive;

        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                Orchestrator o = root.orchestrator(store, runId, interactive);
                o.clearStop(runId);
                return root.executeAndReport(store, runId, interactive);
            }
        }
    }

    @Command(name = "status", description = "Show runs, or the stage table of one run.")
    static final class Status implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;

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

    @Command(name = "approve", description = "Approve a stage awaiting approval (then resumes the run).")
    static final class Approve implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", defaultValue = "") String note;
        @Option(names = "--no-resume") boolean noResume;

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

    @Command(name = "reject", description = "Reject a stage with feedback; the agent re-runs with your note.")
    static final class Reject implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", required = true) String note;
        @Option(names = "--no-resume") boolean noResume;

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

    @Command(name = "retry", description = "After human intervention, give a FAILED stage a fresh retry budget and resume.")
    static final class Retry implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1") String stage;
        @Option(names = "--by", required = true) String by;
        @Option(names = "--note", defaultValue = "") String note;

        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                root.orchestrator(store, runId, false).retryFailed(runId, stage, by, note);
                System.out.println("↻ " + stage + " reset by " + by);
                return root.executeAndReport(store, runId, false);
            }
        }
    }

    @Command(name = "clarify", description = "Answer blocking ambiguities, e.g. AMB-1=\"availability of redirects\".")
    static final class Clarify implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Parameters(index = "1..*", arity = "1..*") List<String> answers;
        @Option(names = "--no-resume") boolean noResume;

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

    @Command(name = "amend", description = "Change the requirement mid-run (triggers re-planning of affected stages only).")
    static final class Amend implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = "--requirement", description = "Replace the requirement") String replace;
        @Option(names = "--append", description = "Append to the requirement") String append;
        @Option(names = "--no-resume") boolean noResume;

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

    @Command(name = "stop", description = "Request a safe-stop: running stages halt at the next safe point and roll back.")
    static final class Stop implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;
        @Option(names = "--reason", defaultValue = "operator request") String reason;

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

    @Command(name = "report", description = "Regenerate the Markdown run report.")
    static final class Report implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;

        public Integer call() throws Exception {
            try (RunStore store = root.store()) {
                Path p = RunReport.write(store, PipelineGraph.defaultSdlc(), runId, root.home().resolve("runs").resolve(runId));
                System.out.println(p);
                return 0;
            }
        }
    }

    @Command(name = "audit", description = "Print the audit trail and verify the hash chain.")
    static final class Audit implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;
        @Option(names = "--verify-only") boolean verifyOnly;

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

    @Command(name = "lineage", description = "Explain why things exist: decisions -> artifacts -> stages -> requirement.")
    static final class Lineage implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0") String runId;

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

    @Command(name = "metrics", description = "Reliability metrics for one run, or aggregated across all runs.")
    static final class MetricsCmd implements Callable<Integer> {
        @ParentCommand SdlcCli root;
        @Parameters(index = "0", arity = "0..1") String runId;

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

    @Command(name = "graph", description = "Print the stage graph (Mermaid).")
    static final class Graph implements Callable<Integer> {
        public Integer call() {
            System.out.print(PipelineGraph.defaultSdlc().toMermaid());
            return 0;
        }
    }
}
