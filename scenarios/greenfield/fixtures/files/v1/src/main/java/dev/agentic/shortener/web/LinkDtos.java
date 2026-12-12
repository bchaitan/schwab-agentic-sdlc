package dev.agentic.shortener.web;

import dev.agentic.shortener.domain.Link;
import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

public final class LinkDtos {
    private LinkDtos() {}

    public record CreateLinkRequest(@NotBlank String url) {}

    public record LinkResponse(String code, String shortUrl, String targetUrl, Instant createdAt) {
        static LinkResponse of(Link link, String baseUrl) {
            return new LinkResponse(link.code(), baseUrl + "/" + link.code(), link.targetUrl(), link.createdAt());
        }
    }
}
