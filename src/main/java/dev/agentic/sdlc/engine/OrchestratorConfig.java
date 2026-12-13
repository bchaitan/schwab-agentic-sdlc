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
     * Default guardrails: 4000 changed lines max, HIGH risk above 400, 200 model calls, 60 minute run budget,
     * 15 minute test timeout, 4 parallel stages. Uses the project's Maven wrapper when present.
     *
     * @param repoRoot project root (where {@code mvnw} lives)
     * @return the default configuration
     */
    public static OrchestratorConfig defaults(Path repoRoot) {
        String wrapper = System.getProperty("os.name", "").toLowerCase().contains("win") ? "mvnw.cmd" : "mvnw";
        Path mvnw = repoRoot.resolve(wrapper);
        List<String> mvn = mvnw.toFile().canExecute() ? List.of(mvnw.toString()) : List.of("mvn");
        return new OrchestratorConfig(repoRoot, mvn, 4000, 400, 200, Duration.ofMinutes(60), Duration.ofMinutes(15), 4);
    }
}
