package dev.agentic.shortener.service;

import dev.agentic.shortener.domain.*;
import dev.agentic.shortener.repository.LinkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Clock;

@Service
public class LinkService {

    static final int MAX_CODE_ATTEMPTS = 5;
    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    private final LinkRepository repository;
    private final CodeGenerator codes;
    private final UrlValidator validator;
    private final Clock clock;
    private final ClickRecorder clicks;
    private final LinkCache cache;

    public LinkService(LinkRepository repository, CodeGenerator codes, UrlValidator validator, Clock clock,
                       ClickRecorder clicks, LinkCache cache) {
        this.repository = repository;
        this.codes = codes;
        this.validator = validator;
        this.clock = clock;
        this.clicks = clicks;
        this.cache = cache;
    }

    public Link create(String rawUrl) {
        String url = validator.validate(rawUrl);
        for (int attempt = 1; attempt <= MAX_CODE_ATTEMPTS; attempt++) {
            Link link = new Link(codes.next(), url, clock.instant());
            try {
                repository.insert(link);
                return link;
            } catch (DuplicateKeyException collision) {
                log.debug("short code collision on attempt {}", attempt);
            }
        }
        throw new CodeSpaceExhaustedException(MAX_CODE_ATTEMPTS);
    }

    public Link get(String code) {
        return repository.findByCode(code).orElseThrow(() -> new LinkNotFoundException(code));
    }

    /**
     * Resolves a code for redirect. The click is handed to the {@link ClickRecorder}
     * (never fails the redirect). If the database is unavailable, recently resolved
     * links are served from the LRU cache; unknown codes then get 503, not 404,
     * because "not found" would be a lie during an outage.
     */
    public Link resolve(String code, String referrer) {
        Link link;
        try {
            link = get(code);
            cache.put(link);
        } catch (DataAccessException e) {
            link = cache.get(code).orElseThrow(() -> new ServiceUnavailableException("link store unavailable", e));
            log.warn("serving {} from cache: link store unavailable ({})", code, e.getClass().getSimpleName());
        }
        clicks.record(new ClickEvent(code, clock.instant(), truncate(referrer, 512)));
        return link;
    }

    public LinkStats stats(String code) {
        get(code);
        return repository.stats(code, 10);
    }

    public void delete(String code) {
        cache.evict(code);
        if (!repository.delete(code)) throw new LinkNotFoundException(code);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.isBlank()) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
