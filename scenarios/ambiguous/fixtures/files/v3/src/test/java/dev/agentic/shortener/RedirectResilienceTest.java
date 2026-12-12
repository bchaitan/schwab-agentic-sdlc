package dev.agentic.shortener;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.Link;
import dev.agentic.shortener.domain.ServiceUnavailableException;
import dev.agentic.shortener.repository.LinkRepository;
import dev.agentic.shortener.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class RedirectResilienceTest {

    final ShortenerProperties props = new ShortenerProperties("http://sho.rt", 7, 2048,
            new ShortenerProperties.RateLimit(10, 10), new ShortenerProperties.Analytics(100, 10), 100);
    final LinkRepository repo = mock(LinkRepository.class);
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-12T00:00:00Z"));
    final ClickRecorder clicks = new ClickRecorder(repo, props, clock);
    final LinkCache cache = new LinkCache(props);
    final LinkService service = new LinkService(repo, mock(CodeGenerator.class), new UrlValidator(props), clock, clicks, cache);
    final Link link = new Link("abc1234", "https://example.com", clock.instant());

    @Test
    void redirectSucceedsWhenAnalyticsStoreIsDown() {
        when(repo.findByCode("abc1234")).thenReturn(Optional.of(link));
        doThrow(new DataAccessResourceFailureException("clicks table locked")).when(repo).recordClicks(anyList());

        assertThat(service.resolve("abc1234", null).targetUrl()).isEqualTo("https://example.com");
        clicks.flush();
        assertThat(clicks.snapshot().pending()).isEqualTo(1); // kept for retry, not lost
    }

    @Test
    void hotLinksKeepRedirectingThroughALinkStoreOutage() {
        when(repo.findByCode("abc1234")).thenReturn(Optional.of(link))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        service.resolve("abc1234", null);

        assertThat(service.resolve("abc1234", null).targetUrl()).isEqualTo("https://example.com");
    }

    @Test
    void uncachedLinksGet503NotA404DuringAnOutage() {
        when(repo.findByCode("zzz9999")).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThatThrownBy(() -> service.resolve("zzz9999", null)).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    void deletedLinksDoNotResurrectFromCache() {
        when(repo.findByCode("abc1234")).thenReturn(Optional.of(link)).thenThrow(new DataAccessResourceFailureException("db down"));
        when(repo.delete("abc1234")).thenReturn(true);
        service.resolve("abc1234", null);
        service.delete("abc1234");

        assertThatThrownBy(() -> service.resolve("abc1234", null)).isInstanceOf(ServiceUnavailableException.class);
    }
}
