# Final engineering summary

**Outcome:** run COMPLETED; release recommendation READY FOR HUMAN SIGN-OFF (overall risk MEDIUM); tests 183/183 passed.

### Plan and rationale

**Goal:** Production-Ready URL Shortener Service with Click Analytics. Design and implement a production-ready, internet-safe HTTP URL shortener service in Java 17 and Spring Boot 3. The service must allow clients to create short links for validated public HTTP/HTTPS URLs while issuing a per-link secret management token, redirect visitors via short codes while durably recording every click's UTC timestamp and referrer, expose token-protected endpoints for link lookup, deletion, and click analytics (total clicks, daily UTC counts, top referrers, recent clicks), enforce SSRF/redirect abuse defenses and IP-based creation flood rate limiting, and expose health checks using only policy-approved Maven dependencies.

**Approach:** Layered Java 17 and Spring Boot 3 architecture for a production-ready URL shortener with durable click analytics, using Spring Web, Spring Validation, Spring JDBC with schema.sql and file-backed H2, and Spring Boot Actuator/Micrometer within the strict Maven allowlist. The design enforces SSRF-safe target URL validation, 256-bit SHA-256 hashed per-link management tokens, bounded in-memory per-IP creation rate limiting, defensive HTTP headers, and anti-cached HTTP 302 redirects backed by indexed UTC click persistence.

**Plan:** 13 tasks, built in dependency order:

- T1 Project Scaffolding, Configuration Properties, Shared Beans, and Metrics
- T2 Domain Records, API DTOs, and Exceptions (after T1)
- T3 Database Schema and LinkRepository (JDBC) (after T1, T2)
- T4 ClickEventRepository and Analytical Queries (JDBC) (after T1, T2, T3)
- T5 Cryptographic TokenService and Base62 ShortCodeGenerator (after T1, T2)
- T6 SSRF-Safe TargetUrlValidator (after T1, T2)
- T7 Thread-Safe Bounded In-Memory Per-IP Rate Limiter (after T1, T2)
- T8 Core LinkService (Creation, Collision Retry, Auth, and Deletion) (after T1, T2, T3, T5, T6)
- T9 AnalyticsService (Click Persistence and Aggregated Metrics) (after T1, T2, T4, T8)
- T10 WebSecurityFilter and GlobalExceptionHandler (after T1, T2)
- T11 LinkManagementController (/api/v1/links) (after T1, T2, T5, T7, T8, T9, T10)
- T12 Public RedirectController (GET /{code}) (after T1, T2, T9, T10)
- T13 End-to-End, Concurrency, Actuator, and Restart Durability Integration Tests (after T1, T3, T4, T11, T12)

**Key decisions**

