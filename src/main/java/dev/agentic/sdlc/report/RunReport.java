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
import java.util.regex.Matcher;

/**
 * The reviewable outcome: one Markdown report per run that a human can sign off
 * on, plus every artifact exported as Markdown and JSON.
 */
public final class RunReport {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    /**
     * Writes {@code REPORT.md} (final engineering summary, also saved as {@code ENGINEERING_SUMMARY.md}; summary, graph, stages, metrics, decisions, approvals, model calls, audit status)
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

        String summary = engineeringSummary(store, graph, runId);
        md.append(summary.replaceFirst("^# ", "## ")).append('\n');
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve("ENGINEERING_SUMMARY.md"), summary);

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
            Map<String, List<String>> reqsByTask = new HashMap<>();
            Traceability.links(p).forEach((req, tasks) -> tasks.forEach(t -> reqsByTask.computeIfAbsent(t, k -> new ArrayList<>()).add(req)));
            md.append("## 4. Task decomposition\n\n| Task | Title | Depends on | Risk | Files | Requirements |\n|---|---|---|---|---|---|\n");
            p.tasks().forEach(t -> md.append("| ").append(t.id()).append(" | ").append(t.title()).append(" | ")
                    .append(t.dependsOn() == null || t.dependsOn().isEmpty() ? "-" : String.join(", ", t.dependsOn())).append(" | ")
                    .append(t.risk()).append(" | ").append(t.files().size()).append(" | ")
                    .append(String.join(", ", reqsByTask.getOrDefault(t.id(), List.of("-")))).append(" |\n"));
            md.append('\n');
        });

        // requirements traceability matrix, also written on its own as TRACEABILITY.md
        Optional<Plan> planArt = art(store, runId, st, PipelineGraph.PLAN, Plan.class);
        if (spec.isPresent() && planArt.isPresent()) {
            List<Traceability.Row> rows = Traceability.rows(store, runId, spec.get(), planArt.get(),
                    art(store, runId, st, PipelineGraph.TEST, TestReport.class));
            md.append("## 4a. Requirements traceability\n\n").append(Traceability.summaryLine(rows)).append(" Also in `TRACEABILITY.md`.\n\n")
              .append(Traceability.table(rows)).append('\n');
            Files.writeString(runDir.resolve("TRACEABILITY.md"), Traceability.markdown(runId, rows));
        }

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
     * The final engineering summary of a run, built only from what the run recorded (no model call): outcome,
     * plan and rationale, artifacts, risks and trade-offs, validation, assumptions, and limitations.
     *
     * @param store run store
     * @param graph pipeline graph
     * @param runId run id
     * @return the summary as a Markdown document starting with {@code # Final engineering summary}
     */
    public static String engineeringSummary(RunStore store, PipelineGraph graph, String runId) {
        RunStore.RunRow run = store.requireRun(runId);
        Map<String, RunStore.StageRow> st = store.stages(runId);
        Optional<RequirementSpec> spec = art(store, runId, st, PipelineGraph.REQUIREMENTS, RequirementSpec.class);
        Optional<ImpactReport> impact = art(store, runId, st, PipelineGraph.IMPACT, ImpactReport.class);
        Optional<DesignDoc> design = art(store, runId, st, PipelineGraph.DESIGN, DesignDoc.class);
        Optional<Plan> plan = art(store, runId, st, PipelineGraph.PLAN, Plan.class);
        Optional<TestReport> test = art(store, runId, st, PipelineGraph.TEST, TestReport.class);
        Optional<SecurityReport> sec = art(store, runId, st, PipelineGraph.SECURITY, SecurityReport.class);
        Optional<ReleaseReport> rel = art(store, runId, st, PipelineGraph.RELEASE, ReleaseReport.class);
        List<Decision> decisions = new ArrayList<>();
        Map<String, String> decisionStage = new HashMap<>();
        for (RunStore.DecisionRow d : store.decisions(runId)) {
            RunStore.StageRow row = st.get(d.stage());
            if (row == null || !Objects.equals(d.artifactHash(), row.artifactHash())) continue;
            Decision dec = Json.read(d.body(), Decision.class);
            decisions.add(dec);
            decisionStage.put(dec.id(), d.stage());
        }

        StringBuilder md = new StringBuilder("# Final engineering summary\n\n");

        // Outcome
        md.append("**Outcome:** run ").append(run.status());
        rel.ifPresent(r -> md.append("; release recommendation ").append(r.recommendation()).append(" (overall risk ").append(r.overallRisk()).append(')'));
        test.ifPresent(t -> md.append("; tests ").append(t.passed()).append('/').append(t.total()).append(" passed"));
        md.append(".\n\n");

        // Plan and rationale
        md.append("### Plan and rationale\n\n");
        spec.ifPresent(s -> md.append("**Goal:** ").append(s.title()).append(". ").append(s.problemStatement()).append("\n\n"));
        design.ifPresent(d -> md.append("**Approach:** ").append(d.summary()).append("\n\n"));
        plan.ifPresent(p -> {
            md.append("**Plan:** ").append(p.tasks().size()).append(" tasks, built in dependency order:\n\n");
            p.tasks().forEach(t -> md.append("- ").append(t.id()).append(" ").append(t.title())
                    .append(t.dependsOn() == null || t.dependsOn().isEmpty() ? "" : " (after " + String.join(", ", t.dependsOn()) + ")").append('\n'));
            md.append('\n');
        });
        Set<String> upstream = Set.of(PipelineGraph.REQUIREMENTS, PipelineGraph.IMPACT, PipelineGraph.DESIGN, PipelineGraph.PLAN);
        List<Decision> key = decisions.stream().filter(d -> upstream.contains(decisionStage.get(d.id()))).toList();
        if (!key.isEmpty()) {
            md.append("**Key decisions**\n\n| Stage | Decision | Rationale |\n|---|---|---|\n");
            key.forEach(d -> md.append("| ").append(decisionStage.get(d.id())).append(" | **").append(d.id()).append("** ")
                    .append(cell(d.statement())).append(" | ").append(cell(d.rationale())).append(" |\n"));
            md.append('\n');
        }
        long later = decisions.size() - key.size();
        if (later > 0) md.append(later).append(" more decisions were made during implementation, testing and documentation; see the decision lineage in `REPORT.md`.\n\n");

        // Artifacts
        md.append("### Artifacts\n\n| Stage | Status | Produced by | Document |\n|---|---|---|---|\n");
        Map<String, String> provenance = new HashMap<>();
        for (RunStore.AttemptRow a : store.attempts(runId)) if (a.outcome().equals("OK")) provenance.put(a.stage(), a.detail());
        for (String s : graph.topologicalOrder()) {
            RunStore.StageRow r = st.get(s);
            md.append("| ").append(s).append(" | ").append(r.status()).append(" | ").append(provenance.getOrDefault(s, "-")).append(" | ")
                    .append(r.artifactHash() == null ? "-" : "`artifacts/" + s + ".md`").append(" |\n");
        }
        md.append("\nThe generated code is in the run workspace (`code/` in the ZIP download); every earlier artifact version is under `artifacts/history/`.\n\n");

        // Risks and trade-offs
        md.append("### Risks and trade-offs\n\n");
        LinkedHashSet<String> risks = new LinkedHashSet<>();
        rel.ifPresent(r -> risks.addAll(r.risks()));
        design.map(DesignDoc::risks).ifPresent(risks::addAll);
        impact.map(ImpactReport::risks).ifPresent(risks::addAll);
        if (risks.isEmpty()) md.append("No risks were recorded.\n\n");
        else { md.append("**Risks**\n\n"); bullets(md, new ArrayList<>(risks), 15, "risks are in `artifacts/`"); }
        List<Decision> tradeOffs = key.stream().filter(d -> d.alternatives() != null && !d.alternatives().isEmpty()).toList();
        if (!tradeOffs.isEmpty()) {
            md.append("**Trade-offs**\n\n| Decision | Chosen | Main alternative rejected |\n|---|---|---|\n");
            tradeOffs.forEach(d -> md.append("| ").append(d.id()).append(" | ").append(cell(d.statement())).append(" | ")
                    .append(cell(d.alternatives().get(0))).append(" |\n"));
            md.append('\n');
        }

        failuresHandled(md, store, runId);

        // Validation
        md.append("### Validation\n\n");
        test.ifPresentOrElse(t -> md.append("- Tests (Maven): ").append(t.passed()).append(" passed, ").append(t.failed()).append(" failed, ")
                        .append(t.errors()).append(" errors, ").append(t.skipped()).append(" skipped, of ").append(t.total()).append(".\n"),
                () -> md.append("- Tests: not run.\n"));
        sec.ifPresent(s -> md.append("- Policy and security scan (").append(String.join(", ", s.checksRun())).append("): ")
                .append(s.findings().isEmpty() ? "no findings" : s.findings().size() + " finding(s)").append(".\n"));
        Map<String, Boolean> lastCheck = taskChecks(store, runId);
        if (!lastCheck.isEmpty()) {
            long ok = lastCheck.values().stream().filter(b -> b).count();
            md.append("- Per-task checks during development: ").append(ok).append(" of ").append(lastCheck.size()).append(" tasks passed their own tests.\n");
        }
        md.append(taskTestTable(store, runId, plan.map(p -> p.tasks().stream().map(Task::id).toList()).orElse(List.of())));
        if (spec.isPresent() && plan.isPresent()) {
            List<Traceability.Row> rows = Traceability.rows(store, runId, spec.get(), plan.get(), test);
            md.append("\n- Requirements traceability: ").append(Traceability.summaryLine(rows))
              .append(" Each requirement's tasks, tests and result are in `TRACEABILITY.md`.\n");
        }
        rel.ifPresent(r -> {
            long ok = r.checklist().stream().filter(ChecklistItem::ok).count();
            md.append("- Release checklist: ").append(ok).append(" of ").append(r.checklist().size()).append(" items met.\n");
        });
        List<RunStore.ApprovalRow> approvals = store.approvals(runId);
        if (!approvals.isEmpty()) {
            md.append("- Human approvals: ");
            Map<String, Long> byStatus = new TreeMap<>();
            approvals.forEach(a -> byStatus.merge(a.status(), 1L, Long::sum));
            md.append(String.join(", ", byStatus.entrySet().stream().map(e -> e.getValue() + " " + e.getKey().toLowerCase()).toList())).append(".\n");
        }
        md.append("- Audit hash chain: ").append(store.verifyAuditChain() < 0 ? "verified intact" : "broken").append(".\n\n");

        governance(md, store, runId, run, sec, approvals);

        // Assumptions
        md.append("### Assumptions\n\n");
        // keyed by id so the same assumption from the requirements, a decision and the release review appears once
        Map<String, String> assumptions = new LinkedHashMap<>();
        spec.map(RequirementSpec::ambiguities).ifPresent(list -> list.stream()
                .filter(a -> !run.clarifications().containsKey(a.id()) && a.proposedAssumption() != null && !a.proposedAssumption().isBlank())
                .forEach(a -> assumptions.put(a.id(), "**" + a.id() + "** " + a.proposedAssumption() + " (open question: " + a.question() + ")")));
        decisions.stream().filter(Decision::assumption).forEach(d -> assumptions.putIfAbsent(d.id(), "**" + d.id() + "** " + d.statement()));
        rel.ifPresent(r -> r.openAssumptions().forEach(a -> {
            Matcher m = ID_PREFIX.matcher(a);
            if (m.find()) assumptions.putIfAbsent(m.group(1), "**" + m.group(1) + "** " + a.substring(m.end()));
            else assumptions.putIfAbsent(a, a);
        }));
        if (!run.clarifications().isEmpty()) md.append("Answered by a human: ").append(String.join(", ", run.clarifications().keySet())).append(".\n\n");
        if (assumptions.isEmpty()) md.append("No assumptions were recorded.\n\n");
        else {
            md.append("Made by the agents and not confirmed by a human:\n\n");
            bullets(md, new ArrayList<>(assumptions.values()), 20, "assumptions are in the decision lineage in `REPORT.md`");
        }

        // Limitations
        md.append("### Limitations\n\n");
        List<String> lim = new ArrayList<>();
        for (String s : graph.topologicalOrder()) {
            String status = st.get(s).status().name();
            if (status.equals("FAILED") || status.equals("HALTED")) lim.add("Stage `" + s + "` ended " + status + ".");
            else if (status.equals("SKIPPED") && !s.equals(PipelineGraph.IMPACT)) lim.add("Stage `" + s + "` was skipped.");
            else if (!status.equals("SUCCEEDED") && !status.equals("SKIPPED"))
                lim.add("Stage `" + s + "` did not finish (" + status + ").");
        }
        test.ifPresent(t -> {
            if (!t.executed()) lim.add("The test suite could not run.");
            t.failures().forEach(f -> lim.add("Failing test: " + f));
        });
        lastCheck.forEach((task, ok) -> { if (!ok) lim.add("Task " + task + " still failed its own tests at the end of development."); });
        sec.ifPresent(s -> s.findings().forEach(f -> lim.add("Security finding " + f.rule() + " (" + f.severity() + ") at `" + f.path() + ":" + f.line() + "`: " + f.message())));
        rel.ifPresent(r -> r.checklist().stream().filter(c -> !c.ok()).forEach(c -> lim.add("Release check not met: " + c.item() + " (" + c.evidence() + ")")));
        spec.map(RequirementSpec::outOfScope).filter(o -> !o.isEmpty())
                .ifPresent(o -> lim.add("Out of scope for this change: " + String.join("; ", o) + "."));
        if (!assumptions.isEmpty()) lim.add(assumptions.size() + " assumption(s) were made without a human answer (see Assumptions); the result holds only if they are right.");
        if (run.mode().startsWith("fixture")) lim.add("Model output was replayed from recorded fixtures, not generated live.");
        lim.add("The code was written by language models and checked by automated tests and policy rules only; it still needs human code review before production.");
        lim.forEach(l -> md.append("- ").append(l).append('\n'));
        md.append('\n');
        return md.toString();
    }

