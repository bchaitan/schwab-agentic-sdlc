# Requirements traceability: `greenfield-mxnmb1vl-d1f6`

**11 of 12 requirements verified by passing tests**; 1 built but not tested.

Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, and their latest result (per-task checks, and the final full test run).

| Requirement | Type | Priority | Tasks | Tests | Status |
|---|---|---|---|---|---|
| **FR-1** Create a short link for a valid absolute http(s) URL; return code, short URL, target URL and creation time. | Functional | MUST | T2, T4, T5 | LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T2 no tests; T4 passes in the final test run; T5 passes in the final test run) |
| **FR-2** GET /{code} redirects to the target URL and records a click with timestamp and referrer. | Functional | MUST | T5 | LinkApiIntegrationTest | verified: its tests pass (T5 passes in the final test run) |
| **FR-3** Return link metadata by code. | Functional | MUST | T2, T4, T5 | LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T2 no tests; T4 passes in the final test run; T5 passes in the final test run) |
| **FR-4** Return analytics per link: total clicks, clicks per day, top referrers. | Functional | MUST | T2, T4, T5 | LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T2 no tests; T4 passes in the final test run; T5 passes in the final test run) |
| **FR-5** Delete a link and its analytics. | Functional | MUST | T2, T4, T5 | LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T2 no tests; T4 passes in the final test run; T5 passes in the final test run) |
| **FR-6** Expose liveness and readiness endpoints. | Functional | MUST | T5 | LinkApiIntegrationTest | verified: its tests pass (T5 passes in the final test run) |
| **NFR-1** Security: reject non-http(s) schemes, credentials in URLs, loopback/private/link-local hosts and self-links (open-redirect/SSRF abuse). | Non-functional | MUST | T3 | UrlValidatorTest, CodeGeneratorTest | verified: its tests pass (T3 passes in the final test run) |
| **NFR-2** Abuse protection: rate-limit link creation per client. | Non-functional | MUST | T6 | RateLimitIntegrationTest | verified: its tests pass (T6 passes in the final test run) |
| **NFR-3** Codes must be unguessable and must never overwrite an existing link. | Non-functional | MUST | T3, T4 | UrlValidatorTest, CodeGeneratorTest, LinkServiceTest | verified: its tests pass (T3 passes in the final test run; T4 passes in the final test run) |
| **NFR-4** Errors use a consistent machine-readable format without leaking internals. | Non-functional | MUST | T5 | LinkApiIntegrationTest | verified: its tests pass (T5 passes in the final test run) |
| **NFR-5** Traceability: request id on every response and in logs. | Non-functional | MUST | T6 | RateLimitIntegrationTest | verified: its tests pass (T6 passes in the final test run) |
| **NFR-6** Testability: unit and integration tests run with mvn test, no external services. | Non-functional | MUST | T1 | - | built, but no test checks it (T1 no tests) |

## Gaps

- **NFR-6** built, but no test checks it (T1 no tests).

## Tasks to requirements

| Task | Requirements |
|---|---|
| T1 | NFR-6 |
| T2 | FR-1, FR-3, FR-4, FR-5 |
| T3 | NFR-1, NFR-3 |
| T4 | FR-1, FR-3, FR-4, FR-5, NFR-3 |
| T5 | FR-1, FR-2, FR-3, FR-4, FR-5, FR-6, NFR-4 |
| T6 | NFR-2, NFR-5 |

Links come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's text mentions). "Verified" means the linked tasks' own tests pass; it is not a human sign-off.
