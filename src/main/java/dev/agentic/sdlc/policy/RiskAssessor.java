package dev.agentic.sdlc.policy;

import dev.agentic.sdlc.graph.Risk;
import dev.agentic.sdlc.model.Artifacts.Plan;
import dev.agentic.sdlc.model.Artifacts.Task;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Computes the risk of a stage output. Risk, not stage name, decides whether a
 * human must approve (the autonomy boundary in docs/ARCHITECTURE.md §5).
 */
public final class RiskAssessor {

    /**
     * @param risk    the assessed risk
     * @param reasons why, shown to the approver
     */
    public record Assessment(Risk risk, List<String> reasons) {}

    private static final List<String> SENSITIVE_HINTS = List.of("security", "auth", "migration", "schema.sql", "pom.xml", "config/");

    /**
     * Rates a plan before any code is written: each task's self-assessed risk, sensitive paths (security, auth,
     * migrations, pom.xml, config) raise it to HIGH, any Java change is at least MEDIUM, and more than 10 tasks is MEDIUM.
     *
     * @param plan the delivery plan
     * @return the plan's risk and reasons
     */
    public Assessment assessPlan(Plan plan) {
        Risk risk = Risk.LOW;
        List<String> reasons = new ArrayList<>();
        for (Task t : plan.tasks()) {
            Risk tr = Risk.parse(t.risk());
            if (tr.atLeast(Risk.MEDIUM)) reasons.add("task " + t.id() + " self-assessed " + tr);
            risk = Risk.max(risk, tr);
            for (String f : t.files() == null ? List.<String>of() : t.files()) {
                for (String hint : SENSITIVE_HINTS) {
                    if (f.contains(hint)) {
                        risk = Risk.max(risk, Risk.HIGH);
                        reasons.add("task " + t.id() + " touches sensitive path " + f);
                    }
                }
            }
        }
        boolean codeChange = plan.tasks().stream().anyMatch(t -> t.files() != null && t.files().stream().anyMatch(f -> f.endsWith(".java")));
        if (codeChange && risk == Risk.LOW) {
            risk = Risk.MEDIUM;
            reasons.add("plan changes production code");
        }
        if (plan.tasks().size() > 10) {
            risk = Risk.max(risk, Risk.MEDIUM);
            reasons.add("large plan (" + plan.tasks().size() + " tasks)");
        }
        return new Assessment(risk, reasons);
    }

    /**
     * Rates an implemented change from its diff: Java changes are MEDIUM, a change above the line threshold or touching
     * a sensitive path is HIGH, and MEDIUM policy findings raise it to at least MEDIUM.
     *
     * @param numstat           changed lines per path
     * @param highLineThreshold changed-lines threshold for HIGH
     * @param policyMedium      whether the policy scan found MEDIUM issues
     * @return the change's risk and reasons
     */
    public Assessment assessChange(Map<String, Integer> numstat, int highLineThreshold, boolean policyMedium) {
        Risk risk = Risk.LOW;
        List<String> reasons = new ArrayList<>();
        int lines = numstat.values().stream().mapToInt(Integer::intValue).sum();
        if (numstat.keySet().stream().anyMatch(p -> p.endsWith(".java"))) {
            risk = Risk.MEDIUM;
            reasons.add("production/test code changed");
        }
        if (lines > highLineThreshold) {
            risk = Risk.HIGH;
            reasons.add(lines + " changed lines > " + highLineThreshold);
        }
        for (String p : numstat.keySet()) {
            for (String hint : SENSITIVE_HINTS) {
                if (p.contains(hint)) {
                    risk = Risk.HIGH;
                    reasons.add("sensitive path changed: " + p);
                }
            }
        }
        if (policyMedium) {
            risk = Risk.max(risk, Risk.MEDIUM);
            reasons.add("policy scan reported MEDIUM findings");
        }
        return new Assessment(risk, reasons);
    }
}
