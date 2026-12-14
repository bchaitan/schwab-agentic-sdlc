# Architecture: Governed Agentic SDLC Orchestrator

> Turns a natural-language requirement into a reviewable engineering outcome (code, tests, API docs, a
> release-readiness report and a full audit trail) by running specialist agents through a stateful, governed
> dependency graph. Demonstrated on a Spring Boot URL shortener in greenfield, brownfield and ambiguous scenarios.

**Guiding principle:** agents execute inside explicit autonomy boundaries; humans own approvals, oversight and
final quality.

Implementation: Java 17, a single Maven module (`dev.agentic.sdlc`), Claude through the official
Spring AI 2.1 for model calls (Anthropic, OpenAI, Google GenAI), SQLite for state, git for workspace checkpoints, picocli for the CLI.

---

## 1. System context

```
                ┌──────────────────────── Human (engineer / approver) ─────────────────────────┐
                │ submit requirement · clarify · approve/reject · amend · stop/resume · retry  │
                └───────────────┬──────────────────────────────────────────────▲───────────────┘
                                │ CLI (`sdlc …`)                                │ approval requests,
                                ▼                                               │ REPORT.md, audit
┌───────────────────────────────────────────────────────────────────────────────┴──────────────┐
│                                ORCHESTRATOR (control plane)                                   │
│  ┌──────────────┐  ┌───────────────┐  ┌──────────────┐  ┌──────────────┐  ┌────────────────┐  │
│  │ PipelineGraph│→ │ Orchestrator  │→ │ Gates +      │→ │ Approval     │  │ Re-planner     │  │
│  │ (DAG spec)   │  │ (completion-  │  │ PolicyEngine │  │ Broker (HITL)│  │ (hash diff →   │  │
│  │              │  │ driven pool)  │  │ RiskAssessor │  │              │  │ stale subgraph)│  │
│  └──────────────┘  └──────┬────────┘  └──────────────┘  └──────────────┘  └────────────────┘  │
│                           │ invokes (typed StageContext in, StageOutput out)                  │
│  ┌────────────────────────▼───────────────────────────────────────────────────────────────┐   │
│  │ Agents  LLM-backed: Requirements · ImpactAnalysis(+RepoMap) · Design · Planner ·      │   │
│  │                     Implementation (task by task) · Docs                                │   │
│  │         Deterministic: Test (Maven/Surefire) · Security (policy scan) · Release        │   │
│  └───────────────┬──────────────────────────────────────────────┬─────────────────────────┘   │
│                  │ structured-output calls                      │ file changes               │
│  ┌───────────────▼───────────────────┐        ┌─────────────────▼─────────────────────────┐   │
│  │ LlmGateway: provider chain        │        │ Workspace: git repo per run, checkpoint   │   │
│  │ Claude Opus 5.5 → Sonnet 5.5      │        │ commit per mutating stage, rollback =     │   │
│  │ (or reference replay), call budget│        │ reset --hard, path sandbox                │   │
│  └───────────────────────────────────┘        └───────────────────────────────────────────┘   │
│  ┌─────────────────────────────────────────────────────────────────────────────────────────┐ │
│  │ RunStore (SQLite): runs · stage_runs · attempts · artifacts(sha256) · decisions ·      │ │
│  │                    approvals · hash-chained events · llm_calls                          │ │
│  └─────────────────────────────────────────────────────────────────────────────────────────┘ │
└───────────────────────────────────────────────────────────────────────────────────────────────┘
```

