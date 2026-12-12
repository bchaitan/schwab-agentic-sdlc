package dev.agentic.shortener.web;

import dev.agentic.shortener.repository.LinkRepository;
import dev.agentic.shortener.service.ClickRecorder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Liveness (process is up) vs readiness (dependencies answer) for the load balancer / orchestrator. */
@RestController
public class HealthController {

    private final LinkRepository repository;
    private final ClickRecorder clicks;

    public HealthController(LinkRepository repository, ClickRecorder clicks) {
        this.repository = repository;
        this.clicks = clicks;
    }

    @GetMapping("/healthz")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            if (repository.ping()) {
                // analytics backlog degrades but does not fail readiness: redirects still work
                String analytics = clicks.snapshot().degraded() ? "DEGRADED" : "UP";
                return ResponseEntity.ok(Map.of("status", "READY", "database", "UP", "analytics", analytics));
            }
        } catch (RuntimeException e) {
            // fall through to 503
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "NOT_READY", "database", "DOWN"));
    }
}
