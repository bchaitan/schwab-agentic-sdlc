package dev.agentic.sdlc.llm;

import java.util.List;

/**
 * One model call.
 *
 * @param fixtureKeys lookup keys for the replay provider, most specific first
 *                    (e.g. {@code implement.rev1.attempt2}, {@code implement})
 */
public record LlmRequest(String runId, String stage, String system, String user, List<String> fixtureKeys, long maxTokens,
                         String effort) {

    /** A request at the model's default thinking effort. */
    public LlmRequest(String runId, String stage, String system, String user, List<String> fixtureKeys, long maxTokens) {
        this(runId, stage, system, user, fixtureKeys, maxTokens, null);
    }

    /**
     * @param level {@code low}, {@code medium}, {@code high}, or null for the model's default
     * @return this request with that thinking effort (providers that have no effort setting ignore it)
     */
    public LlmRequest withEffort(String level) {
        return new LlmRequest(runId, stage, system, user, fixtureKeys, maxTokens, level);
    }
}
