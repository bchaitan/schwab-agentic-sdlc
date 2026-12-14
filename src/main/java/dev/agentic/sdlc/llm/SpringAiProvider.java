package dev.agentic.sdlc.llm;

import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Model calls through Spring AI: one {@link ChatClient} per call, backed by Spring AI's Anthropic, OpenAI or
 * Google GenAI chat model. The artifact's JSON Schema is set as the model's native structured-output schema
 * ({@code outputSchema}), and the reply is bound to the artifact record by {@link ArtifactOutputConverter}.
 *
 * <p>The orchestrator's own concerns stay outside Spring AI: the {@link LlmGateway} still runs the fallback chain,
 * logs every call to the audit store and counts the model-call budget. This class only maps Spring AI's outcome
 * (finish reason, usage, exceptions) onto the gateway's failure taxonomy: a declined request is REFUSAL, a truncated
 * or unparseable one INVALID_OUTPUT, rate limits and network errors TRANSIENT, other API errors UNAVAILABLE.
 */
public final class SpringAiProvider implements LlmProvider {

    private static final Set<String> REFUSED = Set.of("refusal", "content_filter", "safety", "recitation", "blocklist",
            "prohibited_content", "spii");
    private static final Set<String> TRUNCATED = Set.of("max_tokens", "length", "max_output_tokens");

    private final String provider;
    private final String model;

    /**
     * @param provider {@code claude}, {@code openai} or {@code gemini}
     * @param model    model id, e.g. {@code claude-opus-5-5}
     */
    public SpringAiProvider(String provider, String model) {
        if (!Set.of("claude", "openai", "gemini").contains(provider)) throw new IllegalArgumentException("unknown provider " + provider);
        this.provider = provider;
        this.model = model;
    }

    /** @return {@code <provider>:<model>}, the same names the direct clients use, so audit history stays comparable */
    @Override
    public String name() {
        return provider + ":" + model;
    }

