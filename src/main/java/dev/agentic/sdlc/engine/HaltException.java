package dev.agentic.sdlc.engine;

/** Raised at a safe point when a stop was requested; the stage is rolled back and marked HALTED. */
public class HaltException extends RuntimeException {
    public HaltException(String message) {
        super(message);
    }
}
