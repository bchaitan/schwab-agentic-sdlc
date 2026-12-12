package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.model.Artifacts.Decision;

import java.util.List;
import java.util.Map;

/**
 * @param artifact   typed artifact (persisted and hashed)
 * @param decisions  decision records for lineage
 * @param provenance who produced it (provider/model or "deterministic")
 * @param skipped    true if the stage's condition was false (recorded as SKIPPED with reason)
 * @param metadata   extra facts for gates/reports (e.g. changed paths)
 */
public record StageOutput(Object artifact, List<Decision> decisions, String provenance, boolean skipped,
                          Map<String, Object> metadata) {

    public static StageOutput of(Object artifact, List<Decision> decisions, String provenance) {
        return new StageOutput(artifact, decisions == null ? List.of() : decisions, provenance, false, Map.of());
    }

    public static StageOutput skip(String reason) {
        return new StageOutput(Map.of("skipped", reason), List.of(), "deterministic", true, Map.of());
    }

    public StageOutput withMetadata(Map<String, Object> md) {
        return new StageOutput(artifact, decisions, provenance, skipped, md);
    }
}
