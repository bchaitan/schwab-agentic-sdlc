export type StageStatus =
  | 'PENDING' | 'RUNNING' | 'RETRYING' | 'AWAITING_INPUT' | 'AWAITING_APPROVAL'
  | 'SUCCEEDED' | 'SKIPPED' | 'FAILED' | 'STALE' | 'HALTED';

export interface RunRow {
  id: string; scenario: string; requirement: string; requirementRev: number;
  clarifications: Record<string, string>; status: string; mode: string; workspace: string;
  baseCommit: string; autoApprove: string; stopRequested: boolean;
  createdAt: number; updatedAt: number; completedAt: number | null;
}

export interface StageRow {
  stage: string; status: StageStatus; attempts: number; preCheckpoint: string | null;
  postCheckpoint: string | null; artifactHash: string | null; risk: string | null;
  feedback: string | null; lastError: string | null; startedAt: number | null; endedAt: number | null;
}

export interface ApprovalRow {
  id: number; stage: string; artifactHash: string; risk: string; reasons: string; status: string;
  approver: string | null; note: string | null; requestedAt: number; decidedAt: number | null;
}

export interface RunDetail {
  run: RunRow; stages: Record<string, StageRow>; approvals: ApprovalRow[]; busy: boolean;
  console: string[]; pendingQuestions: string[];
}

export interface RunEvent {
  seq: number; ts: number; type: string; stage: string | null; payload: any; hash: string;
}

export interface ArtifactRow { stage: string; hash: string; type: string; derivedFrom: string; createdAt: number; }

export interface DecisionRow {
  stage: string; artifactHash: string; decisionId: string;
  decision: { id: string; statement: string; rationale: string; alternatives: string[]; assumption: boolean; confidence: number };
}

export interface RunMetrics {
  runId: string; status: string; stages: number; succeeded: number; skipped: number; stageSuccessRate: number;
  firstPassYield: number; attempts: number; retries: number; rollbacks: number; feedbackLoops: number; replans: number;
  approvalsRequested: number; autoApproved: number; mttrMs: number; endToEndMs: number; humanWaitMs: number;
  machineMs: number; llmCalls: number; llmInputTokens: number; llmOutputTokens: number; llmFallbacks: number;
  stageLatencyMs: Record<string, number>;
}

export interface Scenario { name: string; type: string; description: string; requirement: string; hasSeed: boolean; }

export interface GraphStage {
  name: string; dependsOn: string[]; mutating: boolean; maxAttempts: number; approval: string; feedbackTarget: string | null;
}

/** A recorded run bundled with the UI (exported from the REST API). */
export interface RecordedRun {
  label: string; exportedFrom: string; detail: RunDetail; events: RunEvent[]; artifacts: ArtifactRow[];
  artifactBodies: Record<string, any>; decisions: DecisionRow[]; metrics: RunMetrics; llm: any[];
  commits: string; report: string;
}
