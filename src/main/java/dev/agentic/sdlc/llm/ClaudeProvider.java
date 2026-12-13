package dev.agentic.sdlc.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.InternalServerException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;

import java.time.Duration;
import java.util.Set;

/**
 * Claude via the official Anthropic Java SDK, using structured outputs so every
 * response is schema-valid for the requested artifact record. The SDK already
 * retries transient failures (429/5xx/connection) with backoff; this class maps
 * what is left into the orchestrator's failure taxonomy.
 *
 * <p>On models with safety classifiers that can decline a request ({@code stop_reason: refusal}), the call opts into
 * Anthropic's server-side refusal fallback ({@code fallbacks: "default"}, beta {@code server-side-fallback-2026-07-01}):
 * a declined request is re-served by Anthropic on a model chosen for the refusal category, inside the same call.
 * This is the remedy the refusal message itself recommends to API integrators.
 */
public final class ClaudeProvider implements LlmProvider {

    /** Models that accept the server-side {@code fallbacks} parameter. */
    static final Set<String> SERVER_FALLBACK_MODELS = Set.of(
            "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1");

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
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(model)
                .maxTokens(req.maxTokens())
                .system(req.system())
                .addUserMessage(req.user());
        if (SERVER_FALLBACK_MODELS.contains(model)) {
            b.fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
        }
        StructuredMessageCreateParams<T> params = b.outputConfig(type).build();
        try {
            StructuredMessage<T> response = client.beta().messages().create(params);
            BetaStopReason stop = response.stopReason().orElse(null);
            if (BetaStopReason.REFUSAL.equals(stop)) {
                String detail = response.stopDetails()
                        .map(d -> " (category=" + d.category().map(Object::toString).orElse("unknown")
                                + d.explanation().map(x -> ", " + x).orElse("") + ")")
                        .orElse("");
                throw new LlmException(LlmException.Kind.REFUSAL, "model declined the request" + detail);
            }
            if (BetaStopReason.MAX_TOKENS.equals(stop)) {
                throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "output truncated at max_tokens=" + req.maxTokens());
            }
            T value = response.content().stream()
                    .flatMap(cb -> cb.text().stream())
                    .map(t -> t.text())
                    .findFirst()
                    .orElseThrow(() -> new LlmException(LlmException.Kind.INVALID_OUTPUT, "no structured text block in response"));
            // with a server-side fallback the reply may come from another model; record the one that answered
            String servedBy = response.model().asString();
            return new LlmResult<>(value, name(), servedBy, response.usage().inputTokens(), response.usage().outputTokens(),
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
