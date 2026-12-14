# Engineering Summary

## 1. Problem and approach

**Goal:** show that an agentic system can take a requirement (clear, vague or about existing code) through the full
SDLC to an outcome a human can review and own, with *controlled* autonomy rather than a linear prompt chain.

**Approach:** separate the *control plane* (a deterministic orchestrator that owns state, ordering, gates, policy,
approvals, retries, rollback and audit) from the *data plane* (agents that do judgment-heavy work through a single
LLM gateway). Agents propose; the orchestrator verifies, records and decides when a human must look.

Key ideas:

1. **Graph as data.** The SDLC is a validated DAG with parallel branches, joins, one explicit and budgeted feedback
   edge (test/security → implement) and a conditional stage (impact analysis is skipped for greenfield work).
2. **Typed artifacts everywhere.** Every stage produces a Java record that is also the Claude structured-output
   schema. Outputs are schema-valid, hashable (lineage, idempotency, re-planning) and checkable by pure gates.
3. **Ground truth over opinion.** Tests are executed (Maven/Surefire), policy is scanned (rules, allowlists,
   protected paths), and the release checklist cites evidence. The LLM is used for interpretation, design,
   decomposition, code and docs, never to judge whether its own work passed.
4. **Risk-based autonomy.** Approval checkpoints are triggered by computed risk (sensitive paths, schema/build
   changes, change size, policy findings), not hard-wired to stage names. Release always needs a human.
5. **Everything is durable and explainable.** Write-ahead state in SQLite, a hash-chained audit log, decision
   records with rationale and alternatives, and a per-run report.

## 2. Plan and rationale (how the 24 hours were spent)

| Step | Output | Rationale |
|---|---|---|
| 1. Architecture first | `docs/ARCHITECTURE.md` | Orchestration is the differentiator; decide the state machine, gates and governance before code |
| 2. Control plane | `graph`, `engine`, `store`, `workspace`, `policy`, `llm` packages + 20 tests | Make the hard guarantees (bounded loops, rollback, durability, audit) testable with fake agents, independent of model behavior |
| 3. Agents and target system | `agents` package; reference URL shortener in three versions | Deterministic agents where facts exist; reference outputs prove the gates accept good work and reject bad work |
| 4. Scenarios | `scenarios/*`, `demo.sh`, sample reports | Each scenario exercises different orchestration paths (see `docs/SCENARIOS.md`) |
| 5. Live validation | live Claude run of the greenfield scenario | Confirms the real model path (structured outputs, clarifications, per-task code generation) |

## 3. Artifacts

| Artifact | Where |
|---|---|
| Orchestrator source and tests | `src/main/java/dev/agentic/sdlc`, `src/test/java/dev/agentic/sdlc` |
| Architecture (components, orchestration model, control flow, decisions) | `docs/ARCHITECTURE.md` |
| Scenario walkthroughs (decomposition, orchestration, validation) | `docs/SCENARIOS.md` |
| Scenario inputs and replay outputs | `scenarios/<name>/scenario.yaml`, `scenarios/<name>/fixtures/` |
| Per-run outputs (generated code repo, REPORT.md, artifacts JSON) | `runs/<run-id>/` (generated), copies in `examples/` |
| Setup and usage | `README.md` |

## 4. Risks, trade-offs and how they are controlled

| Risk | Control in this prototype | Residual risk / next step |
|---|---|---|
| Model produces wrong or insecure code | Executed tests as a gate; policy engine (secrets, injection, exec, deserialization, TLS, RNG, CORS, dependency allowlist); bounded feedback loop; human approval for HIGH-risk diffs and every release | Add Semgrep/CodeQL, SCA and licence scanning; mutation testing to catch weak tests |
| Model "passes" by weakening tests | Tests are part of the same reviewable diff; risk rises with test changes; release requires human sign-off | Protect existing tests as a policy (modifications to pre-existing tests → HIGH) |
| Runaway loops / cost | Per-stage attempt budgets, feedback charged to the target's budget, per-run LLM call budget, wall-clock budget → safe-stop | Token/cost budgets per run (telemetry already recorded) |
| Partial changes after failure or stop | Git checkpoint per mutating stage; rollback on gate failure, error, feedback, stop, rejection, re-plan | – |
| Agent writes outside its remit | Workspace path sandbox (no absolute paths, traversal or `.git`), per-stage write scope (docs agent), protected paths | OS-level sandbox (container) for executing generated tests |
| Executing generated code | Tests run in the run's workspace with a timeout | Run in an isolated container with no network or credentials |
| Wrong interpretation of a vague request | Ambiguities classified BLOCKING / NON_BLOCKING; blocking ones pause the run; assumptions are recorded and resurfaced at release | – |
| Stale approvals after changes | Approvals are tied to artifact hashes and voided when the subgraph is re-planned or re-implemented | – |
| Tampering with history | Hash-chained audit log with verification command | Ship events to an append-only external store (WORM/S3 object lock) |
| Provider outage or refusal | Fallback chain (Opus 5.5 → Sonnet 5.5 → Opus 4.8, or → replay), every fallback audited | Circuit breaker per provider |

