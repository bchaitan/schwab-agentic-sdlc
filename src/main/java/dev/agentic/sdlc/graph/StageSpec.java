package dev.agentic.sdlc.graph;

import java.util.List;
import java.util.Objects;

/**
 * Declarative definition of one node in the SDLC graph.
 *
 * @param name           unique stage id
 * @param dependsOn      upstream stages (all must be SUCCEEDED or SKIPPED)
 * @param mutating       true if the stage writes to the workspace (checkpoint + rollback apply)
 * @param maxAttempts    bounded retry budget for this stage
 * @param approval       human-approval policy
 * @param feedbackTarget if this stage's exit gate fails, re-run this upstream stage with the
 *                       failure report as feedback (the single, explicit, budgeted back-edge)
 */
public record StageSpec(String name, List<String> dependsOn, boolean mutating, int maxAttempts,
                        ApprovalPolicy approval, String feedbackTarget) {

    public StageSpec {
        Objects.requireNonNull(name);
        dependsOn = List.copyOf(dependsOn);
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
    }

    /**
     * @param name     stage id
     * @param deps     upstream stage ids
     * @param mutating whether the stage writes to the workspace
     * @param attempts retry budget
     * @param approval human-approval policy
     * @return a stage spec without a feedback target
     */
    public static StageSpec of(String name, List<String> deps, boolean mutating, int attempts, ApprovalPolicy approval) {
        return new StageSpec(name, deps, mutating, attempts, approval, null);
    }

    /**
     * @param target upstream stage to re-run with this stage's failure report
     * @return a copy of this spec with the feedback edge set
     */
    public StageSpec withFeedbackTarget(String target) {
        return new StageSpec(name, dependsOn, mutating, maxAttempts, approval, target);
    }
}
