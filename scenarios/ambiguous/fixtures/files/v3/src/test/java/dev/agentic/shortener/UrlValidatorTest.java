package dev.agentic.shortener;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.InvalidUrlException;
import dev.agentic.shortener.service.UrlValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlValidatorTest {

    private final UrlValidator validator = new UrlValidator(
            new ShortenerProperties("http://sho.rt", 7, 100, new ShortenerProperties.RateLimit(10, 10), new ShortenerProperties.Analytics(100, 10), 100));

    @Test
    void acceptsPublicHttpsUrl() {
        assertThat(validator.validate("  https://example.com/a?b=c  ")).isEqualTo("https://example.com/a?b=c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ftp://example.com", "javascript:alert(1)", "https://", "http://localhost:8080/x",
            "http://127.0.0.1/", "http://10.1.2.3/", "http://192.168.0.1", "http://172.20.0.1", "http://169.254.169.254/latest",
            "http://[::1]/", "https://user:pw@example.com", "http://sho.rt/abc", "not a url"})
    void rejectsUnsafeOrInvalidUrls(String url) {
        assertThatThrownBy(() -> validator.validate(url)).isInstanceOf(InvalidUrlException.class);
    }

    @Test
    void rejectsOverlongUrl() {
        assertThatThrownBy(() -> validator.validate("https://example.com/" + "a".repeat(200)))
                .isInstanceOf(InvalidUrlException.class).hasMessageContaining("exceeds");
    }
}
