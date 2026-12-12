package dev.agentic.shortener.domain;

public class AliasConflictException extends RuntimeException {
    public AliasConflictException(String alias) {
        super("Alias '" + alias + "' is already taken");
    }
}
