package dev.agentic.shortener.domain;

/** Raised when no free code could be generated within the retry budget. */
public class CodeSpaceExhaustedException extends RuntimeException {
    public CodeSpaceExhaustedException(int attempts) {
        super("Could not allocate a unique short code after " + attempts + " attempts");
    }
}
