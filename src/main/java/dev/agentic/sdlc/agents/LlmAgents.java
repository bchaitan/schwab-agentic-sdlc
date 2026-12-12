package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.llm.LlmResult;
import dev.agentic.sdlc.model.Artifacts.*;
import dev.agentic.sdlc.util.Json;

import java.util.*;

/** The judgment-heavy agents, backed by the LLM gateway. */
public final class LlmAgents {
    private LlmAgents() {}

    static String section(String title, String body) {
        return "## " + title + "\n" + body + "\n\n";
    }

    static String feedbackSection(StageContext ctx) {
        return ctx.feedback().map(f -> section("FEEDBACK (previous attempt failed or was rejected)", f)).orElse("");
    }

    // ---------------------------------------------------------------- requirements
    public static final class RequirementsAgent implements Agent {
        public String stage() { return PipelineGraph.REQUIREMENTS; }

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
    public static final class ImpactAnalysisAgent implements Agent {
        public String stage() { return PipelineGraph.IMPACT; }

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
    public static final class DesignAgent implements Agent {
        public String stage() { return PipelineGraph.DESIGN; }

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
    public static final class PlannerAgent implements Agent {
        public String stage() { return PipelineGraph.PLAN; }

        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
            Optional<ImpactReport> impact = ctx.upstream(PipelineGraph.IMPACT, ImpactReport.class)
                    .filter(i -> i.impactedModules() != null);
            String user = section("REQUIREMENTS", Json.pretty(spec))
                    + section("DESIGN", Json.pretty(design))
                    + section("IMPACT", impact.map(Json::pretty).orElse("(greenfield: no existing code)"))
                    + feedbackSection(ctx);
            LlmResult<Plan> r = ctx.llm().generate(ctx.request(Prompts.PLAN, user, null, 16000), Plan.class);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider());
        }
    }

    // ---------------------------------------------------------------- docs
    public static final class DocsAgent implements Agent {
        public static final Set<String> WRITE_SCOPE = Set.of("README.md", "CHANGELOG.md", "docs/");

        public String stage() { return PipelineGraph.DOCS; }

        public StageOutput run(StageContext ctx) {
            RequirementSpec spec = ctx.upstream(PipelineGraph.REQUIREMENTS, RequirementSpec.class).orElseThrow();
            DesignDoc design = ctx.upstream(PipelineGraph.DESIGN, DesignDoc.class).orElseThrow();
            ChangeSet impl = ctx.upstream(PipelineGraph.IMPLEMENT, ChangeSet.class).orElseThrow();
            String existing = ctx.workspace().exists("README.md") ? ctx.workspace().read("README.md") : "(no README yet)";
            String user = section("REQUIREMENTS", Json.pretty(spec)) + section("DESIGN", Json.pretty(design))
                    + section("IMPLEMENTATION SUMMARY", impl.summary() + "\nFiles: "
                        + impl.files().stream().map(FileChange::path).toList())
                    + section("CURRENT README.md", existing) + feedbackSection(ctx);
            LlmResult<ChangeSet> r = ctx.llm().generate(ctx.request(Prompts.DOCS, user, null, 32000), ChangeSet.class);
            ctx.checkpointSafeStop();
            ctx.workspace().apply(r.value(), WRITE_SCOPE);
            return StageOutput.of(r.value(), r.value().decisions(), r.provider())
                    .withMetadata(Map.of("changedPaths", r.value().files().stream().map(FileChange::path).toList()));
        }
    }
}
