# Final engineering summary

**Outcome:** run COMPLETED; release recommendation READY FOR HUMAN SIGN-OFF (overall risk MEDIUM); tests 143/143 passed.

### Plan and rationale

**Goal:** URL Shortener Service with Click Analytics. Build a production-ready, internet-exposed URL shortener on Java 17 / Spring Boot 3 / Maven. Clients create short links for long http(s) URLs; visiting a short link issues an HTTP redirect to the original URL and durably records a click event (UTC timestamp, referrer). The service exposes per-link analytics (total clicks, clicks per day, top referrers, recent clicks), link lookup and deletion, and health endpoints. It must resist open-redirect and SSRF abuse, throttle link-creation floods, and be operable in production (metrics, health, structured errors, schema management) using only allowlisted dependencies.

**Approach:** Layered Spring Boot 3 / Java 17 monolith. Controllers (LinkController, RedirectController, AnalyticsController) call services (LinkService, ClickService, AnalyticsService, UrlValidator, ShortCodeGenerator) over Spring Data JPA / JdbcTemplate repositories, backed by a schema.sql-managed relational DB (H2 file by default). Cross-cutting pieces are written in-house to stay within the dependency allowlist: a servlet filter for per-IP fixed-window rate limiting on POST /api/links, an API-key filter for management endpoints, a security-headers filter, and a global exception handler returning JSON errors. Metrics go through Micrometer and health through Actuator with a readiness group that includes the DB. Only allowlisted dependencies are used: web, validation, data-jpa, actuator, micrometer-core, h2, test starter.

**Plan:** 14 tasks, built in dependency order:

- T1 Project scaffolding, config properties, shared beans
- T2 Domain entities, repositories and schema.sql (after T1)
- T3 Error model, exceptions and global exception handler (after T1)
- T4 IP classifier, short-code generator, referrer sanitizer (after T1)
- T5 HostResolver and UrlValidator (after T1, T3, T4)
- T6 Metrics wrapper and ClickService (after T1, T2, T4)
- T7 LinkService (after T1, T2, T3, T4, T5, T6)
- T8 AnalyticsService (after T1, T2, T3, T7)
- T9 InMemoryRateLimiter and ClientIpResolver (after T1)
- T10 Servlet filters and registration (after T1, T3, T6, T9)
- T11 Link and redirect controllers with DTOs (after T1, T3, T6, T7)
- T12 AnalyticsController (after T1, T3, T8)
- T13 Full-application integration tests (after T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12)
- T14 Health, persistence-restart tests and README (after T13)

**Key decisions**

