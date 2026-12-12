package dev.agentic.sdlc;

import dev.agentic.sdlc.engine.GateResult;
import dev.agentic.sdlc.engine.Gates;
import dev.agentic.sdlc.model.Artifacts.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GatesTest {

    final Gates gates = new Gates();

    GateResult call(String method, Object... args) throws Exception {
        for (Method m : Gates.class.getDeclaredMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                m.setAccessible(true);
                return (GateResult) m.invoke(gates, args);
            }
        }
        throw new IllegalArgumentException(method);
    }

    RequirementSpec spec(List<Ambiguity> ambiguities) {
        return new RequirementSpec("t", "p", "GREENFIELD", List.of(new Requirement("FR-1", "x", "MUST")), List.of(),
                ambiguities, List.of(), List.of("ac"), List.of());
    }

    @Test
    void blockingAmbiguityPausesForHumanUntilAnswered() throws Exception {
        RequirementSpec s = spec(List.of(new Ambiguity("AMB-1", "what?", Severity.BLOCKING, null),
                new Ambiguity("AMB-2", "minor?", Severity.NON_BLOCKING, "assume x")));
        assertThat(call("requirements", s, Map.of()).outcome()).isEqualTo(GateResult.Outcome.NEEDS_INPUT);
        assertThat(call("requirements", s, Map.of("AMB-1", "answer")).passed()).isTrue();
    }

    @Test
    void planGateRejectsCyclesUnknownDepsAndMissingAcceptanceCriteria() throws Exception {
        Task t1 = new Task("T1", "a", "", List.of("T2"), List.of("f"), List.of("ac"), "LOW");
        Task t2 = new Task("T2", "b", "", List.of("T1"), List.of("f"), List.of("ac"), "LOW");
        assertThat(call("plan", new Plan(List.of(t1, t2), List.of())).reasons()).anyMatch(r -> r.contains("cycle"));
        Task t3 = new Task("T3", "c", "", List.of("T9"), List.of("f"), List.of(), "LOW");
        assertThat(call("plan", new Plan(List.of(t3), List.of())).reasons())
                .anyMatch(r -> r.contains("unknown task T9")).anyMatch(r -> r.contains("no acceptance criteria"));
    }

    @Test
    void testGateRequiresExecutionAndZeroFailures() throws Exception {
        assertThat(call("test", new TestReport(false, 0, 0, 0, 0, 0, List.of(), "", 0)).passed()).isFalse();
        assertThat(call("test", new TestReport(true, 10, 9, 1, 0, 0, List.of("X#y: boom"), "", 0)).reasons()).contains("X#y: boom");
        assertThat(call("test", new TestReport(true, 10, 10, 0, 0, 0, List.of(), "", 0)).passed()).isTrue();
    }
}
