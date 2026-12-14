package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.llm.LlmResult;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.util.Json;

import java.util.*;

/**
 * Executes the plan task by task, in dependency order. Each task is one model
 * call that sees the design, the task, and the current contents of the files it
 * owns (including files written by earlier tasks), and returns complete file
 * contents. Changes are applied to the workspace immediately so later tasks build
 * on them; the engine commits or rolls back the whole stage.
 *
 * <p>Like a developer, the agent checks its own work after each task on live runs: it compiles the workspace and
 * runs the tests the task wrote, and if that fails it fixes the task with the errors in hand before moving on.
 * The QA Engineer's full {@code mvn test} afterwards remains the independent gate.
 *
 * <p>When QA, security or a reviewer sends the stage back, the agent does not regenerate the whole plan: it restores
 * the previous implementation, traces the failures to the tasks that own the files and tests involved
 * ({@link #affectedTasks}), and re-runs only those tasks. If nothing in the feedback maps to a task, every task is redone.
 */
public final class ImplementationAgent implements Agent {

    /** @return {@code implement} */
    @Override
    public String stage() {
        return PipelineGraph.IMPLEMENT;
    }

    /**
     * Runs every task and merges the results.
     *
     * @param ctx stage context
     * @return one change set covering all tasks, with the changed paths as metadata
     */
    @Override
    public StageOutput run(StageContext ctx) {
        Plan plan = ctx.upstream(PipelineGraph.PLAN, Plan.class).orElseThrow();
        DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
        RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();

        List<FileChange> all = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        List<String> summaries = new ArrayList<>();
        Set<String> providers = new LinkedHashSet<>();

        boolean check = taskChecksEnabled(ctx);
        // identical for every task and fix of this stage, so the provider can cache it: instructions, design, criteria
        String shared = LlmAgents.section("DESIGN", Json.pretty(design))
                + LlmAgents.section("ACCEPTANCE CRITERIA (whole change)", String.join("\n", spec.acceptanceCriteria()));
        String system = Prompts.IMPLEMENT + shared;
        // repairs get their own instructions (debug the failures, don't redo the task); also cached across fixes
        String fixSystem = Prompts.FIX + shared;
        List<Task> ordered = orderTasks(plan.tasks());
        List<Task> toRun = ordered;
        Map<String, List<String>> evidence = Map.of();
        // Feedback retry (QA, security or a reviewer): repair the previous implementation instead of regenerating it.
        Optional<ChangeSet> previous = ctx.feedback().isPresent() ? ctx.previousOutput(ChangeSet.class) : Optional.empty();
        if (previous.isPresent()) {
            evidence = affectedTasks(ordered, previous.get(), ctx.feedback().get());
            if (evidence.isEmpty()) {
                ctx.event("TARGETED_RETRY", Map.of("tasks", ordered.stream().map(Task::id).toList(), "kept", List.of(),
                        "fallback", true, "reason", "the feedback names no file or test that a task owns, so every task is redone"));
            } else {
                ctx.workspace().apply(previous.get(), null); // the engine rolled back to the pre-stage checkpoint; restore the last implementation
                all.addAll(previous.get().files());
                if (previous.get().decisions() != null) decisions.addAll(previous.get().decisions());
                Set<String> rerun = evidence.keySet();
                for (String line : String.valueOf(previous.get().summary()).split("\n")) {
                    String id = line.contains(":") ? line.substring(0, line.indexOf(':')).trim() : "";
                    if (!line.isBlank() && !rerun.contains(id)) summaries.add(line);
                }
                toRun = ordered.stream().filter(t -> rerun.contains(t.id())).toList();
                ctx.event("TARGETED_RETRY", Map.of("tasks", List.copyOf(rerun),
                        "kept", ordered.stream().map(Task::id).filter(id -> !rerun.contains(id)).toList(),
                        "evidence", evidence, "fallback", false));
            }
        }
        Map<String, Set<String>> stillFailing = new LinkedHashMap<>();
        for (Task task : toRun) {
            ctx.checkpointSafeStop();
            List<String> why = evidence.getOrDefault(task.id(), List.of());
            List<String> files = new ArrayList<>(task.files() == null ? List.of() : task.files());
            files.addAll(why);
            List<String> uses = contextFiles(task, ordered, dedupePaths(files), ctx.workspace().listFiles(), ctx.workspace()::read);
            if (!uses.isEmpty()) ctx.event("TASK_CONTEXT", Map.of("task", task.id(), "files", uses));
            String user;
            boolean revising = !why.isEmpty();
            if (!revising) {
                user = LlmAgents.section("TASK", Json.pretty(task))
                        + contractsSection(task, ordered)
                        + LlmAgents.section("CURRENT FILES OWNED BY THIS TASK", fileContents(ctx, dedupePaths(files)))
                        + (uses.isEmpty() ? "" : LlmAgents.section("EXISTING CODE THIS TASK BUILDS ON (written by earlier tasks: call these classes exactly as declared here)",
                                fileContents(ctx, uses)))
                        + LlmAgents.section("ALL WORKSPACE FILES", String.join("\n", ctx.workspace().listFiles()));
            } else {
                // QA (or a reviewer) traced failures to this task: a repair, with the failures first
                user = LlmAgents.section("FAILURES TO FIX (reported by " + ctx.feedback().map(f -> f.contains("gate failed") ? f.substring(0, f.indexOf(" gate failed")) : "review").orElse("review")
                                + "; traced to this task through: " + String.join(", ", why) + ")", ctx.feedback().orElse(""))
                        + LlmAgents.section("CURRENT CODE (this task's files and the files the failures point to)", fileContents(ctx, dedupePaths(files)))
                        + (uses.isEmpty() ? "" : LlmAgents.section("CODE IT USES (written by other tasks: call these exactly as declared)", fileContents(ctx, uses)))
                        + LlmAgents.section("TASK (what this code is meant to do; the other tasks' code is not being regenerated)", Json.pretty(task))
                        + LlmAgents.section("REMINDER", "Fix every failure under FAILURES TO FIX at its root cause, with the smallest change.");
            }
            List<String> mustCreate = revising ? List.of() : dedupePaths(task.files() == null ? List.of() : task.files()).stream()
                    .filter(f -> !ctx.workspace().exists(f)).toList();
            // an empty reply for a task that still has files to create is a failed answer, not a finished task:
            // the gateway rejects it and asks the next model (T1 returning nothing once left the run with no pom.xml)
            LlmResult<ChangeSet> r = ctx.llm().generate(ctx.request(revising ? fixSystem : system, user, task.id(), 32000)
                    .withEffort(revising ? fixEffort() : taskEffort(task)), ChangeSet.class,
                    cs -> !mustCreate.isEmpty() && (cs.files() == null || cs.files().isEmpty())
                            ? "task returned no files but must create " + String.join(", ", mustCreate) : null);
            List<String> shown = new ArrayList<>(files);
            shown.addAll(uses);
            r = onlySeenFiles(ctx, task, r, dedupePaths(shown));
            record(ctx, task, r, all, decisions, summaries, providers);
            ctx.event("TASK_COMPLETED", Map.of("task", task.id(), "files", r.value().files().stream().map(FileChange::path).toList(),
                    "provider", r.provider()));
            if (check) {
                Set<String> failing = checkAndFix(ctx, task, ordered, fixSystem, r.value(), all, decisions, summaries, providers);
                if (failing != null) stillFailing.put(task.id(), failing);
            } else {
                // every task gets a test line, even when nothing runs, so it is always explicit
                ctx.event("TASK_CHECK", Map.of("task", task.id(), "round", 0, "ok", false, "skipped", true, "notChecked", true,
                        "tests", testClasses(r.value()), "summary", "tests not run after this task: per-task test runs are off"
                                + " (replay runs, or SDLC_TASK_CHECKS=off); the QA stage runs the full suite"));
            }
        }
        // a task's tests can fail only because a later task had not been written yet (or had a bug a later fix
        // repaired): check the failed tasks once more now that every task is in
        if (!stillFailing.isEmpty()) recheck(ctx, stillFailing);
        ChangeSet merged = new ChangeSet(String.join("\n", summaries), dedupe(all), decisions);
        return StageOutput.of(merged, decisions, String.join(",", providers))
                .withMetadata(Map.of("changedPaths", merged.files().stream().map(FileChange::path).toList()));
    }

