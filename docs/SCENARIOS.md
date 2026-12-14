# Scenarios

Three scenarios exercise the orchestrator end to end. Each lives in `scenarios/<name>/` with a
`scenario.yaml` (the requirement text and optional seed repository) and a `fixtures/` directory of
recorded agent outputs, so every scenario can be replayed deterministically without an API key
(`--mode fixture`). The same scenarios run against Claude with `--mode claude` (see the README).

Run all three with explicit human approvals:

```bash
./demo.sh
```

The numbers below come from that demo run (fixture mode, MacBook-class machine; the `test` stage
dominates latency because it runs the generated project's real Maven test suite). Full reports, with
decision lineage, the audit trail, the engineering summary and the requirements traceability matrix, are in
[`examples/`](../examples).

---

## 1. Greenfield: build a URL shortener from an empty repository

**Requirement (abridged).** Short links with redirect; every click recorded with its timestamp and referrer;
per-link analytics (click count, clicks per day, top referrers, recent clicks); lookup and delete,
health checks; safe on the internet (no open redirect or SSRF, creation-flood protection);
production ready.

**Decomposition.**

| Stage | What it produced |
|---|---|
| requirements | Functional and non-functional requirements with acceptance criteria; non-blocking ambiguities resolved with recorded assumptions (e.g. no user accounts in v1, H2 for the prototype) |
| impact_analysis | **Skipped** with a recorded reason: the workspace has no code to analyse |
| design | Components, REST endpoints (`POST /api/v1/links`, `GET /{code}`, stats, delete, health), data model, security controls |
| plan | Six tasks as a DAG: T1 skeleton → T2 persistence ‖ T3 code generation and URL safety → T4 service → T5 API → T6 rate limiting and tracing |
| implement | One agent call per task in topological order; each change set passes the path sandbox and is committed as a checkpoint |
| test ‖ security_review ‖ docs | Run in parallel after implement. `test` runs the generated project's Maven suite; `security_review` runs the policy engine over the diff; `docs` writes README, CHANGELOG and docs/ |
| release_review | Release checklist; always needs a human |

**Orchestration highlights.**
- `impact_analysis` and `design` start in parallel; `impact_analysis` exits through the SKIPPED path.
- Three approval checkpoints: plan (risk MEDIUM), implement, release.
- The three verification stages run in parallel and synchronise on `release_review`.

**Validation.** 26 generated tests pass (unit tests for code generation and URL validation;
MockMvc integration tests for create, redirect, 404, stats, delete, rate limiting and
problem+json errors). The security review finds no HIGH findings and no protected-path changes.

| Metric | Value |
|---|---|
| Stage success rate | 100% (8 succeeded, 1 skipped) |
| Attempts / failed attempts | 9 / 0 |
| End-to-end latency | 8.6 s (1.6 s waiting on humans) |

---

## 2. Brownfield: aliases, expiry and bug #42 in existing code

**Requirement.** Add custom aliases (unique) and optional expiry (expired links stop redirecting),
fix bug #42 ("an existing short link starts redirecting to someone else's URL"), and keep existing
links and API clients working, while retaining click analytics (every redirect, including through an alias,
still records its timestamp and referrer; existing click data and the stats endpoint are kept).

**Seed.** A legacy v1 service (24 passing tests) with the bug planted: the repository uses a
`MERGE` upsert keyed on the short code, codes come from `java.util.Random`, and there is no
collision retry, so a code collision silently overwrites another user's link.

**Decomposition.**

| Stage | What it produced |
|---|---|
| requirements | Requirements plus the bug as a first-class requirement with a regression-test acceptance criterion |
| impact_analysis | Repo map (regex Java analysis) → impacted modules (`LinkRepository`, `LinkService`, `CodeGenerator`, `schema.sql`, controllers) with dependents; root cause of #42 identified as the upsert |
| design | Insert-only persistence with collision retry; nullable `expires_at` column (additive migration); alias validation and reserved words; 409 for taken aliases, 410 for expired links |
| plan | T1 fix #42 → T2 expiry in schema and domain (**HIGH** risk: schema change) → T3 aliases and expiry in service and API |

**Orchestration highlights: failure, feedback and rollback.**
1. The plan is approved by a human (risk HIGH because of `schema.sql`).
2. The first implementation of T3 contains a realistic bug: the expiry check is inverted.
3. `test` fails with 2 failing tests. The gate does not just fail the run: `test` has a feedback
   edge to `implement`, so the orchestrator **rolls the workspace back** to the pre-implement
   checkpoint (`git reset --hard`), voids the earlier implement approval, and re-runs `implement`
   with the failing test names and messages injected into its context.
4. Attempt 2 fixes the check. Because the change set is different, the human re-approves it.
5. `test`, `security_review` and `docs` re-run on the new code and pass; release is approved.

**Validation.** 32 tests pass in the final workspace, including a regression test for #42
(a forced code collision must not overwrite the existing link) and alias and expiry integration
tests driven by a mutable clock.

| Metric | Value |
|---|---|
| Stage success rate | 100% (9 of 9) |
| Attempts / failed attempts | 13 / 1 |
| Feedback loops / rollbacks | 1 / 1 |
| MTTR (failure → recovery) | 7.2 s |
| End-to-end latency | 15.7 s (2.1 s waiting on humans) |

---

## 3. Ambiguous: "Make the URL shortener more reliable"

**Requirement.** One sentence, deliberately vague, plus one constraint: click analytics (counts, referrers,
timestamps) must be retained.

**What the orchestrator does with it.**
1. `requirements` returns a **BLOCKING** ambiguity (AMB-1: which reliability outcome matters, and
   what target?) and a non-blocking one (AMB-2: may click events be lost?) with a proposed
   assumption ("yes, best-effort, count drops"). The requirements gate returns NEEDS_INPUT and the
   run parks in `AWAITING_INPUT`. Nothing downstream starts.
2. The human answers AMB-1 (`sdlc clarify`): redirect availability during dependency failures,
   99.95%, health checks must tell the truth. `requirements` re-runs (revision 1) and the run
   continues through impact analysis, design and plan.
3. At the plan approval checkpoint, the reviewer overrules the AMB-2 assumption (`sdlc amend`):
   click events must not be silently lost. This changes the requirement content hash, so the
   orchestrator **re-plans**: `requirements` re-runs (revision 2), and every downstream stage whose
   inputs changed (impact_analysis, design, plan) is marked STALE and recomputed. Each
   invalidation is recorded in the audit log with the reason.
4. The new plan (T1 batched click persistence → T2 ClickRecorder with retry and backoff → T3
   resilient resolve with cache fallback → T4 readiness detail and ops endpoint) is approved,
   implemented, verified and released.

**Decision lineage.** `sdlc lineage <run>` shows each decision with its stage, revision and
rationale, including the assumption that was later overruled and the decision that replaced it.

**Validation.** 33 tests pass, including tests that analytics failures do not break redirects,
that failed click writes are re-queued with backoff, and that drops are counted and exposed at
`/api/v1/ops/reliability`.

| Metric | Value |
|---|---|
| Stage success rate | 100% (9 of 9) |
| Clarifications / re-plans | 1 / 1 (the amendment invalidated impact_analysis, design and plan) |
| Attempts / failed attempts | 13 / 0 |
| End-to-end latency | 9.2 s (2.6 s waiting on humans) |

---

## Live run against Claude

The greenfield scenario was also run with `--mode claude` (Claude Opus 5.5 as primary, Claude Sonnet 5.5 as
fallback, auto-approval up to HIGH risk so only the release needs a human). Reports are in
[`examples/greenfield-live/`](../examples/greenfield-live). What happened, from the audit log:

1. **Clarification.** Claude raised two blocking ambiguities that the replay fixture does not
   (who may delete links and view stats; which datastore). The run parked in `AWAITING_INPUT` until
   they were answered with `sdlc clarify`.
2. **Bigger plan.** Design and plan succeeded; Claude decomposed the work into 14 tasks (the fixture uses 6).
3. **Model fallback in practice.** During implementation the primary model declined several task
   requests (`stop_reason: refusal`, typically on the URL-safety and rate-limiting tasks). Each time the
   gateway logged `LLM_CALL_FAILED` and `LLM_FALLBACK_USED`, and the fallback model served the task.
   One attempt was also lost to an output truncated at `max_tokens`; the stage retried from its checkpoint.
4. **Guardrail, rollback and safe-stop.** On the third and last attempt, all 14 tasks completed, but the
   generated `pom.xml` added `flyway-core`, `caffeine` and other libraries that are not on the
   dependency allowlist. The change-control gate failed the stage, the workspace was rolled back to the
   baseline, the retry budget was exhausted, and the run stopped with
   `escalation: human intervention required`. Nothing unapproved reached the workspace. This run is kept
   as [`attempt1-safe-stop`](../examples/greenfield-live/attempt1-safe-stop).
5. **Root cause and fix.** The policy was enforced by the gates but never told to the agents, so they
   designed around libraries the organisation does not allow. The agents' shared system prompt now
   includes the allowlist and the protected paths (`Prompts.PolicyContext`), so policy is applied when the
   plan is written rather than only after the code is generated.
6. **Human-directed retry, then a platform refusal.** The operator retried the stage with a note
   (`sdlc retry <run> implement --note "stay within the allowlist: schema.sql instead of Flyway ..."`),
   which reaches the implementation agent as feedback. On this retry both models declined most
   implementation requests with refusal category `reasoning_extraction`, which the gateway now records
   with the API's explanation. After three attempts the stage failed again, rolled back to the baseline and
   stopped for a human ([`attempt2-refusal-stop`](../examples/greenfield-live/attempt2-refusal-stop)).
   The implementation prompt feeds large amounts of earlier model output (design and plan JSON) back to
   the model, which this classifier appears to weigh. The prototype treats this as an external constraint:
   it does not try to work around the classifier. It records the refusal, falls back, rolls back and
   escalates.

**Takeaway.** Requirements, design and plan ran live end to end. Implementation ran live through all 14
tasks once, and every failure that followed (a policy violation, truncated output, model refusals) was
contained by the same mechanisms the replay scenarios exercise: gates, checkpoints, bounded retries,
fallback, rollback and safe-stop with escalation. The fully green end-to-end path is demonstrated in
replay mode.

Each LLM-backed stage takes one to three minutes, so a live run takes tens of minutes rather than the
seconds a replay takes.
