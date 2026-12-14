# Requirements traceability: `greenfield-mxnk09hh-7855`

**0 of 17 requirements verified by passing tests**; the plan does not link tasks to requirements (made before traceability was added).

Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, and their latest result (per-task checks, and the final full test run).

| Requirement | Type | Priority | Tasks | Tests | Status |
|---|---|---|---|---|---|
| **FR-1** Provide an HTTP endpoint to submit a long target URL and create a short link with a unique URL-safe short code (e.g., Base62, at least 7 characters generated securely with collision retry) and return the short code, full short URL, original URL, UTC creation timestamp, and a one-time secret management token. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-2** Validate submitted target URLs: require valid http or https scheme, maximum length of 2048 characters, valid host, no embedded credentials, no self-referential shortener host, and rejection of localhost, loopback, private, link-local, multicast, or cloud-metadata IP addresses. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-3** Provide a public redirect endpoint (GET /{code}) that resolves an active short code and responds with HTTP 302 Found and Location set to the original URL, plus Cache-Control headers preventing client/proxy caching. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-4** Return HTTP 404 Not Found when a requested short code does not exist or has been deleted, ensuring reserved paths (such as /api/** and /actuator/**) cannot collide with short codes. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-5** Durably persist a click event for every successful redirect containing the link identifier, UTC event timestamp, and sanitized HTTP Referer header (truncated to a safe maximum length, or recorded as null/direct when missing). | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-6** Provide a link lookup endpoint protected by the per-link secret management token that returns the link's short code, short URL, target URL, and UTC creation timestamp. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-7** Provide a link deletion endpoint protected by the per-link secret management token that permanently removes the short link and its associated click events so subsequent redirects and lookups return HTTP 404. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-8** Provide a per-link click analytics endpoint protected by the per-link secret management token returning: total click count, clicks per UTC calendar day, top referrers with click counts, and most recent click events with their UTC timestamps and referrers. | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-9** Expose deployment health checks (liveness/readiness including database connectivity) via Spring Boot Actuator (/actuator/health). | Functional | MUST | - | - | not linked: this plan predates requirement links |
| **FR-10** Expose operational metrics (link creations, redirects, rate-limit rejections, validation failures) via Micrometer and Actuator. | Functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **NFR-1** Security - Token Protection: Generate per-link management tokens using SecureRandom (>= 128 bits of entropy), store only cryptographic hashes (SHA-256) in the database, and verify tokens using constant-time comparison. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-2** Security - SSRF and Open-Redirect Hardening: Never issue server-side HTTP fetches to user-supplied URLs; sanitize Location and Referer handling against CRLF/header injection; include defensive HTTP security headers (X-Content-Type-Options: nosniff, X-Frame-Options: DENY, Referrer-Policy). | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-3** Abuse & Flood Protection: Enforce configurable IP-based rate limiting on link creation (returning HTTP 429 with Retry-After) with bounded memory usage so attacker IP churn cannot exhaust heap memory, and enforce request body size limits. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-4** Durability & Data Integrity: Persist links and click events atomically in a durable relational store (file-backed H2 by default via standard JDBC/JPA configuration) with appropriate indexes on short code and (link_id, clicked_at) for fast redirects and analytics queries. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-5** Policy & Stack Compliance: Build on Java 17, Spring Boot 3, Maven, and JUnit 5 using exclusively allowlisted Maven dependencies without modifying protected repository paths. | Non-functional | MUST | - | - | not linked: this plan predates requirement links |
| **NFR-6** Observability & Error Handling: Return consistent, structured JSON error responses (without stack traces or internal secrets) across validation, authentication, not-found, rate-limit, and unexpected error paths. | Non-functional | SHOULD | - | - | not linked: this plan predates requirement links |
| **NFR-7** Concurrency & Performance: Ensure short-code generation, click recording, and rate limiting are thread-safe under concurrent load without lost click counts or duplicate short codes. | Non-functional | SHOULD | - | - | not linked: this plan predates requirement links |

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
- **NFR-1** not linked: this plan predates requirement links.
- **NFR-2** not linked: this plan predates requirement links.
- **NFR-3** not linked: this plan predates requirement links.
- **NFR-4** not linked: this plan predates requirement links.
- **NFR-5** not linked: this plan predates requirement links.
- **NFR-6** not linked: this plan predates requirement links.
- **NFR-7** not linked: this plan predates requirement links.

## Tasks to requirements

| Task | Requirements |
|---|---|

Links come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's text mentions). "Verified" means the linked tasks' own tests pass; it is not a human sign-off.
