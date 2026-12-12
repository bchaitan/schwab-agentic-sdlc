package dev.agentic.shortener.web;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.Link;
import dev.agentic.shortener.domain.LinkStats;
import dev.agentic.shortener.service.LinkService;
import dev.agentic.shortener.web.LinkDtos.CreateLinkRequest;
import dev.agentic.shortener.web.LinkDtos.LinkResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

@Validated
@RestController
@RequestMapping("/api/v1/links")
public class LinkController {

    static final String CODE_PATTERN = "^[A-Za-z0-9_-]{3,32}$";

    private final LinkService service;
    private final String baseUrl;

    public LinkController(LinkService service, ShortenerProperties props) {
        this.service = service;
        this.baseUrl = props.baseUrl().replaceAll("/+$", "");
    }

    @PostMapping
    public ResponseEntity<LinkResponse> create(@Valid @RequestBody CreateLinkRequest request) {
        Link link = service.create(request.url(), request.customAlias(), request.expiresAt());
        return ResponseEntity.created(URI.create("/api/v1/links/" + link.code())).body(LinkResponse.of(link, baseUrl));
    }

    @GetMapping("/{code}")
    public LinkResponse get(@PathVariable @Pattern(regexp = CODE_PATTERN) String code) {
        return LinkResponse.of(service.get(code), baseUrl);
    }

    @GetMapping("/{code}/stats")
    public LinkStats stats(@PathVariable @Pattern(regexp = CODE_PATTERN) String code) {
        return service.stats(code);
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<Void> delete(@PathVariable @Pattern(regexp = CODE_PATTERN) String code) {
        service.delete(code);
        return ResponseEntity.noContent().build();
    }
}
