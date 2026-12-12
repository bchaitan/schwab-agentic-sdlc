package dev.agentic.shortener.web;

import dev.agentic.shortener.service.ClickRecorder;
import dev.agentic.shortener.service.LinkCache;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Operational visibility: analytics buffer health and cache occupancy. */
@RestController
public class OpsController {

    private final ClickRecorder clicks;
    private final LinkCache cache;

    public OpsController(ClickRecorder clicks, LinkCache cache) {
        this.clicks = clicks;
        this.cache = cache;
    }

    @GetMapping("/api/v1/ops/reliability")
    public Map<String, Object> reliability() {
        return Map.of("analytics", clicks.snapshot(), "linkCacheEntries", cache.size());
    }
}
