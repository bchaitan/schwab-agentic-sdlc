package dev.agentic.shortener.web;

import dev.agentic.shortener.domain.Link;
import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

public final class LinkDtos {
    private LinkDtos() {}

    /**
     * @param customAlias optional vanity code (3-32 of [A-Za-z0-9_-])
     * @param expiresAt   optional ISO-8601 instant after which the link returns 410 Gone
     */
    public record CreateLinkRequest(@NotBlank String url, String customAlias, Instant expiresAt) {}

    public record LinkResponse(String code, String shortUrl, String targetUrl, Instant createdAt, Instant expiresAt) {
        static LinkResponse of(Link link, String baseUrl) {
            return new LinkResponse(link.code(), baseUrl + "/" + link.code(), link.targetUrl(), link.createdAt(), link.expiresAt());
        }
    }
}
