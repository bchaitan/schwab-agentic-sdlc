package dev.agentic.sdlc.graph;

/**
 * When a stage must stop for a human. The autonomy boundary is computed from risk,
 * not hard-coded: a stage declares the minimum risk at which it needs approval.
 */
public enum ApprovalPolicy {
    /** Never pauses (deterministic or low-impact stages). */
    NONE(null),
    /** Pauses when the run's assessed risk is MEDIUM or HIGH. */
    MEDIUM_OR_HIGHER(Risk.MEDIUM),
    /** Pauses only when assessed risk is HIGH. */
    HIGH_ONLY(Risk.HIGH),
    /** Always pauses (release / merge). */
    ALWAYS(Risk.LOW);

    private final Risk threshold;

    /** @param threshold lowest risk that needs approval, or {@code null} for never */
    ApprovalPolicy(Risk threshold) {
        this.threshold = threshold;
    }

    /**
     * @param assessed the risk assessed for the stage's output
     * @return true if a human must approve before the output is accepted
     */
    public boolean requiresApproval(Risk assessed) {
        return threshold != null && assessed.atLeast(threshold);
    }
}
