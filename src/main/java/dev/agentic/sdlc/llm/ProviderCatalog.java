package dev.agentic.sdlc.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.stream.StreamSupport;

/**
 * The LLM providers the agents can run on. A run's mode names the provider and,
 * optionally, the model: {@code claude}, {@code openai:gpt-6.2-sol}, {@code gemini}.
 * Each provider gets a primary model and a cheaper fallback model in the gateway chain.
 */
public final class ProviderCatalog {

    /**
     * Static description of a provider.
     *
     * @param id              provider id used in run modes
     * @param label           display name
     * @param vendor          company name
     * @param defaultModel    primary model
     * @param fallbackModel   second model in the chain
     * @param suggestedModels models offered in the console
     * @param envVars         environment variables checked for the key
     * @param keyUrl          where to create a key
     */
    public record Info(String id, String label, String vendor, String defaultModel, String fallbackModel,
                       List<String> suggestedModels, List<String> envVars, String keyUrl) {}

    public static final List<Info> PROVIDERS = List.of(
            new Info("claude", "Anthropic Claude", "Anthropic", "claude-opus-5-5", "claude-sonnet-5-5",
                    List.of("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-2"),
                    ProviderKeys.envVars("claude"), "https://console.anthropic.com/settings/keys"),
            new Info("openai", "OpenAI GPT", "OpenAI", "gpt-6.3-astra", "gpt-6-luna",
                    List.of("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna"),
                    ProviderKeys.envVars("openai"), "https://platform.openai.com/api-keys"),
            new Info("gemini", "Google Gemini", "Google", "gemini-4-carbon", "gemini-4-neon",
                    List.of("gemini-4-carbon", "gemini-4-neon", "gemini-4-hydrogen"),
                    ProviderKeys.envVars("gemini"), "https://aistudio.google.com/apikey"),
            new Info("copilot", "GitHub Copilot", "GitHub", "claude-opus-5.5", "gpt-6.3-astra",
                    List.of("claude-opus-5.5", "gpt-6.3-astra", "claude-sonnet-5.5", "gemini-4-carbon"),
                    ProviderKeys.envVars("copilot"), "https://docs.github.com/en/copilot/how-tos/set-up/install-copilot-cli"));

    /**
     * Last model in each provider's chain, tried only after the primary and fallback models both decline or fail.
     * Gemini's is its cheapest current model; Copilot's is a model from another vendor, so a refusal or outage of one
     * vendor does not stop the run.
     */
    static final Map<String, String> LAST_RESORT = Map.of(
            "claude", "claude-opus-4-8",
            "gemini", "gemini-4-hydrogen",
            "copilot", "claude-sonnet-5.5");

    /**
     * Implementation-stage chain per provider (one call per task, the bulk of a run's tokens): a faster, cheaper model
     * that handles the code tasks, then the provider's strongest model.
     */
    static final Map<String, List<String>> IMPLEMENT_MODELS = Map.of(
            "claude", List.of("claude-sonnet-5-5", "claude-opus-4-8"),
            "gemini", List.of("gemini-4-neon", "gemini-4-carbon"),
            "copilot", List.of("claude-sonnet-5.5", "gpt-6.3-astra"));

    /**
     * Providers left out of the console's provider list because they have not been tested end to end. They still
     * work from the command line ({@code run --mode openai}). {@code -Dsdlc.console.openai=on} shows OpenAI again.
     */
    static final Set<String> CONSOLE_HIDDEN = Set.of("openai");

    /**
     * @param id provider id
     * @return whether the console offers this provider
     */
    static boolean inConsole(String id) {
        return !CONSOLE_HIDDEN.contains(id) || "on".equals(System.getProperty("sdlc.console." + id));
    }

    /** Not instantiable: static members only. */
    private ProviderCatalog() {}

