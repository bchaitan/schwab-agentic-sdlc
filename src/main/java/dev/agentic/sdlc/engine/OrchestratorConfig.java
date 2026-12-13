package dev.agentic.sdlc.engine;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Tunable guardrails and budgets.
 *
 * @param mavenCommand     command used by the test stage to build/test the workspace
 * @param maxChangedLines  change-control hard limit per implementation (blocking)
 * @param highRiskLines    changed-lines threshold above which risk is HIGH
 * @param maxLlmCalls      per-run model call budget
 * @param maxRunDuration   wall-clock budget; exceeding it triggers a safe-stop
 * @param testTimeout      timeout for the build/test process
 */
public record OrchestratorConfig(Path repoRoot, List<String> mavenCommand, int maxChangedLines, int highRiskLines,
                                 int maxLlmCalls, Duration maxRunDuration, Duration testTimeout, int parallelism) {

    /**
     * Default guardrails: 12000 changed lines max, HIGH risk above 400, 300 model calls, 180 minute run budget,
     * 15 minute test timeout, 4 parallel stages. Uses the project's Maven wrapper when present.
     *
     * <p>The limits are sized for live model runs: a greenfield service written by a model is several thousand lines
     * and its implementation stage alone can take 30 to 60 minutes. Override them with the environment variables
     * {@code SDLC_MAX_CHANGED_LINES}, {@code SDLC_MAX_LLM_CALLS} and {@code SDLC_RUN_BUDGET_MINUTES}.
     *
     * @param repoRoot project root (where {@code mvnw} lives)
     * @return the default configuration
     */
    public static OrchestratorConfig defaults(Path repoRoot) {
        String wrapper = System.getProperty("os.name", "").toLowerCase().contains("win") ? "mvnw.cmd" : "mvnw";
        Path mvnw = repoRoot.resolve(wrapper);
        List<String> mvn = mvnw.toFile().canExecute() ? List.of(mvnw.toString()) : List.of("mvn");
        return new OrchestratorConfig(repoRoot, mvn, env("SDLC_MAX_CHANGED_LINES", 12000), 400, env("SDLC_MAX_LLM_CALLS", 300),
                Duration.ofMinutes(env("SDLC_RUN_BUDGET_MINUTES", 180)), Duration.ofMinutes(15), 4);
    }

    /**
     * @param name     environment variable
     * @param fallback value when unset or not a positive number
     * @return the variable as a positive int, or {@code fallback}
     */
    private static int env(String name, int fallback) {
        try {
            int v = Integer.parseInt(System.getenv().getOrDefault(name, "").trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
