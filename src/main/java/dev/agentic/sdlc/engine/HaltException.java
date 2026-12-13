package dev.agentic.sdlc.engine;

/** Raised at a safe point when a stop was requested; the stage is rolled back and marked HALTED. */
public class HaltException extends RuntimeException {
    /** @param message why the stage stopped (shown in the audit log) */
    public HaltException(String message) {
        super(message);
    }
}
