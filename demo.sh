#!/usr/bin/env bash
# End-to-end demo of all three scenarios in reference-replay mode (no API key needed).
# Approvals are given explicitly at each checkpoint so every human gate is visible.
# Requires: Java 17+, git. First run downloads Maven and Spring Boot dependencies.
set -euo pipefail
cd "$(dirname "$0")"
SDLC=./sdlc
APPROVER="${APPROVER:-$(whoami)}"

latest() { ls -td runs/"$1"-* | head -1 | xargs basename; }
banner() { printf '\n\033[1m════ %s ════\033[0m\n' "$*"; }
approve() { banner "HUMAN: approve $2 ($3)"; $SDLC approve "$1" "$2" --by "$APPROVER" --note "$3"; }

banner "1/3 GREENFIELD: build a URL shortener from an empty repo"
$SDLC run greenfield --mode fixture || true
G=$(latest greenfield)
approve "$G" plan "new service; plan reviewed"
approve "$G" implement "initial implementation reviewed"
approve "$G" release_review "v1.0.0 ready"

banner "2/3 BROWNFIELD: aliases + expiry + fix bug #42 in existing code"
$SDLC run brownfield --mode fixture || true
B=$(latest brownfield)
approve "$B" plan "schema change is additive"
approve "$B" implement "first draft reviewed"            # tests will fail → feedback loop → second draft
approve "$B" implement "re-review after test-driven fix"
approve "$B" release_review "v1.1.0 ready"

banner "3/3 AMBIGUOUS: \"Make the URL shortener more reliable\""
$SDLC run ambiguous --mode fixture || true
A=$(latest ambiguous)
banner "HUMAN: answer the blocking question"
$SDLC clarify "$A" AMB-1="Redirect availability: redirects must keep working when analytics or the database have problems (target 99.95%). Health checks must tell the truth."
banner "HUMAN: reviewing the plan, overrule assumption D-REQ-3 (best-effort analytics) → dynamic re-plan"
$SDLC amend "$A" --append "Click events must not be silently lost: buffer failed analytics writes and retry them; if anything must be dropped, count it and expose it."
approve "$A" plan "re-planned with buffered retry"
approve "$A" implement "config change reviewed"
approve "$A" release_review "reliability release ready"

banner "Cross-run reliability metrics"
$SDLC metrics
banner "Audit chain"
$SDLC audit --verify-only
echo
echo "Reports:"; for r in "$G" "$B" "$A"; do echo "  runs/$r/REPORT.md"; done
echo "Produced code (git repos with one commit per stage):"; for r in "$G" "$B" "$A"; do echo "  runs/$r/workspace"; done
