# Requirements traceability: `greenfield-mxnjemmw-18f8`

**0 of 23 requirements verified by passing tests**; the plan does not link tasks to requirements (made before traceability was added).

Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, and their latest result (per-task checks, and the final full test run).

| Requirement | Type | Priority | Tasks | Tests | Status |
|---|---|---|---|---|---|
| **FR-1** POST /api/links accepts a JSON body with a long URL and returns 201 with the short code, short URL and original URL. Only absolute http/https URLs are accepted. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-2** Short codes are unique, URL-safe, non-sequential (random, base62, 7+ chars) and collision-safe via a DB unique constraint with retry. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-3** GET /{code} responds with a 302 redirect to the stored original URL; unknown or deleted codes return 404. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-4** Every successful redirect records a click event (link, UTC timestamp, referrer from the Referer header, nullable) durably in the relational database; click recording failures must not break the redirect but must be logged and counted in a metric. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-5** GET /api/links/{code}/analytics returns total click count, clicks per day (UTC date, with optional from/to bounds, default last 30 days), top referrers (top N, default 10, with counts; missing referrer grouped as 'direct'), and the most recent clicks (default 20, max 100) with timestamps and referrers. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-6** GET /api/links/{code} returns link metadata (code, original URL, created-at, total clicks); 404 if absent. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-7** DELETE /api/links/{code} deletes the link and its click events and returns 204; 404 if absent. After deletion the short link returns 404. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-8** URL validation rejects non-http(s) schemes (javascript:, file:, data:, etc.), URLs with embedded credentials, over-length URLs (max 2048), and hosts that are localhost, literal private/loopback/link-local/metadata/reserved IPs, or resolve to such addresses (SSRF protection at creation time; the service never fetches the target itself). | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-9** Open-redirect protection: redirects only go to URLs stored and validated at creation, never to a URL taken from request parameters; stored URLs are not rewritten, and the redirect target must not point back at the service's own host (no redirect loops). | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-10** Link creation is rate limited per client IP (default 10 per minute, configurable) using an in-house limiter; excess requests get 429 with Retry-After. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-11** Health endpoints via Actuator: liveness and readiness (readiness includes database connectivity), plus metrics exposure for redirects, creations, rate-limit rejections. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-12** Consistent JSON error responses (status, error code, message) for validation errors, 404, 429 and 500 without leaking stack traces. | Functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **FR-13** Idempotent-ish behaviour is not required: submitting the same URL twice creates two distinct links. | Functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **FR-14** Optional link expiry time at creation. | Functional | COULD | - | - | not linked: this plan predates requirement links |
| **FR-15** Referrer values are truncated to a max length (e.g. 2048) and sanitized before storage; invalid values stored as null. | Functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **NFR-1** Durability: links and clicks are stored in a relational DB via Spring Data JPA/JDBC with schema.sql-managed schema; H2 file mode for default/dev, DB url configurable via environment for production RDBMS. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-2** Performance: redirect p95 under 50 ms at the service level with indexed lookups by code; click aggregation queries use indexes on (link_id, clicked_at). | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-3** Security: no secrets in code or repo; configuration via environment; security headers; input size limits; no stack traces in responses; the rate limiter uses the client IP, honouring X-Forwarded-For only when configured as behind a trusted proxy. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-4** Only allowlisted Maven dependencies are used; no changes to protected paths (.github/, .mvn/, mvnw, policy/, infra/). | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-5** Testing: JUnit 5 unit tests for validation, code generation, rate limiter and analytics; integration tests (MockMvc/SpringBootTest) for the full create-redirect-analytics-delete flow. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-6** Observability: structured logging with no PII beyond what is needed (full IPs not logged for clicks; client IP is not stored with clicks), Micrometer metrics. | Non-functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **NFR-7** Operability: stateless app instances except the in-memory rate limiter (documented limitation for multi-instance deployments); graceful shutdown enabled; Dockerfile not required. | Non-functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **NFR-8** All timestamps are stored and returned in UTC (ISO-8601); day bucketing uses UTC dates. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |

## Gaps

- **FR-1** not linked: this plan predates requirement links.
- **FR-2** not linked: this plan predates requirement links.
- **FR-3** not linked: this plan predates requirement links.
- **FR-4** not linked: this plan predates requirement links.
- **FR-5** not linked: this plan predates requirement links.
- **FR-6** not linked: this plan predates requirement links.
- **FR-7** not linked: this plan predates requirement links.
- **FR-8** not linked: this plan predates requirement links.
- **FR-9** not linked: this plan predates requirement links.
- **FR-10** not linked: this plan predates requirement links.
- **FR-11** not linked: this plan predates requirement links.
- **FR-12** not linked: this plan predates requirement links.
- **FR-13** not linked: this plan predates requirement links.
- **FR-14** not linked: this plan predates requirement links.
- **FR-15** not linked: this plan predates requirement links.
- **NFR-1** not linked: this plan predates requirement links.
- **NFR-2** not linked: this plan predates requirement links.
- **NFR-3** not linked: this plan predates requirement links.
- **NFR-4** not linked: this plan predates requirement links.
- **NFR-5** not linked: this plan predates requirement links.
- **NFR-6** not linked: this plan predates requirement links.
- **NFR-7** not linked: this plan predates requirement links.
- **NFR-8** not linked: this plan predates requirement links.

## Tasks to requirements

| Task | Requirements |
|---|---|

Links come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's text mentions). "Verified" means the linked tasks' own tests pass; it is not a human sign-off.
