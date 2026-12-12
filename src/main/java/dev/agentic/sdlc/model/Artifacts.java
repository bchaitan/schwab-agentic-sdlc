package dev.agentic.sdlc.model;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

/**
 * Typed artifacts exchanged between stages. Every agent output is one of these
 * records, which makes outputs schema-validated (also used as the Claude
 * structured-output schema), hashable, diffable and gate-checkable.
 */
public final class Artifacts {
    private Artifacts() {}

    public enum Severity { BLOCKING, NON_BLOCKING }

    public record Decision(
            @JsonPropertyDescription("Short stable id, e.g. D-REQ-1") String id,
            @JsonPropertyDescription("What was decided") String statement,
            @JsonPropertyDescription("Why") String rationale,
            @JsonPropertyDescription("Alternatives considered and why rejected") List<String> alternatives,
            @JsonPropertyDescription("True if this is an assumption made in lieu of a human answer") boolean assumption,
            @JsonPropertyDescription("Confidence 0.0-1.0") double confidence) {}

    // ---------- requirements ----------
    public record Requirement(String id, String text, String priority) {}

    public record Ambiguity(
            String id,
            String question,
            Severity severity,
            @JsonPropertyDescription("Assumption used if the question is not answered (NON_BLOCKING only)") String proposedAssumption) {}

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
    public record ImpactedModule(String path, String reason, String changeType) {}

    public record ImpactReport(
            List<ImpactedModule> impactedModules,
            List<String> impactedApis,
            List<String> dataFlows,
            List<String> risks,
            List<Decision> decisions) {}

    // ---------- design ----------
    public record Endpoint(String method, String path, String description) {}

    public record DesignDoc(
            String summary,
            List<String> components,
            List<Endpoint> endpoints,
            List<String> dataModel,
            List<String> risks,
            List<Decision> decisions) {}

    // ---------- plan ----------
    public record Task(
            String id,
            String title,
            String description,
            List<String> dependsOn,
            List<String> files,
            List<String> acceptanceCriteria,
            @JsonPropertyDescription("LOW, MEDIUM or HIGH") String risk) {}

    public record Plan(List<Task> tasks, List<Decision> decisions) {}

    // ---------- code / docs changes ----------
    public record FileChange(
            @JsonPropertyDescription("Workspace-relative path") String path,
            @JsonPropertyDescription("CREATE, MODIFY or DELETE") String action,
            @JsonPropertyDescription("Full new file content (empty for DELETE)") String content) {}

    public record ChangeSet(String summary, List<FileChange> files, List<Decision> decisions) {}

    // ---------- verification ----------
    public record TestReport(boolean executed, int total, int passed, int failed, int errors, int skipped,
                             List<String> failures, String outputTail, long durationMs) {}

    public record Finding(String rule, String severity, String path, int line, String message) {}

    public record SecurityReport(List<Finding> findings, List<String> checksRun) {}

    // ---------- release ----------
    public record ChecklistItem(String item, boolean ok, String evidence) {}

    public record ReleaseReport(String recommendation, String overallRisk, List<ChecklistItem> checklist,
                                List<String> openAssumptions, List<String> risks, String diffStat) {}
}
