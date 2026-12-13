# Run report: `brownfield-mxky3cvo-224c`

| | |
|---|---|
| Scenario | brownfield |
| Status | **COMPLETED** |
| LLM mode | fixture |
| Auto-approve ceiling | none |
| Started | 2026-12-12 21:46:54 |
| Workspace | `/tmp/build/runs/brownfield-mxky3cvo-224c/workspace` (git; base `60c37932a032`) |
| Requirement revision | 0 |

## Requirement

> Enhance the existing URL shortener:
> 1. Let users choose a custom alias instead of a random code. Aliases must be unique.
> 2. Let users set an optional expiry time on a link; expired links must stop redirecting.
> 3. Fix bug #42 (see BUGS.md): occasionally an existing short link starts redirecting to someone else's URL
>    after a new link is created.
> Existing links and API clients must keep working.

## Orchestration

```mermaid
flowchart TD
  requirements --> impact_analysis
  requirements --> design
  design --> plan
  impact_analysis --> plan
  plan --> implement
  implement --> test
  test -. on gate failure .-> implement
  implement --> security_review
  security_review -. on gate failure .-> implement
  implement --> docs
  test --> release_review
  security_review --> release_review
  docs --> release_review
```

| Stage | Status | Attempts | Risk | Produced by | Artifact |
|---|---|---|---|---|---|
| requirements | SUCCEEDED | 1 | LOW | fixture:requirements | `368252d837a1` |
| impact_analysis | SUCCEEDED | 1 | LOW | fixture:impact_analysis | `bbe4c8447c86` |
| design | SUCCEEDED | 1 | LOW | fixture:design | `00d90245b98c` |
| plan | SUCCEEDED | 1 | HIGH | fixture:plan | `8d365f6e7ef3` |
| implement | SUCCEEDED | 2 | HIGH | fixture:implement | `fe4a9ac3d423` |
| test | SUCCEEDED | 1 | LOW | deterministic:maven-surefire | `6720808a421b` |
| security_review | SUCCEEDED | 1 | LOW | deterministic:policy-engine | `63579de57736` |
| docs | SUCCEEDED | 1 | LOW | fixture:docs | `b50102ff7688` |
| release_review | SUCCEEDED | 1 | MEDIUM | deterministic:release-checklist | `e4a98aa66561` |

> Output produced by the `fixture` provider is recorded, reviewed model output replayed for reproducibility; `claude:*` is live.

## 1. Requirements (normalized)

**Custom aliases, link expiry and fix for #42**: Extend the link model and API with optional custom aliases and expiry without breaking existing clients or stored links, and eliminate the silent link-overwrite defect.

| Id | Requirement | Priority |
|---|---|---|
| FR-1 | POST /api/v1/links accepts optional customAlias; if taken, respond 409 and never overwrite. | MUST |
| FR-2 | Aliases are 3-32 chars of [A-Za-z0-9_-] and may not shadow routes (api, healthz, readyz, ...). | MUST |
| FR-3 | POST /api/v1/links accepts optional expiresAt (ISO-8601), which must be in the future. | MUST |
| FR-4 | GET /{code} on an expired link returns 410 Gone and does not count a click. | MUST |
| FR-5 | Metadata responses include expiresAt. | MUST |
| FR-6 | Bug #42: creating a link must never overwrite an existing link. | MUST |
| NFR-1 | Backward compatible: existing requests/responses and existing rows keep working (additive, nullable column). | MUST |
| NFR-2 | Regression tests for #42 and for alias/expiry behavior. | MUST |
| NFR-3 | Short codes must be generated from a CSPRNG. | MUST |

**Ambiguities**

| Id | Question | Severity | Resolution |
|---|---|---|---|
| AMB-1 | What status for an expired link: 404 or 410? | NON_BLOCKING | assumed: 410 Gone: the link existed; clients can distinguish expiry from typos. |
| AMB-2 | Should expired links still expose stats? | NON_BLOCKING | assumed: Yes; metadata and stats remain readable after expiry. |
| AMB-3 | Maximum expiry horizon? | NON_BLOCKING | assumed: 5 years. |

**Acceptance criteria**

- Creating with an unused alias returns 201 with code == alias
- Creating with a taken alias returns 409 and the original link still redirects to its URL
- Reserved or malformed aliases return 400
- A link redirects before expiresAt and returns 410 after it
- expiresAt in the past returns 400
- Regression test proves a code collision retries instead of overwriting
- All pre-existing tests still pass

