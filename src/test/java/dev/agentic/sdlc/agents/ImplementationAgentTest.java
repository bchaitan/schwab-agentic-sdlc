package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.model.Artifacts.ChangeSet;
import dev.agentic.sdlc.model.Artifacts.FileChange;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The per-task check runs exactly the tests a task wrote. */
class ImplementationAgentTest {

    @Test
    void picksTheTaskTestClassesForSurefire() {
        ChangeSet cs = new ChangeSet("s", List.of(
                new FileChange("src/main/java/a/LinkService.java", "CREATE", "class LinkService {}"),
                new FileChange("src/test/java/a/LinkServiceTest.java", "CREATE", "class LinkServiceTest {}"),
                new FileChange("src/test/java/a/ApiIT.java", "MODIFY", "class ApiIT {}"),
                new FileChange("src/test/java/a/MutableClock.java", "CREATE", "class MutableClock {}"),
                new FileChange("src/test/java/a/OldTest.java", "DELETE", "")), List.of());
        assertThat(ImplementationAgent.testClasses(cs)).containsExactly("LinkServiceTest", "ApiIT");
    }
}
