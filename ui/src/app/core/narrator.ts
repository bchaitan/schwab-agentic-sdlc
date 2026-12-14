import { RunEvent, StageStatus } from './models';
import { EDGES, STAGE_BY_NAME, stageLabel, shortType } from './sdlc-meta';

export type Tone = 'info' | 'ok' | 'warn' | 'bad' | 'human' | 'handoff';

export interface Narration {
  seq: number;
  ts: number;
  type: string;
  stage: string | null;
  tone: Tone;
  title: string;
  text: string;
  detail?: string[];
}

/** A visual effect the graph should play for an event. */
export interface Effect {
  kind: 'handoff' | 'feedback' | 'pulse';
  from?: string;
  to?: string;
  stage?: string;
  label?: string;
}

const list = (v: unknown): string[] => (Array.isArray(v) ? v.map(String) : []);
const short = (s: string, n = 160) => (s.length > n ? s.slice(0, n - 1) + '…' : s);

/** Applies one event to the stage-status map (used for replay; live runs also get authoritative status from the API). */
export function applyEvent(status: Record<string, StageStatus>, e: RunEvent): Record<string, StageStatus> {
  const s = { ...status };
  const st = e.stage ?? '';
  switch (e.type) {
    case 'STAGE_STARTED': s[st] = e.payload?.attempt > 1 ? 'RETRYING' : 'RUNNING'; break;
    case 'STAGE_OUTPUT': s[st] = 'SUCCEEDED'; break;
    case 'APPROVAL_REQUESTED': s[st] = 'AWAITING_APPROVAL'; break;
    case 'APPROVAL_GRANTED': s[st] = 'SUCCEEDED'; break;
    case 'APPROVAL_REJECTED': s[st] = 'RETRYING'; break;
    case 'STAGE_SKIPPED': s[st] = 'SKIPPED'; break;
    case 'CLARIFICATION_REQUESTED': s[st] = 'AWAITING_INPUT'; break;
    case 'CLARIFICATION_ANSWERED': s[st] = 'PENDING'; break;
    case 'REQUIREMENT_AMENDED': s['requirements'] = 'STALE'; break;
    case 'GATE_FAILED': s[st] = 'RETRYING'; break;
    case 'STAGE_ERROR': s[st] = 'RETRYING'; break;
    case 'STAGE_FAILED': s[st] = 'FAILED'; break;
    case 'STAGE_HALTED': s[st] = 'HALTED'; break;
    case 'HUMAN_RETRY': s[st] = 'PENDING'; break;
    case 'FEEDBACK_LOOP': s[st] = 'RETRYING'; if (e.payload?.from) s[e.payload.from] = 'PENDING'; break;
    case 'REPLANNED':
      for (const x of list(e.payload?.invalidated)) s[x] = 'STALE';
      break;
  }
  return s;
}

export function effectsFor(e: RunEvent): Effect[] {
  const st = e.stage ?? '';
  switch (e.type) {
    case 'STAGE_OUTPUT':
      return EDGES.filter((x) => x.from === st).map((x) => ({ kind: 'handoff' as const, from: x.from, to: x.to, label: shortType(st) }));
    case 'STAGE_SKIPPED':
      return EDGES.filter((x) => x.from === st).map((x) => ({ kind: 'handoff' as const, from: x.from, to: x.to, label: 'skipped' }));
    case 'FEEDBACK_LOOP':
      return [{ kind: 'feedback', from: e.payload?.from, to: st, label: 'failures' }];
    case 'APPROVAL_REQUESTED':
    case 'APPROVAL_GRANTED':
    case 'APPROVAL_REJECTED':
    case 'CLARIFICATION_REQUESTED':
    case 'CLARIFICATION_ANSWERED':
    case 'ROLLBACK':
    case 'GATE_FAILED':
      return [{ kind: 'pulse', stage: st }];
    default:
      return [];
  }
}

