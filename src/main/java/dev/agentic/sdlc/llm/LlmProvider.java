package dev.agentic.sdlc.llm;

public interface LlmProvider {
    String name();

    <T> LlmResult<T> generate(LlmRequest request, Class<T> type) throws LlmException;
}