| Stage | Decision | Rationale |
|---|---|---|
| requirements | **D-REQ-1** Protect management endpoints with a static API key from environment; disabled when unset. | Anonymous delete/analytics on an internet-facing service is unsafe; Spring Security is not on the allowlist so a simple filter is implemented in-house. |
| requirements | **D-REQ-2** Use HTTP 302 for redirects. | Ensures every visit hits the service so clicks are recorded and links can be deleted effectively. |
| requirements | **D-REQ-3** SSRF/open-redirect defence is performed by validating the URL (scheme, host, DNS resolution against private ranges) at creation time, with no server-side fetching of targets. | The service never requests the target, so SSRF risk is limited to storing dangerous targets; checking at creation blocks internal-network links being served from a trusted domain. |
| requirements | **D-REQ-4** Implement the per-IP rate limiter in-house (in-memory token/fixed-window), no bucket4j or similar. | Dependency allowlist forbids extra libraries; single-instance limitation documented. |
| requirements | **D-REQ-5** Store data in a relational DB with schema.sql; H2 file for default, configurable URL for production. | Durable click storage with SQL aggregation for per-day and top-referrer analytics; H2 is the only allowlisted DB driver. |
| requirements | **D-REQ-6** Click recording is synchronous in the redirect path, with failures caught, logged and metered. | Guarantees durability per redirect with simple design; a failure should not block the user's redirect. |
| design | **D-DES-1** Single Maven module with layered packages (web, service, repository, domain, config) and constructor injection throughout. | Smallest design that meets requirements and stays testable; greenfield service with no need for multi-module. |
| design | **D-DES-2** Implement API-key and rate-limit as servlet OncePerRequestFilters (ordered: security headers, rate limit, API key) rather than Spring Security or interceptors. | Spring Security is not allowlisted; filters run before controller binding so unauthorised or throttled requests do no work. Filters write JSON errors using the same ErrorResponse shape. |
| design | **D-DES-3** Adopt AMB-1 assumption: management endpoints need X-API-Key from env APP_ADMIN_API_KEY; if unset they return 403; key compared in constant time; key never logged. | Safe by default for an internet-exposed service and consistent with D-REQ-1; metrics endpoint is not exposed unauthenticated beyond health and info and counters carry no PII. |
| design | **D-DES-4** Short code is 8 random base62 characters from SecureRandom; insert relies on the DB UNIQUE constraint and retries up to 5 times on DataIntegrityViolationException, each attempt in a fresh transaction, then 500. | Satisfies 7+ chars, non-sequential and collision safety without a read-then-write race. 62^8 keeps collision odds negligible. |
| design | **D-DES-5** UrlValidator is a pure, injectable component with a HostResolver abstraction. It resolves every A/AAAA record of the host at creation and rejects if any is blocked. Numeric IP forms are normalised before classification. Redirects are issued with the stored URL only and never re-resolved (per D-REQ-3). | Meets FR-8/FR-9 and keeps the hot path free of DNS. Documented residual risk: DNS rebinding after creation because the service never fetches the target itself. |
| design | **D-DES-6** Self-redirect prevention compares the target host (case-insensitive, with port normalisation) against the host of app.base-url and rejects a match. | Prevents redirect loops per FR-9 using only configuration that already exists. |
| design | **D-DES-7** Rate limiter is a fixed-window per-IP counter in a ConcurrentHashMap with Clock injection, atomic compute per key, scheduled eviction of expired windows, and a max-entries cap. Retry-After is the seconds left in the window. X-Forwarded-For is honoured only when app.trusted-proxy=true, using the last entry appended by the trusted proxy. | Simple, deterministic and testable; satisfies NFR-3 and FR-10. Fixed window permits up to 2N burst across a window boundary, which is acceptable here. |
| design | **D-DES-8** ClickService.record runs synchronously in a separate REQUIRES_NEW transaction after the link lookup, wrapped in try/catch; failures are logged without IP or URL and increment the clicks.record.failures counter; the redirect still returns 302. | Durability per redirect without coupling redirect success to the write, per FR-4 and D-REQ-6. The link lookup is a single indexed query so the p95 target is feasible. |
| design | **D-DES-9** Schema is managed with schema.sql using portable CREATE TABLE IF NOT EXISTS and spring.sql.init.mode=always; Hibernate ddl-auto=none. H2 file default is jdbc:h2:file:./data/shortener, overridable with SPRING_DATASOURCE_URL, USERNAME and PASSWORD env vars. Tests use in-memory H2. | Flyway and Liquibase are not allowlisted. A repeatable, idempotent schema.sql is sufficient for the initial schema. H2 is the only allowlisted driver, so a production RDBMS needs its driver added later, which requires a human allowlist change. |
| design | **D-DES-10** Analytics use SQL aggregates through Spring Data repository queries and the per-day bucket is computed in UTC. The default window is the last 30 days; from/to are inclusive dates, from must not be after to, and the range is capped (e.g. 366 days). Missing referrer is mapped to 'direct' in the service or via COALESCE. Recent limit is capped at 100 and topN at 100. | Avoids loading all clicks into memory and uses the (link_id, clicked_at) index. Bounds prevent expensive queries from a crafted request. |
| design | **D-DES-11** Implement the optional expiry (FR-14) minimally: nullable expires_at on links, validated as a future instant at creation; expired links return 404 on redirect and lookup. | Low cost since the column and check are trivial, and it avoids a later migration. |
| design | **D-DES-12** Referrer is sanitised by ReferrerSanitizer: reject control characters, require an absolute http(s) URI, truncate to 2048, store null otherwise. Stored as sent apart from this; never used as a redirect target. | Meets FR-15 and prevents log injection and oversized data. |
| design | **D-DES-13** Errors are produced by one GlobalExceptionHandler plus a shared JSON writer for filters: {status, error (stable code such as VALIDATION_FAILED, NOT_FOUND, RATE_LIMITED, UNAUTHORIZED, FORBIDDEN, INTERNAL_ERROR), message}. The 500 message is generic and the server.error settings suppress stack traces and messages. | Satisfies FR-12 and NFR-3 consistently across the controller and filter layers. |
| design | **D-DES-14** Logging uses SLF4J with key=value messages and logs only the link code and outcome; client IPs are never logged for clicks, and rate-limit rejections log only a truncated or hashed IP. Request/response bodies and the API key are never logged. | Meets NFR-6 with minimal PII. |
| design | **D-DES-15** Redirect route is GET /{code:[0-9A-Za-z]{7,32}}. Reserved prefixes api and actuator are never valid codes because of the length and character constraints. | Prevents the catch-all path from shadowing API and actuator routes and from matching arbitrary input. |
| plan | **D-PLAN-1** Base package is com.example.shortener, with subpackages config, domain, repository, service and web. T1 owns all scaffolding: pom.xml, the application class, application.yml, AppProperties (a record registered by @ConfigurationPropertiesScan) and AppConfig (Clock bean plus @EnableScheduling). | Scaffolding first, so every later task can compile and test against shared beans. |
| plan | **D-PLAN-2** clicks.clicked_at and links.created_at/expires_at are plain TIMESTAMP columns holding UTC, with hibernate.jdbc.time_zone=UTC. Per-day bucketing uses CAST(clicked_at AS DATE) in native queries. | This avoids dialect-specific AT TIME ZONE syntax, so the day bucketing is portable and index-friendly. It still satisfies NFR-8 because every stored value is UTC. |
| plan | **D-PLAN-3** ClickService and LinkService use a TransactionTemplate (PROPAGATION_REQUIRES_NEW) built from PlatformTransactionManager instead of @Transactional. ClickService.recordClick catches every exception, including commit-time ones. | With @Transactional, a commit failure would surface in the proxy after the method's try/catch and would break the redirect. A template inside the catch scope contains it. It also gives a fresh transaction per short-code retry. |
| plan | **D-PLAN-4** Filters (SecurityHeadersFilter, RateLimitFilter, ApiKeyFilter) are not @Component. They are registered only through FilterRegistrationBean beans in FilterConfig, which sets their order and URL patterns. | This prevents double registration and keeps the ordering explicit. |
| plan | **D-PLAN-5** The in-memory rate limiter fails closed when the key map is at maxEntries after eviction of expired windows: new keys are rejected with the remaining window as Retry-After. | This bounds memory use under an IP-flood attack. The trade-off is that legitimate new clients may be throttled during the attack, which is documented. |
| plan | **D-PLAN-6** A host that does not resolve at creation time is rejected with 400 (InvalidUrlException). | A host that cannot be verified cannot be proven safe against SSRF, so failing closed is the safe default. |
| plan | **D-PLAN-7** Expired and unknown links give 404 for redirect, lookup and analytics, via LinkService.getActive. DELETE uses a lookup that ignores expiry, so expired links can still be deleted. | This is consistent with D-DES-11 and lets admins clean up expired data. |
| plan | **D-PLAN-8** No new dependencies are needed. All tests use spring-boot-starter-test (JUnit 5, AssertJ, Mockito, MockMvc). Integration tests are named *Test so the default surefire run executes them under mvn test. | Meets NFR-4 and the acceptance criterion that mvn test passes. |
| plan | **D-PLAN-9** The actuator metrics endpoint stays exposed (health, info, metrics) without the API key. Only counters without PII are published. | This follows D-DES-3. Exposing it is a documented risk, and operators can restrict it at the network layer. |