    /**
     * @param id provider id
     * @return its description
     * @throws IllegalArgumentException for an unknown provider
     */
    public static Info info(String id) {
        return PROVIDERS.stream().filter(p -> p.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown provider " + id));
    }

    /** Provider part of a mode string ({@code openai:gpt-x} -> {@code openai}). */
    public static String providerOf(String mode) {
        int i = mode.indexOf(':');
        return i < 0 ? mode : mode.substring(0, i);
    }

    /**
     * @param mode run mode
     * @return true if the mode calls a real model
     */
    public static boolean isLive(String mode) {
        String p = providerOf(mode);
        return PROVIDERS.stream().anyMatch(x -> x.id().equals(p)) || p.equals("hybrid");
    }

    /** Validates a mode string; returns it normalized. */
    public static String validateMode(String mode) {
        if (mode == null || mode.isBlank()) throw new IllegalArgumentException("mode is required");
        String p = providerOf(mode);
        if (p.equals("fixture") || p.equals("hybrid")) return p;
        info(p);
        int i = mode.indexOf(':');
        if (i >= 0) {
            String model = mode.substring(i + 1).strip();
            if (!model.matches("[A-Za-z0-9._\\-/]{1,100}")) throw new IllegalArgumentException("bad model name");
            return model.isEmpty() ? p : p + ":" + model;
        }
        return p;
    }

    /**
     * @param mode run mode or provider id
     * @return true if the mode can run now (replay always can)
     */
    public static boolean keyPresent(String mode) {
        String p = providerOf(mode);
        if (p.equals("fixture")) return true;
        if (p.equals("claude") || p.equals("hybrid")) return ClaudeProvider.credentialsPresent();
        if (p.equals("copilot")) return CopilotProvider.available();
        return ProviderKeys.present(p);
    }

    /** @return true if at least one live provider has a key */
    public static boolean anyLive() {
        return PROVIDERS.stream().anyMatch(p -> keyPresent(p.id()));
    }

    /** The gateway chain for a run mode. */
    public static List<LlmProvider> chain(String mode, Path fixtures) {
        String p = providerOf(mode);
        if (p.equals("fixture")) return List.of(new FixtureProvider(fixtures));
        if (p.equals("hybrid")) return List.of(create("claude", "claude-opus-5-5"), new FixtureProvider(fixtures));
        Info info = info(p);
        int i = mode.indexOf(':');
        String primary = i < 0 ? info.defaultModel() : mode.substring(i + 1);
        if (p.equals("copilot")) {
            List<String> adapted = copilotChain(i < 0 ? null : primary, CopilotProvider.PREFERRED, 3);
            if (!adapted.isEmpty()) return adapted.stream().map(m -> create(p, m)).toList();
        }
        List<String> models = new ArrayList<>(List.of(primary));
        if (!info.fallbackModel().equals(primary)) models.add(info.fallbackModel());
        // last resort: used only when both models above decline or fail the same request
        String last = LAST_RESORT.get(p);
        if (last != null && !models.contains(last)) models.add(last);
        return models.stream().map(m -> create(p, m)).toList();
    }

    /**
     * Copilot plans differ in which models they offer, so a Copilot chain is built from the models this machine's
     * subscription offers when they can be listed (strongest first, with a backup from another vendor). When Copilot
     * cannot be reached the fixed defaults are used, and each call reports a model the plan lacks.
     *
     * @return the adapted chain, or an empty list to use the defaults
     */
    private static List<String> copilotChain(String requested, List<String> preference, int size) {
        // -Dsdlc.copilot.adapt=off keeps the fixed defaults (used by the unit tests)
        if ("off".equalsIgnoreCase(System.getProperty("sdlc.copilot.adapt", ""))) return List.of();
        Optional<List<String>> offered = CopilotProvider.offeredIfKnown();
        if (offered.isEmpty() && CopilotProvider.available()) {
            try {
                offered = Optional.of(CopilotProvider.listModels());
            } catch (RuntimeException e) {
                return List.of();
            }
        }
        return offered.map(o -> CopilotProvider.adaptChain(requested, preference, o, size)).orElse(List.of());
    }

    /**
     * Stage-specific chains for a run mode. Claude, Gemini and Copilot runs send the implementation stage (one call per
     * task, the bulk of the cost) to the models in {@link #IMPLEMENT_MODELS}.
     * {@code SDLC_IMPLEMENT_MODEL=<model>} picks another model; {@code SDLC_IMPLEMENT_MODEL=run} uses the run's own chain.
     *
     * @param mode run mode
     * @return stage name to provider chain; empty for replay, hybrid and OpenAI runs
     */
    public static Map<String, List<LlmProvider>> stageChains(String mode) {
        String p = providerOf(mode);
        List<String> defaults = IMPLEMENT_MODELS.get(p);
        if (defaults == null) return Map.of();
        String m = System.getProperty("sdlc.implement.model", System.getenv("SDLC_IMPLEMENT_MODEL"));
        if (m != null && m.strip().equalsIgnoreCase("run")) return Map.of();
        if (p.equals("copilot")) {
            List<String> adapted = copilotChain(m == null || m.isBlank() ? null : m.strip(), CopilotProvider.PREFERRED_IMPLEMENT, 2);
            if (!adapted.isEmpty()) return Map.of("implement", adapted.stream().map(x -> create(p, x)).toList());
        }
        List<String> models = new ArrayList<>(m == null || m.isBlank() ? defaults : List.of(m.strip()));
        for (String d : defaults) if (!models.contains(d)) models.add(d);
        return Map.of("implement", models.stream().map(x -> create(p, x)).toList());
    }

    /**
     * @param provider provider id
     * @param model    model id
     * @return a provider instance for that model: Spring AI by default, the direct client when
     *         {@code SDLC_LLM_CLIENT=direct} (or {@code -Dsdlc.llm.client=direct})
     */
    static LlmProvider create(String provider, String model) {
        // Copilot has no HTTP API key: it is reached through the Copilot SDK and the local Copilot CLI
        if (provider.equals("copilot")) return new CopilotProvider(model);
        // model calls go through Spring AI; SDLC_LLM_CLIENT=direct switches back to the vendor SDK / REST clients
        if (!"direct".equalsIgnoreCase(System.getProperty("sdlc.llm.client", System.getenv("SDLC_LLM_CLIENT")))) {
            return new SpringAiProvider(provider, model);
        }
        return switch (provider) {
            case "claude" -> new ClaudeProvider(model);
            case "openai" -> new OpenAiProvider(model);
            case "gemini" -> new GeminiProvider(model);
            default -> throw new IllegalArgumentException("unknown provider " + provider);
        };
    }

    /**
     * Checks a key by listing the provider's models (a free, read-only call).
     * Returns the model ids the key can use; throws LlmException if the key is rejected.
     */
    public static List<String> listModels(String provider, String key) {
        Duration t = Duration.ofSeconds(30);
        return switch (provider) {
            case "claude" -> ids(HttpJson.call("GET", anthropicBase() + "/models?limit=100",
                    Map.of("x-api-key", key, "anthropic-version", "2023-06-01"), null, t, "Anthropic").path("data"), "id", "");
            case "openai" -> ids(HttpJson.call("GET", OpenAiProvider.baseUrl() + "/models",
                    Map.of("Authorization", "Bearer " + key), null, t, "OpenAI").path("data"), "id", "")
                    .stream().filter(m -> m.startsWith("gpt-") || m.startsWith("o")).sorted().toList();
            case "gemini" -> {
                JsonNode models = HttpJson.call("GET", GeminiProvider.baseUrl() + "/models?pageSize=200",
                        Map.of("x-goog-api-key", key), null, t, "Gemini").path("models");
                yield StreamSupport.stream(models.spliterator(), false)
                        .filter(m -> StreamSupport.stream(m.path("supportedGenerationMethods").spliterator(), false)
                                .anyMatch(x -> x.asText().equals("generateContent")))
                        .map(m -> m.path("name").asText().replaceFirst("^models/", ""))
                        .filter(m -> m.startsWith("gemini")).toList();
            }
            case "copilot" -> {
                if (key.isBlank()) yield CopilotProvider.listModels();
                // the token has to be in place to be tried; a token that fails the check is not kept
                ProviderKeys.set("copilot", key);
                try {
                    yield CopilotProvider.listModels();
                } catch (RuntimeException e) {
                    ProviderKeys.forget("copilot");
                    throw e;
                }
            }
            default -> throw new IllegalArgumentException("unknown provider " + provider);
        };
    }

    /** @return the Anthropic API base URL, honouring {@code ANTHROPIC_BASE_URL} */
    private static String anthropicBase() {
        String b = System.getenv("ANTHROPIC_BASE_URL");
        return (b == null || b.isBlank() ? "https://api.anthropic.com" : b.replaceAll("/+$", "")) + "/v1";
    }

    /**
     * @param arr    JSON array of objects
     * @param field  field to read from each element
     * @param prefix text prepended to each value
     * @return the collected values
     */
    private static List<String> ids(JsonNode arr, String field, String prefix) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(prefix + n.path(field).asText());
        return out;
    }

