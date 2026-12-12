package dev.agentic.shortener.service;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.ClickEvent;
import dev.agentic.shortener.repository.LinkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decouples click analytics from the redirect path. {@link #record} never blocks
 * and never throws, so an analytics outage cannot fail or slow a redirect.
 * Events are buffered in a bounded queue and flushed in batches; a failed flush
 * puts the batch back and backs off exponentially (bounded at 30 s) instead of
 * dropping it. Only when the buffer is full are events dropped, and every drop
 * is counted and exposed (no silent loss).
 */
@Component
public class ClickRecorder {

    static final long MAX_BACKOFF_MS = 30_000;
    private static final Logger log = LoggerFactory.getLogger(ClickRecorder.class);

    private final LinkRepository repository;
    private final Clock clock;
    private final ArrayBlockingQueue<ClickEvent> queue;
    private final int capacity;
    private final int batchSize;
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong flushFailures = new AtomicLong();
    private int consecutiveFailures;
    private Instant nextAttempt = Instant.EPOCH;

    public ClickRecorder(LinkRepository repository, ShortenerProperties props, Clock clock) {
        this.repository = repository;
        this.clock = clock;
        this.capacity = props.analytics().queueCapacity();
        this.batchSize = props.analytics().flushBatchSize();
        this.queue = new ArrayBlockingQueue<>(capacity);
    }

    public void record(ClickEvent event) {
        if (!queue.offer(event)) {
            long n = dropped.incrementAndGet();
            if (n == 1 || n % 1000 == 0) log.warn("click buffer full; {} click event(s) dropped so far", n);
        }
    }

    @Scheduled(fixedDelayString = "${shortener.analytics.flush-interval-ms:500}")
    public void scheduledFlush() {
        if (clock.instant().isBefore(nextAttempt)) return;
        flush();
    }

    /** Drains the buffer in batches. Returns the number of events persisted. */
    public synchronized int flush() {
        int written = 0;
        while (!queue.isEmpty()) {
            List<ClickEvent> batch = new ArrayList<>(batchSize);
            queue.drainTo(batch, batchSize);
            try {
                repository.recordClicks(batch);
                written += batch.size();
                recorded.addAndGet(batch.size());
                consecutiveFailures = 0;
                nextAttempt = Instant.EPOCH;
            } catch (RuntimeException e) {
                requeue(batch);
                flushFailures.incrementAndGet();
                consecutiveFailures++;
                long backoff = Math.min(MAX_BACKOFF_MS, 500L << Math.min(consecutiveFailures, 10));
                nextAttempt = clock.instant().plusMillis(backoff);
                log.warn("click flush failed ({} consecutive); {} event(s) buffered; retrying in {} ms: {}",
                        consecutiveFailures, queue.size(), backoff, e.getClass().getSimpleName());
                break;
            }
        }
        return written;
    }

    private void requeue(List<ClickEvent> batch) {
        for (ClickEvent e : batch) {
            if (!queue.offer(e)) dropped.incrementAndGet();
        }
    }

    public Snapshot snapshot() {
        return new Snapshot(queue.size(), capacity, recorded.get(), dropped.get(), flushFailures.get(), consecutiveFailures > 0);
    }

    public record Snapshot(int pending, int capacity, long recorded, long dropped, long flushFailures, boolean degraded) {}
}
