package dev.agentic.sdlc.llm;

/**
 * One AI model behind a uniform contract. Implementations turn a prompt into a typed artifact record
 * and map provider-specific failures (refusals, truncation, auth, rate limits) to {@link LlmException.Kind}.
 */
public interface LlmProvider {
    /**
     * Stable label used in logs, provenance and reports, e.g. {@code claude:claude-opus-5-5}.
     *
     * @return provider and model label
     */
    String name();

    /**
     * Sends one request and parses the reply into {@code type}.
     *
     * @param request prompt, stage and budget for the call
     * @param type    artifact record the reply must deserialize into
     * @param <T>     artifact type
     * @return the typed value plus provider, model, token and latency details
     * @throws LlmException classified failure (transient, refusal, invalid output, unavailable)
     */
    <T> LlmResult<T> generate(LlmRequest request, Class<T> type) throws LlmException;
}