47 more decisions were made during implementation, testing and documentation; see the decision lineage in `REPORT.md`.

### Artifacts

| Stage | Status | Produced by | Document |
|---|---|---|---|
| requirements | SUCCEEDED | copilot:claude-sonnet-5.5 | `artifacts/requirements.md` |
| impact_analysis | SKIPPED | - | `artifacts/impact_analysis.md` |
| design | SUCCEEDED | copilot:claude-sonnet-5.5 | `artifacts/design.md` |
| plan | SUCCEEDED | copilot:claude-sonnet-5.5 | `artifacts/plan.md` |
| implement | SUCCEEDED | copilot:claude-sonnet-5 | `artifacts/implement.md` |
| test | SUCCEEDED | deterministic:maven-surefire | `artifacts/test.md` |
| security_review | SUCCEEDED | deterministic:policy-engine | `artifacts/security_review.md` |
| docs | SUCCEEDED | copilot:claude-sonnet-5.5 | `artifacts/docs.md` |
| release_review | SUCCEEDED | deterministic:release-checklist | `artifacts/release_review.md` |

The generated code is in the run workspace (`code/` in the ZIP download); every earlier artifact version is under `artifacts/history/`.

### Risks and trade-offs

**Risks**

- DNS rebinding or later DNS change can make a validated hostname point to a private address after creation; mitigated only at creation time since the service never fetches targets (accepted residual risk).
- In-memory rate limiter is per-instance and lost on restart; ineffective across multiple instances (documented limitation). Memory growth from many IPs is bounded by eviction and a size cap.
- Misconfigured trusted-proxy setting either lets clients spoof X-Forwarded-For (bypassing the limiter) or makes all clients share the proxy IP (throttling everyone).
- Single static admin API key: no rotation or per-user audit, and a leaked key permits deletion and analytics access. Rotation requires a redeploy.
- H2 is the only allowlisted DB driver; a production RDBMS needs a driver dependency, which requires a human-approved allowlist change. H2 file mode is not suited to multi-instance deployments.
- schema.sql with IF NOT EXISTS has no versioned migrations; later schema changes need careful manual handling.
- Synchronous click insert adds write latency on the redirect path and could threaten the 50 ms p95 under DB contention; a click write failure loses that click (counted in a metric).
- Public creation endpoint can be used to host phishing or malware links since there is no domain allowlist or reputation check (AMB-5); abuse relies on rate limiting and deletion.
- Short link analytics and deletion require the API key, so there is no per-creator access; creators cannot manage their own links (out of scope without accounts).
- Date-bucketing SQL for UTC may differ across RDBMS; tests run only on H2, so portability is not verified.
- Referer header is attacker-controlled; top-referrer stats can be polluted by spoofed values.

