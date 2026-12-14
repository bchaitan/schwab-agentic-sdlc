package dev.agentic.sdlc.report;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.util.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** The requirements traceability matrix: links, statuses and gaps. */
class TraceabilityTest {

    private static Task task(String id, List<String> reqs, String text) {
        return new Task(id, id, text, List.of(), List.of("f"), List.of(), "LOW", List.of(), reqs);
    }

    private static JsonNode check(String json) {
        return Json.readTree(json);
    }

    private static final RequirementSpec SPEC = new RequirementSpec("t", "p", "GREENFIELD",
            List.of(new Requirement("FR-1", "shorten", "MUST"), new Requirement("FR-2", "redirect", "MUST"),
                    new Requirement("FR-3", "delete", "SHOULD")),
            List.of(new Requirement("NFR-1", "safe", "MUST"), new Requirement("NFR-2", "fast", "COULD")),
            List.of(), List.of(), List.of(), List.of());

    private static final Plan PLAN = new Plan(List.of(
            task("T1", List.of("FR-1", "NFR-1"), ""),
            task("T2", List.of("FR-2"), ""),
            task("T3", List.of(), "Delete links (FR-3)."),       // older plan: linked by the id in its text
            task("T4", List.of("NFR-1"), "")), List.of());

    @Test
    void linksFromFieldAndFromText() {
        Map<String, List<String>> links = Traceability.links(PLAN);
        assertEquals(List.of("T1", "T4"), links.get("NFR-1"));
        assertEquals(List.of("T3"), links.get("FR-3"));
        assertFalse(links.containsKey("NFR-2"));
    }

    @Test
    void statusFromTaskChecksAndFinalRun() {
        Map<String, List<JsonNode>> checks = Map.of(
                "T1", List.of(check("{\"task\":\"T1\",\"ok\":false,\"tests\":[\"ATest\"],\"total\":2,\"failed\":1}"),
                        check("{\"task\":\"T1\",\"round\":1,\"ok\":true,\"tests\":[\"ATest\"],\"total\":2,\"failed\":0}")),
                "T2", List.of(check("{\"task\":\"T2\",\"ok\":true,\"tests\":[\"BTest\"],\"total\":3,\"failed\":0}")),
                "T3", List.of(check("{\"task\":\"T3\",\"ok\":true,\"tests\":[],\"total\":0}")),
                "T4", List.of(check("{\"task\":\"T4\",\"ok\":true,\"tests\":[\"DTest\"],\"total\":1,\"failed\":0}")));
        // DTest passed in its own check but fails in the final full run
        TestReport fin = new TestReport(true, 6, 5, 1, 0, 0, List.of("com.x.DTest#works: boom"), "", 1);
        List<Traceability.Row> rows = Traceability.rows(SPEC, PLAN, checks, Optional.of(fin));
        Map<String, Traceability.Status> st = new java.util.HashMap<>();
        rows.forEach(r -> st.put(r.requirement().id(), r.status()));
        assertEquals(Traceability.Status.VERIFIED, st.get("FR-1"));
        assertEquals(Traceability.Status.VERIFIED, st.get("FR-2"));
        assertEquals(Traceability.Status.NOT_TESTED, st.get("FR-3"));
        assertEquals(Traceability.Status.FAILING, st.get("NFR-1"));
        assertEquals(Traceability.Status.NOT_COVERED, st.get("NFR-2"));
        String md = Traceability.markdown("run-1", rows);
        assertTrue(md.contains("**2 of 5 requirements verified by passing tests**; 1 failing, 1 built but not tested, 1 not covered by any task."), md);
        assertTrue(md.contains("- **NFR-2** no task builds it."), md);
    }

    @Test
    void replayWithoutTaskChecksUsesFinalRun() {
        Map<String, List<JsonNode>> checks = Map.of(
                "T2", List.of(check("{\"task\":\"T2\",\"notChecked\":true,\"ok\":false,\"tests\":[\"BTest\"]}")));
        TestReport fin = new TestReport(true, 3, 3, 0, 0, 0, List.of(), "", 1);
        Traceability.Row fr2 = Traceability.rows(SPEC, PLAN, checks, Optional.of(fin)).get(1);
        assertEquals(Traceability.Status.VERIFIED, fr2.status());
        assertEquals(List.of("T2 passes in the final test run"), fr2.evidence());
    }

    @Test
    void simpleClassNames() {
        assertEquals("FooTest", Traceability.simpleClass("com.a.FooTest#bar: x"));
        assertEquals("FooTest", Traceability.simpleClass("FooTest.bar(int)"));
        assertEquals("FooTest", Traceability.simpleClass("FooTest"));
    }
}
