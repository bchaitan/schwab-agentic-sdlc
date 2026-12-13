package dev.agentic.sdlc.llm;

import dev.agentic.sdlc.store.RunStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** An operator can switch a run's model while it executes; the next call goes to the new model. */
class LlmGatewayTest {

    record Named(String name) implements LlmProvider {
        @SuppressWarnings("unchecked")
        public <T> LlmResult<T> generate(LlmRequest request, Class<T> type) {
            return new LlmResult<>((T) name, name, name.replaceAll("^.*:", ""), 1, 1, 1);
        }
    }

    @Test
    void nextCallUsesTheSwitchedChain(@TempDir Path tmp) throws Exception {
        try (RunStore store = new RunStore(tmp.resolve("runs.db"))) {
            LlmGateway g = new LlmGateway(List.of(new Named("claude:claude-sonnet-5-5")), store, 10);
            LlmRequest req = new LlmRequest("r1", "implement", "s", "u", List.of(), 100);
            assertThat(g.generate(req, String.class).provider()).isEqualTo("claude:claude-sonnet-5-5");

            g.switchTo(List.of(new Named("claude:claude-opus-5-5"), new Named("claude:claude-opus-4-8")));

            assertThat(g.providerNames()).containsExactly("claude:claude-opus-5-5", "claude:claude-opus-4-8");
            assertThat(g.generate(req, String.class).provider()).isEqualTo("claude:claude-opus-5-5");
        }
    }
}
