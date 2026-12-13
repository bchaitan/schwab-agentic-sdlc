package dev.agentic.sdlc.engine;

import dev.agentic.sdlc.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;

/** A scenario definition (scenarios/&lt;name&gt;/scenario.yaml). */
public record Scenario(String name, String type, String description, String requirement, String seed, String fixtures) {

    /**
     * Reads {@code scenario.yaml} from a scenario directory.
     *
     * @param dir the scenario directory, e.g. {@code scenarios/greenfield}
     * @return the parsed scenario
     * @throws IllegalArgumentException if the file is missing
     */
    public static Scenario load(Path dir) {
        Path f = dir.resolve("scenario.yaml");
        if (!Files.isRegularFile(f)) throw new IllegalArgumentException("no scenario.yaml in " + dir);
        return Json.readYaml(f, Scenario.class);
    }

    /**
     * @param scenarioDir the scenario directory
     * @return the seed code directory copied into a new workspace, or {@code null} for an empty (greenfield) start
     */
    public Path seedDir(Path scenarioDir) {
        return seed == null || seed.isBlank() ? null : scenarioDir.resolve(seed).normalize();
    }

    /**
     * @param scenarioDir the scenario directory
     * @return the directory with recorded agent outputs used by replay mode
     */
    public Path fixturesDir(Path scenarioDir) {
        return scenarioDir.resolve(fixtures == null || fixtures.isBlank() ? "fixtures" : fixtures).normalize();
    }
}