**Out of scope:** Editing a link after creation; Alias ownership/authentication

## 2. Impact analysis (brownfield)

| Module | Change | Why |
|---|---|---|
| `src/main/java/dev/agentic/shortener/repository/LinkRepository.java` | MODIFY | Root cause of #42: MERGE (upsert) on insert overwrites existing codes; needs expires_at read/write |
| `src/main/java/dev/agentic/shortener/service/CodeGenerator.java` | MODIFY | java.util.Random: predictable codes and higher collision rate (contributes to #42) |
| `src/main/java/dev/agentic/shortener/service/LinkService.java` | MODIFY | No collision handling; must add alias, expiry validation and expiry check on resolve |
| `src/main/java/dev/agentic/shortener/domain/Link.java` | MODIFY | Add nullable expiresAt and expiry predicate |
| `src/main/java/dev/agentic/shortener/web/LinkDtos.java` | MODIFY | Request gains customAlias/expiresAt; response gains expiresAt (additive) |
| `src/main/java/dev/agentic/shortener/web/LinkController.java` | MODIFY | Pass new fields to the service |
| `src/main/java/dev/agentic/shortener/web/ApiExceptionHandler.java` | MODIFY | Map conflict (409), expired (410), invalid request (400) |
| `src/main/resources/schema.sql` | MODIFY | Additive nullable expires_at column |
| `src/main/java/dev/agentic/shortener/domain/AliasConflictException.java` | CREATE | New error type |
| `src/main/java/dev/agentic/shortener/domain/LinkExpiredException.java` | CREATE | New error type |

**APIs:** POST /api/v1/links (request + response, additive); GET /{code} (new 410 outcome); GET /api/v1/links/{code} (response adds expiresAt)

**Data flows:** create: controller → service (validate alias/expiry) → repository INSERT (no upsert); redirect: controller → service.resolve (expiry check before click record) → repository

**Risks:**
- Schema change on a live table: must be additive and nullable to stay backward compatible
- Aliases share the code namespace with generated codes: reserved words must not shadow routes
- RedirectController, stats and delete paths depend on LinkService and must be regression-tested

## 3. Design

Additive extension of the existing layers. Insert-only persistence with collision retry fixes #42; aliases reuse the code primary key so uniqueness is enforced by the database; expiry is a nullable column checked on resolve.

**Components**

- LinkService: alias validation + reserved words, expiry validation, collision retry, expiry check on resolve
- LinkRepository: INSERT (no MERGE), read/write expires_at
- Link: expiresAt + isExpiredAt(now)
- ApiExceptionHandler: 409/410/400 mappings
- schema.sql: ALTER TABLE links ADD COLUMN IF NOT EXISTS expires_at

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/v1/links` | Adds optional customAlias and expiresAt |
| GET | `/{code}` | 410 Gone when expired |

## 4. Task decomposition

| Task | Title | Depends on | Risk | Files |
|---|---|---|---|---|
| T1 | Fix #42: insert-only persistence, collision retry, SecureRandom codes | - | MEDIUM | 4 |
| T2 | Expiry in schema and domain | T1 | HIGH | 6 |
| T3 | Aliases and expiry in service and API | T2 | MEDIUM | 7 |

## 5. Change set

```
CHANGELOG.md                                       | 14 ++++
 README.md                                          |  8 ++-
 docs/API.md                                        | 14 +++-
 .../shortener/domain/AliasConflictException.java   |  7 ++
 .../shortener/domain/InvalidRequestException.java  |  7 ++
 .../java/dev/agentic/shortener/domain/Link.java    | 14 +++-
 .../shortener/domain/LinkExpiredException.java     |  7 ++
 .../shortener/repository/LinkRepository.java       | 22 ++++--
 .../agentic/shortener/service/CodeGenerator.java   |  9 ++-
 .../dev/agentic/shortener/service/LinkService.java | 60 +++++++++++++++--
 .../agentic/shortener/web/ApiExceptionHandler.java | 19 +++++-
 .../dev/agentic/shortener/web/LinkController.java  |  2 +-
 .../java/dev/agentic/shortener/web/LinkDtos.java   | 10 ++-
 src/main/resources/schema.sql                      |  3 +
 .../shortener/AliasAndExpiryIntegrationTest.java   | 78 ++++++++++++++++++++++
 .../dev/agentic/shortener/LinkServiceTest.java     | 67 +++++++++++++++++++
 .../java/dev/agentic/shortener/MutableClock.java   | 24 +++++++
 17 files changed, 338 insertions(+), 27 deletions(-)
```

## 6. Validation

**Tests:** 32 passed, 0 failed, 0 errors, 0 skipped (6520 ms)


**Policy and security scan** (secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size): no findings


## 7. Release readiness: READY FOR HUMAN SIGN-OFF (overall risk MEDIUM)

- [x] No blocking ambiguity left open: 3 ambiguities reviewed, 0 answered by a human
- [x] Every task has acceptance criteria: 3 tasks
- [x] Build and tests pass: 32/32 passed in 6520 ms
- [x] No HIGH security/compliance findings: 0 HIGH, 0 MEDIUM
- [x] Documentation updated: [README.md, docs/API.md, CHANGELOG.md]
- [x] Changelog entry present: CHANGELOG.md

**Assumptions to confirm**

- AMB-1: 410 Gone: the link existed; clients can distinguish expiry from typos.
- AMB-2: Yes; metadata and stats remain readable after expiry.
- AMB-3: 5 years.
- D-REQ-2: Expired links return 410 and keep stats

**Risks and trade-offs**

- Alias squatting is possible without authentication (accepted for this release)
- Clock skew between instances affects expiry by seconds (acceptable)
- Schema change on a live table: must be additive and nullable to stay backward compatible
- Aliases share the code namespace with generated codes: reserved words must not shadow routes
- RedirectController, stats and delete paths depend on LinkService and must be regression-tested

## 8. Human approvals

| Stage | Risk | Why | Status | By | Note |
|---|---|---|---|---|---|
| plan | HIGH | task T1 self-assessed MEDIUM; task T2 self-assessed HIGH; task T2 touches sensitive path src/main/resources/schema.sql; task T3 self-assessed MEDIUM | APPROVED | chaitanya | schema change is additive |
| implement | HIGH | production/test code changed; sensitive path changed: src/main/resources/schema.sql | VOID | chaitanya | first draft reviewed |
| implement | HIGH | production/test code changed; sensitive path changed: src/main/resources/schema.sql | APPROVED | chaitanya | re-review after test-driven fix |
| release_review | MEDIUM | release always requires human sign-off; READY FOR HUMAN SIGN-OFF | APPROVED | chaitanya | v1.1.0 ready |

## 9. Decision lineage

| Stage | Decision | Rationale | Assumption | Artifact |
|---|---|---|---|---|
| requirements | **D-REQ-1** Treat #42 as a data-integrity defect with highest priority | Silent overwrite redirects users to the wrong destination (security and trust impact) | no | `368252d837a1` |
| requirements | **D-REQ-2** Expired links return 410 and keep stats | Distinguishes expiry from unknown codes; analytics remain valuable | yes | `368252d837a1` |
| design | **D-DES-1** Aliases live in the same code column/PK as generated codes | Single lookup path for redirects; DB enforces uniqueness atomically | no | `00d90245b98c` |
| design | **D-DES-2** Fix #42 by insert-only + bounded retry + SecureRandom | Makes overwrite impossible by construction instead of less likely | no | `00d90245b98c` |
| design | **D-DES-3** Additive nullable column via IF NOT EXISTS | Zero-downtime and backward compatible for existing rows | no | `00d90245b98c` |
| impact_analysis | **D-IMP-1** Root cause of #42 is the MERGE upsert combined with a weak generator, not concurrency | Upsert turns any collision into a silent overwrite; Random(4-7 chars) makes collisions likely enough to be seen in production | no | `bbe4c8447c86` |
| plan | **D-PLAN-1** Ship the bug fix first as its own task | Smallest independently verifiable change; it can be released alone if the features slip | no | `8d365f6e7ef3` |
| implement | **D-IMPL-1** Retry budget of 5 collisions, then 503 | At 62^7 codes, 5 consecutive collisions indicate a systemic problem worth surfacing | no | `fe4a9ac3d423` |
| implement | **D-IMPL-2** Use the domain predicate Link.isExpiredAt in the service instead of re-implementing the comparison | The failing tests showed the inline comparison was inverted; a single tested predicate prevents divergence | no | `fe4a9ac3d423` |

## 10. Execution timeline (audit log excerpt)

| Time | Event | Stage | Detail |
|---|---|---|---|
| 2026-12-12 21:46:54 | RUN_CREATED |  | `{"autoApprove":"none","mode":"fixture","scenario":"brownfield","providers":["fixture"],"baseCommit":"60c37932a03262445ffb71d96c22ced5b64a46f5","graph":["requirements","impact_an...` |
| 2026-12-12 21:46:54 | RUN_EXECUTING |  | `{}` |
| 2026-12-12 21:46:54 | STAGE_OUTPUT | requirements | `{"artifact":"368252d837a10a63932976d5968cd17aae2be7b2d67999072c687719de16b748","risk":"LOW","checkpoint":"","attempt":1,"riskReasons":[],"provenance":"fixture:requirements"}` |
| 2026-12-12 21:46:54 | STAGE_OUTPUT | design | `{"artifact":"00d90245b98cc6d4dcb4c92f4a3dbf29ca8ab96677055f7fa0b9ba5dcbf5d427","risk":"LOW","checkpoint":"","attempt":1,"riskReasons":[],"provenance":"fixture:design"}` |
| 2026-12-12 21:46:54 | STAGE_OUTPUT | impact_analysis | `{"artifact":"bbe4c8447c867fb2953867ad3d9effa9efe0f5d44a951915f3093ffb7cfd1a91","risk":"LOW","checkpoint":"","attempt":1,"riskReasons":[],"provenance":"fixture:impact_analysis"}` |
| 2026-12-12 21:46:54 | STAGE_OUTPUT | plan | `{"artifact":"8d365f6e7ef34980caa71144dd43ab63aa957645b40ed28885b70a3e9818513f","risk":"HIGH","checkpoint":"","attempt":1,"riskReasons":["task T1 self-assessed MEDIUM","task T2 s...` |
| 2026-12-12 21:46:54 | APPROVAL_REQUESTED | plan | `{"reasons":["task T1 self-assessed MEDIUM","task T2 self-assessed HIGH","task T2 touches sensitive path src/main/resources/schema.sql","task T3 self-assessed MEDIUM"],"risk":"HI...` |
| 2026-12-12 21:46:54 | RUN_AWAITING_HUMAN |  | `{}` |
| 2026-12-12 21:46:55 | APPROVAL_GRANTED | plan | `{"note":"schema change is additive","approver":"chaitanya"}` |
| 2026-12-12 21:46:55 | RUN_EXECUTING |  | `{}` |
| 2026-12-12 21:46:55 | STAGE_OUTPUT | implement | `{"artifact":"8d3d6847c1093c9ad84f12575f49c0ca18b8611dbd181ec8d9bca36bdbacb3c8","provenance":"fixture:implement","riskReasons":["production/test code changed","sensitive path cha...` |
| 2026-12-12 21:46:55 | APPROVAL_REQUESTED | implement | `{"reasons":["production/test code changed","sensitive path changed: src/main/resources/schema.sql"],"risk":"HIGH"}` |
| 2026-12-12 21:46:55 | RUN_AWAITING_HUMAN |  | `{}` |
| 2026-12-12 21:46:55 | APPROVAL_GRANTED | implement | `{"note":"first draft reviewed","approver":"chaitanya"}` |
| 2026-12-12 21:46:55 | RUN_EXECUTING |  | `{}` |
| 2026-12-12 21:46:55 | STAGE_OUTPUT | security_review | `{"provenance":"deterministic:policy-engine","riskReasons":[],"attempt":1,"checkpoint":"","risk":"LOW","artifact":"63579de5773653f1e1c986c0664de92ac09034b165e999454075dc19b64c6bd9"}` |
| 2026-12-12 21:46:55 | STAGE_OUTPUT | docs | `{"provenance":"fixture:docs","riskReasons":[],"attempt":1,"checkpoint":"08a8f923a5d5ad96eb8b16afe0b220ea0bdf3c16","risk":"LOW","artifact":"b50102ff768819cefbe50e52d90e3f7a9bbc6e...` |
| 2026-12-12 21:47:02 | GATE_FAILED | test | `{"attempt":1,"provenance":"deterministic:maven-surefire","reasons":["2 test(s) failed","dev.agentic.shortener.LinkServiceTest#expiredLinksAreNotFollowedOrCounted: Expecting code...` |
| 2026-12-12 21:47:02 | ROLLBACK | implement | `{"to":"60c37932a03262445ffb71d96c22ced5b64a46f5","from":"08a8f923a5d5ad96eb8b16afe0b220ea0bdf3c16","reason":"test gate failed"}` |
| 2026-12-12 21:47:02 | FEEDBACK_LOOP | implement | `{"reasons":["2 test(s) failed","dev.agentic.shortener.LinkServiceTest#expiredLinksAreNotFollowedOrCounted: Expecting code to raise a throwable.","dev.agentic.shortener.AliasAndE...` |
| 2026-12-12 21:47:02 | STAGE_OUTPUT | implement | `{"provenance":"fixture:implement","riskReasons":["production/test code changed","sensitive path changed: src/main/resources/schema.sql"],"attempt":2,"checkpoint":"a0589841b49553...` |
| 2026-12-12 21:47:02 | APPROVAL_REQUESTED | implement | `{"risk":"HIGH","reasons":["production/test code changed","sensitive path changed: src/main/resources/schema.sql"]}` |
| 2026-12-12 21:47:02 | RUN_AWAITING_HUMAN |  | `{}` |
| 2026-12-12 21:47:02 | APPROVAL_GRANTED | implement | `{"note":"re-review after test-driven fix","approver":"chaitanya"}` |
| 2026-12-12 21:47:02 | RUN_EXECUTING |  | `{}` |
| 2026-12-12 21:47:02 | STAGE_OUTPUT | security_review | `{"provenance":"deterministic:policy-engine","riskReasons":[],"attempt":1,"checkpoint":"","risk":"LOW","artifact":"63579de5773653f1e1c986c0664de92ac09034b165e999454075dc19b64c6bd9"}` |
| 2026-12-12 21:47:03 | STAGE_OUTPUT | docs | `{"provenance":"fixture:docs","riskReasons":[],"attempt":1,"checkpoint":"206a261a71c59d0e433e72d44166e0a47ac6f75c","risk":"LOW","artifact":"b50102ff768819cefbe50e52d90e3f7a9bbc6e...` |
| 2026-12-12 21:47:09 | STAGE_OUTPUT | test | `{"provenance":"deterministic:maven-surefire","riskReasons":[],"attempt":1,"checkpoint":"","risk":"LOW","artifact":"6720808a421bbe367ffdd16d61a51a47e80fcf79bb68606dd7606153a0547f...` |
| 2026-12-12 21:47:09 | STAGE_OUTPUT | release_review | `{"provenance":"deterministic:release-checklist","riskReasons":["release always requires human sign-off","READY FOR HUMAN SIGN-OFF"],"attempt":1,"checkpoint":"","risk":"MEDIUM","...` |
| 2026-12-12 21:47:09 | APPROVAL_REQUESTED | release_review | `{"reasons":["release always requires human sign-off","READY FOR HUMAN SIGN-OFF"],"risk":"MEDIUM"}` |
| 2026-12-12 21:47:09 | RUN_AWAITING_HUMAN |  | `{}` |
| 2026-12-12 21:47:09 | APPROVAL_GRANTED | release_review | `{"approver":"chaitanya","note":"v1.1.0 ready"}` |
| 2026-12-12 21:47:10 | RELEASE_TAGGED | release_review | `{"tag":"release/brownfield-mxky3cvo-224c","commit":"206a261a71c59d0e433e72d44166e0a47ac6f75c"}` |
| 2026-12-12 21:47:10 | RUN_EXECUTING |  | `{}` |
| 2026-12-12 21:47:10 | RUN_COMPLETED |  | `{}` |

Audit hash chain: **verified intact**

## 11. Reliability metrics

| Metric | Value |
|---|---|
| Run status | COMPLETED |
| Stage success rate | 100% (9 succeeded, 0 skipped of 9) |
| First-pass yield (stages) | 56% |
| Attempts / failed attempts (retries) | 13 / 1 |
| Feedback loops (test→implement) | 1 |
| Rollbacks | 1 |
| Re-plans | 0 |
| Approvals requested (auto-approved) | 4 (0) |
| MTTR (failure → recovery) | 7.2 s |
| End-to-end latency | 15.7 s |
| Agent/tool execution time (summed over stages) | 13.6 s |
| Time waiting on humans (approvals, clarifications) | 2.1 s |
| LLM calls (fallbacks used) | 12 (0) |
| LLM tokens in / out | 0 / 0 |

| Stage | Latency (last successful attempt) |
|---|---|
| requirements | 47 ms |
| design | 36 ms |
| impact_analysis | 45 ms |
| plan | 20 ms |
| implement | 65 ms |
| security_review | 51 ms |
| docs | 89 ms |
| test | 6.5 s |
| release_review | 38 ms |

