package dev.agentic.shortener;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.CodeSpaceExhaustedException;
import dev.agentic.shortener.domain.Link;
import dev.agentic.shortener.repository.LinkRepository;
import dev.agentic.shortener.service.CodeGenerator;
import dev.agentic.shortener.service.LinkService;
import dev.agentic.shortener.service.UrlValidator;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LinkServiceTest {

    private final ShortenerProperties props = new ShortenerProperties("http://sho.rt", 7, 2048, new ShortenerProperties.RateLimit(10, 10));
    private final LinkRepository repo = mock(LinkRepository.class);
    private final CodeGenerator codes = mock(CodeGenerator.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"), ZoneOffset.UTC);
    private final LinkService service = new LinkService(repo, codes, new UrlValidator(props), clock);

    @Test
    void retriesWithANewCodeOnCollisionInsteadOfOverwriting() {
        when(codes.next()).thenReturn("AAAAAAA", "BBBBBBB");
        doThrow(new DuplicateKeyException("dup")).doNothing().when(repo).insert(any(Link.class));

        Link link = service.create("https://example.com");

        assertThat(link.code()).isEqualTo("BBBBBBB");
        verify(repo, times(2)).insert(any(Link.class));
    }

    @Test
    void givesUpAfterBoundedAttempts() {
        when(codes.next()).thenReturn("AAAAAAA");
        doThrow(new DuplicateKeyException("dup")).when(repo).insert(any(Link.class));

        assertThatThrownBy(() -> service.create("https://example.com")).isInstanceOf(CodeSpaceExhaustedException.class);
        verify(repo, times(5)).insert(any(Link.class));
    }

    @Test
    void customAliasConflictIsReportedNotOverwritten() {
        doThrow(new DuplicateKeyException("dup")).when(repo).insert(any(Link.class));

        assertThatThrownBy(() -> service.create("https://example.com", "taken", null))
                .isInstanceOf(dev.agentic.shortener.domain.AliasConflictException.class);
        verify(repo, times(1)).insert(any(Link.class));
    }

    @Test
    void expiredLinksAreNotFollowedOrCounted() {
        when(repo.findByCode("old")).thenReturn(java.util.Optional.of(
                new Link("old", "https://example.com", clock.instant().minusSeconds(100), clock.instant().minusSeconds(1))));

        assertThatThrownBy(() -> service.resolve("old", null)).isInstanceOf(dev.agentic.shortener.domain.LinkExpiredException.class);
        verify(repo, never()).recordClick(any(), any(), any());
    }
}
