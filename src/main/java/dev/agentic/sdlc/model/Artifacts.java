package dev.agentic.sdlc.model;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

/**
 * Typed artifacts exchanged between stages. Every agent output is one of these
 * records, which makes outputs schema-validated (also used as the Claude
 * structured-output schema), hashable, diffable and gate-checkable.
 */
public final class Artifacts {
    /** Not instantiable: static members only. */
    private Artifacts() {}

    /**
     * How much an open question matters: BLOCKING pauses the run for a human; NON_BLOCKING proceeds on the stated assumption.
     */
    public enum Severity { BLOCKING, NON_BLOCKING }

    /** A recorded choice with its rationale; decisions from every stage form the run's decision lineage. */
    public record Decision(
            @JsonPropertyDescription("Short stable id, e.g. D-REQ-1") String id,
            @JsonPropertyDescription("What was decided") String statement,
            @JsonPropertyDescription("Why") String rationale,
            @JsonPropertyDescription("Alternatives considered and why rejected") List<String> alternatives,
            @JsonPropertyDescription("True if this is an assumption made in lieu of a human answer") boolean assumption,
            @JsonPropertyDescription("Confidence 0.0-1.0") double confidence) {}

    // ---------- requirements ----------
    /**
     * One requirement.
     *
     * @param id       FR-n or NFR-n
     * @param text     the requirement
     * @param priority MoSCoW priority (MUST, SHOULD, COULD, WONT)
     */
    public record Requirement(String id, String text, String priority) {}

    /**
     * An open question found in the request.
     *
     * @param id                 stable id, e.g. AMB-1
     * @param question           what needs answering
     * @param severity           whether the run must pause for it
     * @param proposedAssumption assumption used if it is not answered
     */
    public record Ambiguity(
            String id,
            String question,
            Severity severity,
            @JsonPropertyDescription("Assumption used if the question is not answered (NON_BLOCKING only)") String proposedAssumption) {}

    /**
     * Output of the Requirements Analyst: the request normalized into testable requirements, open questions and acceptance criteria.
     */
    public record RequirementSpec(
            String title,
            @JsonPropertyDescription("Normalized engineering problem statement") String problemStatement,
            @JsonPropertyDescription("GREENFIELD or BROWNFIELD") String changeType,
            List<Requirement> functional,
            List<Requirement> nonFunctional,
            List<Ambiguity> ambiguities,
            List<String> outOfScope,
            List<String> acceptanceCriteria,
            List<Decision> decisions) {}

    // ---------- impact analysis (brownfield) ----------
    /**
     * @param path       workspace path
     * @param reason     why it is affected
     * @param changeType MODIFY or CREATE
     */
    public record ImpactedModule(String path, String reason, String changeType) {}

    /** Output of the Codebase Analyst (brownfield only): affected modules, APIs, data flows and risks. */
    public record ImpactReport(
            List<ImpactedModule> impactedModules,
            List<String> impactedApis,
            List<String> dataFlows,
            List<String> risks,
            List<Decision> decisions) {}

    // ---------- design ----------
    /**
     * @param method      HTTP method
     * @param path        URL path
     * @param description what it does
     */
    public record Endpoint(String method, String path, String description) {}

    /** Output of the Solution Architect: components, endpoints, data model, risks and ADR-style decisions. */
    public record DesignDoc(
            String summary,
            List<String> components,
            List<Endpoint> endpoints,
            List<String> dataModel,
            List<String> risks,
            List<Decision> decisions) {}

    // ---------- plan ----------
    /**
     * One implementation task in the plan.
     *
     * @param id                 T1..Tn
     * @param title              short name
     * @param description        what to build
     * @param dependsOn          ids of tasks that must finish first
     * @param files              files the task owns
     * @param acceptanceCriteria how to tell it is done
     * @param risk               LOW, MEDIUM or HIGH
     * @param provides           the public contract this task creates, one entry per class: its constructor and public
     *                           method signatures, which later tasks call exactly as written
     * @param requirements       ids of the requirements (FR-n, NFR-n) this task implements or tests, for traceability
     */
    public record Task(
            String id,
            String title,
            String description,
            List<String> dependsOn,
            List<String> files,
            List<String> acceptanceCriteria,
            @JsonPropertyDescription("LOW, MEDIUM or HIGH") String risk,
            @JsonPropertyDescription("Public contract this task creates, one entry per class, e.g. "
                    + "\"com.example.repo.ClickRepository: ClickRepository(JdbcTemplate jdbc); void insertClick(long linkId, Instant clickedAt, String referrerHost)\". "
                    + "Empty for tasks that only add tests or configuration files.")
            List<String> provides,
            @JsonPropertyDescription("Ids of the requirements this task implements or tests, from the requirements "
                    + "spec, e.g. [\"FR-2\", \"NFR-1\"]")
            List<String> requirements) {

        /** A task without a declared contract or requirement links (older plans and fixtures). */
        public Task(String id, String title, String description, List<String> dependsOn, List<String> files,
                    List<String> acceptanceCriteria, String risk) {
            this(id, title, description, dependsOn, files, acceptanceCriteria, risk, List.of(), List.of());
        }

        /** A task without requirement links (plans made before traceability was added). */
        public Task(String id, String title, String description, List<String> dependsOn, List<String> files,
                    List<String> acceptanceCriteria, String risk, List<String> provides) {
            this(id, title, description, dependsOn, files, acceptanceCriteria, risk, provides, List.of());
        }
    }

    /** Output of the Delivery Planner: an acyclic set of small tasks. */
    public record Plan(List<Task> tasks, List<Decision> decisions) {}

    // ---------- code / docs changes ----------
    /** One file written by the Implementation or Docs agent. */
    public record FileChange(
            @JsonPropertyDescription("Workspace-relative path") String path,
            @JsonPropertyDescription("CREATE, MODIFY or DELETE") String action,
            @JsonPropertyDescription("Full new file content (empty for DELETE)") String content) {}

    /** Output of the Software Engineer and Technical Writer: the files changed, with a summary and decisions. */
    public record ChangeSet(String summary, List<FileChange> files, List<Decision> decisions) {}

    // ---------- verification ----------
    /** Output of the QA Engineer: the result of running the build and tests on the workspace. */
    public record TestReport(boolean executed, int total, int passed, int failed, int errors, int skipped,
                             List<String> failures, String outputTail, long durationMs) {}

    /**
     * One security finding.
     *
     * @param rule     rule id
     * @param severity LOW, MEDIUM or HIGH
     * @param path     file
     * @param line     line number
     * @param message  what was found
     */
    public record Finding(String rule, String severity, String path, int line, String message) {}

    /** Output of the Security Reviewer: findings plus the list of checks that ran. */
    public record SecurityReport(List<Finding> findings, List<String> checksRun) {}

    // ---------- release ----------
    /**
     * @param item     release check
     * @param ok       whether it passed
     * @param evidence what it was based on
     */
    public record ChecklistItem(String item, boolean ok, String evidence) {}

    /**
     * Output of the Release Manager: the recommendation, overall risk, checklist, open assumptions and diff summary.
     */
    public record ReleaseReport(String recommendation, String overallRisk, List<ChecklistItem> checklist,
                                List<String> openAssumptions, List<String> risks, String diffStat) {}
}