Main trade-offs:

* **Custom executor vs. a workflow engine** (Temporal, LangGraph4j): chosen for transparency and testability in a
  prototype; the state model (stage rows, attempts, events) maps directly onto a durable engine for production.
* **Approve implementation before tests (HIGH risk only)**: humans review sensitive diffs (schema, build, config)
  before they propagate; any later change voids the approval and requires re-review. This adds a checkpoint in the
  brownfield demo, which is the intended behavior for schema changes.
* **Per-task code generation**: more calls and latency than one large call, in exchange for smaller outputs,
  visible progress and safe-stop points between tasks.
* **Replay fixtures** make the demo deterministic and free, at the cost of not proving model quality by
  themselves; the live run covers that.

## 5. Validation approach

| Layer | How it is validated |
|---|---|
| Control plane | 20 unit tests with fake agents (see README "Testing approach") |
| Gates and policy | unit tests for each gate and rule family, including negative cases |
| Generated service | its own test suite runs as the `test` gate on every attempt; reference outputs: 26 / 32 / 33 tests |
| Governance | audit chain verification; approvals table in every report; demo shows pause/resume at every checkpoint |
| End to end | `demo.sh` (all scenarios, all checkpoints); live Claude run of greenfield |

## 6. Assumptions

* A single engineer operates the CLI; identity for approvals is the `--by` value (no SSO in the prototype).
* The target stack for generated code is Java 17 / Spring Boot 3 / Maven; the repo map and policy rules are tuned
  for it.
* Generated projects can download Maven dependencies (network access during the `test` stage).
* H2 in PostgreSQL mode stands in for Postgres in the generated service.
* The brownfield seed and its bug (#42) were written for the exercise to have a realistic defect with a clear
  root cause (upsert on insert + weak random codes).

## 7. Limitations

* **Single process.** The scheduler uses a thread pool; no distributed workers, leases or multi-run concurrency
  limits.
* **No approver authentication.** Approvals come from the CLI or the local web console; no SSO, chat or ticketing integration.
* **OpenAI, Gemini and GitHub Copilot not yet run end to end live.** The providers are covered by unit tests (OpenAI and
  Gemini also by a browser run against a local API mock; Copilot by a start-up check against the real Copilot CLI); the
  full live runs so far used Claude. Every provider gets the same prompts, the same JSON Schema for each artifact and
  the same output checks, and a reply that fails a check moves to the next model in the chain.
* **Java-specific repo analysis.** `RepoMap` is regex-based; other languages need tree-sitter/LSP.
* **Heuristic security scanning.** Not a substitute for SAST/SCA tools in CI.
* **Replay fixtures are curated.** They are reference outputs written for reproducibility, not recordings of the
  live model, and are labeled as such in every report. Live runs are non-deterministic.
* **Generated tests run without isolation** beyond a timeout and the workspace directory.
* **Implementation approval happens before tests** for HIGH-risk changes (see trade-offs).
* **Only feedback retries are targeted.** When QA, security or a reviewer sends implement back, only the tasks
  the failures trace to are re-run. A retry after an error inside the stage itself (e.g. every model declined a
  task) still re-runs the task list from the start; per-task resume would save calls on long plans.
* **Refusals are handled by a client-side provider chain.** When the primary model declines a request, the
  gateway retries on the fallback model and records both calls. The API's server-side fallback parameter
  is not used.