| Component | Class | Responsibility | Key decision |
|---|---|---|---|
| Graph | `graph.PipelineGraph`, `StageSpec` | DAG of stages: dependencies, mutating flag, retry budget, approval policy, feedback edge | Graph is data: validated at construction (unknown deps, cycles, feedback edge must point to an ancestor), rendered to Mermaid in every report |
| Executor | `engine.Orchestrator` | Completion-driven scheduler on a thread pool: whenever a stage finishes, every stage whose dependencies are satisfied starts. Parallel branches, joins, budgets, safe-stop | Every transition is written to the store *before* acting on it, so runs survive crashes and are resumable across processes |
| Gates | `engine.Gates` | Deterministic exit gates per stage | Pure functions over typed artifacts; failures carry machine-readable reasons that become agent feedback |
| Policy | `policy.PolicyEngine`, `RiskAssessor` | Security / compliance / change-control guardrails; risk scoring | Lives outside agent prompts, so an agent cannot argue its way past it |
| Approvals | `engine.ApprovalBroker` | Human checkpoints driven by risk; interactive or out-of-band (`sdlc approve`) | Auto-approval is an explicit, recorded per-run ceiling, and it never covers release (unless the demo flag `all` is used, which is recorded as such) |
| Agents | `agents.*` | One responsibility each, typed input (`StageContext.upstream`) and typed output (records in `model.Artifacts`) | Records double as the Claude structured-output schema, so model output is schema-valid by construction |
| LLM gateway | `llm.LlmGateway` | Provider fallback chain, per-run call budget, logging of every call | Single choke point: easy to audit, budget, mock and replay |
| Workspace | `workspace.Workspace` | Target codebase as a git repo | A commit per mutating stage gives exact rollback and a reviewable diff per stage |
| Store | `store.RunStore` | State, lineage, approvals, audit, metrics source | SQLite (WAL) for zero-ops; schema maps 1:1 to Postgres |

---

## 2. Orchestration model

### 2.1 Stage graph

```
                         ┌────────────────────┐
                         │ requirements       │  normalize intent, FR/NFR, ambiguities, acceptance criteria
                         └─────────┬──────────┘  exit gate: no unanswered BLOCKING ambiguity → else AWAITING_INPUT
                    ┌──────────────┴──────────────┐
                    ▼                             ▼                       (parallel)
          ┌────────────────────┐        ┌────────────────────┐
          │ impact_analysis    │        │ design             │  components, endpoints, data model, ADRs
          │ RepoMap + LLM      │        │                    │
          │ (SKIPPED if empty) │        │                    │
          └─────────┬──────────┘        └─────────┬──────────┘
                    └──────────────┬──────────────┘                       (join)
                                   ▼
                         ┌────────────────────┐
                         │ plan               │  task DAG (T1..Tn) with files, deps, acceptance criteria, risk
                         └─────────┬──────────┘  gate: ids unique, deps exist, acyclic · HITL if risk ≥ MEDIUM
                                   ▼
                         ┌────────────────────┐
                         │ implement          │  one LLM call per task in dependency order; checkpointed
                         └─────────┬──────────┘  gate: policy scan of changed files · HITL if risk HIGH
              ┌────────────────────┼────────────────────┐                 (parallel fan-out)
              ▼                    ▼                    ▼
     ┌────────────────┐   ┌────────────────┐   ┌────────────────┐
     │ test           │   │ security_review│   │ docs           │
     │ mvn test +     │   │ policy engine  │   │ README, API,   │
     │ surefire parse │   │ + change ctrl  │   │ CHANGELOG      │
     └───────┬────────┘   └───────┬────────┘   └───────┬────────┘
             │  ╲ gate fail ╱      │                    │
             │   ╲─────────╱ feedback edge → implement (bounded, rolled back first)
             └────────────────────┼────────────────────┘                  (join)
                                  ▼
                         ┌────────────────────┐
                         │ release_review     │  evidence-based checklist, open assumptions, risks
                         └─────────┬──────────┘  gate: checklist complete · HITL: always
                                   ▼
                       COMPLETED + git tag release/<run-id>
```

* **Non-linear**: `impact_analysis ‖ design` and `test ‖ security_review ‖ docs` run concurrently; `plan` and
  `release_review` are synchronization barriers (joins).
* **One explicit back-edge**: when `test` or `security_review` fails its gate, the orchestrator waits for in-flight
  siblings, rolls the workspace back to the pre-implementation checkpoint, and re-runs `implement` with the failure
  report as feedback. The back-edge is declared in the graph (`feedbackTarget`) and charged to `implement`'s retry
  budget (3), so the loop is bounded and the graph stays analyzable.
* **Conditional stage**: `impact_analysis` is `SKIPPED` (with a recorded reason) when the workspace has no code.

### 2.2 Stage lifecycle

```
PENDING ─► RUNNING ─► (exit gate) ─pass─► [approval needed?] ─no──► SUCCEEDED
              │            │                     │yes
              │          fail ─► retry with      ▼
              │            feedback (bounded)  AWAITING_APPROVAL ─approve─► SUCCEEDED
              │            │                     └─reject + note─► RETRYING (fresh budget, note as feedback)
              │            └─budget exhausted─► FAILED (rolled back; `sdlc retry` after human fix)
              ├─ needs input ─► AWAITING_INPUT ─(sdlc clarify)─► STALE ─► re-run
              └─ safe-stop ─► HALTED (rolled back) ─(sdlc resume)─► re-run
SUCCEEDED ─(upstream artifact hash changed)─► STALE ─► re-run (approvals for it are VOID)
```

