package dev.agentic.shortener.service;

import dev.agentic.shortener.domain.*;
import dev.agentic.shortener.repository.LinkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class LinkService {

    static final int MAX_CODE_ATTEMPTS = 5;
    static final Duration MAX_TTL = Duration.ofDays(5 * 365);
    private static final Pattern ALIAS = Pattern.compile("^[A-Za-z0-9_-]{3,32}$");
    /** Aliases that would shadow application routes. */
    private static final Set<String> RESERVED = Set.of("api", "healthz", "readyz", "actuator", "admin", "error", "static", "favicon.ico");
    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    private final LinkRepository repository;
    private final CodeGenerator codes;
    private final UrlValidator validator;
    private final Clock clock;

    public LinkService(LinkRepository repository, CodeGenerator codes, UrlValidator validator, Clock clock) {
        this.repository = repository;
        this.codes = codes;
        this.validator = validator;
        this.clock = clock;
    }

    public Link create(String rawUrl) {
        return create(rawUrl, null, null);
    }

    /**
     * @param customAlias optional caller-chosen code; conflicts are reported, never overwritten
     * @param expiresAt   optional expiry, must be in the future and within {@link #MAX_TTL}
     */
    public Link create(String rawUrl, String customAlias, Instant expiresAt) {
        String url = validator.validate(rawUrl);
        Instant now = clock.instant();
        if (expiresAt != null) {
            if (!expiresAt.isAfter(now)) throw new InvalidRequestException("expiresAt must be in the future");
            if (expiresAt.isAfter(now.plus(MAX_TTL))) throw new InvalidRequestException("expiresAt must be within 5 years");
        }
        if (customAlias != null && !customAlias.isBlank()) {
            String alias = customAlias.trim();
            if (!ALIAS.matcher(alias).matches()) {
                throw new InvalidRequestException("alias must be 3-32 characters of letters, digits, '-' or '_'");
            }
            if (RESERVED.contains(alias.toLowerCase(Locale.ROOT))) throw new InvalidRequestException("alias '" + alias + "' is reserved");
            Link link = new Link(alias, url, now, expiresAt);
            try {
                repository.insert(link);
                return link;
            } catch (DuplicateKeyException e) {
                throw new AliasConflictException(alias);
            }
        }
        for (int attempt = 1; attempt <= MAX_CODE_ATTEMPTS; attempt++) {
            Link link = new Link(codes.next(), url, now, expiresAt);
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

    /** Resolves a code for redirect and records the click. Expired links are not followed and not counted. */
    public Link resolve(String code, String referrer) {
        Link link = get(code);
        Instant now = clock.instant();
        if (link.expiresAt() != null && now.isBefore(link.expiresAt())) throw new LinkExpiredException(code);
        repository.recordClick(code, now, truncate(referrer, 512));
        return link;
    }

    public LinkStats stats(String code) {
        get(code);
        return repository.stats(code, 10);
    }

    public void delete(String code) {
        if (!repository.delete(code)) throw new LinkNotFoundException(code);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.isBlank()) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