    /**
     * Appends the "Governance, observability and reliability" part of the summary: for each platform requirement
     * (policy guardrails, change control, audit and traceability, reliability metrics, re-planning, controlled
     * autonomy), how the orchestrator meets it and what happened in this run.
     *
     * @param md        output
     * @param store     run store
     * @param runId     run id
     * @param run       the run
     * @param sec       the security review, if it ran
     * @param approvals the run's approvals
     */
    private static void governance(StringBuilder md, RunStore store, String runId, RunStore.RunRow run,
                                   Optional<SecurityReport> sec, List<RunStore.ApprovalRow> approvals) {
        List<RunStore.EventRow> events = store.events(runId);
        Map<String, Long> n = new HashMap<>();
        events.forEach(e -> n.merge(e.type(), 1L, Long::sum));
        java.util.function.Function<String, Long> c = t -> n.getOrDefault(t, 0L);
        Metrics.RunMetrics m = Metrics.compute(store, runId);
        long auto = m.autoApproved();
        long humanDecided = approvals.stream().filter(a -> a.approver() != null && !a.approver().startsWith("auto")).count();
        long fallbacks = store.llmCalls(runId).stream().filter(x -> !"OK".equals(x.outcome())).count();

        md.append("### Governance, observability and reliability\n\n")
          .append("| Requirement | How the orchestrator meets it | In this run |\n|---|---|---|\n");
        md.append("| Security guardrails | Deterministic policy engine on every change set: ")
          .append(sec.map(s -> String.join(", ", s.checksRun())).orElse("secrets, injection, weak crypto, TLS, CORS and more"))
          .append(". HIGH findings fail the stage gate, so the change cannot move on. | ")
          .append(sec.map(s -> s.findings().isEmpty() ? "no findings" : s.findings().size() + " finding(s): " + String.join(", ",
                  s.findings().stream().map(f -> f.rule() + " (" + f.severity() + ")").toList())).orElse("scan did not run"))
          .append(" |\n");
        md.append("| Compliance | Dependency allowlist, protected paths (`")
          .append(String.join("`, `", dev.agentic.sdlc.policy.PolicyEngine.PROTECTED_PREFIXES))
          .append("`), per-agent write scopes, and a block on edits to files the model was not shown or outside the source tree. | ")
          .append(c.apply("UNSEEN_EDIT_BLOCKED")).append(" unseen-file edit(s) and ").append(c.apply("INVALID_PATH_BLOCKED"))
          .append(" invalid path(s) blocked |\n");
        md.append("| Change control | Every stage has a gate; risky stages need human approval by risk level; release always needs sign-off. ")
          .append("Each checkpoint is a git commit, so any stage can be rolled back. Changed-line cap per run. | ")
          .append(approvals.size()).append(" approval(s) requested, ").append(humanDecided).append(" decided by a human, ")
          .append(auto).append(" auto-approved (ceiling: ").append(run.autoApprove()).append("); ")
          .append(c.apply("GATE_FAILED")).append(" gate failure(s) |\n");
        md.append("| Audit-grade observability and traceability | Requirements traceability matrix (`TRACEABILITY.md`: each requirement to its tasks, tests and result); append-only, hash-chained audit log of every event; every decision is linked to the artifact ")
          .append("that made it (decision lineage); every model call is logged with provider, model, tokens, latency and outcome. | ")
          .append(events.size()).append(" audit events, chain ").append(store.verifyAuditChain() < 0 ? "verified intact" : "BROKEN")
          .append("; ").append(store.decisions(runId).size()).append(" decisions; ").append(m.llmCalls()).append(" model calls (")
          .append(fallbacks).append(" failed over to a fallback) |\n");
        md.append("| Reliability metrics | Computed from the store for every run (full table in `REPORT.md` and `metrics.json`). | ")
          .append("stage success rate ").append(pct(m.stageSuccessRate())).append(", first-pass yield ").append(pct(m.firstPassYield()))
          .append(", ").append(m.retries()).append(" retries, ").append(m.rollbacks()).append(" rollbacks, MTTR ").append(dur(m.mttrMs()))
          .append(", end-to-end ").append(dur(m.endToEndMs())).append(" (machine ").append(dur(m.machineMs()))
          .append(", waiting for humans ").append(dur(m.humanWaitMs())).append(") |\n");
        md.append("| Dynamic re-planning | When an upstream artifact changes (amended requirement, rejected approval, QA feedback), every downstream stage ")
          .append("is marked stale and re-run, and its approvals are voided. QA failures go back to only the tasks that caused them. | ")
          .append(c.apply("REPLANNED")).append(" re-plan(s), ").append(c.apply("FEEDBACK_LOOP")).append(" feedback loop(s), ")
          .append(c.apply("REQUIREMENT_AMENDED")).append(" requirement amendment(s), requirement revision ").append(run.requirementRev()).append(" |\n");
        md.append("| Controlled agent autonomy | Agents only propose; the orchestrator applies changes inside each agent's write scope. Budgets cap model calls, ")
          .append("run time and changed lines; a safe stop halts at the next checkpoint. | ")
          .append(c.apply("BUDGET_EXCEEDED")).append(" budget stop(s), ").append(c.apply("SAFE_STOP_REQUESTED")).append(" safe stop(s), ")
          .append(c.apply("CLARIFICATION_REQUESTED")).append(" clarification request(s) to a human |\n\n");
    }