### 2.3 Gates

| Stage | Entry gate | Exit gate |
|---|---|---|
| all | every dependency `SUCCEEDED`/`SKIPPED`; run not stopped; budgets left | typed artifact present |
| requirements | – | ≥1 functional requirement, ≥1 acceptance criterion; unanswered BLOCKING ambiguity → `AWAITING_INPUT` |
| impact_analysis | – | ≥1 impacted module; every `MODIFY` path exists in the repo |
| design | – | components and recorded decisions present |
| plan | – | unique ids, known dependencies, acyclic, acceptance criteria and files per task |
| implement | – | files changed; no HIGH policy finding in changed files (secrets, injection, exec, protected paths) |
| test | – | build executed, ≥1 test, 0 failures/errors (else feedback to implement) |
| security_review | – | no HIGH finding across changed files and `src/main` (else feedback to implement) |
| docs | write scope limited to `README.md`, `CHANGELOG.md`, `docs/` (enforced by the workspace sandbox) | README updated |
| release_review | – | every checklist item backed by evidence |

---

## 3. Context, state and decision lineage

* **Typed hand-off**: agents read upstream outputs only through `StageContext.upstream(stage, Type)`, which
  refuses non-ancestors (least-privilege context, smaller prompts).
* **Artifacts** are stored as canonical JSON with a SHA-256 hash and the hashes of the inputs they were derived
  from (`derived_from`), giving a Merkle-style lineage graph. Superseded artifacts are kept.
* **Decision records** (`id, statement, rationale, alternatives, assumption, confidence`) are emitted by every
  LLM stage and stored against the artifact hash. `sdlc lineage <run>` walks decision → artifact → inputs, and the
  report lists only decisions behind *current* artifacts. Assumptions surface again in the release checklist.
* **Durability**: the executor writes each transition before acting; a crashed or stopped run resumes with
  `sdlc resume` from the last durable state, in a new process.

---

## 4. Reliability controls

| Control | Mechanism |
|---|---|
| Bounded retries | `StageSpec.maxAttempts` (requirements/design/plan 2, implement 3, checkers 1); exponential backoff (250 ms → 4 s) on errors; each retry gets the error or gate report as feedback |
| Fallback | `LlmGateway` provider chain per provider: Claude Opus 5.5 → Sonnet 5.5 → Opus 4.8, GPT-6.3 Astra → GPT-6 Luna, Gemini 4 Carbon → Neon → Hydrogen, Copilot: built from the models the plan offers (strongest, best from another vendor, next best), or Opus → reference replay (`--mode hybrid`). Refusals, truncation and API errors fall through to the next provider; every fallback is an audit event |
| Rollback | mutating stages run between a checkpoint commit and either a new commit or `git reset --hard`; used on gate failure, error, feedback loop, safe-stop, rejection and re-planning |
| Planner contracts | Each plan task declares `provides`: the classes it creates with their constructor and public method signatures. Implementation prompts show the other tasks' contracts (CONTRACTS FROM OTHER TASKS), so tasks agree on signatures before the code exists. The planner prompt also requires one owner per file and a scaffolding T1 (pom, application class, configuration properties, shared `@Bean`s) that later tasks depend on. An empty plan is rejected and retried on the next model (`LLM_OUTPUT_REJECTED`). |
| Model cost controls | The implement stage's system prompt carries the instructions, design and acceptance criteria, identical for every task and fix, and Spring AI caches it (`AnthropicCacheStrategy.SYSTEM_ONLY`), so tasks 2..n read it at about a tenth of the input price. Implement goes to a cheaper per-stage chain: Claude `claude-sonnet-5-5` → `claude-opus-4-8`, Gemini `gemini-4-neon` → `gemini-4-carbon`, Copilot `claude-sonnet-5.5` → `gpt-6.3-astra` (`SDLC_IMPLEMENT_MODEL`, `run` to disable). Effort: `low` for LOW-risk tasks and for fixes, `medium` otherwise (`SDLC_IMPLEMENT_EFFORT`, `SDLC_FIX_EFFORT`) |
| Operator model switch | Console `⇄ Switch provider` (provider only; its default models and stage chains apply) (`POST /api/runs/{id}/model`) or `sdlc model <run> <provider:model>`. The run's mode is updated and the live `LlmGateway` swaps its provider chain atomically, so the next model call uses the new model while a call in flight finishes on the old one. Live runs only (replay answers are recorded); audited as `MODEL_SWITCHED` |
| Safe-stop | `sdlc stop`, Ctrl-C (shutdown hook), wall-clock budget or LLM-call budget → stages stop at the next safe point (between tasks), roll back, become `HALTED`; `sdlc resume` continues |
| Escalation | an exhausted budget marks the stage `FAILED` and the run waits for a human; `sdlc retry <run> <stage>` grants a fresh budget with an operator note |
| Idempotency | artifacts are content-addressed; re-running a stage whose output hash is unchanged does not invalidate anything downstream |

