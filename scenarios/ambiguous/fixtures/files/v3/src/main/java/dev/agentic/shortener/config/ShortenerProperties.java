package dev.agentic.shortener.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "shortener")
public record ShortenerProperties(
        @NotBlank String baseUrl,
        @Min(5) @Max(16) int codeLength,
        @Min(32) @Max(8192) int maxUrlLength,
        @NotNull @Valid RateLimit rateLimit,
        @NotNull @Valid Analytics analytics,
        @Min(0) int linkCacheSize) {

    public record RateLimit(@Min(1) int capacity, @Min(1) int refillPerMinute) {}

    /**
     * @param queueCapacity  bounded in-memory buffer for click events awaiting persistence
     * @param flushBatchSize max events written per flush
     */
    public record Analytics(@Min(1) int queueCapacity, @Min(1) int flushBatchSize) {}
}
