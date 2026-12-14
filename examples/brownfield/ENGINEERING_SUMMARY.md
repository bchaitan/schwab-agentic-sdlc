# Final engineering summary

**Outcome:** run COMPLETED; release recommendation READY FOR HUMAN SIGN-OFF (overall risk MEDIUM); tests 32/32 passed.

### Plan and rationale

**Goal:** Custom aliases, link expiry and fix for #42. Extend the link model and API with optional custom aliases and expiry without breaking existing clients or stored links, and eliminate the silent link-overwrite defect.

**Approach:** Additive extension of the existing layers. Insert-only persistence with collision retry fixes #42; aliases reuse the code primary key so uniqueness is enforced by the database; expiry is a nullable column checked on resolve.

**Plan:** 3 tasks, built in dependency order:

- T1 Fix #42: insert-only persistence, collision retry, SecureRandom codes
- T2 Expiry in schema and domain (after T1)
- T3 Aliases and expiry in service and API (after T2)

**Key decisions**

| Stage | Decision | Rationale |
|---|---|---|
| requirements | **D-REQ-1** Treat #42 as a data-integrity defect with highest priority | Silent overwrite redirects users to the wrong destination (security and trust impact) |
| requirements | **D-REQ-2** Expired links return 410 and keep stats | Distinguishes expiry from unknown codes; analytics remain valuable |
| design | **D-DES-1** Aliases live in the same code column/PK as generated codes | Single lookup path for redirects; DB enforces uniqueness atomically |
| design | **D-DES-2** Fix #42 by insert-only + bounded retry + SecureRandom | Makes overwrite impossible by construction instead of less likely |
| design | **D-DES-3** Additive nullable column via IF NOT EXISTS | Zero-downtime and backward compatible for existing rows |
| impact_analysis | **D-IMP-1** Root cause of #42 is the MERGE upsert combined with a weak generator, not concurrency | Upsert turns any collision into a silent overwrite; Random(4-7 chars) makes collisions likely enough to be seen in production |
| plan | **D-PLAN-1** Ship the bug fix first as its own task | Smallest independently verifiable change; it can be released alone if the features slip |

2 more decisions were made during implementation, testing and documentation; see the decision lineage in `REPORT.md`.

### Artifacts

| Stage | Status | Produced by | Document |
|---|---|---|---|
| requirements | SUCCEEDED | fixture:requirements | `artifacts/requirements.md` |
| impact_analysis | SUCCEEDED | fixture:impact_analysis | `artifacts/impact_analysis.md` |
| design | SUCCEEDED | fixture:design | `artifacts/design.md` |
| plan | SUCCEEDED | fixture:plan | `artifacts/plan.md` |
| implement | SUCCEEDED | fixture:implement | `artifacts/implement.md` |
| test | SUCCEEDED | deterministic:maven-surefire | `artifacts/test.md` |
| security_review | SUCCEEDED | deterministic:policy-engine | `artifacts/security_review.md` |
| docs | SUCCEEDED | fixture:docs | `artifacts/docs.md` |
| release_review | SUCCEEDED | deterministic:release-checklist | `artifacts/release_review.md` |

The generated code is in the run workspace (`code/` in the ZIP download); every earlier artifact version is under `artifacts/history/`.

### Risks and trade-offs

**Risks**

- Alias squatting is possible without authentication (accepted for this release)
- Clock skew between instances affects expiry by seconds (acceptable)
- Schema change on a live table: must be additive and nullable to stay backward compatible
- Aliases share the code namespace with generated codes: reserved words must not shadow routes
- RedirectController, stats and delete paths depend on LinkService and must be regression-tested

**Trade-offs**

| Decision | Chosen | Main alternative rejected |
|---|---|---|
| D-REQ-2 | Expired links return 410 and keep stats | 404 (hides expiry) |
| D-DES-1 | Aliases live in the same code column/PK as generated codes | Separate alias table (two lookups, race-prone) |
| D-DES-2 | Fix #42 by insert-only + bounded retry + SecureRandom | Check-then-insert (racy) |
| D-DES-3 | Additive nullable column via IF NOT EXISTS | New table (unneeded) |
| D-IMP-1 | Root cause of #42 is the MERGE upsert combined with a weak generator, not concurrency | Race between concurrent inserts (would need the same code anyway) |

