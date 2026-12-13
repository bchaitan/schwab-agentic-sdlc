/** Static knowledge about the pipeline: who each agent is, what it reads, what it hands over, how it is checked. */

export interface StageMeta {
  name: string;
  agent: string;
  icon: string;
  kind: 'AI agent' | 'Deterministic agent' | 'AI + deterministic';
  mission: string;
  reads: { from: string; what: string }[];
  produces: string;
  producesDetail: string;
  gate: string[];
  approval: string;
  retries: number;
  onFailure: string;
  x: number;
  y: number;
}

export const STAGES: StageMeta[] = [
  {
    name: 'requirements', agent: 'Requirements Analyst', icon: '📋', kind: 'AI agent',
    mission: 'Turns a free-text request into a clear engineering problem: functional and non-functional requirements, acceptance criteria, ambiguities and explicit assumptions.',
    reads: [{ from: 'human', what: 'Requirement text, plus any answers to clarifying questions' }],
    produces: 'RequirementSpec', producesDetail: 'FR-n / NFR-n requirements with priorities, acceptance criteria, ambiguities (BLOCKING or NON_BLOCKING with a proposed assumption), decisions',
    gate: ['Output matches the RequirementSpec schema', 'At least one requirement and one acceptance criterion', 'Every BLOCKING ambiguity is answered, otherwise the run pauses for a human (NEEDS_INPUT)'],
    approval: 'None', retries: 2, onFailure: 'Retry with the gate reasons as feedback', x: 105, y: 260,
  },
  {
    name: 'impact_analysis', agent: 'Codebase Analyst', icon: '🔎', kind: 'AI + deterministic',
    mission: 'For existing code: builds a deterministic repo map (classes, routes, dependencies), then reasons about which modules, APIs and data flows the change touches and what could break.',
    reads: [{ from: 'requirements', what: 'RequirementSpec' }, { from: 'workspace', what: 'Repo map of the current code' }],
    produces: 'ImpactReport', producesDetail: 'Impacted modules (MODIFY / CREATE) with reasons, impacted APIs, data flows, risks',
    gate: ['Every MODIFY path exists in the repository', 'Skipped automatically for an empty repository (greenfield)'],
    approval: 'None', retries: 2, onFailure: 'Retry with feedback', x: 330, y: 140,
  },
  {
    name: 'design', agent: 'Solution Architect', icon: '📐', kind: 'AI agent',
    mission: 'Designs the smallest architecture that meets the requirements: components, REST endpoints, data model, ADR-style decisions and risks.',
    reads: [{ from: 'requirements', what: 'RequirementSpec' }],
    produces: 'DesignDoc', producesDetail: 'Components, endpoints, data model, decisions with rationale and rejected alternatives',
    gate: ['Has components and a data model', 'Endpoints are well formed'],
    approval: 'None', retries: 2, onFailure: 'Retry with feedback', x: 330, y: 380,
  },
  {
    name: 'plan', agent: 'Delivery Planner', icon: '🗂️', kind: 'AI agent',
    mission: 'Decomposes the design into small, ordered implementation tasks. Each task owns specific files, has dependencies, acceptance criteria and a self-assessed risk.',
    reads: [{ from: 'design', what: 'DesignDoc' }, { from: 'impact_analysis', what: 'ImpactReport' }, { from: 'requirements', what: 'RequirementSpec' }],
    produces: 'Plan', producesDetail: 'Tasks T1..Tn forming an acyclic graph, with files, dependencies, acceptance criteria and risk',
    gate: ['Plan has tasks', 'Task graph is acyclic and dependencies exist', 'Risk scored from task risk, sensitive paths (schema, pom.xml, security, config) and size'],
    approval: 'Human approval if risk is MEDIUM or higher', retries: 2, onFailure: 'Retry with feedback', x: 555, y: 260,
  },
  {
    name: 'implement', agent: 'Software Engineer', icon: '👩‍💻', kind: 'AI agent',
    mission: 'Implements the plan task by task in dependency order. Each task sees the design, its acceptance criteria and the current contents of the files it owns, and returns complete files including tests. On live runs it then compiles the code and runs that task\'s tests, and fixes the task with the errors before moving on (up to 2 rounds).',
    reads: [{ from: 'plan', what: 'Plan (one task at a time)' }, { from: 'design', what: 'DesignDoc' }, { from: 'requirements', what: 'Acceptance criteria' }, { from: 'test / security_review', what: 'Failure feedback, when looping back' }],
    produces: 'ChangeSet', producesDetail: 'Complete file contents for every created or changed file, committed to the workspace git repo as a checkpoint',
    gate: ['Path sandbox: no absolute paths, no "..", no .git', 'Protected paths untouched (.github, .mvn, mvnw, policy, infra)', 'Change-size limit', 'Dependencies only from the approved allowlist'],
    approval: 'Human approval if risk is HIGH', retries: 3, onFailure: 'Roll back to the checkpoint and retry with feedback', x: 780, y: 260,
  },
  {
    name: 'test', agent: 'QA Engineer', icon: '🧪', kind: 'Deterministic agent',
    mission: 'Builds the generated project and runs its full test suite with Maven, then parses the JUnit reports. No AI: the result is a fact.',
    reads: [{ from: 'implement', what: 'The committed workspace' }],
    produces: 'TestReport', producesDetail: 'Total, passed, failed, errors, the failing test names and messages, build output tail',
    gate: ['Build succeeds', 'All tests pass'],
    approval: 'None', retries: 1, onFailure: 'Feedback loop: roll back and send the failing tests to the Software Engineer', x: 1005, y: 110,
  },
  {
    name: 'security_review', agent: 'Security Reviewer', icon: '🛡️', kind: 'Deterministic agent',
    mission: 'Scans every changed file with the policy engine: secrets, command execution, SQL concatenation, unsafe deserialization, trust-all TLS, weak randomness, CORS, protected paths, dependency allowlist, change size.',
    reads: [{ from: 'implement', what: 'Changed files since the base commit' }],
    produces: 'SecurityReport', producesDetail: 'Findings with rule id, severity, file and line; the list of checks run',
    gate: ['No HIGH severity findings'],
    approval: 'None', retries: 1, onFailure: 'Feedback loop to the Software Engineer', x: 1005, y: 260,
  },
  {
    name: 'docs', agent: 'Technical Writer', icon: '📝', kind: 'AI agent',
    mission: 'Updates README, API reference, configuration and CHANGELOG for the change. It may only write documentation paths.',
    reads: [{ from: 'implement', what: 'ChangeSet summary' }, { from: 'design', what: 'DesignDoc' }, { from: 'requirements', what: 'RequirementSpec' }],
    produces: 'ChangeSet (docs)', producesDetail: 'README.md, CHANGELOG.md and docs/ files',
    gate: ['Writes only README.md, CHANGELOG.md or docs/'],
    approval: 'None', retries: 2, onFailure: 'Retry with feedback', x: 1005, y: 410,
  },
  {
    name: 'release_review', agent: 'Release Manager', icon: '🚀', kind: 'Deterministic agent',
    mission: 'Synchronises the parallel branches and builds the release checklist: tests green, no HIGH findings, docs updated, ambiguities resolved, open assumptions listed, overall risk.',
    reads: [{ from: 'test', what: 'TestReport' }, { from: 'security_review', what: 'SecurityReport' }, { from: 'docs', what: 'Docs ChangeSet' }, { from: 'requirements', what: 'Ambiguities and assumptions' }],
    produces: 'ReleaseReport', producesDetail: 'Recommendation, checklist, open assumptions, risks, diff stat',
    gate: ['Every checklist item passes'],
    approval: 'Always requires a human sign-off; then the release is tagged in git', retries: 1, onFailure: 'Stop and escalate to a human', x: 1225, y: 260,
  },
];

export const STAGE_BY_NAME: Record<string, StageMeta> = Object.fromEntries(STAGES.map((s) => [s.name, s]));

export const EDGES: { from: string; to: string }[] = [
  { from: 'requirements', to: 'impact_analysis' },
  { from: 'requirements', to: 'design' },
  { from: 'impact_analysis', to: 'plan' },
  { from: 'design', to: 'plan' },
  { from: 'plan', to: 'implement' },
  { from: 'implement', to: 'test' },
  { from: 'implement', to: 'security_review' },
  { from: 'implement', to: 'docs' },
  { from: 'test', to: 'release_review' },
  { from: 'security_review', to: 'release_review' },
  { from: 'docs', to: 'release_review' },
];

export const FEEDBACK_EDGES: { from: string; to: string }[] = [
  { from: 'test', to: 'implement' },
  { from: 'security_review', to: 'implement' },
];

export const NODE_W = 184;
export const NODE_H = 66;

export function stageLabel(name: string | null | undefined): string {
  if (!name) return '';
  return STAGE_BY_NAME[name]?.agent ?? name;
}

export function shortType(stage: string): string {
  return STAGE_BY_NAME[stage]?.produces ?? 'artifact';
}
