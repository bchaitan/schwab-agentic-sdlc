package dev.agentic.sdlc.report;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.store.RunStore;
import dev.agentic.sdlc.util.Json;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The requirements traceability matrix: each requirement, the plan tasks that build it, the tests those tasks wrote,
 * and whether those tests pass. Written as {@code TRACEABILITY.md} and as a section of {@code REPORT.md}.
 *
 * <p>Links come from each task's {@code requirements} field. Plans made before that field existed (and recorded
 * fixtures) are linked by the requirement ids their title, description or acceptance criteria mention.
 */
public final class Traceability {

    private static final Pattern REQ_ID = Pattern.compile("\\b(N?FR-\\d+)\\b");

    /** Status of one requirement, best first. */
    public enum Status {
        VERIFIED("verified: its tests pass"),
        FAILING("**failing: a linked test fails**"),
        NOT_TESTED("built, but no test checks it"),
        NOT_RUN("built, tests not run"),
        NOT_COVERED("**no task builds it**"),
        NOT_LINKED("not linked: this plan predates requirement links");

        final String label;

        Status(String label) { this.label = label; }
    }

    /**
     * One row of the matrix.
     *
     * @param requirement the requirement
     * @param kind        Functional or Non-functional
     * @param tasks       linked task ids, in plan order
     * @param tests       test classes those tasks wrote
     * @param status      overall status
     * @param evidence    per-task result, e.g. "T2 passed 7/7"
     */
    public record Row(Requirement requirement, String kind, List<String> tasks, List<String> tests, Status status,
                      List<String> evidence) {}

