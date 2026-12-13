package dev.agentic.sdlc.agents;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The per-task fix prompt gets javac's real errors, not "build failed - see output tail". */
class MavenRunnerTest {

    @Test
    void turnsMavenCompilerOutputIntoOneLinePerError() {
        Path ws = Path.of("/tmp/wsdbg");
        List<String> out = List.of(
                "[INFO] Compiling 31 source files",
                "[ERROR] COMPILATION ERROR : ",
                "[ERROR] /tmp/wsdbg/src/main/java/com/example/shortener/service/ClickRecorder.java:[52,14] setLink(com.example.shortener.domain.Link) is not public in com.example.shortener.domain.ClickEvent; cannot be accessed from outside package",
                "[ERROR] /tmp/wsdbg/src/main/java/com/example/shortener/web/RateLimitFilter.java:[30,23] cannot find symbol",
                "  symbol:   method getRateLimit()",
                "  location: variable props of type com.example.shortener.config.AppProperties",
                "[INFO] 2 errors",
                // Maven repeats every error in its summary
                "[ERROR] /tmp/wsdbg/src/main/java/com/example/shortener/web/RateLimitFilter.java:[30,23] cannot find symbol",
                "  symbol:   method getRateLimit()",
                "  location: variable props of type com.example.shortener.config.AppProperties",
                "[ERROR] -> [Help 1]");

        assertThat(MavenRunner.compileErrors(out, ws)).containsExactly(
                "compile error src/main/java/com/example/shortener/service/ClickRecorder.java:52: setLink(com.example.shortener.domain.Link) is not public in com.example.shortener.domain.ClickEvent; cannot be accessed from outside package",
                "compile error src/main/java/com/example/shortener/web/RateLimitFilter.java:30: cannot find symbol (symbol: method getRateLimit(); location: variable props of type com.example.shortener.config.AppProperties)");
    }

    @Test
    void ignoresOutputWithoutCompilerErrors() {
        assertThat(MavenRunner.compileErrors(List.of("[INFO] BUILD SUCCESS", "[ERROR] -> [Help 1]"), Path.of("/w"))).isEmpty();
    }

    @Test
    void findsTheRootCauseBehindFailedToLoadApplicationContext() {
        String trace = """
                java.lang.IllegalStateException: Failed to load ApplicationContext for [MergedContextConfiguration@1 ...]
                	at org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate.loadContext(X.java:1)
                Caused by: org.springframework.beans.factory.BeanCreationException: Error creating bean with name &apos;dataSourceScriptDatabaseInitializer&apos;
                Caused by: org.h2.jdbc.JdbcSQLSyntaxErrorException: Syntax error in SQL statement &quot;CREATE TABLE link_daily_clicks ( link_id BIGINT, [*]day DATE )&quot;; expected &quot;identifier&quot;
                	at org.h2.message.DbException.getJdbcSQLException(DbException.java:514)
                """;
        assertThat(MavenRunner.rootCause(trace)).isEqualTo(
                "org.h2.jdbc.JdbcSQLSyntaxErrorException: Syntax error in SQL statement \"CREATE TABLE link_daily_clicks ( link_id BIGINT, [*]day DATE )\"; expected \"identifier\"");
        assertThat(MavenRunner.rootCause("java.lang.AssertionError: expected 1")).isNull();
    }
}
