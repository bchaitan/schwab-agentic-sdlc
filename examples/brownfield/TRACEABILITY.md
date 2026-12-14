# Requirements traceability: `brownfield-mxnmbbwc-2730`

**9 of 9 requirements verified by passing tests**.

Each requirement from the requirements stage, the plan tasks that build it, the tests those tasks wrote, and their latest result (per-task checks, and the final full test run).

| Requirement | Type | Priority | Tasks | Tests | Status |
|---|---|---|---|---|---|
| **FR-1** POST /api/v1/links accepts optional customAlias; if taken, respond 409 and never overwrite. | Functional | MUST | T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T3 passes in the final test run) |
| **FR-2** Aliases are 3-32 chars of [A-Za-z0-9_-] and may not shadow routes (api, healthz, readyz, ...). | Functional | MUST | T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T3 passes in the final test run) |
| **FR-3** POST /api/v1/links accepts optional expiresAt (ISO-8601), which must be in the future. | Functional | MUST | T2, T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T2 no tests; T3 passes in the final test run) |
| **FR-4** GET /{code} on an expired link returns 410 Gone and does not count a click. | Functional | MUST | T2, T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T2 no tests; T3 passes in the final test run) |
| **FR-5** Metadata responses include expiresAt. | Functional | MUST | T2, T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T2 no tests; T3 passes in the final test run) |
| **FR-6** Bug #42: creating a link must never overwrite an existing link. | Functional | MUST | T1 | LinkServiceTest | verified: its tests pass (T1 passes in the final test run) |
| **NFR-1** Backward compatible: existing requests/responses and existing rows keep working (additive, nullable column). | Non-functional | MUST | T2, T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | verified: its tests pass (T2 no tests; T3 passes in the final test run) |
| **NFR-2** Regression tests for #42 and for alias/expiry behavior. | Non-functional | MUST | T1, T3 | LinkServiceTest, AliasAndExpiryIntegrationTest | verified: its tests pass (T1 passes in the final test run; T3 passes in the final test run) |
| **NFR-3** Short codes must be generated from a CSPRNG. | Non-functional | MUST | T1 | LinkServiceTest | verified: its tests pass (T1 passes in the final test run) |

## Gaps

None: every requirement is built by a task whose tests pass.

## Tasks to requirements

| Task | Requirements |
|---|---|
| T1 | FR-6, NFR-2, NFR-3 |
| T2 | FR-3, FR-4, FR-5, NFR-1 |
| T3 | FR-1, FR-2, FR-3, FR-4, FR-5, NFR-1, NFR-2 |

Links come from each task's `requirements` list in the plan (for older plans, the requirement ids the task's text mentions). "Verified" means the linked tasks' own tests pass; it is not a human sign-off.
