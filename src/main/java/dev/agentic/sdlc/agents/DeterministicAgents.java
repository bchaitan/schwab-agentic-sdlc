package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.policy.PolicyEngine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Stages where facts exist are run by tools, not by the model: tests are
 * executed, policy is scanned, and the release checklist is assembled from
 * evidence. "Ground truth beats opinion."
 */
public final class DeterministicAgents {
    /** Not instantiable: static members only. */
    private DeterministicAgents() {}

    // ---------------------------------------------------------------- test
    /**
     * QA Engineer. Runs {@code mvn test} on the workspace and parses the Surefire XML reports. No AI model involved.
     */
    public static final class TestAgent implements Agent {
        private static final Pattern SUITE = Pattern.compile("<testsuite[^>]*?tests=\"(\\d+)\"[^>]*?>");
        private static final Pattern ATTR = Pattern.compile("(tests|failures|errors|skipped)=\"(\\d+)\"");
        private static final Pattern CASE_FAIL = Pattern.compile(
                "<testcase[^>]*name=\"([^\"]+)\"[^>]*classname=\"([^\"]+)\"[^>]*>\\s*<(failure|error)(?:\\s[^>]*?message=\"([^\"]*)\")?", Pattern.DOTALL);

        /** @return {@code test} */
        public String stage() { return PipelineGraph.TEST; }

        /**
         * Builds and tests the workspace within the configured timeout.
         *
         * @param ctx stage context
         * @return the test report (counts, failing tests, output tail); {@code executed=false} if there is no pom.xml
         * @throws Exception if the build process cannot be started
         */
        public StageOutput run(StageContext ctx) throws Exception {
            Path ws = ctx.workspace().root();
            if (!Files.exists(ws.resolve("pom.xml"))) {
                return StageOutput.of(new TestReport(false, 0, 0, 0, 0, 0, List.of("no pom.xml in workspace"), "", 0), List.of(), "deterministic");
            }
            deleteRecursively(ws.resolve("target/surefire-reports"));
            List<String> cmd = new ArrayList<>(ctx.config().mavenCommand());
            cmd.addAll(List.of("-B", "-q", "-f", ws.resolve("pom.xml").toString(), "test"));
            long start = System.currentTimeMillis();
            Process p = new ProcessBuilder(cmd).directory(ws.toFile()).redirectErrorStream(true).start();
            List<String> lines = new ArrayList<>();
            Thread reader = new Thread(() -> {
                try (var r = p.inputReader(StandardCharsets.UTF_8)) {
                    String l;
                    while ((l = r.readLine()) != null) synchronized (lines) { lines.add(l); }
                } catch (IOException ignored) {
                    // process ended
                }
            });
            reader.start();
            boolean finished = p.waitFor(ctx.config().testTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) p.destroyForcibly();
            reader.join(5000);
            long duration = System.currentTimeMillis() - start;
            String tail;
            synchronized (lines) {
                // JVM banner lines ("Picked up JAVA_TOOL_OPTIONS ...") can carry host proxy settings: keep them out of artifacts
                List<String> kept = lines.stream().filter(l -> !l.startsWith("Picked up ")).toList();
                tail = String.join("\n", kept.subList(Math.max(0, kept.size() - 60), kept.size()));
            }
            int total = 0, failed = 0, errors = 0, skipped = 0;
            List<String> failures = new ArrayList<>();
            Path reports = ws.resolve("target/surefire-reports");
            if (Files.isDirectory(reports)) {
                try (Stream<Path> s = Files.list(reports)) {
                    for (Path f : s.filter(x -> x.getFileName().toString().startsWith("TEST-") && x.toString().endsWith(".xml")).toList()) {
                        String xml = Files.readString(f);
                        Matcher sm = SUITE.matcher(xml);
                        if (sm.find()) {
                            Matcher am = ATTR.matcher(sm.group(0));
                            while (am.find()) {
                                int v = Integer.parseInt(am.group(2));
                                switch (am.group(1)) {
                                    case "tests" -> total += v;
                                    case "failures" -> failed += v;
                                    case "errors" -> errors += v;
                                    default -> skipped += v;
                                }
                            }
                        }
                        Matcher cm = CASE_FAIL.matcher(xml);
                        while (cm.find()) failures.add(cm.group(2) + "#" + cm.group(1) + ": " + (cm.group(4) == null ? cm.group(3) : unescape(cm.group(4))));
                    }
                }
            }
            if (!finished) failures.add("build timed out after " + ctx.config().testTimeout());
            if (p.isAlive() || (finished && p.exitValue() != 0 && failed + errors == 0)) {
                failures.add("build failed (exit " + (finished ? p.exitValue() : "timeout") + ") - see output tail");
            }
            int passed = total - failed - errors - skipped;
            boolean executed = finished && total > 0;
            return StageOutput.of(new TestReport(executed, total, passed, failed, errors, skipped, failures, tail, duration),
                    List.of(), "deterministic:maven-surefire");
        }

        /**
         * @param s XML attribute text
         * @return the text unescaped, whitespace-collapsed and capped at 400 characters
         */
        private static String unescape(String s) {
            String u = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#10;", " ").replace("&apos;", "'").replace("&amp;", "&");
            u = u.replaceAll("\\s+", " ").trim();
            return u.length() > 400 ? u.substring(0, 397) + "..." : u;
        }

        /**
         * @param p file or directory to delete; missing paths are ignored
         * @throws IOException if a file cannot be deleted
         */
        private static void deleteRecursively(Path p) throws IOException {
            if (!Files.exists(p)) return;
            try (Stream<Path> s = Files.walk(p)) {
                for (Path x : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
            }
        }
    }