    /**
     * Sends the system and user text through a Spring AI ChatClient and binds the reply to {@code type}.
     *
     * @param req  the request
     * @param type artifact record class
     * @return the typed artifact with the model that answered, token usage and latency
     * @throws LlmException classified as REFUSAL, INVALID_OUTPUT, TRANSIENT or UNAVAILABLE
     */
    @Override
    public <T> LlmResult<T> generate(LlmRequest req, Class<T> type) {
        long start = System.currentTimeMillis();
        String key = ProviderKeys.get(provider)
                .orElseThrow(() -> new LlmException(LlmException.Kind.UNAVAILABLE, "no API key for " + provider));
        ArtifactOutputConverter<T> converter = new ArtifactOutputConverter<>(type);
        // native structured output: the artifact's JSON Schema goes on the chat options, the API enforces it
        ChatModel chatModel = chatModel(key, (int) req.maxTokens(), converter.getJsonSchema(), req.effort());
        // messages are passed as a Prompt, not as template text: artifacts are JSON and full of braces
        Prompt prompt = new Prompt(List.of(new SystemMessage(req.system()), new UserMessage(req.user())));
        ChatResponse response;
        try {
            response = ChatClient.create(chatModel).prompt(prompt).call().chatResponse();
        } catch (RuntimeException e) {
            throw classify(e);
        }
        Generation g = response == null ? null : response.getResult();
        String finish = g == null || g.getMetadata() == null || g.getMetadata().getFinishReason() == null
                ? "" : g.getMetadata().getFinishReason().toLowerCase(Locale.ROOT);
        if (REFUSED.contains(finish)) {
            throw new LlmException(LlmException.Kind.REFUSAL, "model declined the request (finish reason " + finish + ")");
        }
        if (TRUNCATED.contains(finish)) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "output truncated at max_tokens=" + req.maxTokens());
        }
        String text = g == null || g.getOutput() == null ? null : g.getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new LlmException(LlmException.Kind.INVALID_OUTPUT, "empty reply (finish reason " + finish + ")");
        }
        T entity = converter.convert(text);
        ChatResponseMetadata meta = response.getMetadata();
        Usage usage = meta == null ? null : meta.getUsage();
        String servedBy = meta == null || meta.getModel() == null || meta.getModel().isBlank() ? model : meta.getModel();
        return new LlmResult<>(entity, name(), servedBy,
                usage == null || usage.getPromptTokens() == null ? 0 : usage.getPromptTokens(),
                usage == null || usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens(),
                System.currentTimeMillis() - start);
    }

    /**
     * Builds the Spring AI chat model for this provider. Keys come from the console or the environment; base URLs
     * can be redirected (a proxy, or a mock server in tests) the same way as for the direct clients.
     */
    private ChatModel chatModel(String key, int maxTokens, String schema, String effort) {
        Duration timeout = Duration.ofMinutes(10);
        return switch (provider) {
            case "claude" -> {
                AnthropicChatOptions.Builder o = AnthropicChatOptions.builder();
                o.model(model).maxTokens(maxTokens);
                o.outputSchema(schema);
                // the system prompt (instructions plus the stage's shared context, e.g. the design) is the same for
                // every task of a stage: cache it, so later calls pay about a tenth of the input price for it
                o.cacheOptions(org.springframework.ai.anthropic.AnthropicCacheOptions.builder()
                        .strategy(org.springframework.ai.anthropic.AnthropicCacheStrategy.SYSTEM_ONLY).build());
                // keeps the schema set above; lower effort means fewer thinking (output) tokens
                if (effort != null && !effort.isBlank()) o.effort(com.anthropic.models.messages.OutputConfig.Effort.of(effort));
                o.apiKey(key).timeout(timeout).maxRetries(2);
                String base = System.getProperty("sdlc.anthropic.baseUrl", System.getenv("ANTHROPIC_BASE_URL"));
                if (base != null && !base.isBlank()) o.baseUrl(base);
                yield AnthropicChatModel.builder().options(o.build()).build();
            }
            case "openai" -> {
                OpenAiChatOptions.Builder o = OpenAiChatOptions.builder();
                o.model(model).maxTokens(maxTokens);
                o.outputSchema(schema);
                o.apiKey(key).baseUrl(OpenAiProvider.baseUrl()).timeout(timeout).maxRetries(2);
                yield OpenAiChatModel.builder().options(o.build()).build();
            }
            default -> {
                com.google.genai.Client client = com.google.genai.Client.builder()
                        .apiKey(key)
                        .httpOptions(com.google.genai.types.HttpOptions.builder()
                                .baseUrl(GeminiProvider.baseUrl().replaceAll("/v1(beta)?/?$", ""))
                                .timeout((int) timeout.toMillis())
                                .build())
                        .build();
                GoogleGenAiChatOptions.Builder o = GoogleGenAiChatOptions.builder();
                // Gemini counts thinking tokens against maxOutputTokens: allow the model's synchronous maximum
                // (65,536), so long thinking does not truncate the JSON reply
                o.model(model).maxOutputTokens(Math.max(maxTokens, GEMINI_MAX_OUTPUT));
                o.outputSchema(schema);
                // effort maps to Gemini's thinking level (low / medium / high)
                org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel level = geminiThinking(effort);
                if (level != null) o.thinkingLevel(level);
                yield GoogleGenAiChatModel.builder().genAiClient(client).options(o.build()).build();
            }
        };
    }

    /** Largest synchronous Gemini 4 reply, thinking included. */
    static final int GEMINI_MAX_OUTPUT = 65_536;

    /**
     * @param effort run effort (low, medium, high, xhigh, max), or null
     * @return the Gemini thinking level for it, or null to keep the model's default
     */
    static org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel geminiThinking(String effort) {
        if (effort == null || effort.isBlank()) return null;
        return switch (effort.toLowerCase(Locale.ROOT)) {
            case "low" -> org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel.LOW;
            case "medium" -> org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel.MEDIUM;
            default -> org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel.HIGH;
        };
    }

    /** Maps an exception from Spring AI or the vendor SDK underneath it onto the gateway's failure kinds. */
    static LlmException classify(Throwable e) {
        Integer status = null;
        String text = e.getMessage();
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof com.anthropic.errors.AnthropicServiceException a) status = a.statusCode();
            else if (t instanceof com.openai.errors.OpenAIServiceException o) status = o.statusCode();
            else if (t instanceof com.google.genai.errors.ApiException g) status = g.code();
            if (t instanceof com.anthropic.errors.AnthropicIoException || t instanceof com.openai.errors.OpenAIIoException
                    || t instanceof java.io.IOException) {
                return new LlmException(LlmException.Kind.TRANSIENT, "network error: " + t.getMessage(), e);
            }
            if (status != null) { text = t.getMessage(); break; }
        }
        String msg = e.getClass().getSimpleName() + ": " + text;
        if (status == null) {
            // no HTTP status: the call worked but the reply could not be bound to the artifact record
            return new LlmException(LlmException.Kind.INVALID_OUTPUT, "could not parse structured output: " + msg, e);
        }
        if (status == 429 || status == 529 || status >= 500) return new LlmException(LlmException.Kind.TRANSIENT, "API error " + status + ": " + text, e);
        return new LlmException(LlmException.Kind.UNAVAILABLE, "API error " + status + ": " + text, e);
    }
}
