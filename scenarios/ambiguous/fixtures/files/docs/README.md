# URL Shortener Service

A small, production-minded URL shortener: create short links, redirect, and see click analytics.
Built with Java 17, Spring Boot 3 and an embedded H2 database (PostgreSQL-compatible mode).

## Run

```bash
./mvnw spring-boot:run            # or: mvn spring-boot:run
curl -s -X POST localhost:8080/api/v1/links -H 'Content-Type: application/json' -d '{"url":"https://example.com/docs"}'
```

## API

| Method | Path | Description |
|---|---|---|
| POST | `/api/v1/links` | Create a short link. Body: `{"url": "https://..."}`. Returns `201` with `code`, `shortUrl`, `targetUrl`, `createdAt`. |
| GET | `/{code}` | `307` redirect to the target URL; records a click (referrer, timestamp). |
| GET | `/api/v1/links/{code}` | Link metadata. |
| GET | `/api/v1/links/{code}/stats` | `totalClicks`, `clicksByDay`, `topReferrers`. |
| DELETE | `/api/v1/links/{code}` | Delete a link and its click history (`204`). |
| GET | `/healthz` | Liveness. |
| GET | `/readyz` | Readiness: `503` if the database is down; reports `analytics: DEGRADED` while click writes are backing off. |
| GET | `/api/v1/ops/reliability` | Analytics buffer (pending, recorded, dropped, flush failures) and link-cache size. |

Errors are returned as RFC 9457 `application/problem+json`. See [docs/API.md](docs/API.md) for examples.

## Configuration

| Property | Env override | Default |
|---|---|---|
| `shortener.base-url` | `SHORTENER_BASE_URL` | `http://localhost:8080` |
| `spring.datasource.url` | `SHORTENER_DB_URL` | file-backed H2 in `./data` |
| `shortener.code-length` | | `7` (base62 → 3.5 trillion codes) |
| `shortener.rate-limit.capacity` / `refill-per-minute` | | `60` / `60` per client IP on link creation |
| `shortener.analytics.queue-capacity` | | `10000` buffered click events |
| `shortener.analytics.flush-batch-size` / `flush-interval-ms` | | `500` / `500` |
| `shortener.link-cache-size` | | `10000` recently resolved links |

## Design notes

- **Codes** are random base62 from `SecureRandom`; collisions are detected by the primary key and retried (max 5), never overwritten.
- **Redirects** use `307` with `Cache-Control: no-store` so every click reaches the service and is counted.
- **URL safety**: only `http`/`https`, no credentials in URLs, no loopback/private/link-local hosts, no links back to the shortener.
- **Reliability** (see [docs/RELIABILITY.md](docs/RELIABILITY.md)): redirects never wait on or fail because of
  analytics; click events are buffered, batched and retried with backoff; hot links keep redirecting through a
  short database outage from an LRU cache; unknown links return `503` (not a misleading `404`) during an outage.
- **Rate limiting**: per-client token bucket on `POST /api/v1/links` (in-memory, per instance).
- **Traceability**: every response carries `X-Request-Id` (propagated if supplied), also placed in the logging MDC.

## Test

```bash
./mvnw test
```

Unit tests cover URL validation, code generation and collision handling; integration tests (MockMvc + H2) cover
the full create → redirect → stats → delete flow, validation errors, health, request ids and rate limiting.