**Trade-offs**

| Decision | Chosen | Main alternative rejected |
|---|---|---|
| D-REQ-1 | Protect management endpoints with a static API key from environment; disabled when unset. | Fully public management endpoints: unsafe, anyone could delete links |
| D-REQ-2 | Use HTTP 302 for redirects. | 301: cached by browsers, losing clicks and delete semantics |
| D-REQ-3 | SSRF/open-redirect defence is performed by validating the URL (scheme, host, DNS resolution against private ranges) at creation time, with no server-side fetching of targets. | Re-resolve DNS at redirect time: adds latency and DNS dependency to the hot path |
| D-REQ-4 | Implement the per-IP rate limiter in-house (in-memory token/fixed-window), no bucket4j or similar. | bucket4j/resilience4j: not allowlisted |
| D-REQ-5 | Store data in a relational DB with schema.sql; H2 file for default, configurable URL for production. | In-memory storage: not durable |
| D-REQ-6 | Click recording is synchronous in the redirect path, with failures caught, logged and metered. | Async queue: risk of loss on crash, more complexity |
| D-DES-1 | Single Maven module with layered packages (web, service, repository, domain, config) and constructor injection throughout. | Hexagonal/multi-module: unnecessary overhead |
| D-DES-2 | Implement API-key and rate-limit as servlet OncePerRequestFilters (ordered: security headers, rate limit, API key) rather than Spring Security or interceptors. | HandlerInterceptor: runs after more processing and is awkward for error shape |
| D-DES-3 | Adopt AMB-1 assumption: management endpoints need X-API-Key from env APP_ADMIN_API_KEY; if unset they return 403; key compared in constant time; key never logged. | Public management: unsafe |
| D-DES-4 | Short code is 8 random base62 characters from SecureRandom; insert relies on the DB UNIQUE constraint and retries up to 5 times on DataIntegrityViolationException, each attempt in a fresh transaction, then 500. | Check existsByCode before insert: racy |
| D-DES-5 | UrlValidator is a pure, injectable component with a HostResolver abstraction. It resolves every A/AAAA record of the host at creation and rejects if any is blocked. Numeric IP forms are normalised before classification. Redirects are issued with the stored URL only and never re-resolved (per D-REQ-3). | Re-resolve at redirect: latency and DNS dependency |
| D-DES-6 | Self-redirect prevention compares the target host (case-insensitive, with port normalisation) against the host of app.base-url and rejects a match. | Check the Host header of each request: attacker-controlled and unreliable |
| D-DES-7 | Rate limiter is a fixed-window per-IP counter in a ConcurrentHashMap with Clock injection, atomic compute per key, scheduled eviction of expired windows, and a max-entries cap. Retry-After is the seconds left in the window. X-Forwarded-For is honoured only when app.trusted-proxy=true, using the last entry appended by the trusted proxy. | Token bucket: smoother but more code |
| D-DES-8 | ClickService.record runs synchronously in a separate REQUIRES_NEW transaction after the link lookup, wrapped in try/catch; failures are logged without IP or URL and increment the clicks.record.failures counter; the redirect still returns 302. | Async queue: loss on crash, more complexity |
| D-DES-9 | Schema is managed with schema.sql using portable CREATE TABLE IF NOT EXISTS and spring.sql.init.mode=always; Hibernate ddl-auto=none. H2 file default is jdbc:h2:file:./data/shortener, overridable with SPRING_DATASOURCE_URL, USERNAME and PASSWORD env vars. Tests use in-memory H2. | Hibernate ddl-auto=update: unsafe in production |
| D-DES-10 | Analytics use SQL aggregates through Spring Data repository queries and the per-day bucket is computed in UTC. The default window is the last 30 days; from/to are inclusive dates, from must not be after to, and the range is capped (e.g. 366 days). Missing referrer is mapped to 'direct' in the service or via COALESCE. Recent limit is capped at 100 and topN at 100. | Aggregate in Java: does not scale |
| D-DES-11 | Implement the optional expiry (FR-14) minimally: nullable expires_at on links, validated as a future instant at creation; expired links return 404 on redirect and lookup. | Omit: COULD priority, but would need a schema change later |
| D-DES-12 | Referrer is sanitised by ReferrerSanitizer: reject control characters, require an absolute http(s) URI, truncate to 2048, store null otherwise. Stored as sent apart from this; never used as a redirect target. | Store raw header: injection and size risk |
| D-DES-13 | Errors are produced by one GlobalExceptionHandler plus a shared JSON writer for filters: {status, error (stable code such as VALIDATION_FAILED, NOT_FOUND, RATE_LIMITED, UNAUTHORIZED, FORBIDDEN, INTERNAL_ERROR), message}. The 500 message is generic and the server.error settings suppress stack traces and messages. | Spring default error attributes: inconsistent shape and may leak details |
| D-DES-14 | Logging uses SLF4J with key=value messages and logs only the link code and outcome; client IPs are never logged for clicks, and rate-limit rejections log only a truncated or hashed IP. Request/response bodies and the API key are never logged. | Add logstash JSON encoder: not allowlisted; key=value is enough |
| D-DES-15 | Redirect route is GET /{code:[0-9A-Za-z]{7,32}}. Reserved prefixes api and actuator are never valid codes because of the length and character constraints. | Prefix redirects with /r/: contradicts the required GET /{code} |
| D-PLAN-1 | Base package is com.example.shortener, with subpackages config, domain, repository, service and web. T1 owns all scaffolding: pom.xml, the application class, application.yml, AppProperties (a record registered by @ConfigurationPropertiesScan) and AppConfig (Clock bean plus @EnableScheduling). | Each task adds its own properties: violates the one-owner rule |
| D-PLAN-2 | clicks.clicked_at and links.created_at/expires_at are plain TIMESTAMP columns holding UTC, with hibernate.jdbc.time_zone=UTC. Per-day bucketing uses CAST(clicked_at AS DATE) in native queries. | TIMESTAMP WITH TIME ZONE plus AT TIME ZONE: less portable |
| D-PLAN-3 | ClickService and LinkService use a TransactionTemplate (PROPAGATION_REQUIRES_NEW) built from PlatformTransactionManager instead of @Transactional. ClickService.recordClick catches every exception, including commit-time ones. | @Transactional(REQUIRES_NEW) on the method: commit exceptions escape the try/catch |
| D-PLAN-4 | Filters (SecurityHeadersFilter, RateLimitFilter, ApiKeyFilter) are not @Component. They are registered only through FilterRegistrationBean beans in FilterConfig, which sets their order and URL patterns. | @Component plus @Order: risks double registration and implicit URL scope |
| D-PLAN-5 | The in-memory rate limiter fails closed when the key map is at maxEntries after eviction of expired windows: new keys are rejected with the remaining window as Retry-After. | Evict arbitrary entries: lets an attacker reset counters |
| D-PLAN-6 | A host that does not resolve at creation time is rejected with 400 (InvalidUrlException). | Accept unresolvable hosts: bypasses the SSRF check |
| D-PLAN-7 | Expired and unknown links give 404 for redirect, lookup and analytics, via LinkService.getActive. DELETE uses a lookup that ignores expiry, so expired links can still be deleted. | Treat expired links as absent for delete: leaves undeletable rows |
| D-PLAN-8 | No new dependencies are needed. All tests use spring-boot-starter-test (JUnit 5, AssertJ, Mockito, MockMvc). Integration tests are named *Test so the default surefire run executes them under mvn test. | Failsafe *IT: not required, and would not run under mvn test |
| D-PLAN-9 | The actuator metrics endpoint stays exposed (health, info, metrics) without the API key. Only counters without PII are published. | Guard /actuator/metrics with ApiKeyFilter: possible follow-up |