    /** Fix rounds per task when its build/test check fails; after that the QA stage's feedback loop takes over. */
    static final int MAX_FIX_ROUNDS = 2;

    /**
     * Per-task checks run on live model runs. Replay runs skip them (the curated outputs are already known to build)
     * unless {@code SDLC_TASK_CHECKS=on}; {@code SDLC_TASK_CHECKS=off} disables them everywhere.
     *
     * @param ctx stage context
     * @return true if each task's code is compiled and its tests run before the next task starts
     */
    static boolean taskChecksEnabled(StageContext ctx) {
        String flag = System.getProperty("sdlc.taskChecks", System.getenv().getOrDefault("SDLC_TASK_CHECKS", "")).trim().toLowerCase(Locale.ROOT);
        if (flag.equals("off") || flag.equals("false")) return false;
        if (flag.equals("on") || flag.equals("true")) return true;
        String mode = ctx.mode() == null ? "" : ctx.mode();
        return !mode.startsWith("fixture");
    }

    /**
     * The developer's own check after a task: compile everything and run the tests this task wrote. If the build or
     * those tests fail, the same task is sent back to the model with the failures (up to {@link #MAX_FIX_ROUNDS}
     * times). A task that still fails does not stop the stage: the QA Engineer's full test run is the gate.
     */
    private Set<String> checkAndFix(StageContext ctx, Task task, List<Task> planTasks, String system, ChangeSet first, List<FileChange> all,
                                    List<Decision> decisions, List<String> summaries, Set<String> providers) {
        Set<String> testClasses = new LinkedHashSet<>(testClasses(first));
        if (!ctx.workspace().exists("pom.xml")) {
            // nothing can build yet: say so, and check this task again once every task is written
            ctx.event("TASK_CHECK", Map.of("task", task.id(), "round", 0, "ok", false, "skipped", true, "notChecked", true,
                    "summary", "not checked yet: there is no pom.xml in the workspace; the task's tests run after all tasks are written"));
            return testClasses;
        }
        for (int round = 0; ; round++) {
            ctx.checkpointSafeStop();
            MavenRunner.Result res;
            List<String> args = testClasses.isEmpty()
                    ? List.of("test-compile")
                    : List.of("-Dtest=" + String.join(",", testClasses), "-Dsurefire.failIfNoSpecifiedTests=false", "test");
            try {
                res = MavenRunner.run(ctx.config().mavenCommand(), ctx.workspace().root(), args, ctx.config().testTimeout());
            } catch (Exception e) {
                ctx.event("TASK_CHECK", Map.of("task", task.id(), "round", round, "ok", false, "skipped", true,
                        "summary", "build could not start: " + e.getMessage()));
                return null;
            }
            String what = testClasses.isEmpty() ? "compiled (no tests in this task)"
                    : "compiled; " + (res.total() - res.failed() - res.errors() - res.skipped()) + " of " + res.total() + " task tests passed";
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("task", task.id());
            ev.put("round", round);
            ev.put("ok", res.ok());
            ev.put("tests", List.copyOf(testClasses));
            ev.put("total", res.total());
            ev.put("passed", res.total() - res.failed() - res.errors() - res.skipped());
            ev.put("failed", res.failed() + res.errors());
            ev.put("durationMs", res.durationMs());
            ev.put("summary", res.ok() ? what : String.join("; ", res.failures().stream().limit(5).toList()));
            ctx.event("TASK_CHECK", ev);
            if (res.ok()) return null;
            if (round >= MAX_FIX_ROUNDS) return testClasses;

            List<String> related = new ArrayList<>(referencedFiles(ctx, res));
            related.addAll(task.files() == null ? List.of() : task.files());
            // the bug may be in code this task builds on (an earlier task's controller, DTO or config): show it too,
            // and allow the fix to change it
            related.addAll(contextFiles(task, planTasks, dedupePaths(related), ctx.workspace().listFiles(), ctx.workspace()::read));
            // the application configuration is often where a fix belongs (time zone, datasource, properties)
            for (String cfg : List.of("src/main/resources/application.yml", "src/main/resources/application.properties")) {
                if (ctx.workspace().exists(cfg)) related.add(cfg);
            }
            related = dedupePaths(related);
            String user = LlmAgents.section("FAILURES TO FIX (the build/test check after task " + task.id() + (round > 0 ? ", fix " + round : "") + ")",
                            "- " + String.join("\n- ", res.failures()))
                    + LlmAgents.section("CURRENT CODE (files named in the errors, the classes they use, and this task's files)", fileContents(ctx, related))
                    + LlmAgents.section("TASK (what this code is meant to do)", Json.pretty(task))
                    + contractsSection(task, planTasks)
                    + LlmAgents.section("BUILD OUTPUT (last lines)", res.tail())
                    + LlmAgents.section("TEST ENVIRONMENT", testEnvironment())
                    + LlmAgents.section("REMINDER", "Fix every failure under FAILURES TO FIX at its root cause, with the smallest change."
                            + " Keep every public method, field and constructor that other code uses.");
            LlmResult<ChangeSet> fix;
            try {
                fix = ctx.llm().generate(ctx.request(system, user, task.id() + ".fix" + (round + 1), 32000).withEffort(fixEffort()), ChangeSet.class);
            } catch (dev.agentic.sdlc.llm.LlmException e) {
                // no model could produce a fix (or a replay has none recorded): leave it to the QA stage's feedback loop
                ctx.event("TASK_CHECK", Map.of("task", task.id(), "round", round + 1, "ok", false, "skipped", true,
                        "summary", "no fix produced (" + e.kind() + "); the QA stage will report it"));
                return testClasses;
            }
            fix = onlySeenFiles(ctx, task, fix, related);
            if (fix.value().files().isEmpty()) {
                // another round with the same input would not help either: stop paying for it
                ctx.event("TASK_CHECK", Map.of("task", task.id(), "round", round + 1, "ok", false, "skipped", true,
                        "summary", "the fix changed no files; the task is checked again after the last task, then by QA"));
                return testClasses;
            }
            record(ctx, task, fix, all, decisions, summaries, providers);
            testClasses.addAll(testClasses(fix.value()));
            ctx.event("TASK_FIXED", Map.of("task", task.id(), "round", round + 1,
                    "files", fix.value().files().stream().map(FileChange::path).toList(), "provider", fix.provider()));
        }
    }

