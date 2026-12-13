package dev.agentic.sdlc.llm;

/** A classified model-call failure. The kind decides what the gateway and orchestrator do next. */
public class LlmException extends RuntimeException {
    /**
     * Failure classes: TRANSIENT (retry), REFUSAL (try the fallback model), INVALID_OUTPUT (retry with feedback),
     * UNAVAILABLE (try the fallback, e.g. bad key or unknown model), BUDGET_EXCEEDED (safe-stop the run).
     */
    public enum Kind { TRANSIENT, REFUSAL, INVALID_OUTPUT, UNAVAILABLE, BUDGET_EXCEEDED }

    private final Kind kind;

    /**
     * @param kind    failure class
     * @param message human-readable detail (never contains API keys)
     * @param cause   underlying exception, may be {@code null}
     */
    public LlmException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * @param kind    failure class
     * @param message human-readable detail
     */
    public LlmException(Kind kind, String message) {
        this(kind, message, null);
    }

    /** @return the failure class */
    public Kind kind() {
        return kind;
    }
}
