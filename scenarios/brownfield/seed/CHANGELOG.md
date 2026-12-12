# Changelog

## 1.0.0 — 2026-12-12

### Added
- Create, resolve (307 redirect), inspect and delete short links.
- Click analytics: total clicks, clicks by day, top referrers.
- URL safety validation (scheme allowlist, private/loopback host blocking, self-link prevention).
- Per-client rate limiting on link creation; request-id propagation; liveness and readiness endpoints.
