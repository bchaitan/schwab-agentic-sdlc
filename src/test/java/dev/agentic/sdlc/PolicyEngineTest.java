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

    @Test
    void productionDatabaseDriversAndFlywayAreAllowlisted() throws Exception {
        String pom = String.join("\n",
                "<dependency><groupId>com.mysql</groupId><artifactId>mysql-connector-j</artifactId></dependency>",
                "<dependency><groupId>org.flywaydb</groupId><artifactId>flyway-core</artifactId></dependency>",
                "<dependency><groupId>org.flywaydb</groupId><artifactId>flyway-mysql</artifactId></dependency>",
                "<dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId></dependency>",
                "<dependency><groupId>com.oracle.database.jdbc</groupId><artifactId>ojdbc11</artifactId></dependency>");
        // only the database the change-control list has not approved is flagged
        assertThat(scan("pom.xml", pom)).extracting(Finding::message)
                .containsExactly("dependency 'ojdbc11' is not on the approved allowlist");
    }

    @Test
    void zipReadmeExplainsDevAndProductionDatabase() throws Exception {
        String pom = "<parent><artifactId>spring-boot-starter-parent</artifactId></parent><artifactId>url-shortener</artifactId>"
                + "<dependency><artifactId>h2</artifactId></dependency><dependency><artifactId>mysql-connector-j</artifactId></dependency>"
                + "<dependency><artifactId>flyway-core</artifactId></dependency>";
        Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(dir.resolve("src/main/resources/application-prod.yml"), "spring.datasource.url: ${DB_URL}");
        String md = dev.agentic.sdlc.server.ApiServer.databaseSection(new Workspace(dir), pom, "./mvnw");
        assertThat(md).contains("embedded H2", "CREATE DATABASE url_shortener", "export DB_URL='jdbc:mysql://localhost:3306/url_shortener",
                "SPRING_PROFILES_ACTIVE=prod", "Flyway creates the tables");
        // a project without the MySQL driver or a prod profile gets the how-to instead of commands
        Files.delete(dir.resolve("src/main/resources/application-prod.yml"));
        assertThat(dev.agentic.sdlc.server.ApiServer.databaseSection(new Workspace(dir),
                "<dependency><artifactId>h2</artifactId></dependency>", "mvn")).contains("No production database profile was generated");
        assertThat(dev.agentic.sdlc.server.ApiServer.databaseSection(new Workspace(dir), "<artifactId>x</artifactId>", "mvn")).isEmpty();
    }
}