### Failures handled in this run

| What happened | How it was handled |
|---|---|
| 1 model call failure(s) | refusal, truncation, invalid output or unavailable model; each went to the next model in the chain (1 answered by a fallback model) |
| 3 developer task(s) failed their first test check | fixed with the errors fed back; 0 still failing at the end (see the tests table below) |
| 1 gate failure(s) | sent back for a fix (1 feedback loop(s), 1 targeted to the failing tasks) |
| 1 rollback(s) | the workspace was reset to the last checkpoint before re-running |

The failure scenarios the orchestrator is built for are listed in `docs/ENGINEERING_SUMMARY.md`.

### Validation

- Tests (Maven): 143 passed, 0 failed, 0 errors, 0 skipped, of 143.
- Policy and security scan (secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size): no findings.
- Per-task checks during development: 14 of 14 tasks passed their own tests.

**Tests run after each developer task**

| Task | Test classes | Right after the task | After fixes | Final recheck |
|---|---|---|---|---|
| T1 | AppPropertiesTest | passed 2/2 | - | - |
| T2 | RepositoryTest | passed 7/7 | - | - |
| T3 | GlobalExceptionHandlerTest | passed 6/6 | - | - |
| T4 | IpAddressClassifierTest, ShortCodeGeneratorTest, ReferrerSanitizerTest | **failed 1/32** | passed 32/32 | - |
| T5 | UrlValidatorTest | passed 28/28 | - | - |
| T6 | ClickServiceTest | passed 3/3 | - | - |
| T7 | LinkServiceTest | **failed 1/9** | passed 9/9 | - |
| T8 | AnalyticsServiceTest | passed 7/7 | - | - |
| T9 | InMemoryRateLimiterTest, ClientIpResolverTest | passed 10/10 | - | - |
| T10 | RateLimitFilterTest, ApiKeyFilterTest, SecurityHeadersFilterTest | passed 8/8 | - | - |
| T11 | LinkControllerTest, RedirectControllerTest | **failed 1/12** | passed 12/12 | - |
| T12 | AnalyticsControllerTest | passed 4/4 | - | - |
| T13 | TestHostResolverConfig, FullFlowIntegrationTest, ValidationAndErrorsIntegrationTest, RateLimitIntegrationTest | passed 11/11 | - | - |
| T14 | HealthIntegrationTest, PersistenceRestartTest | passed 4/4 | - | - |

