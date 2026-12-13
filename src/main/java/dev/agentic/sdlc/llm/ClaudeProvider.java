package dev.agentic.sdlc.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.InternalServerException;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.StructuredMessage;
import com.anthropic.models.messages.StructuredMessageCreateParams;

import java.time.Duration;

/**
 * Claude via the official Anthropic Java SDK, using structured outputs so every
 * response is schema-valid for the requested artifact record. The SDK already
 * retries transient failures (429/5xx/connection) with backoff; this class maps
 * what is left into the orchestrator's failure taxonomy.
 */
public final class ClaudeProvider implements LlmProvider {

    private final AnthropicClient client;
    private final String model;

    /**
     * Builds an Anthropic client from the environment; a key entered in the web console takes precedence.
     *
     * @param model Claude model id, e.g. {@code claude-opus-5-5}
     */
    public ClaudeProvider(String model) {
        this.model = model;
        AnthropicOkHttpClient.Builder b = AnthropicOkHttpClient.builder()
                .fromEnv()
                .timeout(Duration.ofMinutes(10))
                .maxRetries(2);
        // a key entered in the web console (held in memory only) wins over the environment
        if (ProviderKeys.source("claude") == ProviderKeys.Source.SESSION) {
            b.apiKey(ProviderKeys.get("claude").orElseThrow());
        }
        this.client = b.build();
    }

    /**
     * @return true if a Claude key (console or {@code ANTHROPIC_API_KEY}) or {@code ANTHROPIC_AUTH_TOKEN} is available
     */
    public static boolean credentialsPresent() {
        String token = System.getenv("ANTHROPIC_AUTH_TOKEN");
        return ProviderKeys.present("claude") || (token != null && !token.isBlank());
    }

    /** @return {@code claude:<model>} */
    @Override
    public String name() {
        return "claude:" + model;
    }

    /**
     * Calls the Messages API with structured outputs, so the reply is schema-valid for {@code type}.
     * A {@code refusal} stop reason maps to REFUSAL (with the classifier category), {@code max_tokens} to INVALID_OUTPUT,
     * rate limits, server and network errors to TRANSIENT, and other API errors to UNAVAILABLE.
     */
    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        long start = System.currentTimeMillis();
        StructuredMessageCreateParams<T> params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(req.maxTokens())
                .system(req.system())
                .addUserMessage(req.user())
                .outputConfig(type)
                .build();
        try {
            StructuredMessage<T> response = client.messages().create(params);
            StopReason stop = response.stopReason().orElse(null);
            if (StopReason.REFUSAL.equals(stop)) {
                String detail = response.stopDetails()
                        .map(d -> " (category=" + d.category().map(Object::toString).orElse("unknown")
                                + d.explanation().map(x -> ", " + x).orElse("") + ")")
                        .orElse("");
                throw new LlmException(LlmException.Kind.REFUSAL, "model declined the request" + detail);
            }
            if (StopReason.MAX_TOKENS.equals(stop)) {
                throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "output truncated at max_tokens=" + req.maxTokens());
            }
            T value = response.content().stream()
                    .flatMap(cb -> cb.text().stream())
                    .map(t -> t.text())
                    .findFirst()
                    .orElseThrow(() -> new LlmException(LlmException.Kind.INVALID_OUTPUT, "no structured text block in response"));
            return new LlmResult<>(value, name(), model, response.usage().inputTokens(), response.usage().outputTokens(),
                    System.currentTimeMillis() - start);
        } catch (RateLimitException | InternalServerException | AnthropicIoException e) {
            throw new LlmException(LlmException.Kind.TRANSIENT, e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        } catch (AnthropicServiceException e) {
            throw new LlmException(LlmException.Kind.UNAVAILABLE, "API error " + e.statusCode() + ": " + e.getMessage(), e);
        } catch (LlmException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "could not parse structured output: " + e.getMessage(), e);
        }
    }
}
