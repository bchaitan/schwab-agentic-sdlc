package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.llm.LlmResult;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.util.Json;

import java.util.*;

/** The judgment-heavy agents, backed by the LLM gateway. */
public final class LlmAgents {
    /** Not instantiable: static members only. */
    private LlmAgents() {}

    /**
     * @param title section heading
     * @param body  section text
     * @return a Markdown section for the user message
     */
    static String section(String title, String body) {
        return "## " + title + "\n" + body + "\n\n";
    }

    /**
     * @param ctx stage context
     * @return the FEEDBACK section if the previous attempt failed or was rejected, else an empty string
     */
    static String feedbackSection(StageContext ctx) {
        return ctx.feedback().map(f -> section("FEEDBACK (previous attempt failed or was rejected)", f)).orElse("");
    }

    // ---------------------------------------------------------------- requirements
    /**
     * Requirements Analyst. Turns the request into a {@link RequirementSpec}: functional and non-functional requirements,
     * ambiguities (BLOCKING ones pause the run), acceptance criteria and decisions.
     */
    public static final class RequirementsAgent implements Agent {
        /** @return {@code requirements} */
        public String stage() { return PipelineGraph.REQUIREMENTS; }

        /**
         * Sends the request text, any human clarifications, the workspace type and feedback to the model.
         *
         * @param ctx stage context
         * @return the requirement spec
         */
        public StageOutput run(StageContext ctx) {
            String user = section("REQUEST", ctx.requirement())
                    + section("CLARIFICATIONS", ctx.clarifications().isEmpty() ? "(none)" : Json.pretty(ctx.clarifications()))
                    + section("WORKSPACE", ctx.workspace().isEmpty() ? "empty (greenfield)"
                        : "existing codebase with " + ctx.workspace().listFiles().size() + " files (brownfield)")
                    + feedbackSection(ctx);
            LlmResult<RequirementSpec> r = ctx.llm().generate(ctx.request(Prompts.REQUIREMENTS, user, null, 16000), RequirementSpec.class);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider());
        }
    }

    // ---------------------------------------------------------------- impact
    /**
     * Codebase Analyst (brownfield). Combines a deterministic {@link RepoMap} with keyword matching and asks the model
     * which modules, APIs and data flows the change affects. Skips itself on an empty workspace.
     */
    public static final class ImpactAnalysisAgent implements Agent {
        /** @return {@code impact_analysis} */
        public String stage() { return PipelineGraph.IMPACT; }

        /**
         * @param ctx stage context
         * @return the impact report, or a skip marker for greenfield runs
         */
        public StageOutput run(StageContext ctx) {
            RepoMap map = RepoMap.build(ctx.workspace());
            if (map.isEmpty()) return StageOutput.skip("greenfield: workspace has no source code to analyze");
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            Set<String> keywords = new TreeSet<>();
            for (Requirement fr : spec.functional()) {
                for (String w : fr.text().split("[^A-Za-z]+")) if (w.length() >= 4) keywords.add(w.toLowerCase(Locale.ROOT));
            }
            Map<String, String> candidates = map.candidates(keywords);
            String user = section("REQUIREMENTS", Json.pretty(spec))
                    + section("REPO MAP", map.render())
                    + section("KEYWORD CANDIDATES", Json.pretty(candidates))
                    + feedbackSection(ctx);
            LlmResult<ImpactReport> r = ctx.llm().generate(ctx.request(Prompts.IMPACT, user, null, 16000), ImpactReport.class);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider())
                    .withMetadata(Map.of("repoMapClasses", map.classes().size(), "candidates", candidates.keySet()));
        }
    }

    // ---------------------------------------------------------------- design
    /**
     * Solution Architect. Designs components, endpoints and the data model from the requirements and any existing code.
     */
    public static final class DesignAgent implements Agent {
        /** @return {@code design} */
        public String stage() { return PipelineGraph.DESIGN; }

        /**
         * @param ctx stage context
         * @return the design document
         */
        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            RepoMap map = RepoMap.build(ctx.workspace());
            String user = section("REQUIREMENTS", Json.pretty(spec))
                    + section("EXISTING CODE", map.isEmpty() ? "(none: greenfield)" : map.render())
                    + feedbackSection(ctx);
            LlmResult<DesignDoc> r = ctx.llm().generate(ctx.request(Prompts.DESIGN, user, null, 16000), DesignDoc.class);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider());
        }
    }

    // ---------------------------------------------------------------- plan
    /** Delivery Planner. Breaks the design into small ordered tasks with owned files, dependencies and risk. */
    public static final class PlannerAgent implements Agent {
        /** @return {@code plan} */
        public String stage() { return PipelineGraph.PLAN; }

        /**
         * @param ctx stage context
         * @return the task plan
         */
        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
            Optional<ImpactReport> impact = ctx.upstream(PipelineGraph.IMPACT, ImpactReport.class)
                    .filter(i -> i.impactedModules() != null);
            String user = section("REQUIREMENTS", Json.pretty(spec))
                    + section("DESIGN", Json.pretty(design))
                    + section("IMPACT", impact.map(Json::pretty).orElse("(greenfield: no existing code)"))
                    + feedbackSection(ctx);
            // an empty plan is treated like an invalid reply: logged with what the model returned, then the next model is tried
            LlmResult<Plan> r = ctx.llm().generate(ctx.request(Prompts.PLAN, user, null, 32000), Plan.class,
                    p -> p.tasks() == null || p.tasks().isEmpty() ? "plan has no tasks" : null);
            Plan plan = ensurePom(ctx, r.value());
            traceability(ctx, spec, plan);
            return StageOutput.of(plan, plan.decisions(), r.provider());
        }

        /**
         * Records which requirements the plan covers, so a requirement no task builds is visible in the audit log
         * (and in TRACEABILITY.md) before any code is written.
         */
        static void traceability(StageContext ctx, RequirementSpec spec, Plan plan) {
            List<String> ids = new ArrayList<>();
            if (spec.functional() != null) spec.functional().forEach(q -> ids.add(q.id()));
            if (spec.nonFunctional() != null) spec.nonFunctional().forEach(q -> ids.add(q.id()));
            Map<String, List<String>> links = dev.agentic.sdlc.report.Traceability.links(plan);
            List<String> uncovered = ids.stream().filter(id -> !links.containsKey(id)).toList();
            ctx.event("PLAN_TRACEABILITY", Map.of("requirements", ids.size(), "covered", ids.size() - uncovered.size(),
                    "uncovered", uncovered));
        }

        /**
         * A new project needs a build file before anything can compile or be tested. When the workspace has no
         * pom.xml and no task owns one, pom.xml is added to the first task's files ({@code PLAN_ADJUSTED} event).
         *
         * @param ctx  stage context
         * @param plan the planner's plan
         * @return the plan, with pom.xml owned by the first task if it was missing
         */
        static Plan ensurePom(StageContext ctx, Plan plan) {
            if (ctx.workspace().exists("pom.xml")) return plan;
            boolean owned = plan.tasks().stream().anyMatch(t -> t.files() != null && t.files().contains("pom.xml"));
            if (owned) return plan;
            List<Task> tasks = new ArrayList<>(plan.tasks());
            Task t1 = tasks.get(0);
            List<String> files = new ArrayList<>();
            files.add("pom.xml");
            if (t1.files() != null) files.addAll(t1.files());
            tasks.set(0, new Task(t1.id(), t1.title(), t1.description() + " Create pom.xml (the Maven build) first.", t1.dependsOn(),
                    files, t1.acceptanceCriteria(), t1.risk(), t1.provides(), t1.requirements()));
            ctx.event("PLAN_ADJUSTED", Map.of("task", t1.id(), "added", "pom.xml",
                    "reason", "the workspace has no pom.xml and no task created one"));
            return new Plan(tasks, plan.decisions());
        }
    }

    // ---------------------------------------------------------------- docs
    /**
     * Technical Writer. Updates README.md, CHANGELOG.md and docs/ for the implemented change; it cannot write anywhere else.
     */
    public static final class DocsAgent implements Agent {
        /** Paths the docs agent may write (exact files or directory prefixes). */
        public static final Set<String> WRITE_SCOPE = Set.of("README.md", "CHANGELOG.md", "docs/");

        /** @return {@code docs} */
        public String stage() { return PipelineGraph.DOCS; }

        /**
         * The files the README's build, run and database sections must match: pom.xml, the main application
         * configuration files (every profile), and the names of the schema migrations.
         */
        static String configuration(StageContext ctx) {
            StringBuilder b = new StringBuilder();
            List<String> files = ctx.workspace().listFiles();
            for (String f : files) {
                boolean config = f.equals("pom.xml")
                        || (f.startsWith("src/main/resources/application") && (f.endsWith(".yml") || f.endsWith(".yaml") || f.endsWith(".properties")));
                if (config) b.append("--- ").append(f).append('\n').append(ctx.workspace().read(f)).append("\n\n");
            }
            List<String> schema = files.stream().filter(f -> f.startsWith("src/main/resources/db/migration/") || f.endsWith("schema.sql")).toList();
            b.append("Schema files: ").append(schema.isEmpty() ? "(none)" : String.join(", ", schema)).append('\n');
            return b.toString();
        }

        /**
         * Generates the documentation and writes it to the workspace within {@link #WRITE_SCOPE}.
         *
         * @param ctx stage context
         * @return the docs change set
         */
        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
            ChangeSet impl = ctx.upstream(PipelineGraph.IMPLEMENT, ChangeSet.class).orElseThrow();
            String existing = ctx.workspace().exists("README.md") ? ctx.workspace().read("README.md") : "(no README yet)";
            String user = section("REQUIREMENTS", Json.pretty(spec)) + section("DESIGN", Json.pretty(design))
                    + section("IMPLEMENTATION SUMMARY", impl.summary() + "\nFiles: "
                        + impl.files().stream().map(FileChange::path).toList())
                    + section("CONFIGURATION (build file, application configuration and schema migrations, as built)", configuration(ctx))
                    + section("CURRENT README.md", existing) + feedbackSection(ctx);
            LlmResult<ChangeSet> r = ctx.llm().generate(ctx.request(Prompts.DOCS, user, null, 32000), ChangeSet.class);
            ctx.checkpointSafeStop();
            ctx.workspace().apply(r.value(), WRITE_SCOPE);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider())
                    .withMetadata(Map.of("changedPaths", r.value().files().stream().map(FileChange::path).toList()));
        }
    }
}