/** Plain-English explanation of an event, for presenting to a non-technical audience. */
export function narrate(e: RunEvent): Narration {
  const p = e.payload ?? {};
  const who = stageLabel(e.stage);
  const base = { seq: e.seq, ts: e.ts, type: e.type, stage: e.stage };
  switch (e.type) {
    case 'RUN_CREATED':
      return { ...base, tone: 'info', title: 'Run created',
        text: `Scenario "${p.scenario}" (${p.type}) in ${p.mode === 'fixture' ? 'replay' : p.mode} mode. The orchestrator seeded a git workspace (base commit ${String(p.baseCommit ?? '').slice(0, 7)}) and loaded the 9-stage dependency graph.`,
        detail: [`Model providers in fallback order: ${list(p.providers).join(' → ') || 'n/a'}`,
          ...Object.entries(p.stageProviders ?? {}).map(([st, ps]) => `${st} stage uses: ${list(ps).join(' → ')}`),
          `Auto-approve ceiling: ${p.autoApprove}`] };
    case 'RUN_EXECUTING':
      return { ...base, tone: 'info', title: 'Orchestrator scheduling', text: 'The scheduler starts every stage whose dependencies are satisfied, in parallel where the graph allows.' };
    case 'STAGE_STARTED':
      return { ...base, tone: p.attempt > 1 ? 'warn' : 'info', title: `${who} started${p.attempt > 1 ? ` (attempt ${p.attempt})` : ''}`,
        text: p.feedback
          ? `${who} runs again. This time its input includes feedback describing what went wrong last time.`
          : `${who} receives the artifacts from the stages it depends on and starts work. ${STAGE_BY_NAME[e.stage ?? '']?.mission ?? ''}` };
    case 'TASK_COMPLETED':
      return { ...base, tone: 'info', title: `Task ${p.task} implemented`,
        text: `The Software Engineer finished plan task ${p.task}${p.provider ? ` (served by ${p.provider})` : ''} and wrote ${list(p.files).length} file(s) into the workspace.`,
        detail: list(p.files).slice(0, 8) };
    case 'TARGETED_RETRY':
      return p.fallback
        ? { ...base, tone: 'warn', title: 'Redoing every task',
            text: `The feedback did not point to a file or test that a specific task owns, so the Software Engineer redoes all tasks: ${list(p.tasks).join(', ')}.` }
        : { ...base, tone: 'info', title: `Fixing only ${list(p.tasks).join(', ')}`,
            text: `The Software Engineer traced the failures back to the tasks that own the failing files and tests, restored the previous implementation and re-runs only ${list(p.tasks).join(', ')}.${list(p.kept).length ? ` Tasks ${list(p.kept).join(', ')} are kept as they were.` : ''}`,
            detail: Object.entries(p.evidence ?? {}).map(([t, files]) => `${t} ← ${list(files).map((f: string) => f.split('/').pop()).join(', ')}`) };
    case 'LLM_OUTPUT_REJECTED':
      return { ...base, tone: 'warn', title: `Reply from ${p.provider} rejected: ${p.reason}`,
        text: `The model answered, but the answer was unusable (${p.reason}), so the next model in the fallback chain is asked instead. What the model returned is kept in the audit log.`,
        detail: [String(p.output ?? '').slice(0, 300)] };
    case 'TASK_CONTEXT':
      return { ...base, tone: 'info', title: `Task ${p.task}: reading the code it builds on`,
        text: `Before writing task ${p.task}, the Software Engineer is shown the current code of ${list(p.files).length} class(es) written by earlier tasks, so it calls them with their real signatures.`,
        detail: list(p.files).map((f: string) => f.split('/').pop() ?? f) };
    case 'MODEL_SWITCHED':
      return { ...base, tone: 'warn', title: `Model switched to ${p.to}`,
        text: `${p.by ?? 'The operator'} switched the run from ${p.from} to ${p.to}. ${p.appliesTo === 'next model call' ? 'The next model call uses it; a call already in progress finishes on the previous model.' : 'It is used when the run resumes.'}`,
        detail: list(p.chain).length ? [`Fallback order: ${list(p.chain).join(' → ')}`] : [] };
    case 'INVALID_PATH_BLOCKED':
      return { ...base, tone: 'warn', title: `Ignored file(s) with an invalid path in task ${p.task}`,
        text: 'The model returned a file whose path is not a project path (for example "x"), so it was not written.',
        detail: list(p.files) };
    case 'UNSEEN_EDIT_BLOCKED':
      return { ...base, tone: 'warn', title: `Blocked a blind rewrite in task ${p.task}`,
        text: `The model tried to change existing file(s) it had not been shown. Rewriting a file from memory drops methods other code relies on, so these edits were discarded. If the change was needed, the next check names the file and it is shown to the model.`,
        detail: list(p.files) };
    case 'TASK_CHECK': {
      const tests = list(p.tests);
      const names = tests.length ? tests.join(', ') : 'none written by this task';
      const counts = (n: unknown) => `${n ?? 0} of ${p.total ?? 0}`;
      const compileError = !p.ok && !p.total && String(p.summary ?? '').startsWith('compile error');
      const result = p.ok
        ? (tests.length ? `${counts(p.passed ?? p.total)} passed` : 'no tests; the code compiles')
        : (compileError ? 'the code does not compile' : `${counts(p.failed)} failed`);
      const detail = [`Test classes: ${names}`, ...(p.summary ? [String(p.summary)] : [])];
      if (p.round === 'recheck') return { ...base, tone: p.ok ? 'ok' : 'warn',
        title: `Task ${p.task} tests (final recheck): ${p.notChecked ? 'not run' : result}`,
        text: p.notChecked ? String(p.summary ?? '')
          : p.ok ? `With every task written, task ${p.task}'s tests pass: its earlier failure came from code a later task wrote or fixed.`
          : `With every task written, task ${p.task}'s tests still fail. The QA Engineer will report it and only the tasks involved are redone.`,
        detail };
      if (p.notChecked) return { ...base, tone: 'warn', title: `Task ${p.task} tests: not run`, text: String(p.summary ?? ''), detail };
      if (p.skipped) return { ...base, tone: 'warn', title: `Task ${p.task} tests: no further fix`, text: String(p.summary ?? ''), detail };
      return { ...base, tone: p.ok ? 'ok' : 'warn',
        title: `Task ${p.task} tests${p.round ? ` (after fix ${p.round})` : ''}: ${result}`,
        text: p.ok
          ? `After writing task ${p.task}, the Software Engineer compiled the project and ran the task's tests (${names}): ${result}.`
          : `After writing task ${p.task}, the Software Engineer compiled the project and ran the task's tests (${names}): ${result}. ${p.round < 2 ? 'It fixes the task now, with the errors in hand, before starting the next one.' : 'It moves on; the QA Engineer\'s full test run will catch anything left.'}`,
        detail };
    }
    case 'PLAN_ADJUSTED':
      return { ...base, tone: 'info', title: `Plan adjusted: ${p.task} now creates ${p.added}`,
        text: `${p.reason}, so the orchestrator added it to task ${p.task}. Without a build file no task could be compiled or tested.` };
    case 'PLAN_TRACEABILITY': {
      const gaps = list(p.uncovered);
      return { ...base, tone: gaps.length ? 'warn' : 'info',
        title: gaps.length ? `Plan covers ${p.covered} of ${p.requirements} requirements` : `Plan covers all ${p.requirements} requirements`,
        text: gaps.length ? `No task is linked to ${gaps.join(', ')}. These will show as gaps in TRACEABILITY.md.`
          : 'Every requirement is linked to at least one task. TRACEABILITY.md will show each one with its tests and result.' };
    }
    case 'TASK_FIXED':
      return { ...base, tone: 'info', title: `Task ${p.task} fixed (round ${p.round})`,
        text: `The Software Engineer rewrote task ${p.task} using the compiler and test errors${p.provider ? ` (served by ${p.provider})` : ''}. The check runs again.`,
        detail: list(p.files).slice(0, 8) };
    case 'STAGE_OUTPUT':
      return { ...base, tone: 'handoff', title: `${who} handed over its ${shortType(e.stage ?? '')}`,
        text: `The output passed its exit gate. It is stored as an immutable, content-hashed artifact (${String(p.artifact ?? '').slice(0, 12)}) and handed to the next agents. Risk assessed: ${p.risk}.${p.checkpoint ? ` Code checkpoint committed: ${String(p.checkpoint).slice(0, 7)}.` : ''}`,
        detail: [`Produced by: ${p.provenance}`, ...list(p.riskReasons).map((r) => `Risk reason: ${r}`)] };
    case 'STAGE_SKIPPED':
      return { ...base, tone: 'info', title: `${who} skipped`, text: `${p.reason}. The graph continues without it.` };
    case 'GATE_FAILED':
      return { ...base, tone: 'bad', title: `${who}'s output failed its gate`,
        text: 'An automated check rejected the output, so it will not be passed on. The reasons become feedback for the next attempt.',
        detail: list(p.reasons).slice(0, 6).map((r) => short(r)) };
    case 'STAGE_ERROR':
      return { ...base, tone: 'bad', title: `${who} hit an error`, text: String(p.error ?? '') };
    case 'ROLLBACK':
      return { ...base, tone: 'warn', title: 'Rollback',
        text: `The workspace was reset from ${String(p.from ?? '').slice(0, 7)} to the last good checkpoint ${String(p.to ?? '').slice(0, 7)} (${p.reason}). No half-finished change survives.` };
    case 'FEEDBACK_LOOP':
      return { ...base, tone: 'warn', title: `Feedback loop: ${stageLabel(p.from)} → ${who}`,
        text: `${stageLabel(p.from)} found problems, so the orchestrator sends the work back to ${who} with the exact failures attached. Downstream results are invalidated and will be recomputed.`,
        detail: list(p.reasons).slice(0, 5).map((r) => short(r)) };
    case 'APPROVAL_REQUESTED':
      return { ...base, tone: 'human', title: `Human approval needed: ${who}`,
        text: `Risk is ${p.risk}, which is above the auto-approval ceiling, so the run pauses here. Nothing downstream starts until a person approves or rejects.`,
        detail: list(p.reasons).map((r) => short(r)) };
    case 'APPROVAL_GRANTED':
      return { ...base, tone: 'human', title: `Approved by ${p.approver}`, text: `${who}'s output was approved${p.note ? `: "${p.note}"` : ''}. The approval is recorded in the audit trail.` };
    case 'APPROVAL_REJECTED':
      return { ...base, tone: 'human', title: `Rejected by ${p.approver}`, text: `The reviewer sent ${who} back with feedback: "${p.note}". The agent re-runs with this note.` };
    case 'CLARIFICATION_REQUESTED':
      return { ...base, tone: 'human', title: 'Clarification needed',
        text: 'The Requirements Analyst found a question where a wrong guess would be costly. The run pauses rather than inventing an answer.',
        detail: list(p.questions).map((q) => short(q, 240)) };
    case 'CLARIFICATION_ANSWERED':
      return { ...base, tone: 'human', title: 'Clarification answered',
        text: 'The human answer is attached to the requirement and the Requirements Analyst re-derives the spec.',
        detail: Object.entries(p.answers ?? {}).map(([k, v]) => `${k}: ${short(String(v), 200)}`) };
    case 'REQUIREMENT_AMENDED':
      return { ...base, tone: 'human', title: 'Requirement changed mid-run', text: 'A reviewer changed the requirement. The orchestrator will re-plan only what is affected.', detail: [short(String(p.requirement ?? ''), 300)] };
    case 'REPLANNED':
      return { ...base, tone: 'warn', title: 'Dynamic re-plan',
        text: `${who}'s artifact changed (content hash ${String(p.oldArtifact ?? '').slice(0, 8)} → ${String(p.newArtifact ?? '').slice(0, 8)}), so only the stages that depend on it are marked stale and recomputed: ${list(p.invalidated).map(stageLabel).join(', ') || 'none'}.` };
    case 'LLM_CALL_FAILED':
      return { ...base, tone: 'warn', title: p.kind === 'REFUSAL' ? `Model declined the request (${p.provider})` : `Model call failed (${p.provider}, ${p.kind})`,
        text: p.kind === 'REFUSAL'
          ? "The provider's safety classifier declined this call. The gateway sends the same request to the next model in the chain; the run only fails if every model declines."
          : 'The gateway will try the next model in the chain.',
        detail: [String(p.message ?? '')] };
    case 'LLM_FALLBACK_USED':
      return { ...base, tone: 'info', title: `Fallback model used: ${p.servedBy}`,
        text: `The primary model did not return a result for this step, so the gateway handed it to the fallback model (${p.servedBy}) and the run continued.` };
    case 'STAGE_FAILED':
      return { ...base, tone: 'bad', title: `${who} failed: escalated to a human`,
        text: 'The retry budget is exhausted. The workspace is back at the last good checkpoint and the run stops safely until a person intervenes.',
        detail: list(p.reasons).slice(0, 5).map((r) => String(r)).concat(p.reason ? [String(p.reason)] : []) };
    case 'STAGE_HALTED':
      return { ...base, tone: 'warn', title: `${who} halted`, text: `Safe-stop: ${p.reason}` };
    case 'SAFE_STOP_REQUESTED':
      return { ...base, tone: 'warn', title: 'Safe-stop requested', text: `${p.reason}. Running stages stop at the next safe point and roll back.` };
    case 'HUMAN_RETRY':
      return { ...base, tone: 'human', title: `Retry granted by ${p.by}`, text: `A fresh retry budget for ${who}.${p.note ? ` Note to the agent: "${short(String(p.note), 200)}"` : ''}` };
    case 'BUDGET_EXCEEDED':
      return { ...base, tone: 'bad', title: 'Budget exceeded', text: String(p.budget ?? '') };
    case 'RELEASE_TAGGED':
      return { ...base, tone: 'ok', title: 'Release tagged', text: `Git tag ${p.tag} on commit ${String(p.commit ?? '').slice(0, 7)}.` };
    case 'RUN_AWAITING_HUMAN':
      return { ...base, tone: 'human', title: 'Waiting for a human', text: 'The run is paused at a checkpoint. Its full state is saved, so it can resume later, even after a restart.' };
    case 'RUN_COMPLETED':
      return { ...base, tone: 'ok', title: 'Run completed', text: 'Every stage succeeded and the release was signed off. The code, tests, docs, report and audit trail are ready for review.' };
    case 'RUN_FAILED':
      return { ...base, tone: 'bad', title: 'Run stopped for human intervention', text: 'A stage exhausted its retries. Nothing unapproved was left in the workspace.' };
    case 'RUN_HALTED':
      return { ...base, tone: 'warn', title: 'Run halted', text: 'Stopped safely; it can be resumed.' };
    case 'ORCHESTRATOR_ERROR':
      return { ...base, tone: 'bad', title: 'Orchestrator error', text: String(p.error ?? '') };
    default:
      return { ...base, tone: 'info', title: e.type, text: short(JSON.stringify(p), 200) };
  }
}