| Stage | Decision | Rationale |
|---|---|---|
| requirements | **D-REQ-1** Issue a cryptographically random per-link secret management token once upon link creation and require it via header authentication for link lookup, analytics, and deletion; store only a SHA-256 hash of the token at rest. | Directly incorporates human clarification AMB-1 while keeping link creation frictionless and ensuring only the creator holding the per-link secret token can inspect metadata, view analytics, or delete the link. |
| requirements | **D-REQ-2** Perform redirects using HTTP 302 Found with explicit anti-caching headers. | The specification requires every redirect to be recorded as a click event; temporary 302 redirects with no-store cache directives guarantee repeat visits hit the server. |
| requirements | **D-REQ-3** Use Spring Data JPA / JDBC with file-backed H2 configured via externalized Spring datasource properties for durable runtime persistence, and in-memory H2 for automated tests. | H2 is the only relational database engine on the approved Maven allowlist; configuring H2 in file-backed mode (with AUTO_SERVER/durable file path configurable via environment properties and schema initialization) satisfies durable persistence while strictly complying with organisation dependency policy. |
| requirements | **D-REQ-4** Implement a thread-safe in-memory per-IP rate limiter with configurable window, burst capacity, and bounded eviction to protect link creation against floods. | Organisation policy explicitly mandates implementing small utilities such as rate limiters in-house rather than introducing non-allowlisted dependencies. |
| requirements | **D-REQ-5** Validate target URLs syntactically and semantically without making outbound HTTP connections: allow only http and https schemes, enforce max length of 2048 chars, disallow embedded userinfo credentials, disallow self-redirects to the service host, and block localhost, loopback, link-local, private IP literals, and resolved internal/metadata addresses. | Internet-facing URL shorteners are prime targets for open-redirect phishing loops, XSS schemes, and internal network/metadata redirection attacks. |
| design | **D-DES-1** Use Spring JDBC (JdbcTemplate) with schema.sql migrations against a configurable file-backed H2 datasource for runtime durability, storing both UTC clicked_at timestamp and UTC click_date date on click_events. | Using spring-boot-starter-jdbc (JdbcTemplate) with explicit schema.sql and file-backed H2 in production (and isolated in-memory H2 in tests) keeps SQL aggregations simple, fast, and deterministic while complying strictly with the approved dependency allowlist. Storing an explicit UTC click_date DATE column computed in Java from Instant at ZoneOffset.UTC eliminates JVM/database local timezone drift in daily analytics. |
| design | **D-DES-2** Generate 8-character Base62 short codes using SecureRandom with up to 5 collision retries against the database UNIQUE constraint, and restrict redirect path matching via regex and reserved-word checks. | An 8-character Base62 code generated via SecureRandom provides 62^8 (~2.18e14) keyspace, preventing enumeration while meeting the >= 7 character requirement. Constraining GET /{code:[0-9A-Za-z]{7,16}} and rejecting reserved words (api, actuator, error) prevents routing collisions with management and operational endpoints. |
| design | **D-DES-3** Authenticate per-link management endpoints via Authorization: Bearer or X-Management-Token using SHA-256 hashed 256-bit tokens and constant-time comparison, returning 404 if link is absent, 401 if token is missing, and 403 if token is invalid. | Issuing a 32-byte (256-bit) SecureRandom token encoded as Base64URL, storing only its SHA-256 hash, accepting either Authorization: Bearer <token> or X-Management-Token headers, and verifying via MessageDigest.isEqual satisfies NFR-1, AC-7, AC-9, and AC-10. Checking link existence first ensures non-existent/deleted codes return 404, missing tokens return 401, and invalid tokens for existing links return 403. |
| design | **D-DES-4** Validate target URLs purely via URI parsing, hostname/self-host policy, IP literal range analysis, and configurable DNS address inspection without performing any outbound HTTP requests. | Combining strict URI syntax checks (http/https only, <= 2048 chars, no userinfo, no ASCII control/CRLF chars, non-self host) with comprehensive IPv4/IPv6/mapped-IPv6 range blocking (loopback, unspecified, RFC1918, RFC4193, link-local/169.254.169.254 metadata, CGNAT, multicast, broadcast) and internal hostname denylisting prevents open-redirect abuse and SSRF without making outbound HTTP connections. |
| design | **D-DES-5** Respond to GET /{code} with HTTP 302 Found, explicit no-store caching headers, and synchronous durable click-event persistence including sanitized Referer truncated to 512 chars. | Returning HTTP 302 Found with Cache-Control: no-store, no-cache, must-revalidate, max-age=0 and Pragma: no-cache forces every visit through the endpoint, and writing the click row synchronously within a short JDBC transaction guarantees every successful redirect is durably persisted. |
| design | **D-DES-6** Enforce a bounded-memory per-IP rate limiter (default 20 requests/minute, max 10,000 tracked IPs) on POST /api/v1/links, returning HTTP 429 with Retry-After seconds when exceeded. | A self-contained synchronized/lock-striped sliding-window rate limiter defaulting to 20 creations per 60-second window per IP and capped at 10,000 tracked IPs (evicting expired entries first, then oldest LRU entry) bounds heap memory strictly. Using request.getRemoteAddr() by default (with optional trustForwardedHeaders config for trusted proxies) prevents header-spoofing bypasses. |
| design | **D-DES-7** Default analytics limits to topLimit=10 and recentLimit=20 (configurable via query params in range 1..100), normalizing absent referrers as 'direct' in topReferrers and null in recentClicks. | Bounding topReferrers (default 10, max 100) and recentClicks (default 20, max 100) keeps responses predictable and fast. Grouping null referrers as 'direct' in topReferrers while returning null for missing referrers in recentClicks satisfies FR-5, FR-8, and AC-8 cleanly. |
| design | **D-DES-8** Implement DELETE /api/v1/links/{code} as an immediate hard delete cascading to click_events, without automatic TTL expiration. | Executing a hard DELETE on short_links with ON DELETE CASCADE to click_events permanently purges both the link and its analytics atomically with no automatic TTL expiration. |
| plan | **D-PLAN-1** Initialize database schema via src/main/resources/schema.sql (with CREATE TABLE IF NOT EXISTS and CREATE INDEX IF NOT EXISTS) and implement repositories with Spring JdbcTemplate against file-backed H2 in runtime and isolated in-memory H2 in tests. | Spring Boot's built-in SQL initialization via schema.sql paired with spring-boot-starter-jdbc (JdbcTemplate) and file-backed H2 satisfies durable storage, atomic cascading deletes, and indexed UTC analytics queries using exclusively allowlisted dependencies. |
| plan | **D-PLAN-2** Register shared Clock (UTC), SecureRandom, DnsResolver, and ShortenerMetrics beans in T1 scaffolding so all services share consistent, testable infrastructure. | Providing java.time.Clock, java.security.SecureRandom, and a functional com.shortener.config.DnsResolver bean from T1 AppConfig allows downstream tasks to deterministically test time-window eviction, token generation, and DNS resolution without network calls. |
| plan | **D-PLAN-3** Enforce request body size limits in WebSecurityFilter via both Content-Length check and a bounded ServletInputStream wrapper, returning HTTP 413 Payload Too Large as structured JSON. | Wrapping the servlet request input stream in WebSecurityFilter to enforce a strict byte limit (default 8192 bytes) alongside Content-Length inspection protects the service against oversized payload floods regardless of transfer encoding. |
| plan | **D-PLAN-4** Include a dedicated restart durability integration test using a JUnit @TempDir file-backed H2 URL across two sequential Spring context lifecycles. | Starting two sequential Spring ApplicationContexts pointed at the same temporary H2 database file in JUnit @TempDir deterministically proves durable persistence across restarts without polluting the workspace. |