    // ---------------------------------------------------------------- security
    /**
     * Security Reviewer. Scans changed and production files with the {@link PolicyEngine} rules plus change-control limits.
     */
    public static final class SecurityAgent implements Agent {
        private final PolicyEngine policy = new PolicyEngine();

        /** @return {@code security_review} */
        public String stage() { return PipelineGraph.SECURITY; }

        /**
         * @param ctx stage context
         * @return the findings and the list of checks that ran
         */
        public StageOutput run(StageContext ctx) {
            var ws = ctx.workspace();
            Map<String, Integer> numstat = ws.numstat(ctx.baseCommit(), ws.head());
            Set<String> scope = new TreeSet<>(numstat.keySet());
            ws.listFiles().stream().filter(p -> p.contains("src/main/") || p.endsWith("pom.xml")).forEach(scope::add);
            List<Finding> findings = new ArrayList<>(policy.scan(ws, scope));
            int changedLines = numstat.values().stream().mapToInt(Integer::intValue).sum();
            findings.addAll(policy.changeControl(numstat.keySet(), changedLines, ctx.config().maxChangedLines()));
            List<String> checks = List.of("secrets", "command-exec", "sql-injection", "deserialization", "tls", "weak-random",
                    "cors", "dependency-allowlist", "protected-paths", "change-size");
            return StageOutput.of(new SecurityReport(findings, checks), List.of(), "deterministic:policy-engine")
                    .withMetadata(Map.of("scannedFiles", scope.size(), "changedLines", changedLines));
        }
    }

    // ---------------------------------------------------------------- release
    /**
     * Release Manager. Builds the release checklist from every upstream artifact. Always followed by human sign-off.
     */
    public static final class ReleaseAgent implements Agent {
        /** @return {@code release_review} */
        public String stage() { return PipelineGraph.RELEASE; }

        /**
         * Checks open ambiguities, task acceptance criteria, test results, HIGH findings, docs and changelog,
         * and collects open assumptions and risks.
         *
         * @param ctx stage context
         * @return the release report with a READY or HOLD recommendation
         */
        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
            Plan plan = ctx.upstream(PipelineGraph.PLAN, Plan.class).orElseThrow();
            TestReport tests = ctx.upstream(PipelineGraph.TEST, TestReport.class).orElseThrow();
            SecurityReport sec = ctx.upstream(PipelineGraph.SECURITY, SecurityReport.class).orElseThrow();
            ChangeSet docs = ctx.upstream(PipelineGraph.DOCS, ChangeSet.class).orElseThrow();
            Optional<ImpactReport> impact = ctx.upstream(PipelineGraph.IMPACT, ImpactReport.class).filter(i -> i.impactedModules() != null);

            long high = sec.findings().stream().filter(f -> "HIGH".equals(f.severity())).count();
            long medium = sec.findings().stream().filter(f -> "MEDIUM".equals(f.severity())).count();
            List<ChecklistItem> checklist = List.of(
                    new ChecklistItem("No blocking ambiguity left open", spec.ambiguities().stream()
                            .noneMatch(a -> a.severity() == Severity.BLOCKING && !ctx.clarifications().containsKey(a.id())),
                            spec.ambiguities().size() + " ambiguities reviewed, " + ctx.clarifications().size() + " answered by a human"),
                    new ChecklistItem("Every task has acceptance criteria", plan.tasks().stream()
                            .allMatch(t -> t.acceptanceCriteria() != null && !t.acceptanceCriteria().isEmpty()), plan.tasks().size() + " tasks"),
                    new ChecklistItem("Build and tests pass", tests.executed() && tests.failed() + tests.errors() == 0,
                            tests.passed() + "/" + tests.total() + " passed in " + tests.durationMs() + " ms"),
                    new ChecklistItem("No HIGH security/compliance findings", high == 0, high + " HIGH, " + medium + " MEDIUM"),
                    new ChecklistItem("Documentation updated", !docs.files().isEmpty(),
                            docs.files().stream().map(FileChange::path).toList().toString()),
                    new ChecklistItem("Changelog entry present", ctx.workspace().exists("CHANGELOG.md"), "CHANGELOG.md"));
            List<String> assumptions = new ArrayList<>();
            spec.ambiguities().stream().filter(a -> a.severity() == Severity.NON_BLOCKING)
                    .forEach(a -> assumptions.add(a.id() + ": " + a.proposedAssumption()));
            Stream.of(spec.decisions(), design.decisions(), plan.decisions()).filter(Objects::nonNull).flatMap(List::stream)
                    .filter(Decision::assumption).forEach(d -> assumptions.add(d.id() + ": " + d.statement()));
            List<String> risks = new ArrayList<>(design.risks() == null ? List.of() : design.risks());
            impact.ifPresent(i -> risks.addAll(i.risks()));
            boolean ok = checklist.stream().allMatch(ChecklistItem::ok);
            String overall = high > 0 ? "HIGH" : (medium > 0 || !assumptions.isEmpty()) ? "MEDIUM" : "LOW";
            String diffStat = ctx.workspace().diffStat(ctx.baseCommit(), ctx.workspace().head());
            ReleaseReport report = new ReleaseReport(ok ? "READY FOR HUMAN SIGN-OFF" : "HOLD - checklist incomplete",
                    overall, checklist, assumptions, risks, lastLine(diffStat));
            return StageOutput.of(report, List.of(), "deterministic:release-checklist");
        }

        /**
         * @param s multi-line text
         * @return its last line, trimmed
         */
        private static String lastLine(String s) {
            String[] l = s.split("\n");
            return l.length == 0 ? "" : l[l.length - 1].trim();
        }
    }
}
