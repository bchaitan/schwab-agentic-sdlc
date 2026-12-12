package dev.agentic.sdlc.llm;

/** A typed model output plus provenance (which provider/model actually produced it). */
public record LlmResult<T>(T value, String provider, String model, long inputTokens, long outputTokens, long latencyMs) {}