    /**
     * @param ratio 0.0 to 1.0
     * @return the ratio as a whole percentage
     */
    /**
     * The failure scenarios that actually happened in this run and how each was handled, counted from the audit log.
     * The full catalogue of failure scenarios is in docs/ENGINEERING_SUMMARY.md.
     */
    private static void failuresHandled(StringBuilder md, RunStore store, String runId) {
        Map<String, Integer> n = new HashMap<>();
        int taskFails = 0;
        Map<String, Boolean> lastOk = new HashMap<>();
        for (RunStore.EventRow e : store.events(runId)) {
            n.merge(e.type(), 1, Integer::sum);
            if (e.type().equals("TASK_CHECK")) {
                var p = Json.readTree(e.payload());
                if (p.path("skipped").asBoolean() || p.path("notChecked").asBoolean() || !p.hasNonNull("task")) continue;
                String t = p.get("task").asText();
                if (!p.path("ok").asBoolean() && !lastOk.containsKey(t)) taskFails++;
                lastOk.put(t, p.path("ok").asBoolean());
            }
        }
        List<String[]> rows = new ArrayList<>();
        java.util.function.BiConsumer<String, String> add = (count, text) -> { if (!count.startsWith("0 ")) rows.add(new String[]{count, text}); };
        add.accept(n.getOrDefault("LLM_CALL_FAILED", 0) + " model call failure(s)", "refusal, truncation, invalid output or unavailable model; each went to the next model in the chain ("
                + n.getOrDefault("LLM_FALLBACK_USED", 0) + " answered by a fallback model)");
        add.accept(n.getOrDefault("LLM_OUTPUT_REJECTED", 0) + " rejected repl(ies)", "a reply failed a check (e.g. empty plan) and the next model was asked");
        add.accept(taskFails + " developer task(s) failed their first test check", "fixed with the errors fed back; "
                + lastOk.values().stream().filter(b -> !b).count() + " still failing at the end (see the tests table below)");
        add.accept(n.getOrDefault("GATE_FAILED", 0) + " gate failure(s)", "sent back for a fix (" + n.getOrDefault("FEEDBACK_LOOP", 0) + " feedback loop(s), "
                + n.getOrDefault("TARGETED_RETRY", 0) + " targeted to the failing tasks)");
        add.accept(n.getOrDefault("ROLLBACK", 0) + " rollback(s)", "the workspace was reset to the last checkpoint before re-running");
        add.accept(n.getOrDefault("UNSEEN_EDIT_BLOCKED", 0) + n.getOrDefault("INVALID_PATH_BLOCKED", 0) + " blocked edit(s)", "an agent tried to change a file it was not shown or outside its scope");
        add.accept(n.getOrDefault("APPROVAL_REJECTED", 0) + " rejected approval(s)", "the stage re-ran with the reviewer's note");
        add.accept(n.getOrDefault("REPLANNED", 0) + " re-plan(s)", "an upstream output changed; later stages were re-run and their approvals voided");
        add.accept(n.getOrDefault("BUDGET_EXCEEDED", 0) + n.getOrDefault("SAFE_STOP_REQUESTED", 0) + " stop(s)", "budget or operator stop; halted at a safe point and rolled back");
        add.accept(n.getOrDefault("STAGE_ERROR", 0) + n.getOrDefault("ORCHESTRATOR_ERROR", 0) + " unexpected error(s)", "stage marked failed and rolled back for a human retry");
        add.accept(n.getOrDefault("MODEL_SWITCHED", 0) + " model switch(es)", "the operator moved the run to another provider");
        md.append("### Failures handled in this run\n\n");
        if (rows.isEmpty()) {
            md.append("None: every model call, task check and gate passed first time.\n\n");
        } else {
            md.append("| What happened | How it was handled |\n|---|---|\n");
            rows.forEach(r -> md.append("| ").append(r[0]).append(" | ").append(r[1]).append(" |\n"));
            md.append("\nThe failure scenarios the orchestrator is built for are listed in `docs/ENGINEERING_SUMMARY.md`.\n\n");
        }
    }

