package dev.agentic.sdlc.engine;

import java.util.List;

public record GateResult(Outcome outcome, List<String> reasons) {
    public enum Outcome { PASS, FAIL, NEEDS_INPUT }

    public static GateResult pass() {
        return new GateResult(Outcome.PASS, List.of());
    }

    public static GateResult fail(List<String> reasons) {
        return new GateResult(Outcome.FAIL, List.copyOf(reasons));
    }

    public static GateResult needsInput(List<String> questions) {
        return new GateResult(Outcome.NEEDS_INPUT, List.copyOf(questions));
    }

    public boolean passed() {
        return outcome == Outcome.PASS;
    }
}
