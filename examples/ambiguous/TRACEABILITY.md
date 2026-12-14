# Requirements traceability: `ambiguous-mxnmbrc5-8bb5`

**7 of 8 requirements verified by passing tests**; 1 built but not tested.

Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, and their latest result (per-task checks, and the final full test run).

| Requirement | Type | Priority | Tasks | Tests | Status |
|---|---|---|---|---|---|
| **FR-1** Redirects (GET /{code}) must not fail or slow down because click analytics cannot be written. | Functional | MUST | T2 | ClickRecorderTest | verified: its tests pass (T2 passes in the final test run) |
| **FR-2** Recently used links keep redirecting during a short database outage. | Functional | MUST | T3 | RedirectResilienceTest, LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T3 passes in the final test run) |
| **FR-3** Readiness reflects database health; analytics degradation is visible. | Functional | MUST | T4 | - | built, but no test checks it (T4 no tests) |
| **FR-4** Unknown links during an outage return a retryable 503, not 404. | Functional | MUST | T3 | RedirectResilienceTest, LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T3 passes in the final test run) |
| **FR-5** Click events must not be silently lost: failed writes are buffered and retried; only buffer overflow may drop events, and drops are counted and exposed. | Functional | MUST | T1, T2 | UrlValidatorTest, CodeGeneratorTest, ClickRecorderTest | verified: its tests pass (T1 passes in the final test run; T2 passes in the final test run) |
| **NFR-1** No regression in existing behavior or API. | Non-functional | MUST | T3 | RedirectResilienceTest, LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T3 passes in the final test run) |
| **NFR-2** Memory used for buffering and caching is bounded and configurable. | Non-functional | MUST | T1, T3 | UrlValidatorTest, CodeGeneratorTest, RedirectResilienceTest, LinkServiceTest, LinkApiIntegrationTest | verified: its tests pass (T1 passes in the final test run; T3 passes in the final test run) |
| **NFR-3** Degradation is observable (counters, readiness detail). | Non-functional | MUST | T2, T4 | ClickRecorderTest | verified: its tests pass (T2 passes in the final test run; T4 no tests) |

## Gaps

- **FR-3** built, but no test checks it (T4 no tests).

## Tasks to requirements

| Task | Requirements |
|---|---|
| T1 | FR-5, NFR-2 |
| T2 | FR-1, FR-5, NFR-3 |
| T3 | FR-2, FR-4, NFR-1, NFR-2 |
| T4 | FR-3, NFR-3 |

Links come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's text mentions). "Verified" means the linked tasks' own tests pass; it is not a human sign-off.
