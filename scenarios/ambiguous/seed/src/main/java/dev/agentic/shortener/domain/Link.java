package dev.agentic.shortener.domain;

import java.time.Instant;

public record Link(String code, String targetUrl, Instant createdAt) {}
