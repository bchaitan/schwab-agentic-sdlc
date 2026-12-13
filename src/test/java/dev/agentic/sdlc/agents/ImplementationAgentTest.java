package dev.agentic.sdlc.agents;

import dev.agentic.sdlc.model.Artifacts.ChangeSet;
import dev.agentic.sdlc.model.Artifacts.FileChange;
import dev.agentic.sdlc.model.Artifacts.Task;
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

    static Task task(String id, String... files) {
        return new Task(id, id, "", List.of(), List.of(files), List.of(), "LOW");
    }

    @Test
    void tracesQaFailuresBackToTheTasksThatOwnTheFiles() {
        List<Task> tasks = List.of(
                task("T1", "pom.xml", "src/main/java/a/App.java"),
                task("T2", "src/main/java/a/LinkService.java", "src/test/java/a/LinkServiceTest.java"),
                task("T3", "src/main/java/a/web/LinkController.java", "src/test/java/a/web/LinkApiIntegrationTest.java"));
        ChangeSet prev = new ChangeSet("T1: x\nT2: y\nT3: z", List.of(), List.of());

        // a failing integration test: its own task, found via the qualified test name
        assertThat(ImplementationAgent.affectedTasks(tasks, prev,
                "test gate failed:\n- a.web.LinkApiIntegrationTest#propagatesRequestId: expected header"))
                .containsOnlyKeys("T3");

        // a compile error in a production file owned by T2
        assertThat(ImplementationAgent.affectedTasks(tasks, prev,
                "build failed; [ERROR] /tmp/run/workspace/src/main/java/a/LinkService.java:[12,5] cannot find symbol"))
                .containsOnlyKeys("T2");

        // a file two tasks touch belongs to the later one; a failing test also points at the class it tests
        List<Task> shared = List.of(task("T1", "src/main/java/a/LinkService.java", "src/test/java/a/LinkServiceTest.java"),
                task("T2", "src/main/java/a/Link.java"),
                task("T3", "src/main/java/a/LinkService.java", "src/test/java/a/LinkServiceTest.java"));
        assertThat(ImplementationAgent.affectedTasks(shared, prev,
                "2 test(s) failed\n- a.LinkServiceTest#expired: boom\nbuild output tail:\n at a.Link.of(Link.java:3)"))
                .containsOnlyKeys("T3");

        // nothing traceable: empty, so the caller redoes every task
        assertThat(ImplementationAgent.affectedTasks(tasks, prev, "change of 7643 lines exceeds the limit")).isEmpty();
    }

    @Test
    void showsTheProjectClassesAFailingFileCalls() {
        String src = """
                package com.example.service;

                import com.example.repository.ClickRepository;
                import java.time.Instant;
                import org.springframework.stereotype.Service;

                @Service
                class ClickService {
                    private final ClickRepository clickRepository;
                    private final LinkLookup lookup;
                    void record(Instant at) { clickRepository.insertClick(lookup.id(), at); }
                }
                """;
        java.util.Set<String> ws = java.util.Set.of(
                "src/main/java/com/example/repository/ClickRepository.java",
                "src/main/java/com/example/service/LinkLookup.java",
                "src/main/java/com/example/service/ClickService.java");
        assertThat(ImplementationAgent.dependencies("src/main/java/com/example/service/ClickService.java", src, ws::contains))
                .containsExactly("src/main/java/com/example/repository/ClickRepository.java",
                        "src/main/java/com/example/service/LinkLookup.java");
    }

    @Test
    void showsATaskTheEarlierCodeItBuildsOn() {
        List<Task> tasks = List.of(
                new Task("T9", "Link repository", "", List.of(), List.of(
                        "src/main/java/a/repository/LinkRepository.java", "src/main/java/a/repository/LinkRow.java",
                        "src/test/java/a/repository/LinkRepositoryTest.java"), List.of(), "LOW"),
                new Task("T10", "Click repository", "", List.of("T9"), List.of("src/main/java/a/repository/ClickRepository.java"), List.of(), "LOW"),
                new Task("T11", "Cache", "", List.of(), List.of("src/main/java/a/cache/LruCache.java"), List.of(), "LOW"),
                new Task("T13", "Click service", "Record clicks asynchronously; use LruCache for code lookups.", List.of("T10"),
                        List.of("src/main/java/a/service/ClickService.java"), List.of(), "LOW"));
        List<String> ws = List.of("src/main/java/a/repository/LinkRepository.java", "src/main/java/a/repository/LinkRow.java",
                "src/test/java/a/repository/LinkRepositoryTest.java", "src/main/java/a/repository/ClickRepository.java",
                "src/main/java/a/cache/LruCache.java", "src/main/java/a/Unrelated.java");

        List<String> ctx = ImplementationAgent.contextFiles(tasks.get(3), tasks,
                List.of("src/main/java/a/service/ClickService.java"), ws, f -> "class X {}");

        // named class first, then the direct dependency, then its dependency; no tests, nothing unrelated
        assertThat(ctx).containsExactly("src/main/java/a/cache/LruCache.java", "src/main/java/a/repository/ClickRepository.java",
                "src/main/java/a/repository/LinkRepository.java", "src/main/java/a/repository/LinkRow.java");
    }
}
