package dev.agentic.sdlc.llm;

import java.util.List;

/**
 * One model call.
 *
 * @param fixtureKeys lookup keys for the replay provider, most specific first
 *                    (e.g. {@code implement.rev1.attempt2}, {@code implement})
 */
public record LlmRequest(String runId, String stage, String system, String user, List<String> fixtureKeys, long maxTokens) {}
