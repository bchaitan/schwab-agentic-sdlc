package dev.agentic.shortener.domain;

import java.time.Instant;

public record ClickEvent(String code, Instant at, String referrer) {}