    /** Public description for the console: never includes the key itself. */
    public static List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Info p : PROVIDERS) {
            if (!inConsole(p.id())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("label", p.label());
            m.put("vendor", p.vendor());
            m.put("defaultModel", p.defaultModel());
            m.put("fallbackModel", p.fallbackModel());
            m.put("suggestedModels", p.suggestedModels());
            m.put("envVars", p.envVars());
            m.put("keyUrl", p.keyUrl());
            m.put("lastResortModel", LAST_RESORT.get(p.id()));
            m.put("implementModels", IMPLEMENT_MODELS.getOrDefault(p.id(), List.of()));
            if (p.id().equals("copilot")) {
                // once the subscription's models are known, show the chain a run will really use
                CopilotProvider.offeredIfKnown().ifPresent(o -> {
                    List<String> c = CopilotProvider.adaptChain(null, CopilotProvider.PREFERRED, o, 3);
                    if (!c.isEmpty()) {
                        m.put("defaultModel", c.get(0));
                        m.put("fallbackModel", c.size() > 1 ? c.get(1) : c.get(0));
                        m.put("lastResortModel", c.size() > 2 ? c.get(2) : null);
                    }
                    List<String> impl = CopilotProvider.adaptChain(null, CopilotProvider.PREFERRED_IMPLEMENT, o, 2);
                    if (!impl.isEmpty()) m.put("implementModels", impl);
                });
            }
            // Copilot signs in through the Copilot CLI; a GitHub token is optional
            m.put("credential", p.id().equals("copilot") ? "cli" : "apiKey");
            m.put("keyConfigured", keyPresent(p.id()));
            m.put("keySource", p.id().equals("claude") && ProviderKeys.source("claude") == ProviderKeys.Source.NONE
                    && ClaudeProvider.credentialsPresent() ? "ENVIRONMENT" : ProviderKeys.source(p.id()).name());
            out.add(m);
        }
        return out;
    }
}