---

## 5. Governance and guardrails

**Risk-based autonomy boundary** (`RiskAssessor`, `ApprovalPolicy`):

| Stage | Policy | Typical triggers |
|---|---|---|
| plan | approve if risk ≥ MEDIUM | production code changes; any task touching `pom.xml`, `schema.sql`, `config/`, security/auth or migration paths → HIGH |
| implement | approve if risk HIGH | > 400 changed lines, sensitive paths, MEDIUM policy findings raise risk |
| release_review | always | final human sign-off; the run is tagged only after approval |

Auto-approval (`--auto-approve low|medium|high`) is a recorded ceiling; `release_review` is never auto-approved by
it. `--auto-approve all` exists for unattended demos and is recorded as `auto-approve(all) [demo flag]`.

**Policy guardrails** (`PolicyEngine`, enforced in exit gates, independent of prompts):

* *Security*: AWS/Anthropic key literals, private keys, hard-coded credentials, OS command execution, SQL built
  by string concatenation, unsafe deserialization, disabled TLS verification (all HIGH: blocking); non-crypto RNG
  and wildcard CORS (MEDIUM: raise risk); `printStackTrace` (LOW).
* *Compliance*: dependency allowlist for `pom.xml` (non-allowlisted dependency = HIGH).
* *Change control*: protected paths (`.github/`, `.mvn/`, `mvnw`, `policy/`, `infra/`), change-size limit, workspace
  path sandbox (no absolute paths, no `..`, no `.git`), per-stage write scopes (docs agent can only touch docs).
  Agents never push or merge; release creates a local tag only after human approval.

---

## 6. Observability and metrics

* **Audit log**: append-only `events` table; each row stores the SHA-256 of the previous row, so editing any past
  event breaks the chain (`sdlc audit --verify-only`; covered by a unit test that tampers with a row).
* **LLM telemetry**: every call's provider, model, tokens, latency and outcome (`llm_calls`).
* **Metrics** (`report.Metrics`, computed from the store): stage success rate, first-pass yield, attempts and
  failed attempts, feedback loops, rollbacks, re-plans, approvals (and how many were auto-approved), MTTR (failed
  attempt → next success of the same stage), end-to-end latency, summed agent/tool time, human wait time,
  per-stage latency, LLM calls/tokens/fallbacks. `sdlc metrics` aggregates across runs.
* **Run report**: `runs/<id>/REPORT.md` plus every artifact as JSON in `runs/<id>/artifacts/`.
* **Requirements traceability**: the planner links each task to the requirement ids it implements or tests (`Task.requirements`),
  and `PLAN_TRACEABILITY` records any requirement no task covers before code is written. `Traceability` joins requirements,
  tasks, per-task test checks and the final test run into `runs/<id>/TRACEABILITY.md`: each requirement is verified, failing,
  built but not tested, or not covered.

---

## 7. Dynamic re-planning

1. A human answers a clarification (`sdlc clarify`) or amends the requirement (`sdlc amend`). The requirement
   revision increments and `requirements` becomes `STALE`.
2. When any stage succeeds with an artifact hash different from its previous one, every downstream stage that had
   already produced output becomes `STALE` (only that subgraph; pending stages are untouched), its approvals become
   `VOID`, and the workspace is rolled back to before the earliest invalidated mutating stage.
3. If the new artifact hash is identical (e.g. a rewording that normalizes to the same spec), nothing downstream
   re-runs.
4. A `REPLANNED` event records the old and new hashes and the invalidated stages.

---

## 8. Target system: URL shortener (what the agents build)

