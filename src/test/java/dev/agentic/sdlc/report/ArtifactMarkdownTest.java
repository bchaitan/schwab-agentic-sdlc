package dev.agentic.sdlc.report;

import dev.agentic.sdlc.util.Json;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The Markdown rendering reviewers read at approval checkpoints and in downloads. */
class ArtifactMarkdownTest {

    @Test
    void planRendersTasksDecisionsAndTitle() {
        String json = """
                {"tasks":[{"id":"T1","title":"Add expiry","description":"Store an expiry per link","dependsOn":[],
                  "files":["src/A.java"],"acceptanceCriteria":["expired links return 410"],"risk":"HIGH"}],
                 "decisions":[{"id":"D-PLAN-1","statement":"One task per module","rationale":"Small reviewable diffs",
                  "alternatives":["One big task"]}]}""";
        String md = ArtifactMarkdown.render("plan", Json.readTree(json), "0123456789abcdef");
        assertThat(md).startsWith("# Implementation plan")
                .contains("`0123456789ab`")
                .contains("### T1: Add expiry", "- **Risk:** HIGH", "- expired links return 410")
                .contains("### D-PLAN-1: One task per module", "**Why:** Small reviewable diffs", "- One big task");
    }

    @Test
    void recordsBecomeTablesAndFilesBecomeCodeBlocks() {
        String json = """
                {"summary":"short","files":[{"path":"src/Main.java","action":"CREATE","content":"class Main {}\\n"}],
                 "findings":[{"rule":"R1","severity":"LOW","path":"a|b","line":3,"message":"m"}]}""";
        String md = ArtifactMarkdown.render("implement", Json.readTree(json), null);
        assertThat(md).contains("| Summary | short |")
                .contains("### `src/Main.java` (CREATE)", "```java\nclass Main {}\n```")
                .contains("| Rule | Severity | Path | Line | Message |", "| R1 | LOW | a\\|b | 3 | m |");
    }
}
