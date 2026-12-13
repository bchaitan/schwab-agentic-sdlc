package dev.agentic.sdlc.report;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.util.Hashing;
import dev.agentic.sdlc.util.Json;
import dev.agentic.sdlc.workspace.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * The reviewable outcome: one Markdown report per run that a human can sign off
 * on, plus every artifact exported as Markdown and JSON.
 */
public final class RunReport {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    /**
     * Writes {@code REPORT.md} (summary, graph, stages, metrics, decisions, approvals, model calls, audit status)
     * and the latest artifact of each stage to {@code artifacts/<stage>.md} (readable) and {@code artifacts/<stage>.json}.
     *
     * @param store  run store
     * @param graph  pipeline graph
     * @param runId  run id
     * @param runDir output directory, usually {@code runs/<run-id>}
     * @return the report path
     * @throws IOException if a file cannot be written
     */
    public static Path write(RunStore store, PipelineGraph graph, String runId, Path runDir) throws IOException {
        RunStore.RunRow run = store.requireRun(runId);
        Map<String, RunStore.StageRow> st = store.stages(runId);
        Files.createDirectories(runDir.resolve("artifacts"));
        StringBuilder md = new StringBuilder();
        md.append("# Run report: `").append(runId).append("`\n\n");
        md.append("| | |\n|---|---|\n");
        md.append("| Scenario | ").append(run.scenario()).append(" |\n");
        md.append("| Status | **").append(run.status()).append("** |\n");
        md.append("| LLM mode | ").append(run.mode()).append(" |\n");
        md.append("| Auto-approve ceiling | ").append(run.autoApprove()).append(" |\n");
        md.append("| Started | ").append(TS.format(Instant.ofEpochMilli(run.createdAt()))).append(" |\n");
        md.append("| Workspace | `").append(run.workspace()).append("` (git; base `").append(Hashing.short12(run.baseCommit())).append("`) |\n");
        md.append("| Requirement revision | ").append(run.requirementRev()).append(" |\n\n");

        md.append("## Requirement\n\n> ").append(run.requirement().replace("\n", "\n> ")).append("\n\n");
        if (!run.clarifications().isEmpty()) {
            md.append("**Human clarifications:**\n\n");
            run.clarifications().forEach((k, v) -> md.append("- **").append(k).append("**: ").append(v).append('\n'));
            md.append('\n');
        }

        md.append("## Orchestration\n\n```mermaid\n").append(graph.toMermaid()).append("```\n\n");
        md.append("| Stage | Status | Attempts | Risk | Produced by | Artifact |\n|---|---|---|---|---|---|\n");
        Map<String, String> provenance = new HashMap<>();
        for (RunStore.AttemptRow a : store.attempts(runId)) if (a.outcome().equals("OK")) provenance.put(a.stage(), a.detail());
        for (String s : graph.topologicalOrder()) {
            RunStore.StageRow r = st.get(s);
            md.append("| ").append(s).append(" | ").append(r.status()).append(" | ").append(r.attempts()).append(" | ")
                    .append(r.risk() == null ? "-" : r.risk()).append(" | ").append(provenance.getOrDefault(s, "-")).append(" | `")
                    .append(Hashing.short12(r.artifactHash())).append("` |\n");
        }
        md.append("\n> Output produced by the `fixture` provider is recorded, reviewed model output replayed for reproducibility; `claude:*` is live.\n\n");

        Optional<RequirementSpec> spec = art(store, runId, st, PipelineGraph.REQUIREMENTS, RequirementSpec.class);
        spec.ifPresent(s -> {
            md.append("## 1. Requirements (normalized)\n\n**").append(s.title()).append("**: ").append(s.problemStatement()).append("\n\n");
            md.append("| Id | Requirement | Priority |\n|---|---|---|\n");
            s.functional().forEach(r -> md.append("| ").append(r.id()).append(" | ").append(r.text()).append(" | ").append(r.priority()).append(" |\n"));
            if (s.nonFunctional() != null) s.nonFunctional().forEach(r -> md.append("| ").append(r.id()).append(" | ").append(r.text()).append(" | ").append(r.priority()).append(" |\n"));
            if (s.ambiguities() != null && !s.ambiguities().isEmpty()) {
                md.append("\n**Ambiguities**\n\n| Id | Question | Severity | Resolution |\n|---|---|---|---|\n");
                s.ambiguities().forEach(a -> md.append("| ").append(a.id()).append(" | ").append(a.question()).append(" | ")
                        .append(a.severity()).append(" | ").append(run.clarifications().getOrDefault(a.id(),
                                a.proposedAssumption() == null ? "-" : "assumed: " + a.proposedAssumption())).append(" |\n"));
            }
            md.append("\n**Acceptance criteria**\n\n");
            s.acceptanceCriteria().forEach(a -> md.append("- ").append(a).append('\n'));
            if (s.outOfScope() != null && !s.outOfScope().isEmpty()) {
                md.append("\n**Out of scope:** ").append(String.join("; ", s.outOfScope())).append('\n');
            }
            md.append('\n');
        });

        RunStore.StageRow impactRow = st.get(PipelineGraph.IMPACT);
        if (impactRow.status().name().equals("SKIPPED")) {
            md.append("## 2. Impact analysis\n\nSkipped: greenfield (no existing code).\n\n");
        } else {
            art(store, runId, st, PipelineGraph.IMPACT, ImpactReport.class).filter(i -> i.impactedModules() != null).ifPresent(i -> {
                md.append("## 2. Impact analysis (brownfield)\n\n| Module | Change | Why |\n|---|---|---|\n");
                i.impactedModules().forEach(m -> md.append("| `").append(m.path()).append("` | ").append(m.changeType()).append(" | ").append(m.reason()).append(" |\n"));
                md.append("\n**APIs:** ").append(String.join("; ", i.impactedApis())).append("\n\n**Data flows:** ")
                        .append(String.join("; ", i.dataFlows())).append("\n\n**Risks:**\n");
                i.risks().forEach(r -> md.append("- ").append(r).append('\n'));
                md.append('\n');
            });
        }

        art(store, runId, st, PipelineGraph.DESIGN, DesignDoc.class).ifPresent(d -> {
            md.append("## 3. Design\n\n").append(d.summary()).append("\n\n**Components**\n\n");
            d.components().forEach(c -> md.append("- ").append(c).append('\n'));
            if (d.endpoints() != null && !d.endpoints().isEmpty()) {
                md.append("\n| Method | Path | Purpose |\n|---|---|---|\n");
                d.endpoints().forEach(e -> md.append("| ").append(e.method()).append(" | `").append(e.path()).append("` | ").append(e.description()).append(" |\n"));
            }
            md.append('\n');
        });

        art(store, runId, st, PipelineGraph.PLAN, Plan.class).ifPresent(p -> {
            md.append("## 4. Task decomposition\n\n| Task | Title | Depends on | Risk | Files |\n|---|---|---|---|---|\n");
            p.tasks().forEach(t -> md.append("| ").append(t.id()).append(" | ").append(t.title()).append(" | ")
                    .append(t.dependsOn() == null || t.dependsOn().isEmpty() ? "-" : String.join(", ", t.dependsOn())).append(" | ")
                    .append(t.risk()).append(" | ").append(t.files().size()).append(" |\n"));
            md.append('\n');
        });

        if (run.baseCommit() != null && Files.isDirectory(Path.of(run.workspace(), ".git"))) {
            Workspace ws = new Workspace(Path.of(run.workspace()));
            md.append("## 5. Change set\n\n```\n").append(ws.diffStat(run.baseCommit(), ws.head())).append("\n```\n\n");
        }

        art(store, runId, st, PipelineGraph.TEST, TestReport.class).ifPresent(t -> {
            md.append("## 6. Validation\n\n**Tests:** ").append(t.passed()).append(" passed, ").append(t.failed()).append(" failed, ")
                    .append(t.errors()).append(" errors, ").append(t.skipped()).append(" skipped (").append(t.durationMs()).append(" ms)\n\n");
            t.failures().forEach(f -> md.append("- ✖ ").append(f).append('\n'));
        });
        art(store, runId, st, PipelineGraph.SECURITY, SecurityReport.class).ifPresent(s -> {
            md.append("\n**Policy and security scan** (").append(String.join(", ", s.checksRun())).append("): ")
                    .append(s.findings().isEmpty() ? "no findings" : s.findings().size() + " finding(s)").append("\n\n");
            if (!s.findings().isEmpty()) {
                md.append("| Rule | Severity | Location | Message |\n|---|---|---|---|\n");
                s.findings().forEach(f -> md.append("| ").append(f.rule()).append(" | ").append(f.severity()).append(" | `")
                        .append(f.path()).append(':').append(f.line()).append("` | ").append(f.message()).append(" |\n"));
            }
            md.append('\n');
        });

        art(store, runId, st, PipelineGraph.RELEASE, ReleaseReport.class).ifPresent(r -> {
            md.append("## 7. Release readiness: ").append(r.recommendation()).append(" (overall risk ").append(r.overallRisk()).append(")\n\n");
            r.checklist().forEach(c -> md.append(c.ok() ? "- [x] " : "- [ ] ").append(c.item()).append(": ").append(c.evidence()).append('\n'));
            if (!r.openAssumptions().isEmpty()) {
                md.append("\n**Assumptions to confirm**\n\n");
                r.openAssumptions().forEach(a -> md.append("- ").append(a).append('\n'));
            }
            if (!r.risks().isEmpty()) {
                md.append("\n**Risks and trade-offs**\n\n");
                r.risks().forEach(a -> md.append("- ").append(a).append('\n'));
            }
            md.append('\n');
        });

        md.append("## 8. Human approvals\n\n");
        List<RunStore.ApprovalRow> approvals = store.approvals(runId);
        if (approvals.isEmpty()) md.append("None requested.\n\n");
        else {
            md.append("| Stage | Risk | Why | Status | By | Note |\n|---|---|---|---|---|---|\n");
            approvals.forEach(a -> md.append("| ").append(a.stage()).append(" | ").append(a.risk()).append(" | ")
                    .append(String.join("; ", Json.read(a.reasons(), String[].class))).append(" | ").append(a.status()).append(" | ")
                    .append(a.approver() == null ? "-" : a.approver()).append(" | ").append(a.note() == null ? "-" : a.note()).append(" |\n"));
            md.append('\n');
        }

        md.append("## 9. Decision lineage\n\n| Stage | Decision | Rationale | Assumption | Artifact |\n|---|---|---|---|---|\n");
        for (RunStore.DecisionRow d : store.decisions(runId)) {
            if (!Objects.equals(d.artifactHash(), st.get(d.stage()).artifactHash())) continue; // only decisions behind current artifacts
            Decision dec = Json.read(d.body(), Decision.class);
            md.append("| ").append(d.stage()).append(" | **").append(dec.id()).append("** ").append(dec.statement()).append(" | ")
                    .append(dec.rationale()).append(" | ").append(dec.assumption() ? "yes" : "no").append(" | `")
                    .append(Hashing.short12(d.artifactHash())).append("` |\n");
        }

        md.append("\n## 10. Execution timeline (audit log excerpt)\n\n| Time | Event | Stage | Detail |\n|---|---|---|---|\n");
        for (RunStore.EventRow e : store.events(runId)) {
            if (e.type().equals("STAGE_STARTED") || e.type().equals("TASK_COMPLETED")) continue;
            String p = e.payload().length() > 180 ? e.payload().substring(0, 177) + "..." : e.payload();
            md.append("| ").append(TS.format(Instant.ofEpochMilli(e.ts()))).append(" | ").append(e.type()).append(" | ")
                    .append(e.stage() == null ? "" : e.stage()).append(" | `").append(p.replace("|", "\\|")).append("` |\n");
        }
        long broken = store.verifyAuditChain();
        md.append("\nAudit hash chain: ").append(broken < 0 ? "**verified intact**" : "**BROKEN at event " + broken + "**").append("\n\n");

        md.append("## 11. Reliability metrics\n\n").append(Metrics.render(Metrics.compute(store, runId))).append('\n');

        Path report = runDir.resolve("REPORT.md");
        Files.writeString(report, md.toString());
        for (String s : graph.topologicalOrder()) {
            String h = st.get(s).artifactHash();
            if (h == null) continue;
            store.artifact(runId, h, Object.class).ifPresent(o -> {
                try {
                    Files.writeString(runDir.resolve("artifacts").resolve(s + ".json"), Json.pretty(o));
                    Files.writeString(runDir.resolve("artifacts").resolve(s + ".md"),
                            ArtifactMarkdown.render(s, Json.mapper().valueToTree(o), h));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        }
        return report;
    }

    /**
     * @param store run store
     * @param runId run id
     * @param st    stage states
     * @param stage stage id
     * @param type  artifact record class
     * @param <T>   artifact type
     * @return the stage's latest artifact, if any
     */
    private static <T> Optional<T> art(RunStore store, String runId, Map<String, RunStore.StageRow> st, String stage, Class<T> type) {
        RunStore.StageRow r = st.get(stage);
        if (r == null || r.artifactHash() == null) return Optional.empty();
        try {
            return store.artifact(runId, r.artifactHash(), type);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Not instantiable: static members only. */
    private RunReport() {}
}
