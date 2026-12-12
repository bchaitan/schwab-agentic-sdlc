package dev.agentic.shortener.domain;

import java.time.Instant;

/**
 * @param expiresAt optional; null means the link never expires
 */
public record Link(String code, String targetUrl, Instant createdAt, Instant expiresAt) {

    public Link(String code, String targetUrl, Instant createdAt) {
        this(code, targetUrl, createdAt, null);
    }

    public boolean isExpiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