* **API**: `POST /api/v1/links`, `GET /{code}` (307), `GET /api/v1/links/{code}`, `GET /api/v1/links/{code}/stats`,
  `DELETE /api/v1/links/{code}`, `GET /healthz`, `GET /readyz`; brownfield adds aliases (409 on conflict) and expiry
  (410 Gone); the ambiguous scenario adds `/api/v1/ops/reliability`.
* **Design**: Spring Boot 3, layered (controllers → `LinkService` → `LinkRepository` on `JdbcTemplate`), H2 in
  PostgreSQL mode (swap via `SHORTENER_DB_URL`), SecureRandom base62 codes with insert-only collision retry,
  URL safety validation (scheme allowlist, private/loopback/link-local hosts, credentials, self-links), per-IP token
  bucket on creation, RFC 9457 problem details, `X-Request-Id` propagation.
* **Database**: live runs of new services build for MySQL 8 in production and embedded H2 for development and tests
  (the design, planning and developer rules require it): H2 in MySQL mode by default, a `prod` Spring profile that
  reads `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` from the environment, `mysql-connector-j` at runtime scope, and the
  schema as Flyway migrations (`db/migration/V1__init.sql`, ...) in SQL that runs on both. The generated README has a
  "Production database (MySQL)" section, and the ZIP README adds the commands. The MySQL, PostgreSQL and Flyway
  artifacts are on the dependency allowlist; any other database driver needs human approval. The recipe was checked
  on a generated service: its repository tests pass on H2 and on a MySQL-compatible server (MariaDB 10.11) through
  the `prod` profile. The recorded replay outputs predate this and use H2 with `schema.sql`.

---

## 9. Key decisions and trade-offs

| Decision | Alternatives | Why |
|---|---|---|
| Purpose-built DAG executor (~600 lines) | LangGraph4j, Temporal, Airflow | Full control of gates, approvals, lineage and rollback with zero infrastructure; every behavior is unit-tested with fake agents. Temporal is the production path for distributed durability |
| Deterministic test/security/release stages | LLM "reviews" | Facts beat opinions: Maven runs the tests, the policy engine scans the code, the checklist cites evidence |
| Typed records as structured-output schema | Free-text agent chat | Gates can validate, artifacts are hashable and diffable, prompts stay small |
| Per-task implementation calls | One giant call | Smaller outputs, progress visible per task, safe-stop between tasks |
| Targeted repair on feedback | Regenerate every task | When QA, security or a reviewer sends implement back, the agent restores its previous output, traces the failures to tasks (files in compiler errors and findings, failing test classes and the class each one tests; a file several tasks touch belongs to the last of them) and re-runs only those tasks. Untraceable feedback (e.g. a change-size limit) falls back to redoing all tasks. Logged as `TARGETED_RETRY` with the evidence |
| Per-task build/test check inside implement | Only the QA stage runs tests | Like a developer running their tests before moving on: after each task the agent compiles and runs that task's tests (`-Dtest=...`), and fixes the task with the errors in hand (up to 2 rounds). Each task's prompt also carries the current code it builds on (classes the task names, the production files of the tasks it depends on, and the project classes its existing files use; up to 20 files), so it calls earlier tasks' classes with their real signatures (`TASK_CONTEXT`). The developer prompt also requires a Spring bean-wiring check before a task is finished (every injected type must have a component, a `@Bean` method or an auto-configured bean; missing ones are created in the task), and the repair prompt treats `NoSuchBeanDefinitionException` / `UnsatisfiedDependencyException` as a missing bean. A fix also sees, and may change, the code of the tasks this task depends on (a bug is often in an earlier task's controller or DTO); a fix that changes nothing ends the fix rounds; and after the last task, every task whose check still failed is re-checked once (`round: recheck`), since a later task may have supplied or repaired what it needed. Fixes (after a failed check, or when QA traces failures back to a task) use a separate repair prompt (`Prompts.FIX`): debug the listed failures with the smallest change, never weaken tests, keep public APIs; the user message puts FAILURES TO FIX first and repeats a reminder at the end, so the errors are not lost behind the task. A fix prompt carries javac's parsed errors (file, line, message, symbol and location) and the current content of the files and types those errors point to, so the model can see, for example, that `ClickEvent.setLink` is package-private. Edits to existing files the model was not shown are discarded (`UNSEEN_EDIT_BLOCKED`), because a rewrite from memory drops methods other code calls. Errors surface at the task that caused them instead of after the whole plan, and a failing task no longer forces every task to be regenerated. A task that replies with no files while it still has files to create is rejected (`LLM_OUTPUT_REJECTED`) and the next model is asked, so a silent empty scaffolding task can no longer leave the project without a `pom.xml`. If there is still no `pom.xml` when a task finishes, the check says so (`TASK_CHECK` with `notChecked`) and the task's tests run in the final recheck instead of being skipped silently. The QA stage's full `mvn test` stays the independent gate. On for live runs, off for replay (`SDLC_TASK_CHECKS=on/off`) |
| Git checkpoints for rollback | File snapshots | Exact, cheap, and the per-stage diff is the review artifact |
| Reference-replay provider | Always live | Reproducible demos and CI without credentials or cost; always labeled as replay in reports and the audit log |
| SQLite store | Postgres, event bus | Single-node prototype; portable schema |