35 more decisions were made during implementation, testing and documentation; see the decision lineage in `REPORT.md`.

### Artifacts

| Stage | Status | Produced by | Document |
|---|---|---|---|
| requirements | SUCCEEDED | gemini:gemini-4-carbon | `artifacts/requirements.md` |
| impact_analysis | SKIPPED | - | `artifacts/impact_analysis.md` |
| design | SUCCEEDED | gemini:gemini-4-carbon | `artifacts/design.md` |
| plan | SUCCEEDED | gemini:gemini-4-carbon | `artifacts/plan.md` |
| implement | SUCCEEDED | gemini:gemini-4-neon | `artifacts/implement.md` |
| test | SUCCEEDED | deterministic:maven-surefire | `artifacts/test.md` |
| security_review | SUCCEEDED | deterministic:policy-engine | `artifacts/security_review.md` |
| docs | SUCCEEDED | gemini:gemini-4-carbon | `artifacts/docs.md` |
| release_review | SUCCEEDED | deterministic:release-checklist | `artifacts/release_review.md` |

The generated code is in the run workspace (`code/` in the ZIP download); every earlier artifact version is under `artifacts/history/`.

### Risks and trade-offs

**Risks**

- DNS Rebinding on Redirect Targets: A public domain that passes validation at creation time could later resolve in a visitor's browser to an internal IP; mitigated by strict hostname/IP literal validation at creation, optional server-side DNS address validation, and never making server-side HTTP requests.
- Single-Node H2 File Locking and Write Contention: Embedded file-backed H2 limits horizontal multi-instance scaling and very high write concurrency; mitigated by lightweight indexed JDBC inserts and externalized Spring datasource configuration allowing straightforward migration once other JDBC drivers are allowlisted.
- In-Memory Rate Limiter Eviction Under Extreme DDoS: When unique attacker IPs exceed maxTrackedIps (10,000) within a single 60-second window, LRU eviction could reset counters for older IPs; mitigated by purging expired windows before LRU eviction, keeping per-entry state tiny, and recommending upstream edge/WAF throttling in production.
- X-Forwarded-For Spoofing Behind Misconfigured Proxies: Trusting forwarded headers directly from the internet allows trivial IP rotation; mitigated by defaulting trustForwardedHeaders to false and relying on socket remoteAddr unless explicitly enabled behind a trusted reverse proxy.

**Trade-offs**

