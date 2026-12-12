import { Component } from '@angular/core';
import { RouterLink } from '@angular/router';
import { PipelineGraph } from '../shared/pipeline-graph';

@Component({
  selector: 'app-home',
  imports: [RouterLink, PipelineGraph],
  template: `
    <section class="page">
      <div class="hero">
        <div>
          <p class="eyebrow">Agentic SDLC · prototype</p>
          <h1>From a requirement to a reviewable engineering outcome</h1>
          <p class="lede">Nine specialist agents, one governed workflow. AI does the analysis, design and coding; deterministic gates,
            human checkpoints, rollback and an audit trail keep it safe to use on real code.</p>
          <div class="cta">
            <a class="btn primary big" routerLink="/pipeline">▶ Watch it run</a>
            <a class="btn big" routerLink="/agents">Meet the agents</a>
            <a class="btn big" routerLink="/setup">Set it up</a>
          </div>
        </div>
      </div>

      <div class="card"><app-pipeline-graph [legend]="false" [statuses]="demoStatus" /></div>

      <h2>How it works in five steps</h2>
      <ol class="flow">
        <li><b>A request comes in.</b> A sentence or a ticket: "Add custom aliases and fix bug #42", or just "make it more reliable".</li>
        <li><b>Agents analyse and plan.</b> Requirements, impact on the existing code, design and a task plan. Questions that need a person stop the run instead of being guessed.</li>
        <li><b>People approve what matters.</b> Risk is scored automatically; risky plans and code changes wait for a named approver. Low-risk steps flow through.</li>
        <li><b>Agents build; facts check them.</b> Code is written task by task and committed as checkpoints. Real tests and a policy scan judge it. Failures go back to the coding agent with the evidence, and bad changes are rolled back.</li>
        <li><b>A reviewable outcome.</b> Code, tests, docs, a release report, decision lineage and a tamper-evident audit trail, signed off by a human.</li>
      </ol>

      <h2>What makes it governed, not just automated</h2>
      <div class="grid3">
        <div class="card feat"><h3>🧭 Explicit workflow</h3><p>A dependency graph with entry and exit gates, parallel branches that synchronise, and a feedback edge from testing back to implementation.</p></div>
        <div class="card feat"><h3>👤 Human checkpoints</h3><p>Risk-based approvals for plans and code; release always needs a person. Rejections carry feedback to the agent.</p></div>
        <div class="card feat"><h3>↩️ Safe failure</h3><p>Bounded retries, model fallback, git checkpoints with rollback, safe-stop and escalation. Nothing unapproved stays in the code.</p></div>
        <div class="card feat"><h3>🛡️ Policy guardrails</h3><p>Secrets, injection risks, weak crypto, protected paths, dependency allowlist and change-size limits are enforced by code, not by prompts.</p></div>
        <div class="card feat"><h3>🔁 Dynamic re-planning</h3><p>Every artifact is content-hashed. When a requirement changes, only the stages that depend on it are recomputed.</p></div>
        <div class="card feat"><h3>🧾 Audit-grade evidence</h3><p>Hash-chained event log, decision lineage (why every choice was made), and metrics: success rate, retries, rollbacks, MTTR, latency.</p></div>
      </div>

      <h2>Suggested 10-minute demo script</h2>
      <div class="card script">
        <ol>
          <li><b>1 min · The problem.</b> This page: AI can write code, but enterprises need control, evidence and safe failure.</li>
          <li><b>2 min · The team.</b> <a routerLink="/agents">Agents</a>: click through the nine agents and the "How agents pass information" section.</li>
          <li><b>4 min · Brownfield run.</b> <a routerLink="/pipeline" [queryParams]="{ recorded: 'brownfield' }">Live pipeline → Brownfield</a>: approve the plan, watch the test agent catch a bug, the rollback and the feedback loop, then approve the fix and the release.</li>
          <li><b>2 min · Ambiguity.</b> <a routerLink="/pipeline" [queryParams]="{ recorded: 'ambiguous' }">Ambiguous</a>: the run stops to ask a question; then change the requirement and watch only the affected stages re-plan.</li>
          <li><b>1 min · Evidence.</b> <a routerLink="/results">Results</a>: metrics, decision lineage, audit-chain verification and the generated code history.</li>
        </ol>
        <p class="muted small">With the backend running (<code>./sdlc serve</code>), switch the pipeline page to "Run it live" to start a real run and click Approve yourself.</p>
      </div>
    </section>
  `,
  styles: [`
    .hero { padding: 8px 0 18px; }
    .eyebrow { text-transform: uppercase; letter-spacing: .12em; font-size: 12.5px; color: var(--accent); font-weight: 700; margin: 0 0 6px; }
    .hero h1 { font-size: 40px; line-height: 1.15; margin: 0 0 12px; max-width: 22ch; }
    .cta { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 18px; }
    .big { padding: 12px 20px; font-size: 16px; }
    .flow { counter-reset: f; list-style: none; padding: 0; display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; }
    .flow li { counter-increment: f; background: var(--card); border: 1px solid var(--line); border-radius: 12px; padding: 14px; position: relative; font-size: 14.5px; line-height: 1.5; }
    .flow li::before { content: counter(f); display: flex; width: 28px; height: 28px; border-radius: 50%; background: var(--accent); color: #fff; font-weight: 700; align-items: center; justify-content: center; margin-bottom: 8px; }
    .flow b { display: block; margin-bottom: 4px; }
    .grid3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; }
    .feat h3 { margin: 0 0 6px; font-size: 17px; } .feat p { margin: 0; color: var(--muted); font-size: 14.5px; line-height: 1.5; }
    .script ol { margin: 0; padding-left: 20px; } .script li { margin: 8px 0; }
    @media (max-width: 1100px) { .flow { grid-template-columns: 1fr 1fr; } .grid3 { grid-template-columns: 1fr; } }
  `],
})
export class Home {
  readonly demoStatus = {
    requirements: 'SUCCEEDED', impact_analysis: 'SUCCEEDED', design: 'SUCCEEDED', plan: 'SUCCEEDED', implement: 'RUNNING',
    test: 'PENDING', security_review: 'PENDING', docs: 'PENDING', release_review: 'PENDING',
  } as const;
}