### Failures handled in this run

| What happened | How it was handled |
|---|---|
| 1 gate failure(s) | sent back for a fix (1 feedback loop(s), 1 targeted to the failing tasks) |
| 1 rollback(s) | the workspace was reset to the last checkpoint before re-running |

The failure scenarios the orchestrator is built for are listed in `docs/ENGINEERING_SUMMARY.md`.

### Validation

- Tests (Maven): 32 passed, 0 failed, 0 errors, 0 skipped, of 32.
- Policy and security scan (secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size): no findings.

**Tests run after each developer task**

| Task | Test classes | Right after the task | After fixes | Final recheck |
|---|---|---|---|---|
| T1 | LinkServiceTest | not run | - | - |
| T2 | none written | not run | - | - |
| T3 | AliasAndExpiryIntegrationTest, LinkServiceTest | not run | - | - |

- Requirements traceability: **9 of 9 requirements verified by passing tests**. Each requirement's tasks, tests and result are in `TRACEABILITY.md`.
- Release checklist: 6 of 6 items met.
- Human approvals: 3 approved, 1 void.
- Audit hash chain: verified intact.

### Governance, observability and reliability

| Requirement | How the orchestrator meets it | In this run |
|---|---|---|
| Security guardrails | Deterministic policy engine on every change set: secrets, command-exec, sql-injection, deserialization, tls, weak-random, cors, dependency-allowlist, protected-paths, change-size. HIGH findings fail the stage gate, so the change cannot move on. | no findings |
| Compliance | Dependency allowlist, protected paths (`.github/`, `.mvn/`, `mvnw`, `policy/`, `infra/`), per-agent write scopes, and a block on edits to files the model was not shown or outside the source tree. | 0 unseen-file edit(s) and 0 invalid path(s) blocked |
| Change control | Every stage has a gate; risky stages need human approval by risk level; release always needs sign-off. Each checkpoint is a git commit, so any stage can be rolled back. Changed-line cap per run. | 4 approval(s) requested, 4 decided by a human, 0 auto-approved (ceiling: none); 1 gate failure(s) |
| Audit-grade observability and traceability | Requirements traceability matrix (`TRACEABILITY.md`: each requirement to its tasks, tests and result); append-only, hash-chained audit log of every event; every decision is linked to the artifact that made it (decision lineage); every model call is logged with provider, model, tokens, latency and outcome. | 62 audit events, chain verified intact; 10 decisions; 10 model calls (0 failed over to a fallback) |
| Reliability metrics | Computed from the store for every run (full table in `REPORT.md` and `metrics.json`). | stage success rate 100%, first-pass yield 56%, 1 retries, 1 rollbacks, MTTR 8s, end-to-end 19s (machine 16s, waiting for humans 2s) |
| Dynamic re-planning | When an upstream artifact changes (amended requirement, rejected approval, QA feedback), every downstream stage is marked stale and re-run, and its approvals are voided. QA failures go back to only the tasks that caused them. | 0 re-plan(s), 1 feedback loop(s), 0 requirement amendment(s), requirement revision 0 |
| Controlled agent autonomy | Agents only propose; the orchestrator applies changes inside each agent's write scope. Budgets cap model calls, run time and changed lines; a safe stop halts at the next checkpoint. | 0 budget stop(s), 0 safe stop(s), 0 clarification request(s) to a human |

### Assumptions

Made by the agents and not confirmed by a human:

- **AMB-1** 410 Gone: the link existed; clients can distinguish expiry from typos. (open question: What status for an expired link: 404 or 410?)
- **AMB-2** Yes; metadata and stats remain readable after expiry. (open question: Should expired links still expose stats?)
- **AMB-3** 5 years. (open question: Maximum expiry horizon?)
- **D-REQ-2** Expired links return 410 and keep stats

### Limitations

- Out of scope for this change: Editing a link after creation; Alias ownership/authentication.
- 4 assumption(s) were made without a human answer (see Assumptions); the result holds only if they are right.
- Model output was replayed from recorded fixtures, not generated live.
- The code was written by language models and checked by automated tests and policy rules only; it still needs human code review before production.

