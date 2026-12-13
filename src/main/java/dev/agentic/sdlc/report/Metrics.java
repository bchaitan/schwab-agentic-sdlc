package dev.agentic.sdlc.report;

import dev.agentic.sdlc.graph.StageStatus;
import dev.agentic.sdlc.store.RunStore;

import java.util.*;

/** Reliability metrics derived from the durable store (never from in-memory counters). */
public final class Metrics {

    /**
     * Reliability and cost metrics for one run: success rate, first-pass yield, retries, rollbacks, feedback loops,
     * re-plans, approvals, MTTR, latency split between machine and human time, and model calls and tokens.
     */
    public record RunMetrics(String runId, String status, int stages, int succeeded, int skipped, double stageSuccessRate,
                             double firstPassYield, int attempts, int retries, int rollbacks, int feedbackLoops, int replans,
                             int approvalsRequested, int autoApproved, long mttrMs, long endToEndMs, long humanWaitMs,
                             long machineMs, int llmCalls, long llmInputTokens, long llmOutputTokens, int llmFallbacks,
                             Map<String, Long> stageLatencyMs) {}

    /**
     * Derives the metrics from the run's stored stages, attempts, events, approvals and model calls.
     *
     * @param store run store
     * @param runId run id
     * @return the metrics
     */
    public static RunMetrics compute(RunStore store, String runId) {
        RunStore.RunRow run = store.requireRun(runId);
        Map<String, RunStore.StageRow> st = store.stages(runId);
        List<RunStore.AttemptRow> attempts = store.attempts(runId);
        List<RunStore.EventRow> events = store.events(runId);

        int succeeded = (int) st.values().stream().filter(s -> s.status() == StageStatus.SUCCEEDED).count();
        int skipped = (int) st.values().stream().filter(s -> s.status() == StageStatus.SKIPPED).count();
        int countable = st.size() - skipped;

        Map<String, List<RunStore.AttemptRow>> byStage = new LinkedHashMap<>();
        for (RunStore.AttemptRow a : attempts) byStage.computeIfAbsent(a.stage(), k -> new ArrayList<>()).add(a);
        int firstPass = 0;
        for (var e : byStage.entrySet()) {
            List<RunStore.AttemptRow> l = e.getValue().stream().filter(a -> !a.outcome().equals("HALTED") && !a.outcome().equals("NEEDS_INPUT")).toList();
            if (!l.isEmpty() && (l.get(0).outcome().equals("OK") || l.get(0).outcome().equals("SKIPPED")) && l.size() == 1) firstPass++;
        }
        int realAttempts = (int) attempts.stream().filter(a -> !a.outcome().equals("NEEDS_INPUT") && !a.outcome().equals("HALTED")).count();
        int failures = (int) attempts.stream().filter(a -> a.outcome().equals("ERROR") || a.outcome().equals("GATE_FAILED")).count();

        // MTTR: from each failed attempt to the next successful attempt of the same stage
        List<Long> repair = new ArrayList<>();
        for (int i = 0; i < attempts.size(); i++) {
            RunStore.AttemptRow a = attempts.get(i);
            if (!a.outcome().equals("ERROR") && !a.outcome().equals("GATE_FAILED")) continue;
            for (int j = i + 1; j < attempts.size(); j++) {
                RunStore.AttemptRow b = attempts.get(j);
                if (b.stage().equals(a.stage()) && b.outcome().equals("OK")) {
                    repair.add(b.endedAt() - a.endedAt());
                    break;
                }
            }
        }
        long mttr = repair.isEmpty() ? 0 : (long) repair.stream().mapToLong(Long::longValue).average().orElse(0);

        long humanWait = 0;
        int autoApproved = 0;
        List<RunStore.ApprovalRow> approvals = store.approvals(runId);
        for (RunStore.ApprovalRow ap : approvals) {
            if (ap.approver() != null && ap.approver().startsWith("auto")) autoApproved++;
            long end = ap.decidedAt() != null ? ap.decidedAt() : System.currentTimeMillis();
            humanWait += end - ap.requestedAt();
        }
        Long clarifyStart = null;
        for (RunStore.EventRow e : events) {
            if (e.type().equals("CLARIFICATION_REQUESTED")) clarifyStart = e.ts();
            if (e.type().equals("CLARIFICATION_ANSWERED") && clarifyStart != null) {
                humanWait += e.ts() - clarifyStart;
                clarifyStart = null;
            }
        }
        long end = run.completedAt() != null ? run.completedAt() : System.currentTimeMillis();
        long e2e = end - run.createdAt();
        // time while nothing was executing (between process invocations) counts as human wait as well
        long machine = attempts.stream().mapToLong(a -> a.endedAt() - a.startedAt()).sum();

        Map<String, Long> latency = new LinkedHashMap<>();
        for (var e : byStage.entrySet()) {
            e.getValue().stream().filter(a -> a.outcome().equals("OK") || a.outcome().equals("SKIPPED"))
                    .reduce((a, b) -> b).ifPresent(a -> latency.put(e.getKey(), a.endedAt() - a.startedAt()));
        }
        var calls = store.llmCalls(runId);
        return new RunMetrics(runId, run.status(), st.size(), succeeded, skipped,
                countable == 0 ? 0 : (double) succeeded / countable,
                byStage.isEmpty() ? 0 : (double) firstPass / byStage.size(),
                realAttempts, failures,
                count(events, "ROLLBACK"), count(events, "FEEDBACK_LOOP"), count(events, "REPLANNED"),
                approvals.size(), autoApproved, mttr, e2e, Math.min(humanWait, e2e), machine,
                calls.size(), calls.stream().mapToLong(RunStore.LlmCallRow::inputTokens).sum(),
                calls.stream().mapToLong(RunStore.LlmCallRow::outputTokens).sum(), count(events, "LLM_FALLBACK_USED"), latency);
    }

