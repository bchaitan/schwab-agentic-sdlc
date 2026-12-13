package dev.agentic.sdlc.llm;

import dev.agentic.sdlc.store.RunStore;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single choke point for model calls: provider fallback chain, per-run call
 * budget, and audit logging of every call (provider, model, tokens, latency,
 * outcome). Agents never talk to a provider directly.
 */
public final class LlmGateway {

    /** Replaced as a whole by {@link #switchTo}; each call reads it once, so a call in flight finishes on its own chain. */
    private volatile List<LlmProvider> chain;
    private final RunStore store;
    private final int maxCallsPerRun;
    private final AtomicInteger calls = new AtomicInteger();

    /**
     * @param chain          providers in fallback order (primary first); must not be empty
     * @param store          run store used to log every call and fallback
     * @param maxCallsPerRun call budget; exceeding it fails with BUDGET_EXCEEDED
     */
    public LlmGateway(List<LlmProvider> chain, RunStore store, int maxCallsPerRun) {
        if (chain.isEmpty()) throw new IllegalArgumentException("at least one provider required");
        this.chain = List.copyOf(chain);
        this.store = store;
        this.maxCallsPerRun = maxCallsPerRun;
    }

    /**
     * Swaps the provider chain (an operator switching model mid-run). Calls already in flight finish on the old
     * chain; the next call uses the new one.
     *
     * @param newChain providers in fallback order; must not be empty
     */
    public void switchTo(List<LlmProvider> newChain) {
        if (newChain.isEmpty()) throw new IllegalArgumentException("at least one provider required");
        this.chain = List.copyOf(newChain);
    }

    /** @return the names of the providers in the chain, in order */
    public List<String> providerNames() {
        return chain.stream().map(LlmProvider::name).toList();
    }

    /**
     * Sends the request to each provider in turn until one succeeds. Every attempt is logged with provider,
     * tokens, latency and outcome; a success after a failure also records {@code LLM_FALLBACK_USED}.
     *
     * @param req  the request
     * @param type artifact record the reply must parse into
     * @param <T>  artifact type
     * @return the first successful result
     * @throws LlmException the last provider's failure if all fail, or BUDGET_EXCEEDED
     */
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        if (calls.incrementAndGet() > maxCallsPerRun) {
            throw new LlmException(LlmException.Kind.BUDGET_EXCEEDED, "LLM call budget of " + maxCallsPerRun + " exhausted");
        }
        LlmException last = null;
        List<LlmProvider> chain = this.chain;
        for (int i = 0; i < chain.size(); i++) {
            LlmProvider p = chain.get(i);
            long start = System.currentTimeMillis();
            try {
                LlmResult<T> r = p.generate(req, type);
                store.llmCall(req.runId(), req.stage(), r.provider(), r.model(), r.inputTokens(), r.outputTokens(), r.latencyMs(), "OK");
                if (i > 0) {
                    store.event(req.runId(), "LLM_FALLBACK_USED", req.stage(),
                            Map.of("servedBy", r.provider(), "primaryError", String.valueOf(last == null ? "" : last.getMessage())));
                } else if (r.model() != null && !r.provider().startsWith("fixture") && !r.provider().endsWith(":" + r.model())) {
                    // the provider's own server-side fallback answered with a different model (e.g. after a refusal)
                    store.event(req.runId(), "LLM_FALLBACK_USED", req.stage(),
                            Map.of("servedBy", r.provider().replaceAll(":.*$", "") + ":" + r.model(),
                                    "primaryError", r.provider() + " declined; re-served by the provider's server-side fallback"));
                }
                return r;
            } catch (LlmException e) {
                last = e;
                store.llmCall(req.runId(), req.stage(), p.name(), null, 0, 0, System.currentTimeMillis() - start, e.kind().name());
                store.event(req.runId(), "LLM_CALL_FAILED", req.stage(),
                        Map.of("provider", p.name(), "kind", e.kind().name(), "message", String.valueOf(e.getMessage())));
            }
        }
        throw last;
    }
}
