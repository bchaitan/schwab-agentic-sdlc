# Example runs

Each folder is the output of one orchestrator run, copied from `runs/<run-id>/`. Paths in the reports are relative to
the project folder.

| Folder | Run | Provider | Outcome |
|---|---|---|---|
| `greenfield/` | Build a URL shortener with click analytics from an empty repo | Reference replay (`./demo.sh`) | Completed; 26 tests pass; 11 of 12 requirements verified |
| `brownfield/` | Add aliases and expiry to existing code and fix bug #42 (a failing test drives a feedback loop and rollback) | Reference replay | Completed; 32 tests pass; 9 of 9 requirements verified |
| `ambiguous/` | "Make the URL shortener more reliable": blocking question, human answer, mid-run amendment, re-plan | Reference replay | Completed; 33 tests pass; 7 of 8 requirements verified |
| `greenfield-live-copilot/` | Greenfield, live | GitHub Copilot: Claude Sonnet 5.5, backup GPT-6.1 Terra (used once) | Completed; 143 tests pass; 3 tasks fixed after their first check, 1 QA feedback loop |
| `greenfield-live-gemini/` | Greenfield, live | Google Gemini 4 Carbon (planning), Gemini 4 Neon (developer tasks) | Completed; 183 tests pass; 4 tasks fixed after their first check |
| `greenfield-live/` | Two earlier live Claude attempts that stopped safely (dependency guardrail, model refusals) | Anthropic Claude | Safe-stop and escalation, see `docs/SCENARIOS.md` |

Files in each folder:

| File | Contents |
|---|---|
| `ENGINEERING_SUMMARY.md` | Outcome, plan and rationale, artifacts, risks and trade-offs, failures handled, validation (including the per-task test table), governance, assumptions, limitations |
| `TRACEABILITY.md` | Each requirement, the tasks that build it, their tests and result, and the gaps |
| `REPORT.md` | Full report: the summary, stages, task decomposition, traceability, decisions, approvals, timeline, metrics |
| `AUDIT.txt` | The hash-chained audit log (`sdlc audit`) |
| `LINEAGE.txt` | Decision lineage: decisions, the artifacts that made them, and the requirement (`sdlc lineage`) |
| `WORKSPACE_GIT_LOG.txt` | The generated project's git history, one commit per stage |
| `artifacts/*.json` | Each stage's typed output |

The two live runs on Copilot and Gemini were planned before tasks were linked to requirements, so their
`TRACEABILITY.md` lists the requirements without task links; runs made with the current build link every task.
