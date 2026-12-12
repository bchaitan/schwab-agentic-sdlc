package dev.agentic.shortener;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.ClickEvent;
import dev.agentic.shortener.repository.LinkRepository;
import dev.agentic.shortener.service.ClickRecorder;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class ClickRecorderTest {

    final LinkRepository repo = mock(LinkRepository.class);
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-12T00:00:00Z"));

    ClickRecorder recorder(int capacity) {
        return new ClickRecorder(repo, new ShortenerProperties("http://sho.rt", 7, 2048,
                new ShortenerProperties.RateLimit(10, 10), new ShortenerProperties.Analytics(capacity, 2), 10), clock);
    }

    ClickEvent click(int i) {
        return new ClickEvent("code" + i, clock.instant(), null);
    }

    @Test
    void failedFlushKeepsEventsAndRetriesAfterBackoff() {
        ClickRecorder r = recorder(10);
        doThrow(new DataAccessResourceFailureException("db down")).doNothing().when(repo).recordClicks(anyList());
        r.record(click(1));
        r.record(click(2));

        assertThat(r.flush()).isZero();
        assertThat(r.snapshot().pending()).isEqualTo(2);
        assertThat(r.snapshot().degraded()).isTrue();

        r.scheduledFlush(); // still inside the backoff window: no attempt
        verify(repo, times(1)).recordClicks(anyList());

        clock.advance(Duration.ofSeconds(31));
        r.scheduledFlush();
        assertThat(r.snapshot().pending()).isZero();
        assertThat(r.snapshot().recorded()).isEqualTo(2);
        assertThat(r.snapshot().dropped()).isZero();
        assertThat(r.snapshot().degraded()).isFalse();
    }

    @Test
    void recordNeverThrowsAndCountsOverflowInsteadOfLosingSilently() {
        ClickRecorder r = recorder(2);
        assertThatCode(() -> { for (int i = 0; i < 5; i++) r.record(click(i)); }).doesNotThrowAnyException();
        assertThat(r.snapshot().pending()).isEqualTo(2);
        assertThat(r.snapshot().dropped()).isEqualTo(3);
    }

    @Test
    void flushesInBatches() {
        ClickRecorder r = recorder(10);
        for (int i = 0; i < 5; i++) r.record(click(i));
        assertThat(r.flush()).isEqualTo(5);
        verify(repo, times(3)).recordClicks(anyList()); // batch size 2 → 2 + 2 + 1
    }
}
