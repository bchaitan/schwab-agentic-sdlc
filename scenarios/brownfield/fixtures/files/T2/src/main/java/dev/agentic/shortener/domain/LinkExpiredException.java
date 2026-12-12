package dev.agentic.shortener.domain;

public class LinkExpiredException extends RuntimeException {
    public LinkExpiredException(String code) {
        super("Link '" + code + "' has expired");
    }
}
