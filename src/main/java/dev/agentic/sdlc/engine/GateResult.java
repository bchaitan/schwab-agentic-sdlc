package dev.agentic.sdlc.engine;

import java.util.List;

/**
 * Outcome of an entry or exit gate check on a stage's output.
 *
 * @param outcome PASS, FAIL (retry with feedback) or NEEDS_INPUT (pause for a human answer)
 * @param reasons failure reasons or open questions, empty on PASS
 */
public record GateResult(Outcome outcome, List<String> reasons) {
    /** PASS accepts the output, FAIL retries with the reasons as feedback, NEEDS_INPUT pauses for a human. */
    public enum Outcome { PASS, FAIL, NEEDS_INPUT }

    /** @return a passing result with no reasons */
    public static GateResult pass() {
        return new GateResult(Outcome.PASS, List.of());
    }

    /**
     * @param reasons why the output was rejected; fed back to the agent on retry
     * @return a failing result
     */
    public static GateResult fail(List<String> reasons) {
        return new GateResult(Outcome.FAIL, List.copyOf(reasons));
    }

    /**
     * @param questions blocking questions for a human
     * @return a result that pauses the run until the questions are answered
     */
    public static GateResult needsInput(List<String> questions) {
        return new GateResult(Outcome.NEEDS_INPUT, List.copyOf(questions));
    }

    /** @return true if the gate passed */
    public boolean passed() {
        return outcome == Outcome.PASS;
    }
}