    /**
     * @param plan the plan
     * @return requirement id to the ids of the tasks linked to it, in plan order
     */
    public static Map<String, List<String>> links(Plan plan) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (plan == null || plan.tasks() == null) return out;
        for (Task t : plan.tasks()) {
            Set<String> ids = new LinkedHashSet<>();
            if (t.requirements() != null) t.requirements().forEach(r -> { if (r != null && !r.isBlank()) ids.add(r.strip()); });
            if (ids.isEmpty()) {
                // older plans: the ids the task's own text mentions
                StringBuilder text = new StringBuilder().append(t.title()).append(' ').append(t.description());
                if (t.acceptanceCriteria() != null) t.acceptanceCriteria().forEach(a -> text.append(' ').append(a));
                Matcher m = REQ_ID.matcher(text);
                while (m.find()) ids.add(m.group(1));
            }
            ids.forEach(id -> out.computeIfAbsent(id, k -> new ArrayList<>()).add(t.id()));
        }
        return out;
    }

    /**
     * Builds the matrix from the run's requirements, plan, per-task checks and final test report.
     *
     * @param store  run store (for the TASK_CHECK events)
     * @param runId  run id
     * @param spec   requirements
     * @param plan   plan
     * @param report final test report, if the test stage ran
     * @return one row per requirement, functional first
     */
    public static List<Row> rows(RunStore store, String runId, RequirementSpec spec, Plan plan, Optional<TestReport> report) {
        Map<String, List<JsonNode>> checks = new HashMap<>();
        for (RunStore.EventRow e : store.events(runId)) {
            if (!e.type().equals("TASK_CHECK")) continue;
            JsonNode n = Json.readTree(e.payload());
            if (!n.hasNonNull("task")) continue;
            for (String task : n.get("task").asText().split(",")) checks.computeIfAbsent(task.strip(), k -> new ArrayList<>()).add(n);
        }
        return rows(spec, plan, checks, report);
    }

    /** {@link #rows(RunStore, String, RequirementSpec, Plan, Optional)} on already-loaded task checks. */
    static List<Row> rows(RequirementSpec spec, Plan plan, Map<String, List<JsonNode>> checks, Optional<TestReport> report) {
        Map<String, List<String>> links = links(plan);
        // test classes that fail in the final full suite ("pkg.FooTest#method: ..." or "FooTest.method ...")
        Set<String> finalFailing = new HashSet<>();
        boolean finalRan = report.filter(TestReport::executed).isPresent();
        report.filter(TestReport::executed).ifPresent(r -> {
            if (r.failures() != null) r.failures().forEach(f -> finalFailing.add(simpleClass(f)));
        });
        List<Row> rows = new ArrayList<>();
        List<Requirement> all = new ArrayList<>();
        Map<String, String> kind = new HashMap<>();
        if (spec.functional() != null) spec.functional().forEach(r -> { all.add(r); kind.put(r.id(), "Functional"); });
        if (spec.nonFunctional() != null) spec.nonFunctional().forEach(r -> { all.add(r); kind.put(r.id(), "Non-functional"); });
        for (Requirement r : all) {
            List<String> tasks = links.getOrDefault(r.id(), List.of());
            List<String> tests = new ArrayList<>();
            List<String> evidence = new ArrayList<>();
            boolean anyFail = false, anyPass = false, anyNotRun = false;
            for (String t : tasks) {
                List<JsonNode> evs = checks.getOrDefault(t, List.of());
                JsonNode last = evs.stream().filter(n -> !n.path("skipped").asBoolean()).reduce((a, b) -> b).orElse(null);
                List<String> taskTests = new ArrayList<>();
                evs.forEach(n -> n.path("tests").forEach(x -> { if (!taskTests.contains(x.asText())) taskTests.add(x.asText()); }));
                taskTests.forEach(x -> { if (!tests.contains(x)) tests.add(x); });
                boolean failsAtEnd = taskTests.stream().anyMatch(x -> finalFailing.contains(simpleClass(x)));
                if (last == null || last.path("notChecked").asBoolean()) {
                    // no per-task check (checks off, or a replay): the final full test run decides
                    if (finalRan && !taskTests.isEmpty()) {
                        if (failsAtEnd) {
                            anyFail = true;
                            evidence.add(t + " fails in the final test run");
                        } else {
                            anyPass = true;
                            evidence.add(t + " passes in the final test run");
                        }
                    } else if (finalRan) {
                        evidence.add(t + " no tests");
                    } else {
                        anyNotRun = true;
                        evidence.add(t + " not run");
                    }
                } else if (!last.path("ok").asBoolean() || failsAtEnd) {
                    anyFail = true;
                    evidence.add(t + (failsAtEnd ? " fails in the final test run" : " failed " + last.path("failed").asInt() + "/" + last.path("total").asInt()));
                } else if (last.path("total").asInt() > 0) {
                    anyPass = true;
                    evidence.add(t + " passed " + last.path("total").asInt() + "/" + last.path("total").asInt());
                } else {
                    evidence.add(t + " compiles, no tests");
                }
            }
            Status s = links.isEmpty() ? Status.NOT_LINKED
                    : tasks.isEmpty() ? Status.NOT_COVERED
                    : anyFail ? Status.FAILING
                    : anyPass ? Status.VERIFIED
                    : anyNotRun ? Status.NOT_RUN
                    : Status.NOT_TESTED;
            rows.add(new Row(r, kind.get(r.id()), tasks, tests, s, evidence));
        }
        return rows;
    }

    /** @return the simple test class name in a test id or failure line ("a.b.FooTest#m: x" → "FooTest") */
    static String simpleClass(String s) {
        String head = s.split("[#:\\s(]", 2)[0];
        String[] parts = head.split("\\.");
        // "pkg.FooTest.method" → FooTest: the last segment that starts with an upper-case letter
        for (int i = parts.length - 1; i >= 0; i--) {
            if (!parts[i].isEmpty() && Character.isUpperCase(parts[i].charAt(0))) return parts[i];
        }
        return parts[parts.length - 1];
    }

    /**
     * @param runId run id
     * @param rows  matrix rows
     * @return the TRACEABILITY.md document
     */
    public static String markdown(String runId, List<Row> rows) {
        StringBuilder md = new StringBuilder("# Requirements traceability: `").append(runId).append("`\n\n");
        md.append(summaryLine(rows)).append("\n\n");
        md.append("Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, ")
          .append("and their latest result (per-task checks, and the final full test run).\n\n");
        md.append(table(rows));
        List<Row> gaps = rows.stream().filter(r -> r.status() != Status.VERIFIED).toList();
        md.append("\n## Gaps\n\n");
        if (gaps.isEmpty()) {
            md.append("None: every requirement is built by a task whose tests pass.\n");
        } else {
            for (Row r : gaps) md.append("- **").append(r.requirement().id()).append("** ").append(r.status().label.replace("**", ""))
                    .append(r.evidence().isEmpty() ? "" : " (" + String.join("; ", r.evidence()) + ")").append(".\n");
        }
        md.append("\n## Tasks to requirements\n\n| Task | Requirements |\n|---|---|\n");
        Map<String, Set<String>> byTask = new TreeMap<>(Comparator.comparingInt(String::length).thenComparing(t -> t));
        rows.forEach(r -> r.tasks().forEach(t -> byTask.computeIfAbsent(t, k -> new LinkedHashSet<>()).add(r.requirement().id())));
        byTask.forEach((t, reqs) -> md.append("| ").append(t).append(" | ").append(String.join(", ", reqs)).append(" |\n"));
        md.append("\nLinks come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's ")
          .append("text mentions). \"Verified\" means the linked tasks' own tests pass; it is not a human sign-off.\n");
        return md.toString();
    }

    /**
     * @param rows matrix rows
     * @return the Markdown table
     */
    public static String table(List<Row> rows) {
        StringBuilder md = new StringBuilder("| Requirement | Type | Priority | Tasks | Tests | Status |\n|---|---|---|---|---|---|\n");
        for (Row r : rows) {
            md.append("| **").append(r.requirement().id()).append("** ").append(cell(r.requirement().text())).append(" | ")
              .append(r.kind()).append(" | ").append(r.requirement().priority() == null ? "-" : r.requirement().priority()).append(" | ")
              .append(r.tasks().isEmpty() ? "-" : String.join(", ", r.tasks())).append(" | ")
              .append(r.tests().isEmpty() ? "-" : String.join(", ", r.tests())).append(" | ")
              .append(r.status().label).append(r.evidence().isEmpty() ? "" : " (" + String.join("; ", r.evidence()) + ")").append(" |\n");
        }
        return md.toString();
    }

    /**
     * @param rows matrix rows
     * @return e.g. "**9 of 12 requirements verified by passing tests**; 1 failing, 2 not covered by any task."
     */
    public static String summaryLine(List<Row> rows) {
        Map<Status, Long> n = new EnumMap<>(Status.class);
        rows.forEach(r -> n.merge(r.status(), 1L, Long::sum));
        StringBuilder s = new StringBuilder("**").append(n.getOrDefault(Status.VERIFIED, 0L)).append(" of ").append(rows.size())
                .append(" requirements verified by passing tests**");
        List<String> rest = new ArrayList<>();
        if (n.containsKey(Status.FAILING)) rest.add(n.get(Status.FAILING) + " failing");
        if (n.containsKey(Status.NOT_TESTED)) rest.add(n.get(Status.NOT_TESTED) + " built but not tested");
        if (n.containsKey(Status.NOT_RUN)) rest.add(n.get(Status.NOT_RUN) + " with tests not run");
        if (n.containsKey(Status.NOT_COVERED)) rest.add(n.get(Status.NOT_COVERED) + " not covered by any task");
        if (n.containsKey(Status.NOT_LINKED)) rest.add("the plan does not link tasks to requirements (made before traceability was added)");
        return s.append(rest.isEmpty() ? "." : "; " + String.join(", ", rest) + ".").toString();
    }

    private static String cell(String text) {
        return text == null ? "" : text.replace("|", "\\|").replace('\n', ' ');
    }

    /** Not instantiable: static members only. */
    private Traceability() {}
}
