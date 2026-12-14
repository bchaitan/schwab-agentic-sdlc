package dev.agentic.sdlc;

import dev.agentic.sdlc.llm.LlmProvider;
import dev.agentic.sdlc.llm.ProviderCatalog;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Provider chains for Claude, Gemini and Copilot, and Copilot's model-name matching and reply cleanup. */
class ProviderChainsTest {

    static {
        // the fixed defaults, whatever Copilot plan the machine running the tests has
        System.setProperty("sdlc.copilot.adapt", "off");
    }

    private static List<String> names(List<LlmProvider> chain) {
        return chain.stream().map(LlmProvider::name).toList();
    }

    @Test
    void geminiChainUsesCurrentModels() {
        assertEquals(List.of("gemini:gemini-4-carbon", "gemini:gemini-4-neon", "gemini:gemini-4-hydrogen"),
                names(ProviderCatalog.chain("gemini", null)));
        assertEquals(List.of("gemini:gemini-4-neon", "gemini:gemini-4-carbon"),
                names(ProviderCatalog.stageChains("gemini").get("implement")));
    }

    @Test
    void copilotChainMixesVendors() {
        assertEquals(List.of("copilot:claude-opus-5.5", "copilot:gpt-6.3-astra", "copilot:claude-sonnet-5.5"),
                names(ProviderCatalog.chain("copilot", null)));
        assertEquals(List.of("copilot:claude-sonnet-5.5", "copilot:gpt-6.3-astra"),
                names(ProviderCatalog.stageChains("copilot").get("implement")));
        assertEquals("copilot:gemini-4-carbon", names(ProviderCatalog.chain("copilot:gemini-4-carbon", null)).get(0));
    }

    @Test
    void claudeChainsUnchanged() {
        assertEquals(List.of("claude:claude-opus-5-5", "claude:claude-sonnet-5-5", "claude:claude-opus-4-8"),
                names(ProviderCatalog.chain("claude", null)));
        assertEquals(List.of("claude:claude-sonnet-5-5", "claude:claude-opus-4-8"),
                names(ProviderCatalog.stageChains("claude").get("implement")));
        assertTrue(ProviderCatalog.stageChains("openai").isEmpty());
    }

    @Test
    void validatesCopilotMode() {
        assertEquals("copilot:claude-opus-5.5", ProviderCatalog.validateMode("copilot:claude-opus-5.5"));
    }
}