| Decision | Chosen | Main alternative rejected |
|---|---|---|
| D-REQ-1 | Issue a cryptographically random per-link secret management token once upon link creation and require it via header authentication for link lookup, analytics, and deletion; store only a SHA-256 hash of the token at rest. | Global API key shared by all callers (rejected: contradicts human clarification AMB-1 and fails to isolate tenants/users per link). |
| D-REQ-2 | Perform redirects using HTTP 302 Found with explicit anti-caching headers. | HTTP 301 Moved Permanently (rejected: browsers cache 301 redirects indefinitely, causing subsequent visits to skip the service and breaking mandatory click recording). |
| D-REQ-3 | Use Spring Data JPA / JDBC with file-backed H2 configured via externalized Spring datasource properties for durable runtime persistence, and in-memory H2 for automated tests. | PostgreSQL/MySQL driver dependency (rejected: neither driver is in the organisation Maven dependency allowlist). |
| D-REQ-4 | Implement a thread-safe in-memory per-IP rate limiter with configurable window, burst capacity, and bounded eviction to protect link creation against floods. | Bucket4j or Resilience4j rate limiter (rejected: outside the approved Maven dependency allowlist). |
| D-REQ-5 | Validate target URLs syntactically and semantically without making outbound HTTP connections: allow only http and https schemes, enforce max length of 2048 chars, disallow embedded userinfo credentials, disallow self-redirects to the service host, and block localhost, loopback, link-local, private IP literals, and resolved internal/metadata addresses. | Perform outbound HTTP validation/preview check against target URL (rejected: introduces direct SSRF vulnerability and latency). |
| D-DES-1 | Use Spring JDBC (JdbcTemplate) with schema.sql migrations against a configurable file-backed H2 datasource for runtime durability, storing both UTC clicked_at timestamp and UTC click_date date on click_events. | spring-boot-starter-data-jpa with Hibernate ORM (rejected: adds ORM overhead and H2/Hibernate dialect variance for UTC date grouping and cascading bulk deletes). |
| D-DES-2 | Generate 8-character Base62 short codes using SecureRandom with up to 5 collision retries against the database UNIQUE constraint, and restrict redirect path matching via regex and reserved-word checks. | Sequential auto-increment ID encoded in Base62 (rejected: makes link URLs predictable and enumerable by attackers). |
| D-DES-3 | Authenticate per-link management endpoints via Authorization: Bearer or X-Management-Token using SHA-256 hashed 256-bit tokens and constant-time comparison, returning 404 if link is absent, 401 if token is missing, and 403 if token is invalid. | Store plaintext management tokens (rejected: violates NFR-1 and exposes secrets on database compromise). |
| D-DES-4 | Validate target URLs purely via URI parsing, hostname/self-host policy, IP literal range analysis, and configurable DNS address inspection without performing any outbound HTTP requests. | Perform an outbound HEAD/GET request to verify target URL reachability (rejected: introduces direct SSRF vulnerability and violates AC-3 and NFR-2). |
| D-DES-5 | Respond to GET /{code} with HTTP 302 Found, explicit no-store caching headers, and synchronous durable click-event persistence including sanitized Referer truncated to 512 chars. | HTTP 301 Moved Permanently (rejected: cached indefinitely by browsers, bypassing server-side click tracking). |
| D-DES-6 | Enforce a bounded-memory per-IP rate limiter (default 20 requests/minute, max 10,000 tracked IPs) on POST /api/v1/links, returning HTTP 429 with Retry-After seconds when exceeded. | Bucket4j or Resilience4j (rejected: disallowed by Maven dependency allowlist). |
| D-DES-7 | Default analytics limits to topLimit=10 and recentLimit=20 (configurable via query params in range 1..100), normalizing absent referrers as 'direct' in topReferrers and null in recentClicks. | Unbounded analytics lists (rejected: large click histories could produce oversized JSON payloads and high memory pressure). |
| D-DES-8 | Implement DELETE /api/v1/links/{code} as an immediate hard delete cascading to click_events, without automatic TTL expiration. | Soft-delete flag on short_links (rejected: retains sensitive link/click data unnecessarily and complicates unique code cleanup; AMB-5 proposes permanent hard delete). |
| D-PLAN-1 | Initialize database schema via src/main/resources/schema.sql (with CREATE TABLE IF NOT EXISTS and CREATE INDEX IF NOT EXISTS) and implement repositories with Spring JdbcTemplate against file-backed H2 in runtime and isolated in-memory H2 in tests. | spring-boot-starter-data-jpa with Hibernate entities (rejected: unnecessary ORM complexity for two tables and dialect differences in UTC date grouping and cascading deletes) |
| D-PLAN-2 | Register shared Clock (UTC), SecureRandom, DnsResolver, and ShortenerMetrics beans in T1 scaffolding so all services share consistent, testable infrastructure. | Hardcode InetAddress.getAllByName directly inside TargetUrlValidator (rejected: makes deterministic unit testing of DNS rebinding/private IP resolution brittle and slow in offline CI environments) |
| D-PLAN-3 | Enforce request body size limits in WebSecurityFilter via both Content-Length check and a bounded ServletInputStream wrapper, returning HTTP 413 Payload Too Large as structured JSON. | Rely solely on Content-Length header check for request size limiting (rejected: chunked transfer encoding omits Content-Length and could bypass a header-only check) |
| D-PLAN-4 | Include a dedicated restart durability integration test using a JUnit @TempDir file-backed H2 URL across two sequential Spring context lifecycles. | Test only against in-memory H2 (rejected: fails to verify AC-12 requiring links and click events to survive application restarts on a file-backed H2 store) |