- Requirements traceability: **0 of 23 requirements verified by passing tests**; the plan does not link tasks to requirements (made before traceability was added). Each requirement's tasks, tests and result are in `TRACEABILITY.md`.
- Release checklist: 6 of 6 items met.
- Human approvals: 3 approved, 1 void.
- Audit hash chain: verified intact.

### Governance, observability and reliability

| Requirement | How the orchestrator meets it | In this run |
|---|---|---|
| Security guardrails | Deterministic policy engine on every change set: secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size. HIGH findings fail the stage gate, so the change cannot move on. | no findings |
| Compliance | Dependency allowlist, protected paths (`.github/`, `.mvn/`, `mvnw`, `policy/`, `infra/`), per-agent write scopes, and a block on edits to files the model was not shown or outside the source tree. | 0 unseen-file edit(s) and 0 invalid path(s) blocked |
| Change control | Every stage has a gate; risky stages need human approval by risk level; release always needs sign-off. Each checkpoint is a git commit, so any stage can be rolled back. Changed-line cap per run. | 4 approval(s) requested, 4 decided by a human, 0 auto-approved (ceiling: none); 1 gate failure(s) |
| Audit-grade observability and traceability | Requirements traceability matrix (`TRACEABILITY.md`: each requirement to its tasks, tests and result); append-only, hash-chained audit log of every event; every decision is linked to the artifact that made it (decision lineage); every model call is logged with provider, model, tokens, latency and outcome. | 103 audit events, chain verified intact; 122 decisions; 25 model calls (1 failed over to a fallback) |
| Reliability metrics | Computed from the store for every run (full table in `REPORT.md` and `metrics.json`). | stage success rate 100%, first-pass yield 56%, 1 retries, 1 rollbacks, MTTR 1m 11s, end-to-end 16m 27s (machine 14m 55s, waiting for humans 1m 43s) |
| Dynamic re-planning | When an upstream artifact changes (amended requirement, rejected approval, QA feedback), every downstream stage is marked stale and re-run, and its approvals are voided. QA failures go back to only the tasks that caused them. | 0 re-plan(s), 1 feedback loop(s), 0 requirement amendment(s), requirement revision 0 |
| Controlled agent autonomy | Agents only propose; the orchestrator applies changes inside each agent's write scope. Budgets cap model calls, run time and changed lines; a safe stop halts at the next checkpoint. | 0 budget stop(s), 0 safe stop(s), 0 clarification request(s) to a human |

