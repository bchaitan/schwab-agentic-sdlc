package dev.agentic.sdlc.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** Copilot's model-name matching, reply cleanup and failure classification (no Copilot CLI needed). */
class CopilotProviderTest {

    @Test
    void matchesModelNamesIgnoringPunctuation() {
        List<String> offered = List.of("claude-sonnet-5.5", "gpt-6.3-astra");
        assertEquals(Optional.of("claude-sonnet-5.5"), CopilotProvider.resolve("claude-sonnet-5-5", offered));
        assertEquals(Optional.of("gpt-6.3-astra"), CopilotProvider.resolve("gpt-6.3-astra", offered));
        assertTrue(CopilotProvider.resolve("claude-opus-5.5", offered).isEmpty());
    }

    @Test
    void stripsFencesAndProse() {
        assertEquals("{\"a\":1}", CopilotProvider.stripFences("```json\n{\"a\":1}\n```"));
        assertEquals("{\"a\":{\"b\":2}}", CopilotProvider.stripFences("Here it is: {\"a\":{\"b\":2}} done"));
    }

    @Test
    void classifiesFailures() {
        assertEquals(LlmException.Kind.TRANSIENT, CopilotProvider.classify(new RuntimeException("HTTP 429 rate limit")).kind());
        assertEquals(LlmException.Kind.UNAVAILABLE, CopilotProvider.classify(new RuntimeException("premium request quota exceeded")).kind());
    }

    /** The plan from a real run: no Claude Opus 5.5 and no GPT-6.3 Astra. */
    private static final List<String> PLAN = List.of("auto", "claude-sonnet-5.5", "claude-sonnet-5", "claude-haiku-5.5",
            "claude-haiku-4.5", "gpt-6.1-terra", "gpt-6-luna", "gpt-5.6-luna", "gpt-5.3-codex", "mai-code-2",
            "gemini-4-hydrogen", "gemini-3.8-flash", "grok-4.7", "grok-4.6", "kimi-k3");

    @Test
    void adaptsChainToOfferedModelsWithBackupFromAnotherVendor() {
        assertEquals(List.of("claude-sonnet-5.5", "gpt-6.1-terra", "claude-sonnet-5"),
                CopilotProvider.adaptChain(null, CopilotProvider.PREFERRED, PLAN, 3));
        assertEquals(List.of("claude-sonnet-5.5", "gpt-6.1-terra"),
                CopilotProvider.adaptChain(null, CopilotProvider.PREFERRED_IMPLEMENT, PLAN, 2));
    }

    @Test
    void keepsRequestedModelFirstAndMatchesLooseNames() {
        assertEquals(List.of("grok-4.7", "claude-sonnet-5.5", "gpt-6.1-terra"),
                CopilotProvider.adaptChain("grok-4-7", CopilotProvider.PREFERRED, PLAN, 3));
        // a requested model the plan lacks is skipped, not tried
        assertEquals("claude-sonnet-5.5", CopilotProvider.adaptChain("claude-opus-5.5", CopilotProvider.PREFERRED, PLAN, 3).get(0));
        assertEquals(List.of(), CopilotProvider.adaptChain(null, CopilotProvider.PREFERRED, List.of("kimi-k3"), 3));
    }
}
