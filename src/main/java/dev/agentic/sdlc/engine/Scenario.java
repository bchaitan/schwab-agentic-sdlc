package dev.agentic.sdlc.engine;

import dev.agentic.sdlc.util.Json;

import java.nio.file.Files;
import java.nio.file.Path;

/** A scenario definition (scenarios/&lt;name&gt;/scenario.yaml). */
public record Scenario(String name, String type, String description, String requirement, String seed, String fixtures) {

    public static Scenario load(Path dir) {
        Path f = dir.resolve("scenario.yaml");
        if (!Files.isRegularFile(f)) throw new IllegalArgumentException("no scenario.yaml in " + dir);
        return Json.readYaml(f, Scenario.class);
    }

    public Path seedDir(Path scenarioDir) {
        return seed == null || seed.isBlank() ? null : scenarioDir.resolve(seed).normalize();
    }

    public Path fixturesDir(Path scenarioDir) {
        return scenarioDir.resolve(fixtures == null || fixtures.isBlank() ? "fixtures" : fixtures).normalize();
    }
}
