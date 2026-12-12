# Changelog

## 1.1.0 — 2026-12-12

### Changed (reliability)
- Click analytics are recorded asynchronously through a bounded buffer with batched writes and retry/backoff;
  a failing or slow analytics write can no longer fail or delay a redirect.
- Redirects for recently resolved links are served from an LRU cache when the database is unavailable; unknown
  links return `503` with `Retry-After` instead of `404` during an outage.
- `/readyz` reports analytics degradation; new `/api/v1/ops/reliability` endpoint.

## 1.0.0 — 2026-12-12

### Added
- Create, resolve (307 redirect), inspect and delete short links.
- Click analytics: total clicks, clicks by day, top referrers.
- URL safety validation (scheme allowlist, private/loopback host blocking, self-link prevention).
- Per-client rate limiting on link creation; request-id propagation; liveness and readiness endpoints.