### Assumptions

Made by the agents and not confirmed by a human:

- **AMB-1** No user accounts exist. Management endpoints (lookup, analytics, delete) are protected by a single static admin API key supplied via environment variable (X-API-Key header); if unset, management endpoints are disabled (return 403) so nothing is exposed unauthenticated by default. Creation and redirect are public. (open question: Who may look up, view analytics for, and delete a link? The request mentions no authentication.)
- **AMB-2** 302, so browsers do not cache and every visit is recorded as a click. (open question: Should redirects be 301 (permanent) or 302 (temporary)?)
- **AMB-3** Keep all clicks until the link is deleted; no bot filtering; every redirect counts. (open question: Is click retention limited, and should bots/duplicate clicks be filtered?)
- **AMB-4** Configured via property app.base-url (env APP_BASE_URL), defaulting to http://localhost:8080. (open question: Is a public base URL for building short links configured?)
- **AMB-5** No domain allowlist; only the scheme and SSRF/private-address checks apply. (open question: Should an allow/deny list of target domains be enforced?)
- **D-REQ-1** Protect management endpoints with a static API key from environment; disabled when unset.
- **D-REQ-2** Use HTTP 302 for redirects.
- **D-REQ-5** Store data in a relational DB with schema.sql; H2 file for default, configurable URL for production.
- **D-REQ-6** Click recording is synchronous in the redirect path, with failures caught, logged and metered.
- **D-DES-3** Adopt AMB-1 assumption: management endpoints need X-API-Key from env APP_ADMIN_API_KEY; if unset they return 403; key compared in constant time; key never logged.
- **D-DES-8** ClickService.record runs synchronously in a separate REQUIRES_NEW transaction after the link lookup, wrapped in try/catch; failures are logged without IP or URL and increment the clicks.record.failures counter; the redirect still returns 302.
- **D-DES-9** Schema is managed with schema.sql using portable CREATE TABLE IF NOT EXISTS and spring.sql.init.mode=always; Hibernate ddl-auto=none. H2 file default is jdbc:h2:file:./data/shortener, overridable with SPRING_DATASOURCE_URL, USERNAME and PASSWORD env vars. Tests use in-memory H2.
- **D-DES-11** Implement the optional expiry (FR-14) minimally: nullable expires_at on links, validated as a future instant at creation; expired links return 404 on redirect and lookup.
- **D-PLAN-5** The in-memory rate limiter fails closed when the key map is at maxEntries after eviction of expired windows: new keys are rejected with the remaining window as Retry-After.
- **D-PLAN-6** A host that does not resolve at creation time is rejected with 400 (InvalidUrlException).
- **D-PLAN-7** Expired and unknown links give 404 for redirect, lookup and analytics, via LinkService.getActive. DELETE uses a lookup that ignores expiry, so expired links can still be deleted.
- **D-PLAN-9** The actuator metrics endpoint stays exposed (health, info, metrics) without the API key. Only counters without PII are published.
- **D-T4-2** isBlocked also blocks IPv6 multicast (ff00::/8) and the documentation prefix 2001:db8::/32, beyond the listed ranges.
- **D-T5-3** The self-host check compares the lowercase host plus the port normalised to the scheme default, so a different port on the same host is allowed.
- **D-T13-2** The 500 path is triggered with @SpyBean LinkService, stubbing getDetails to throw an IllegalStateException on a specific code.
- 4 more assumptions are in the decision lineage in `REPORT.md`.

### Limitations

- Out of scope for this change: User accounts, authentication and per-user link ownership; Custom vanity aliases; Link editing/updating; Fetching or previewing target pages; Geo/device/user-agent analytics; Admin UI or frontend; Distributed rate limiting and horizontal-scale shared state; Containerization/infra provisioning (infra/ and CI are protected).
- 24 assumption(s) were made without a human answer (see Assumptions); the result holds only if they are right.
- The code was written by language models and checked by automated tests and policy rules only; it still needs human code review before production.