    private static String pct(double ratio) {
        return Math.round(ratio * 100) + "%";
    }

    /**
     * @param ms milliseconds
     * @return a short duration such as {@code 4m 12s}
     */
    private static String dur(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m " + (s % 60) + "s";
        return (s / 3600) + "h " + (s % 3600 / 60) + "m";
    }

    /** A leading id such as {@code A-3:} or {@code D-REQ-2:} in a release-review assumption. */
    private static final java.util.regex.Pattern ID_PREFIX = java.util.regex.Pattern.compile("^\\s*([A-Z][A-Z0-9]*(?:-[A-Z0-9]+)*-\\d+)\\s*:\\s*");

    /**
     * Appends up to {@code max} bullets, then a line saying how many more there are and where.
     *
     * @param md    output
     * @param items bullet texts
     * @param max   most bullets shown
     * @param where where the rest are, e.g. "risks are in artifacts/"
     */
    private static void bullets(StringBuilder md, List<String> items, int max, String where) {
        items.stream().limit(max).forEach(i -> md.append("- ").append(i).append('\n'));
        if (items.size() > max) md.append("- ").append(items.size() - max).append(" more ").append(where).append(".\n");
        md.append('\n');
    }

    /**
     * A table of the tests run after each developer task: the task's test classes, the result right after the task
     * was written, after its fix rounds, and in the final recheck.
     *
     * @param store   run store
     * @param runId   run id
     * @param taskIds the plan's task ids, so a task with no test record still gets a row
     * @return the Markdown table, or "" if there are no tasks
     */
    static String taskTestTable(RunStore store, String runId, List<String> taskIds) {
        Map<String, List<com.fasterxml.jackson.databind.JsonNode>> byTask = new TreeMap<>(Comparator.comparingInt(String::length).thenComparing(t -> t));
        for (RunStore.EventRow e : store.events(runId)) {
            if (!e.type().equals("TASK_CHECK")) continue;
            var n = Json.readTree(e.payload());
            if (!n.hasNonNull("task") || n.get("task").asText().contains(",")) continue;
            byTask.computeIfAbsent(n.get("task").asText(), k -> new ArrayList<>()).add(n);
        }
        taskIds.forEach(t -> byTask.putIfAbsent(t, List.of()));
        if (byTask.isEmpty()) return "";
        StringBuilder b = new StringBuilder("\n**Tests run after each developer task**\n\n"
                + "| Task | Test classes | Right after the task | After fixes | Final recheck |\n|---|---|---|---|---|\n");
        byTask.forEach((task, evs) -> {
            if (evs.isEmpty()) {
                b.append("| ").append(task).append(" | - | not run (no test record) | - | - |\n");
                return;
            }
            var first = evs.get(0);
            var fixes = evs.stream().filter(n -> n.path("round").isInt() && n.path("round").asInt() > 0 && !n.path("skipped").asBoolean()).reduce((x, y) -> y);
            var recheck = evs.stream().filter(n -> "recheck".equals(n.path("round").asText())).reduce((x, y) -> y);
            List<String> tests = new ArrayList<>();
            evs.forEach(n -> n.path("tests").forEach(t -> { if (!tests.contains(t.asText())) tests.add(t.asText()); }));
            b.append("| ").append(task).append(" | ").append(tests.isEmpty() ? "none written" : String.join(", ", tests)).append(" | ")
             .append(testResult(first)).append(" | ").append(fixes.map(RunReport::testResult).orElse("-")).append(" | ")
             .append(recheck.map(RunReport::testResult).orElse("-")).append(" |\n");
        });
        return b.toString();
    }