    /**
     * @param events events to search
     * @param type   event type
     * @return how many events have that type
     */
    private static int count(List<RunStore.EventRow> events, String type) {
        return (int) events.stream().filter(e -> e.type().equals(type)).count();
    }

    /**
     * @param m metrics
     * @return a Markdown table for the run report
     */
    public static String render(RunMetrics m) {
        StringBuilder sb = new StringBuilder();
        sb.append("| Metric | Value |\n|---|---|\n");
        row(sb, "Run status", m.status());
        row(sb, "Stage success rate", pct(m.stageSuccessRate()) + " (" + m.succeeded() + " succeeded, " + m.skipped() + " skipped of " + m.stages() + ")");
        row(sb, "First-pass yield (stages)", pct(m.firstPassYield()));
        row(sb, "Attempts / failed attempts (retries)", m.attempts() + " / " + m.retries());
        row(sb, "Feedback loops (test→implement)", String.valueOf(m.feedbackLoops()));
        row(sb, "Rollbacks", String.valueOf(m.rollbacks()));
        row(sb, "Re-plans", String.valueOf(m.replans()));
        row(sb, "Approvals requested (auto-approved)", m.approvalsRequested() + " (" + m.autoApproved() + ")");
        row(sb, "MTTR (failure → recovery)", ms(m.mttrMs()));
        row(sb, "End-to-end latency", ms(m.endToEndMs()));
        row(sb, "Agent/tool execution time (summed over stages)", ms(m.machineMs()));
        row(sb, "Time waiting on humans (approvals, clarifications)", ms(m.humanWaitMs()));
        row(sb, "LLM calls (fallbacks used)", m.llmCalls() + " (" + m.llmFallbacks() + ")");
        row(sb, "LLM tokens in / out", m.llmInputTokens() + " / " + m.llmOutputTokens());
        sb.append("\n| Stage | Latency (last successful attempt) |\n|---|---|\n");
        m.stageLatencyMs().forEach((k, v) -> row(sb, k, ms(v)));
        return sb.toString();
    }

    /**
     * @param sb output
     * @param k  metric name
     * @param v  value
     */
    private static void row(StringBuilder sb, String k, String v) {
        sb.append("| ").append(k).append(" | ").append(v).append(" |\n");
    }

    /**
     * @param d fraction 0..1
     * @return a whole-number percentage
     */
    static String pct(double d) {
        return String.format(Locale.ROOT, "%.0f%%", d * 100);
    }

    /**
     * @param ms duration in milliseconds
     * @return a readable duration (ms, s or min)
     */
    static String ms(long ms) {
        if (ms < 1000) return ms + " ms";
        if (ms < 120_000) return String.format(Locale.ROOT, "%.1f s", ms / 1000.0);
        return String.format(Locale.ROOT, "%.1f min", ms / 60000.0);
    }
}
