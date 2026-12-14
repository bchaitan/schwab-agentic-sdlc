# Agentic SDLC Orchestrator

A working prototype that turns a requirement into a **reviewable engineering outcome** (code, tests, API docs,
a release-readiness report and a tamper-evident audit trail) by running specialist AI agents through a
**governed, stateful dependency graph** with human approval checkpoints.

It is demonstrated on a URL shortener service (Spring Boot) across three scenarios:

| Scenario | Request | What it shows |
|---|---|---|
| **Greenfield** | "Build a URL shortener service…" (empty repo) | requirement normalization, task decomposition (6 tasks), parallel branches, 26 generated tests passing, risk-based approvals |
| **Brownfield** | "Add custom aliases and expiry, fix bug #42…" (existing legacy code) | codebase reasoning (repo map, root cause of #42), a test failure fed back to the coding agent, rollback, re-approval, fix |
| **Ambiguous** | "Make the URL shortener more reliable." | blocking clarification, recorded assumptions, mid-flight requirement change, dynamic re-planning of only the affected stages |

**New here? Open [docs/USER_GUIDE.html](docs/USER_GUIDE.html) in a browser** for step-by-step setup and usage.

Start with [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), then [docs/ENGINEERING_SUMMARY.md](docs/ENGINEERING_SUMMARY.md).
Sample outputs from each scenario, and complete live runs on GitHub Copilot and Google Gemini, are in [examples/](examples/) (index in [examples/README.md](examples/README.md)).

```
requirements ─┬─ impact_analysis ─┐
              └─ design ──────────┴─ plan ─[HITL]─ implement ─[HITL]─┬─ test ──────────┐
                                                     ▲               ├─ security_review ┼─ release_review ─[HITL]─ tag
                                                     └─ feedback ────┤                  │
                                                                     └─ docs ───────────┘
```

## Quick start

Requirements: **Java 17+** and **git**. Maven is downloaded automatically by the wrapper.

Optional, for live mode only (replay mode needs none of these):

| Provider | What you need | Setup |
|---|---|---|
| Anthropic Claude | API key | `export ANTHROPIC_API_KEY=...` or paste it in the console |
| OpenAI | API key | Command line only (`export OPENAI_API_KEY=...`, `--mode openai`). Hidden from the console because it has not been tested live; `-Dsdlc.console.openai=on` shows it |
| Google Gemini | API key from [Google AI Studio](https://aistudio.google.com/apikey) | `export GEMINI_API_KEY=...` (or `GOOGLE_API_KEY`) or paste it in the console |
| GitHub Copilot | A Copilot plan, Node.js 22+ and the Copilot CLI | `npm install -g @github/copilot`, run `copilot` once and type `/login`. No API key. Optional: `COPILOT_GITHUB_TOKEN`, or `COPILOT_CLI_PATH` if `copilot` is not on the PATH |

```bash
./sdlc --help                      # builds the orchestrator on first use
./demo.sh                          # runs all three scenarios end to end (replay mode, ~3-5 min first time)
```

Or step through a scenario yourself:

```bash
./sdlc run greenfield              # stops at the first human checkpoint and prints what to do next
./sdlc status <run-id>
./sdlc approve <run-id> plan --by <you> --note "looks good"     # resumes automatically
./sdlc reject  <run-id> implement --by <you> --note "use SecureRandom"   # agent re-runs with your feedback
./sdlc run greenfield -i           # interactive: approve/reject in the terminal
```

Each run produces:

* `runs/<run-id>/workspace/`: the generated code as a git repo with **one commit per stage**
  (`git log` and `git diff` to review; run it with `./mvnw -f runs/<run-id>/workspace/pom.xml spring-boot:run`)
* Generated services run on embedded H2 for development and tests and on MySQL 8 in production (`SPRING_PROFILES_ACTIVE=prod`
  with `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`; Flyway migrations); each generated README and ZIP explains both.
* `runs/<run-id>/TRACEABILITY.md`: requirements traceability matrix (requirement → tasks → tests → result, with gaps).
* `runs/<run-id>/REPORT.md`: requirements, decomposition, design decisions, diff, test and policy results,
  approvals, decision lineage, timeline and reliability metrics
* `runs/<run-id>/artifacts/*.json`: every stage's typed output

### Web console (for live demos)

```bash
./sdlc serve                       # then open http://localhost:8090
```

An Angular console bundled in the jar: an overview and demo script, a step-by-step setup guide, the nine agents and a
handoff explorer showing what each agent passes to the next, an animated live pipeline (replay recorded runs, or start a
real run and approve, reject, clarify and amend from the browser), and a results view with metrics, decision lineage,
approvals, audit-chain verification and the engineering report. Source in `ui/`; see the user guide, section 5a.

### Live mode (any provider: Claude, OpenAI, Gemini, GitHub Copilot)

The agents are provider-agnostic: they talk to an `LlmGateway`, and each provider turns the same prompt and
artifact record type into a typed result. In the web console, pick the provider under **Agents run on**, choose a
model and paste the API key (checked with a free "list models" call, held in server memory only, never written
to disk, logs or the run history). From the terminal, set the provider's environment variable:

```bash
export ANTHROPIC_API_KEY=...   # or OPENAI_API_KEY / GEMINI_API_KEY; never put a key in a file in this repo
# GitHub Copilot needs no API key: install the Copilot CLI (npm install -g @github/copilot), run `copilot`, /login
./sdlc run greenfield --mode copilot --auto-approve medium
./sdlc run greenfield --mode claude --auto-approve medium
./sdlc run greenfield --mode openai:gpt-6.2-sol          # provider:model picks a specific model
```

| `--mode` | Providers (fallback chain) |
|---|---|
| `fixture` | reference replay of curated outputs (deterministic, no key, used by `demo.sh`) |
| `claude[:model]` | Claude Opus 5.5 → Claude Sonnet 5.5 → Claude Opus 4.8 (Spring AI Anthropic) |
| `openai[:model]` | GPT-6.3 Astra → GPT-6 Luna (Spring AI OpenAI) |
| `gemini[:model]` | Gemini 4 Carbon → Gemini 4 Neon → Gemini 4 Hydrogen (Spring AI Google GenAI, up to 65k output tokens, thinking level set from each stage's effort) |
| `copilot[:model]` | Through your GitHub Copilot subscription (Copilot SDK for Java driving the Copilot CLI, tools turned off). The chain is built from the models your plan offers: the strongest first, then the best model from another vendor, then the next best; e.g. Claude Opus 5.5 → GPT-6.3 Astra → Claude Opus 5, or on a plan without those, Claude Sonnet 5.5 → GPT-6.1 Terra → Claude Sonnet 5 |
| `hybrid` | Claude Opus 5.5 → reference replay |
| `auto` (default) | first provider with a key set (Copilot counts when its CLI is installed), else `fixture` |

Model calls go through **Spring AI 2.1** (`ChatClient` over Spring AI's Anthropic, OpenAI and Google GenAI chat
models). Each artifact record is turned into a JSON Schema and set as the model's native structured-output schema,
and the reply is bound back to the same record type, so agents, gates and approvals do not change. The orchestrator
keeps its own fallback chain, budget and audit around Spring AI. Setting `SDLC_LLM_CLIENT=direct` switches back to
the earlier direct clients (Anthropic Java SDK, OpenAI Responses API, Gemini REST), which remain in the code. Refusals, safety stops, truncation, bad keys and
rate limits are mapped to the same failure kinds for every provider. Every call is logged with provider, model,
tokens and latency, and labeled in the report as live or replay. Model names change often: the console can list
the models your key can use, and any model name can be typed in.

A recorded live run of the greenfield scenario, including a policy-driven safe-stop and model refusals
handled by fallback, rollback and escalation, is described in [docs/SCENARIOS.md](docs/SCENARIOS.md#live-run-against-claude)
and kept in `examples/greenfield-live/`. Complete live greenfield runs on the other providers are in
`examples/greenfield-live-copilot/` (GitHub Copilot: Claude Sonnet 5.5 with GPT-6.1 Terra as backup; 143 tests pass) and
`examples/greenfield-live-gemini/` (Gemini 4 Carbon and Neon; 183 tests pass).

## Commands

| Command | Purpose |
|---|---|
| `run <scenario> [--mode] [--auto-approve none\|low\|medium\|high\|all] [-i]` | start a run |
| `status [run]` | list runs, or stages of one run with next steps |
| `approve / reject <run> <stage> --by <name> [--note]` | human checkpoint decisions (reject = feedback to the agent) |
| `clarify <run> AMB-1="answer" …` | answer blocking ambiguities |
| `amend <run> --append "…"` / `--requirement "…"` | change the requirement mid-run (dynamic re-plan) |
| `stop <run>` / `resume <run>` | safe-stop at the next safe point (with rollback) and continue later |
| `retry <run> <stage> --by <name>` | escalation: fresh retry budget for a FAILED stage after a human fix |
| `report <run>` · `audit [run] [--verify-only]` · `lineage <run>` · `metrics [run]` · `graph` | review and observability |
| `serve [--port 8090]` | web console and REST API |

## Repository layout

```
src/main/java/dev/agentic/sdlc/
  graph/       PipelineGraph, StageSpec, ApprovalPolicy, Risk, StageStatus
  engine/      Orchestrator (scheduler, retries, feedback edge, approvals, re-plan, safe-stop), Gates, ApprovalBroker
  agents/      LLM agents (requirements, impact, design, plan, implementation, docs), RepoMap,
               deterministic agents (test via Maven, security via policy engine, release checklist)
  llm/         LlmGateway (fallback chain, budget, telemetry), SpringAiProvider (Spring AI ChatClient for Claude, OpenAI, Gemini), CopilotProvider (Copilot SDK), direct clients, FixtureProvider
  policy/      PolicyEngine (security, compliance, change control), RiskAssessor
  store/       RunStore (SQLite: state, artifacts, decisions, approvals, hash-chained audit, LLM calls)
  workspace/   Workspace (git checkpoints, rollback, path sandbox)
  report/      RunReport (REPORT.md), Traceability (TRACEABILITY.md), Metrics
  cli/         SdlcCli (picocli), ServeCommand
  server/      ApiServer (REST API + static hosting of the web console)
src/test/java/ orchestrator unit tests (fake agents) for graph, gates, policy and the control plane
scenarios/     greenfield | brownfield (seed = legacy code with bug #42) | ambiguous (seed = v1)
               each with scenario.yaml and fixtures/ (reference replay outputs)
ui/           Angular web console (built copy bundled in src/main/resources/ui)
docs/          ARCHITECTURE.md, ENGINEERING_SUMMARY.md, SCENARIOS.md, USER_GUIDE.html
examples/      reports, traceability and artifacts from the three scenario runs and the live runs
```

### API documentation (Javadoc)

Every class and method in `src/main/java` has Javadoc. Generate the HTML reference (including private members) with:

```bash
./mvnw -q javadoc:javadoc -Dshow=private
open target/reports/apidocs/index.html
```

## Testing approach

* **Orchestrator** (`./mvnw test`, 58 tests including the web API): the control plane is tested with deterministic fake agents on a
  small graph: parallel branches actually overlap (latch), transient errors are retried with feedback, a failing
  verification feeds back to the mutating stage with rollback, exhausted budgets fail safely and restore the last
  good workspace, approvals pause/resume and rejections carry feedback, amendments re-plan only the affected
  subgraph and void stale approvals, unchanged outputs do not re-plan, safe-stop halts and resumes, the audit
  chain detects tampering, and agents cannot write outside the workspace. Gates, policy rules and graph
  validation have their own unit tests. Further tests cover the provider chains (Claude, Gemini, Copilot, and Copilot's
  chain built from the models a plan offers), the developer agent's per-task checks and fix context, the report
  (per-task test table, engineering summary) and the requirements traceability matrix.
* **Per developer task**: during a run, each task's own tests are compiled and run right after the task, failures
  get up to two fix rounds (with the errors, the code and the test machine's time zone), and every task that still
  fails is re-checked at the end. Each result is shown in the console and in the report's per-task test table.
* **Traceability**: `TRACEABILITY.md` links every requirement to the tasks that build it and the tests that check
  it, and marks it verified, failing, built but not tested, or not covered.
* **Generated service**: every run executes the generated project's own test suite (`mvn test`) as a gate.
  The reference outputs carry 26 (greenfield), 32 (brownfield) and 33 (ambiguous) tests: unit tests (URL safety,
  code generation, collision handling, analytics buffering, outage fallback) and MockMvc integration tests.
* **End to end**: `demo.sh` drives all three scenarios through every checkpoint (reference outputs: 26, 32 and 33
  tests; 11 of 12, 9 of 9 and 7 of 8 requirements verified). Live runs: greenfield on Claude, GitHub Copilot (143 tests)
  and Gemini (183 tests), all in `examples/`. A separate API script checked a generated service against its
  documented API (63 of 63 checks).

## Limitations

See [docs/ENGINEERING_SUMMARY.md](docs/ENGINEERING_SUMMARY.md#limitations), which also lists the risks, trade-offs
and failure scenarios. In short: single-process executor; approvals from the CLI or local web console without SSO;
Java/Spring-specific repo analysis and prompt rules; heuristic security scanning (no SAST/SCA); generated tests run
without container isolation; and replay fixtures that are curated reference outputs. Live runs (Claude, GitHub
Copilot, Gemini; OpenAI tested against a mock only) are non-deterministic, which is what the gates and tests are for.