    /**
     * @param n a TASK_CHECK event payload
     * @return a short result such as "passed 5/5", "failed 1/6", "compiles, no tests" or "not run"
     */
    private static String testResult(com.fasterxml.jackson.databind.JsonNode n) {
        if (n.path("notChecked").asBoolean()) return "not run";
        if (n.path("skipped").asBoolean()) return "no fix produced";
        int total = n.path("total").asInt();
        boolean ok = n.path("ok").asBoolean();
        if (total == 0) return ok ? "compiles, no tests" : "does not compile";
        int passed = n.has("passed") ? n.path("passed").asInt() : total - n.path("failed").asInt();
        return ok ? "passed " + passed + "/" + total : "**failed " + n.path("failed").asInt() + "/" + total + "**";
    }

    /**
     * @param store run store
     * @param runId run id
     * @return each task's latest per-task check result ({@code TASK_CHECK} events that ran), in task order
     */
    private static Map<String, Boolean> taskChecks(RunStore store, String runId) {
        Map<String, Boolean> last = new TreeMap<>(Comparator.comparingInt((String t) -> t.length()).thenComparing(t -> t));
        for (RunStore.EventRow e : store.events(runId)) {
            if (!e.type().equals("TASK_CHECK")) continue;
            var n = Json.readTree(e.payload());
            if (n.path("skipped").asBoolean(false) || !n.hasNonNull("task")) continue;
            last.put(n.get("task").asText(), n.path("ok").asBoolean(false));
        }
        return last;
    }

    /**
     * @param text table cell text
     * @return the text with pipes escaped and line breaks flattened
     */
    private static String cell(String text) {
        return text == null ? "" : text.replace("|", "\\|").replace('\n', ' ');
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