    /**
     * Runs the tests of tasks whose check still failed, once, after every task has been written. Their failures may
     * have been caused by a task that came later (or fixed by one), so this shows which failures are real before QA.
     */
    /**
     * Facts about the machine the tests run on that a model cannot see, chiefly the default time zone: a test that
     * passes in UTC and fails here (a date one day off, a count split across two days) is a time-zone bug.
     */
    static String testEnvironment() {
        return "The tests run on a JVM whose default time zone is " + java.time.ZoneId.systemDefault()
                + " (Java " + System.getProperty("java.specification.version") + ")."
                + " If dates or per-day counts are off by one day, timestamps are being converted through this zone:"
                + " keep them in UTC: Instant fields and Instant query parameters (not LocalDateTime), and for JPA with"
                + " TIMESTAMP columns both spring.jpa.properties.hibernate.jdbc.time_zone: UTC and"
                + " spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type: TIMESTAMP."
                + " You may change the configuration file that sets this even if another task created it.";
    }

    private void recheck(StageContext ctx, Map<String, Set<String>> failing) {
        if (!ctx.workspace().exists("pom.xml")) {
            ctx.event("TASK_CHECK", Map.of("task", String.join(",", failing.keySet()), "round", "recheck", "ok", false, "skipped", true,
                    "notChecked", true, "summary", "tests could not run: still no pom.xml after all tasks; the QA stage will send this back"));
            return;
        }
        for (Map.Entry<String, Set<String>> e : failing.entrySet()) {
            ctx.checkpointSafeStop();
            List<String> args = e.getValue().isEmpty() ? List.of("test-compile")
                    : List.of("-Dtest=" + String.join(",", e.getValue()), "-Dsurefire.failIfNoSpecifiedTests=false", "test");
            MavenRunner.Result res;
            try {
                res = MavenRunner.run(ctx.config().mavenCommand(), ctx.workspace().root(), args, ctx.config().testTimeout());
            } catch (Exception ex) {
                return;
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("task", e.getKey());
            ev.put("round", "recheck");
            ev.put("ok", res.ok());
            ev.put("tests", List.copyOf(e.getValue()));
            ev.put("total", res.total());
            ev.put("passed", res.total() - res.failed() - res.errors() - res.skipped());
            ev.put("failed", res.failed() + res.errors());
            ev.put("durationMs", res.durationMs());
            ev.put("summary", res.ok() ? "passes now that all tasks are written: " + (res.total() - res.skipped()) + " of " + res.total() + " task tests passed"
                    : String.join("; ", res.failures().stream().limit(5).toList()));
            ctx.event("TASK_CHECK", ev);
        }
    }

    /** Applies a model reply to the workspace and adds it to the stage's merged output. */
    private static void record(StageContext ctx, Task task, LlmResult<ChangeSet> r, List<FileChange> all, List<Decision> decisions,
                               List<String> summaries, Set<String> providers) {
        ctx.workspace().apply(r.value(), null);
        all.addAll(r.value().files());
        if (r.value().decisions() != null) decisions.addAll(r.value().decisions());
        summaries.add(task.id() + ": " + r.value().summary());
        providers.add(r.provider().replaceAll("\\..*$", ""));
    }

    /** Current contents of the given workspace files, as Markdown sections. */
    private static String fileContents(StageContext ctx, List<String> paths) {
        StringBuilder files = new StringBuilder();
        for (String f : paths == null ? List.<String>of() : paths) {
            if (ctx.workspace().exists(f)) files.append("### ").append(f).append("\n```\n").append(ctx.workspace().read(f)).append("\n```\n");
            else files.append("### ").append(f).append(" (new file)\n");
        }
        return files.toString();
    }

    /**
     * Thinking effort for a task: {@code low} for a LOW-risk task, {@code medium} otherwise. Lower effort means fewer
     * thinking tokens, which are billed as output. {@code SDLC_IMPLEMENT_EFFORT=low|medium|high} sets one level for
     * every task; {@code default} leaves it to the model.
     */
    static String taskEffort(Task task) {
        String fixed = effortSetting("SDLC_IMPLEMENT_EFFORT", "sdlc.implement.effort");
        if (fixed != null) return fixed.equals("default") ? null : fixed;
        return "LOW".equalsIgnoreCase(task.risk()) ? "low" : "medium";
    }

    /**
     * Thinking effort for a fix after a failed check: {@code low} by default, since the compiler or test errors and
     * the files they point to are in the prompt. {@code SDLC_FIX_EFFORT=low|medium|high|default} overrides it.
     */
    static String fixEffort() {
        String fixed = effortSetting("SDLC_FIX_EFFORT", "sdlc.fix.effort");
        return fixed == null ? "low" : fixed.equals("default") ? null : fixed;
    }

    private static String effortSetting(String env, String property) {
        String v = System.getProperty(property, System.getenv(env));
        if (v == null || v.isBlank()) return null;
        v = v.strip().toLowerCase(Locale.ROOT);
        if (!List.of("low", "medium", "high", "xhigh", "max", "default").contains(v)) {
            throw new IllegalArgumentException(env + " must be low, medium, high, xhigh, max or default, not " + v);
        }
        return v;
    }

    /**
     * The public contracts ("provides") the other tasks declare, so a task calls classes that do not exist yet, or
     * whose code is not shown, with the planned signatures instead of guessing them.
     */
    static String contractsSection(Task task, List<Task> all) {
        StringBuilder b = new StringBuilder();
        for (Task t : all) {
            if (t.id().equals(task.id()) || t.provides() == null || t.provides().isEmpty()) continue;
            b.append(t.id()).append(" (").append(t.title()).append("):\n");
            for (String p : t.provides()) b.append("- ").append(p).append('\n');
        }
        return b.isEmpty() ? "" : LlmAgents.section("CONTRACTS FROM OTHER TASKS (planned public signatures; call them exactly)", b.toString());
    }

    static final int CONTEXT_MAX_FILES = 20;
    static final int CONTEXT_MAX_CHARS = 150_000;

    /**
     * Existing workspace files a task builds on, so the model calls earlier tasks' classes with their real
     * signatures instead of guessing them from file names. In order: classes the task names in its title,
     * description or acceptance criteria; the production files of the tasks it depends on (direct dependencies
     * first, then theirs); and the project classes its own existing files use. Capped at
     * {@value #CONTEXT_MAX_FILES} files and {@value #CONTEXT_MAX_CHARS} characters.
     *
     * @param task      the task about to run
     * @param all       every task in the plan
     * @param own       paths already shown as the task's own files (excluded)
     * @param workspace every file currently in the workspace
     * @param read      reads a workspace file
     * @return workspace paths to show as read-only context
     */
    static List<String> contextFiles(Task task, List<Task> all, List<String> own, List<String> workspace,
                                     java.util.function.Function<String, String> read) {
        Set<String> present = new HashSet<>(workspace);
        Set<String> out = new LinkedHashSet<>();
        // 1. classes the task mentions by name
        Map<String, String> bySimpleName = new HashMap<>();
        for (String f : workspace) {
            if (f.endsWith(".java") && f.contains("src/main/java/")) bySimpleName.putIfAbsent(f.substring(f.lastIndexOf('/') + 1, f.length() - 5), f);
        }
        String text = String.join("\n", task.title() == null ? "" : task.title(), task.description() == null ? "" : task.description(),
                String.join("\n", task.acceptanceCriteria() == null ? List.of() : task.acceptanceCriteria()));
        java.util.regex.Matcher m = TYPE_NAME.matcher(text);
        while (m.find()) if (bySimpleName.containsKey(m.group(1))) out.add(bySimpleName.get(m.group(1)));
        // 2. production files of the tasks it depends on, breadth-first
        Map<String, Task> byId = new HashMap<>();
        for (Task t : all) byId.put(t.id(), t);
        Deque<String> queue = new ArrayDeque<>(task.dependsOn() == null ? List.of() : task.dependsOn());
        Set<String> visited = new HashSet<>();
        while (!queue.isEmpty()) {
            Task dep = byId.get(queue.poll());
            if (dep == null || !visited.add(dep.id())) continue;
            for (String f : dep.files() == null ? List.<String>of() : dep.files()) {
                if (present.contains(f) && !f.contains("src/test/")) out.add(f);
            }
            if (dep.dependsOn() != null) queue.addAll(dep.dependsOn());
        }
        // 3. project classes the task's existing files already use
        for (String f : own) {
            if (present.contains(f) && f.endsWith(".java")) out.addAll(dependencies(f, read.apply(f), present::contains));
        }
        own.forEach(out::remove);
        List<String> capped = new ArrayList<>();
        int chars = 0;
        for (String f : out) {
            if (capped.size() >= CONTEXT_MAX_FILES) break;
            int len = read.apply(f).length();
            if (chars + len > CONTEXT_MAX_CHARS) continue;
            capped.add(f);
            chars += len;
        }
        return capped;
    }

    /** Simple class names of the test classes a change set writes, for {@code -Dtest=}. */
    static List<String> testClasses(ChangeSet cs) {
        List<String> out = new ArrayList<>();
        for (FileChange f : cs.files()) {
            String p = f.path().replace('\\', '/');
            if (p.contains("src/test/java/") && p.endsWith(".java") && !"DELETE".equalsIgnoreCase(f.action())) {
                String name = p.substring(p.lastIndexOf('/') + 1, p.length() - ".java".length());
                if (name.endsWith("Test") || name.endsWith("Tests") || name.startsWith("Test") || name.endsWith("IT")) out.add(name);
            }
        }
        return out;
    }

    private static final java.util.regex.Pattern SRC_PATH = java.util.regex.Pattern.compile("(src/(?:main|test)/java/[\\w/$.-]+?\\.java)");

    private static final java.util.regex.Pattern FQN = java.util.regex.Pattern.compile("\\b((?:[a-z_][\\w]*\\.){2,}[A-Z][\\w]*)");

    /**
     * Workspace files a failed check points to, capped at ten: files named in compiler errors, failing test classes,
     * and the types the errors refer to (e.g. {@code location: variable p of type a.b.AppProperties}), so the model
     * sees the class that is missing a method instead of guessing its contents.
     */
    static List<String> referencedFiles(StageContext ctx, MavenRunner.Result res) {
        Set<String> out = new LinkedHashSet<>();
        String text = String.join("\n", res.failures()) + "\n" + res.tail();
        java.util.regex.Matcher m = SRC_PATH.matcher(text);
        while (m.find() && out.size() < 10) if (ctx.workspace().exists(m.group(1))) out.add(m.group(1));
        // resources named through the build output (e.g. "file [.../target/classes/schema.sql]") map back to src/
        m = BUILT_RESOURCE.matcher(text);
        while (m.find() && out.size() < 10) {
            String src = (m.group(1) == null ? "src/main/resources/" : "src/test/resources/") + m.group(2);
            if (ctx.workspace().exists(src)) out.add(src);
        }
        m = FQN.matcher(text);
        while (m.find() && out.size() < 10) {
            String rel = m.group(1).replace('.', '/') + ".java";
            for (String root : List.of("src/main/java/", "src/test/java/")) if (ctx.workspace().exists(root + rel)) out.add(root + rel);
        }
        // an error such as "incompatible types" names only the calling file; the cause is often the signature of a
        // class it calls (written by an earlier task), so also show the project classes each failing file uses
        m = COMPILE_ERROR_FILE.matcher(String.join("\n", res.failures()));
        Set<String> broken = new LinkedHashSet<>();
        while (m.find()) broken.add(m.group(1));
        for (String f : broken) {
            if (!ctx.workspace().exists(f)) continue;
            for (String dep : dependencies(f, ctx.workspace().read(f), ctx.workspace()::exists)) {
                if (out.size() >= 16) break;
                out.add(dep);
            }
        }
        return List.copyOf(out);
    }

    private static final java.util.regex.Pattern BUILT_RESOURCE = java.util.regex.Pattern.compile("target/(test-)?classes/([\\w/.-]+\\.(?:sql|properties|ya?ml|xml|json))");
    private static final java.util.regex.Pattern COMPILE_ERROR_FILE = java.util.regex.Pattern.compile("compile error (src/[\\w/$.-]+?\\.java):");
    private static final java.util.regex.Pattern IMPORT = java.util.regex.Pattern.compile("(?m)^import\\s+([\\w.]+)\\s*;");
    private static final java.util.regex.Pattern TYPE_NAME = java.util.regex.Pattern.compile("\\b([A-Z][A-Za-z0-9]+)\\b");

    /**
     * Project classes a Java source file uses: its imports that resolve to workspace files, and same-package classes
     * it mentions by simple name.
     *
     * @param path   the file's workspace path, e.g. {@code src/main/java/a/b/C.java}
     * @param source its content
     * @param exists whether a workspace path exists
     * @return workspace paths of the classes it uses, in order of first mention, without the file itself
     */
    static List<String> dependencies(String path, String source, java.util.function.Predicate<String> exists) {
        Set<String> out = new LinkedHashSet<>();
        java.util.regex.Matcher m = IMPORT.matcher(source);
        while (m.find()) {
            String rel = m.group(1).replace('.', '/') + ".java";
            for (String root : List.of("src/main/java/", "src/test/java/")) if (exists.test(root + rel)) out.add(root + rel);
        }
        int slash = path.lastIndexOf('/');
        String dir = slash < 0 ? "" : path.substring(0, slash + 1);
        String body = source.replaceAll("(?m)^\\s*(import|package)\\s.*$", "");
        m = TYPE_NAME.matcher(body);
        while (m.find()) {
            String sibling = dir + m.group(1) + ".java";
            if (!sibling.equals(path) && exists.test(sibling)) out.add(sibling);
        }
        out.remove(path);
        return List.copyOf(out);
    }

    /**
     * Drops edits to existing files the model was not shown. A model that rewrites a file from memory loses whatever
     * it could not see (methods other code calls), which then breaks the build somewhere else. New files are always
     * allowed; a dropped edit is logged, and if it mattered the next check names the file so it is shown next time.
     */
    private static LlmResult<ChangeSet> onlySeenFiles(StageContext ctx, Task task, LlmResult<ChangeSet> r, List<String> shown) {
        Set<String> seen = new HashSet<>(shown);
        List<FileChange> keep = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (FileChange f : r.value().files()) {
            if (!plausiblePath(f.path())) invalid.add(f.path());
            else if (seen.contains(f.path()) || !ctx.workspace().exists(f.path())) keep.add(f);
            else dropped.add(f.path());
        }
        if (!invalid.isEmpty()) ctx.event("INVALID_PATH_BLOCKED", Map.of("task", task.id(), "files", invalid));
        if (!invalid.isEmpty() && dropped.isEmpty()) {
            ChangeSet cs = new ChangeSet(r.value().summary(), keep, r.value().decisions());
            return new LlmResult<>(cs, r.provider(), r.model(), r.inputTokens(), r.outputTokens(), r.latencyMs());
        }
        if (dropped.isEmpty()) return r;
        ctx.event("UNSEEN_EDIT_BLOCKED", Map.of("task", task.id(), "files", dropped));
        ChangeSet cs = new ChangeSet(r.value().summary(), keep, r.value().decisions());
        return new LlmResult<>(cs, r.provider(), r.model(), r.inputTokens(), r.outputTokens(), r.latencyMs());
    }

    /** Project files live under src/ or docs/, or are known top-level files; anything else (e.g. "x") is a model slip. */
    static boolean plausiblePath(String path) {
        if (path == null || path.isBlank()) return false;
        String p = path.replace('\\', '/');
        return p.startsWith("src/main/") || p.startsWith("src/test/") || p.startsWith("docs/")
                || List.of("pom.xml", "README.md", "CHANGELOG.md", ".gitignore", "mvnw", "mvnw.cmd").contains(p)
                || p.startsWith(".mvn/");
    }

    private static List<String> dedupePaths(List<String> paths) {
        return List.copyOf(new LinkedHashSet<>(paths));
    }

    private static final java.util.regex.Pattern FEEDBACK_PATH = java.util.regex.Pattern.compile(
            "((?:src/(?:main|test)/[\\w/$.-]+?\\.(?:java|sql|properties|ya?ml|xml|json))|pom\\.xml)");
    private static final java.util.regex.Pattern QUALIFIED_TEST = java.util.regex.Pattern.compile(
            "\\b((?:[a-z_][\\w]*\\.)+)([A-Z][\\w$]*)#");
    private static final java.util.regex.Pattern SIMPLE_CLASS = java.util.regex.Pattern.compile("\\b([A-Z][A-Za-z0-9]+)\\b");

    /**
     * Traces feedback back to the plan tasks that caused it: the files named in compiler errors and policy findings,
     * the failing test classes, and the production class each failing test exercises ({@code FooTest} → {@code Foo}).
     * A file several tasks touch is attributed to the last of them, whose version is the one in the workspace.
     *
     * @param tasks    plan tasks in order
     * @param previous the previous implementation
     * @param feedback the feedback text
     * @return task id → the files that point to it; empty if nothing in the feedback maps to a task
     */
    static Map<String, List<String>> affectedTasks(List<Task> tasks, ChangeSet previous, String feedback) {
        Set<String> known = new LinkedHashSet<>();
        for (Task t : tasks) if (t.files() != null) known.addAll(t.files());
        for (FileChange f : previous.files()) known.add(f.path());
        Map<String, String> bySimpleName = new LinkedHashMap<>();
        for (String k : known) if (k.endsWith(".java")) bySimpleName.putIfAbsent(k.substring(k.lastIndexOf('/') + 1, k.length() - 5), k);

        Set<String> hits = new LinkedHashSet<>();
        java.util.regex.Matcher m = FEEDBACK_PATH.matcher(feedback);
        while (m.find()) {
            String p = m.group(1);
            for (String k : known) if (k.equals(p) || k.endsWith("/" + p) || p.endsWith("/" + k) || p.equals(k)) hits.add(k);
        }
        // class names are only trusted in the failure lines: the build output tail is full of framework frames
        int tailAt = feedback.indexOf("build output tail");
        String failureLines = tailAt < 0 ? feedback : feedback.substring(0, tailAt);
        m = QUALIFIED_TEST.matcher(failureLines);
        while (m.find()) {
            String path = "src/test/java/" + m.group(1).replace('.', '/') + m.group(2) + ".java";
            if (known.contains(path)) hits.add(path);
            else if (bySimpleName.containsKey(m.group(2))) hits.add(bySimpleName.get(m.group(2)));
        }
        m = SIMPLE_CLASS.matcher(failureLines);
        while (m.find()) if (bySimpleName.containsKey(m.group(1))) hits.add(bySimpleName.get(m.group(1)));
        // a failing test also points at the class it tests
        for (String h : List.copyOf(hits)) {
            String simple = h.substring(h.lastIndexOf('/') + 1).replaceAll("\\.java$", "");
            String subject = simple.replaceAll("(IntegrationTest|Tests|Test|IT)$", "");
            if (h.contains("src/test/") && !subject.equals(simple) && bySimpleName.containsKey(subject)) hits.add(bySimpleName.get(subject));
        }

        // a file several tasks touch is attributed to the last of them: its version is the one in the workspace
        Map<String, List<String>> byTask = new LinkedHashMap<>();
        for (String h : hits) {
            Task owner = null;
            for (Task t : tasks) if (t.files() != null && t.files().contains(h)) owner = t;
            if (owner != null) byTask.computeIfAbsent(owner.id(), k -> new ArrayList<>()).add(h);
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Task t : tasks) if (byTask.containsKey(t.id())) out.put(t.id(), byTask.get(t.id()));
        return out;
    }

    /** Last write wins per path, preserving first-seen order. */
    private static List<FileChange> dedupe(List<FileChange> changes) {
        LinkedHashMap<String, FileChange> m = new LinkedHashMap<>();
        for (FileChange c : changes) m.put(c.path(), c);
        return List.copyOf(m.values());
    }

    /** Kahn's algorithm over task dependencies (the plan gate already guarantees acyclicity). */
    static List<Task> orderTasks(List<Task> tasks) {
        Map<String, Task> byId = new LinkedHashMap<>();
        tasks.forEach(t -> byId.put(t.id(), t));
        Map<String, Integer> indeg = new LinkedHashMap<>();
        for (Task t : tasks) indeg.put(t.id(), (int) safe(t.dependsOn()).stream().filter(byId::containsKey).count());
        Deque<String> ready = new ArrayDeque<>();
        indeg.forEach((k, v) -> { if (v == 0) ready.add(k); });
        List<Task> out = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            out.add(byId.get(id));
            for (Task t : tasks) {
                if (safe(t.dependsOn()).contains(id) && indeg.merge(t.id(), -1, Integer::sum) == 0) ready.add(t.id());
            }
        }
        if (out.size() != tasks.size()) throw new IllegalStateException("task graph has a cycle");
        return out;
    }

    /**
     * @param l list, may be {@code null}
     * @return the list, or an empty list
     */
    private static List<String> safe(List<String> l) {
        return l == null ? List.of() : l;
    }
}
