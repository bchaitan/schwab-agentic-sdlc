package dev.agentic.sdlc;

import dev.agentic.sdlc.model.Artifacts.Finding;
import dev.agentic.sdlc.policy.PolicyEngine;
import dev.agentic.sdlc.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyEngineTest {

    @TempDir Path dir;
    final PolicyEngine policy = new PolicyEngine();

    List<Finding> scan(String path, String content) throws Exception {
        Path f = dir.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
        return policy.scan(new Workspace(dir), List.of(path));
    }

    @Test
    void flagsSecretsInjectionExecAndWeakRandomInMainSources() throws Exception {
        List<Finding> f = scan("src/main/java/A.java", String.join("\n",
                "String apiKey = \"abcd1234efgh5678\";",
                "jdbc.query(\"SELECT * FROM t WHERE id = \" + id);",
                "Runtime.getRuntime().exec(cmd);",
                "Random r = new Random();",
                "String k = \"sk-ant-api03-AAAAAAAAAAAAAAAAAAAAAAAA\";"));
        assertThat(f).extracting(Finding::rule).contains("SEC-HARDCODED-CREDENTIAL", "SEC-SQL-CONCAT", "SEC-COMMAND-EXEC",
                "SEC-WEAK-RANDOM", "SEC-SECRET-ANTHROPIC");
        assertThat(PolicyEngine.blocking(f)).isTrue();
    }

    @Test
    void cleanCodeAndTestOnlyPatternsDoNotBlock() throws Exception {
        assertThat(scan("src/main/java/B.java", "jdbc.query(\"SELECT * FROM t WHERE id = ?\", id);\nSecureRandom r = new SecureRandom();")).isEmpty();
        assertThat(PolicyEngine.blocking(scan("src/test/java/BTest.java", "Random r = new Random();"))).isFalse();
    }

    @Test
    void dependencyAllowlistAndChangeControl() throws Exception {
        List<Finding> f = scan("pom.xml", "<dependency>\n<groupId>org.evil</groupId>\n<artifactId>left-pad</artifactId>\n</dependency>\n"
                + "<dependency><groupId>com.h2database</groupId><artifactId>h2</artifactId></dependency>");
        assertThat(f).extracting(Finding::rule).containsExactly("COMP-DEPENDENCY-NOT-ALLOWLISTED");
        assertThat(policy.changeControl(List.of(".github/workflows/ci.yml", "src/A.java"), 10, 100))
                .extracting(Finding::rule).containsExactly("CC-PROTECTED-PATH");
        assertThat(policy.changeControl(List.of("src/A.java"), 101, 100)).extracting(Finding::rule).containsExactly("CC-CHANGE-SIZE");
    }
}