## 10. Known limitations

* Single-process executor (thread pool); no distributed workers or leases.
* Approvals via the CLI or the local web console (no SSO, chat or ticketing integration).
* Repo analysis is Java-specific (regex-based `RepoMap`); other languages would need tree-sitter or LSP.
* The policy engine is heuristic; production would add Semgrep/CodeQL, dependency (SCA) and licence scanning.
* Replay fixtures are curated reference outputs, not recordings of the live model; live runs produce different
  (and non-deterministic) code, which is exactly why the gates and tests exist.

## Web console

`sdlc serve` starts `server/ApiServer`, a small REST API on the JDK's built-in HTTP server, bound to localhost.
It uses the same `RunStore` and `Orchestrator` as the CLI, so a run started in the browser can be inspected or
approved from the terminal and the other way round. Each run executes on a background thread; the browser polls
`/api/runs/{id}` (state, pending approvals and questions) and `/api/runs/{id}/events?after=N` (the audit events), and
drives checkpoints through `POST /api/runs/{id}/approve | reject | clarify | amend | stop | resume | retry`.

The Angular UI (`ui/`, built into `src/main/resources/ui/`) derives the animation from the same audit events: a
`STAGE_OUTPUT` event becomes an artifact travelling along the graph edges to the dependent agents, `FEEDBACK_LOOP`
travels back along the feedback edge, and approvals and clarifications open a decision panel. Recorded runs exported
from the API are bundled as JSON, so the console can replay them without the backend.

## Provider-agnostic LLM layer

```
agents ──> LlmGateway (budget, fallback chain, audit of every call)
              ├─ SpringAiProvider  (default) Spring AI ChatClient over AnthropicChatModel, OpenAiChatModel or
              │                    GoogleGenAiChatModel; artifact schema set as native structured output,
              │                    reply bound by ArtifactOutputConverter
              ├─ CopilotProvider   GitHub Copilot SDK for Java driving the local Copilot CLI: one tool-less session
              │                    per call, stage prompt replaces Copilot's, artifact JSON Schema in the prompt
              ├─ ClaudeProvider / OpenAiProvider / GeminiProvider   direct clients (SDLC_LLM_CLIENT=direct)
              └─ FixtureProvider   reference replay
```

Spring AI is used as a library, not as a Spring Boot application: the engine, store and web console stay
framework-free, and the gateway keeps the cross-cutting concerns Spring AI does not model the way this pipeline needs
(fallback across models on refusal, a per-run call budget, a hash-chained audit entry per call).

`ProviderCatalog` maps a run mode (`claude`, `openai:gpt-6.2-sol`, `gemini`, ...) to a chain of a primary and a
fallback model. Every provider returns the same typed artifact record and maps refusals, safety stops,
truncation, auth errors and rate limits to the same `LlmException` kinds, so the orchestrator, gates and
approvals are unchanged. `ProviderKeys` holds keys entered in the web console in process memory only
(never persisted, logged or returned by the API) and falls back to `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`,
`GEMINI_API_KEY`. GitHub Copilot uses the Copilot CLI's own sign-in (or `COPILOT_GITHUB_TOKEN` / `GH_TOKEN` /
`GITHUB_TOKEN`), and Copilot model names are matched ignoring punctuation (`claude-sonnet-5-5` = `claude-sonnet-5.5`).
Gemini gets up to 65,536 output tokens because its thinking counts against that limit, and a thinking level
taken from the stage's effort. The console's key check is a read-only "list models" call. Adding a provider means one
class implementing `LlmProvider` and one catalog entry.
