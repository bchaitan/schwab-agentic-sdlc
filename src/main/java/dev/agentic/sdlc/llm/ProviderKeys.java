package dev.agentic.sdlc.llm;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * API keys per provider. A key entered in the web console lives only in this
 * process's memory: it is never written to disk, the run database, the audit log
 * or any API response, and it is gone when {@code sdlc serve} stops. When no key
 * was entered, the provider's usual environment variable is used.
 */
public final class ProviderKeys {

    /** Where a provider's key comes from: entered in the console (SESSION), an environment variable, or nowhere. */
    public enum Source { SESSION, ENVIRONMENT, NONE }

    private static final Map<String, String> SESSION = new ConcurrentHashMap<>();

    /** Not instantiable: static members only. */
    private ProviderKeys() {}

    /**
     * Stores a key in memory for this process only.
     *
     * @param provider provider id ({@code claude}, {@code openai}, {@code gemini})
     * @param key      the API key
     * @throws IllegalArgumentException if the key is blank
     */
    public static void set(String provider, String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("API key is empty");
        SESSION.put(provider, key.strip());
    }

    /** @param provider provider id whose console-entered key should be dropped */
    public static void forget(String provider) {
        SESSION.remove(provider);
    }

    /**
     * @param provider provider id
     * @return the console-entered key, else the first non-blank environment variable for the provider
     */
    public static Optional<String> get(String provider) {
        String s = SESSION.get(provider);
        if (s != null) return Optional.of(s);
        for (String env : envVars(provider)) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) return Optional.of(v.strip());
        }
        return Optional.empty();
    }

    /**
     * @param provider provider id
     * @return where the key in use comes from
     */
    public static Source source(String provider) {
        if (SESSION.containsKey(provider)) return Source.SESSION;
        return get(provider).isPresent() ? Source.ENVIRONMENT : Source.NONE;
    }

    /**
     * @param provider provider id
     * @return true if a key is available from any source
     */
    public static boolean present(String provider) {
        return source(provider) != Source.NONE;
    }

    /**
     * @param provider provider id
     * @return the environment variables checked for its key, in order
     */
    public static List<String> envVars(String provider) {
        return switch (provider) {
            case "claude" -> List.of("ANTHROPIC_API_KEY");
            case "openai" -> List.of("OPENAI_API_KEY");
            case "gemini" -> List.of("GEMINI_API_KEY", "GOOGLE_API_KEY");
            // optional for Copilot: without a token, the Copilot CLI's own sign-in is used
            case "copilot" -> List.of("COPILOT_GITHUB_TOKEN", "GH_TOKEN", "GITHUB_TOKEN");
            default -> List.of();
        };
    }
}
