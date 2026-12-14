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
}
