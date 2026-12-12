package dev.agentic.shortener.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "shortener")
public record ShortenerProperties(
        @NotBlank String baseUrl,
        @Min(5) @Max(16) int codeLength,
        @Min(32) @Max(8192) int maxUrlLength,
        RateLimit rateLimit) {

    public record RateLimit(@Min(1) int capacity, @Min(1) int refillPerMinute) {}
}
