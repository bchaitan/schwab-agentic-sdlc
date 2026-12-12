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

    private final List<LlmProvider> chain;
    private final RunStore store;
    private final int maxCallsPerRun;
    private final AtomicInteger calls = new AtomicInteger();

    public LlmGateway(List<LlmProvider> chain, RunStore store, int maxCallsPerRun) {
        if (chain.isEmpty()) throw new IllegalArgumentException("at least one provider required");
        this.chain = List.copyOf(chain);
        this.store = store;
        this.maxCallsPerRun = maxCallsPerRun;
    }

    public List<String> providerNames() {
        return chain.stream().map(LlmProvider::name).toList();
    }

    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        if (calls.incrementAndGet() > maxCallsPerRun) {
            throw new LlmException(LlmException.Kind.BUDGET_EXCEEDED, "LLM call budget of " + maxCallsPerRun + " exhausted");
        }
        LlmException last = null;
        for (int i = 0; i < chain.size(); i++) {
            LlmProvider p = chain.get(i);
            long start = System.currentTimeMillis();
            try {
                LlmResult<T> r = p.generate(req, type);
                store.llmCall(req.runId(), req.stage(), r.provider(), r.model(), r.inputTokens(), r.outputTokens(), r.latencyMs(), "OK");
                if (i > 0) {
                    store.event(req.runId(), "LLM_FALLBACK_USED", req.stage(),
                            Map.of("servedBy", r.provider(), "primaryError", String.valueOf(last == null ? "" : last.getMessage())));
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