### Failures handled in this run

| What happened | How it was handled |
|---|---|
| 4 developer task(s) failed their first test check | fixed with the errors fed back; 0 still failing at the end (see the tests table below) |

The failure scenarios the orchestrator is built for are listed in `docs/ENGINEERING_SUMMARY.md`.

### Validation

- Tests (Maven): 183 passed, 0 failed, 0 errors, 0 skipped, of 183.
- Policy and security scan (secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size): no findings.
- Per-task checks during development: 13 of 13 tasks passed their own tests.

**Tests run after each developer task**

| Task | Test classes | Right after the task | After fixes | Final recheck |
|---|---|---|---|---|
| T1 | UrlShortenerApplicationTests | does not compile | passed 2/2 | - |
| T2 | DtoValidationTest | passed 5/5 | - | - |
| T3 | LinkRepositoryTest | passed 8/8 | - | - |
| T4 | ClickEventRepositoryTest | passed 6/6 | - | - |
| T5 | TokenServiceTest, ShortCodeGeneratorTest | does not compile | passed 15/15 | - |
| T6 | TargetUrlValidatorTest | passed 81/81 | - | - |
| T7 | IpRateLimiterTest | passed 10/10 | - | - |
| T8 | LinkServiceTest | passed 14/14 | - | - |
| T9 | AnalyticsServiceTest | passed 8/8 | - | - |
| T10 | WebSecurityAndExceptionHandlerTest | does not compile | passed 14/14 | - |
| T11 | LinkManagementControllerTest | passed 15/15 | - | - |
| T12 | RedirectControllerTest | passed 5/5 | - | - |
| T13 | UrlShortenerEndToEndIT, FilePersistenceRestartIT | does not compile | passed 6/6 | - |

- Requirements traceability: **0 of 17 requirements verified by passing tests**; the plan does not link tasks to requirements (made before traceability was added). Each requirement's tasks, tests and result are in `TRACEABILITY.md`.
- Release checklist: 6 of 6 items met.
- Human approvals: 3 approved.
- Audit hash chain: verified intact.

### Governance, observability and reliability

| Requirement | How the orchestrator meets it | In this run |
|---|---|---|
| Security guardrails | Deterministic policy engine on every change set: secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size. HIGH findings fail the stage gate, so the change cannot move on. | no findings |
| Compliance | Dependency allowlist, protected paths (`.github/`, `.mvn/`, `mvnw`, `policy/`, `infra/`), per-agent write scopes, and a block on edits to files the model was not shown or outside the source tree. | 0 unseen-file edit(s) and 0 invalid path(s) blocked |
| Change control | Every stage has a gate; risky stages need human approval by risk level; release always needs sign-off. Each checkpoint is a git commit, so any stage can be rolled back. Changed-line cap per run. | 3 approval(s) requested, 3 decided by a human, 0 auto-approved (ceiling: none); 0 gate failure(s) |
| Audit-grade observability and traceability | Requirements traceability matrix (`TRACEABILITY.md`: each requirement to its tasks, tests and result); append-only, hash-chained audit log of every event; every decision is linked to the artifact that made it (decision lineage); every model call is logged with provider, model, tokens, latency and outcome. | 85 audit events, chain verified intact; 57 decisions; 22 model calls (0 failed over to a fallback) |
| Reliability metrics | Computed from the store for every run (full table in `REPORT.md` and `metrics.json`). | stage success rate 100%, first-pass yield 100%, 0 retries, 0 rollbacks, MTTR 0s, end-to-end 31m 35s (machine 25m 23s, waiting for humans 6m 14s) |
| Dynamic re-planning | When an upstream artifact changes (amended requirement, rejected approval, QA feedback), every downstream stage is marked stale and re-run, and its approvals are voided. QA failures go back to only the tasks that caused them. | 0 re-plan(s), 0 feedback loop(s), 0 requirement amendment(s), requirement revision 1 |
| Controlled agent autonomy | Agents only propose; the orchestrator applies changes inside each agent's write scope. Budgets cap model calls, run time and changed lines; a safe stop halts at the next checkpoint. | 0 budget stop(s), 0 safe stop(s), 1 clarification request(s) to a human |

