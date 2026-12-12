package dev.agentic.shortener;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.service.CodeGenerator;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CodeGeneratorTest {

    @Test
    void generatesBase62CodesOfConfiguredLengthWithoutObviousCollisions() {
        CodeGenerator gen = new CodeGenerator(new ShortenerProperties("http://sho.rt", 8, 2048, new ShortenerProperties.RateLimit(1, 1), new ShortenerProperties.Analytics(100, 10), 100));
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            String c = gen.next();
            assertThat(c).hasSize(8).matches("[0-9A-Za-z]+");
            seen.add(c);
        }
        assertThat(seen).hasSize(10_000);
    }
}
