package dev.agentic.sdlc.engine;

import dev.agentic.sdlc.graph.ApprovalPolicy;
import dev.agentic.sdlc.graph.Risk;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Human-in-the-loop checkpoint. Auto-approval is an explicit, recorded, per-run
 * setting that can only cover risk up to a ceiling; ALWAYS-policy stages
 * (release) are never auto-approved unless the run was started with "all",
 * which is recorded in the audit log as such.
 */
public final class ApprovalBroker {

    /** Result of an approval check; PENDING means the run pauses until a human decides. */
    public enum Verdict { APPROVED, REJECTED, PENDING }

    /**
     * @param verdict  the decision
     * @param approver who or which policy decided, {@code null} if pending
     * @param note     approver's note or the auto-approve reason
     */
    public record Outcome(Verdict verdict, String approver, String note) {}

    private final boolean interactive;
    private final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

    /** @param interactive true to prompt in the terminal; false to pause the run (web console and scripted use) */
    public ApprovalBroker(boolean interactive) {
        this.interactive = interactive;
    }

    /**
     * Decides an approval request: {@code all} approves everything (recorded as a demo flag); otherwise risk at or under
     * the ceiling is auto-approved, except ALWAYS-policy stages; anything else prompts in the terminal or pauses.
     *
     * @param runId     run id
     * @param stage     stage awaiting approval
     * @param policy    the stage's approval policy
     * @param risk      assessed risk
     * @param reasons   why approval is needed
     * @param autoLevel the run's auto-approve setting (none, low, medium, high, all)
     * @param summary   short summary shown in the terminal prompt
     * @return the decision
     */
    public synchronized Outcome decide(String runId, String stage, ApprovalPolicy policy, Risk risk, List<String> reasons,
                                       String autoLevel, String summary) {
        String level = autoLevel == null ? "none" : autoLevel.toLowerCase(Locale.ROOT);
        if (level.equals("all")) return new Outcome(Verdict.APPROVED, "auto-approve(all) [demo flag]", "auto-approved by run setting");
        Risk ceiling = switch (level) {
            case "low" -> Risk.LOW;
            case "medium" -> Risk.MEDIUM;
            case "high" -> Risk.HIGH;
            default -> null;
        };
        if (ceiling != null && policy != ApprovalPolicy.ALWAYS && ceiling.atLeast(risk)) {
            return new Outcome(Verdict.APPROVED, "auto-policy(<=" + ceiling + ")", "risk " + risk + " within auto-approve ceiling");
        }
        if (!interactive) return new Outcome(Verdict.PENDING, null, null);
        System.out.println();
        System.out.println("┌─ APPROVAL REQUIRED ─ run " + runId + " · stage " + stage + " · risk " + risk);
        reasons.forEach(r -> System.out.println("│  • " + r));
        if (summary != null && !summary.isBlank()) summary.lines().limit(25).forEach(l -> System.out.println("│  " + l));
        System.out.print("└─ approve? [y]es / [n]o (reject with feedback) / [l]ater: ");
        System.out.flush();
        try {
            String ans = in.readLine();
            if (ans == null) return new Outcome(Verdict.PENDING, null, null);
            ans = ans.trim().toLowerCase(Locale.ROOT);
            if (ans.startsWith("y")) return new Outcome(Verdict.APPROVED, System.getProperty("user.name", "human"), "approved interactively");
            if (ans.startsWith("n")) {
                System.out.print("   feedback for the agent: ");
                System.out.flush();
                String fb = in.readLine();
                return new Outcome(Verdict.REJECTED, System.getProperty("user.name", "human"), fb == null ? "" : fb);
            }
        } catch (IOException e) {
            // fall through: treat as deferred
        }
        return new Outcome(Verdict.PENDING, null, null);
    }
}
