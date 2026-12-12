package dev.agentic.sdlc.llm;

public class LlmException extends RuntimeException {
    public enum Kind { TRANSIENT, REFUSAL, INVALID_OUTPUT, UNAVAILABLE, BUDGET_EXCEEDED }

    private final Kind kind;

    public LlmException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public LlmException(Kind kind, String message) {
        this(kind, message, null);
    }

    public Kind kind() {
        return kind;
    }
}