### Assumptions

Answered by a human: AMB-1.

Made by the agents and not confirmed by a human:

- **AMB-2** Use HTTP 302 Found with Cache-Control: no-store, no-cache, must-revalidate so browsers and proxies do not cache redirects and bypass click tracking. (open question: Should short-link redirection use HTTP 302 Found (temporary) or HTTP 301 Moved Permanently?)
- **AMB-3** Default topReferrers to top 10 entries and recentClicks to the 20 most recent click events, allowing optional bounded query parameters (e.g., topLimit and recentLimit up to 100). (open question: What default and maximum item limits should apply to topReferrers and recentClicks in the analytics response?)
- **AMB-4** Enforce a configurable per-IP token-bucket/sliding-window rate limit defaulting to 20 link creations per minute per client IP, returning HTTP 429 with Retry-After. (open question: What exact rate-limit threshold and window should protect the link creation endpoint against floods?)
- **AMB-5** Delete links strictly via hard delete (cascading to click events) upon DELETE request, with no automatic TTL expiration unless specified later. (open question: Should links expire automatically after a TTL, and should deletion permanently purge associated click analytics?)
- **D-REQ-2** Perform redirects using HTTP 302 Found with explicit anti-caching headers.
- **D-REQ-3** Use Spring Data JPA / JDBC with file-backed H2 configured via externalized Spring datasource properties for durable runtime persistence, and in-memory H2 for automated tests.
- **D-REQ-4** Implement a thread-safe in-memory per-IP rate limiter with configurable window, burst capacity, and bounded eviction to protect link creation against floods.
- **D-DES-1** Use Spring JDBC (JdbcTemplate) with schema.sql migrations against a configurable file-backed H2 datasource for runtime durability, storing both UTC clicked_at timestamp and UTC click_date date on click_events.
- **D-DES-5** Respond to GET /{code} with HTTP 302 Found, explicit no-store caching headers, and synchronous durable click-event persistence including sanitized Referer truncated to 512 chars.
- **D-DES-6** Enforce a bounded-memory per-IP rate limiter (default 20 requests/minute, max 10,000 tracked IPs) on POST /api/v1/links, returning HTTP 429 with Retry-After seconds when exceeded.
- **D-DES-7** Default analytics limits to topLimit=10 and recentLimit=20 (configurable via query params in range 1..100), normalizing absent referrers as 'direct' in topReferrers and null in recentClicks.
- **D-DES-8** Implement DELETE /api/v1/links/{code} as an immediate hard delete cascading to click_events, without automatic TTL expiration.
- **D-PLAN-3** Enforce request body size limits in WebSecurityFilter via both Content-Length check and a bounded ServletInputStream wrapper, returning HTTP 413 Payload Too Large as structured JSON.
- **D-IMPL-T6-2** Fail closed with InvalidUrlException and increment link.validation.failures when resolveDns is true and DnsResolver throws UnknownHostException or returns no addresses.
- **D-IMPL-T8-1** LinkService.createLink attempts short-code generation and insertion up to properties.maxCollisionRetries() total times on DuplicateKeyException before failing with IllegalStateException.
- **D-DOC-2** Assume standard Spring Boot HTTP port 8080, packaged executable JAR output in target/ (e.g., target/url-shortener-0.0.1-SNAPSHOT.jar), and configuration prefix app.shortener for AppProperties fields.

### Limitations

- Out of scope for this change: User registration, login sessions, OAuth2/OIDC identity integration, and multi-link user dashboards.; Web UI / HTML frontend pages (service exposes REST JSON APIs and HTTP redirect endpoints).; Custom vanity aliases, QR code generation, and link target editing/updating after creation.; Geo-IP enrichment or User-Agent device/browser fingerprinting in click analytics.; Distributed multi-node Redis rate limiting or external message brokers (disallowed by Maven dependency allowlist)..
- 16 assumption(s) were made without a human answer (see Assumptions); the result holds only if they are right.
- The code was written by language models and checked by automated tests and policy rules only; it still needs human code review before production.

