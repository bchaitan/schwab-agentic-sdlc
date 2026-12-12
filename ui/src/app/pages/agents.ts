import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { ApiService } from '../core/api.service';
import { RecordedRun } from '../core/models';
import { EDGES, STAGES, STAGE_BY_NAME } from '../core/sdlc-meta';
import { PipelineGraph } from '../shared/pipeline-graph';
import { ArtifactView } from '../shared/artifact-view';

/** How the receiving agent uses what it is handed. */
const USES: Record<string, string> = {
  'requirements>impact_analysis': 'Uses the requirements as search terms against the repo map to find the code that must change.',
  'requirements>design': 'Designs only what the requirements ask for; acceptance criteria shape the endpoints and the data model.',
  'impact_analysis>plan': 'Turns impacted modules into task ownership, so each task edits files that really exist.',
  'design>plan': 'Breaks components and endpoints into small ordered tasks, each with acceptance criteria and a risk level.',
  'plan>implement': 'Executes one task per model call in dependency order; each call sees only that task, the design and the files it owns.',
  'implement>test': 'Builds and runs the real test suite on the committed code. Failures go back to the Software Engineer.',
  'implement>security_review': 'Scans exactly the files changed since the base commit with the policy engine.',
  'implement>docs': 'Documents what was actually implemented (API, configuration, changelog).',
  'test>release_review': 'Tests must be green for the release checklist to pass.',
  'security_review>release_review': 'No HIGH findings is a release criterion.',
  'docs>release_review': 'Documentation updated is a release criterion.',
};

@Component({
  selector: 'app-agents',
  imports: [PipelineGraph, ArtifactView, RouterLink],
  template: `
    <section class="page">
      <h1>Meet the agents</h1>
      <p class="lede">Nine specialists, each with one job, one typed output and one gate. Six use AI; three are deterministic, because some answers
        (do the tests pass? is there a secret in the code?) should be facts, not opinions.</p>

      <div class="card"><app-pipeline-graph [focus]="sel()" [selected]="sel()" [legend]="false" [showStatus]="false" (nodeClick)="sel.set($event)" /></div>

      <div class="layout">
        <div class="roster">
          @for (s of stages; track s.name) {
            <button class="agent" [class.on]="sel() === s.name" (click)="sel.set(s.name)">
              <span class="ic">{{ s.icon }}</span>
              <span><b>{{ s.agent }}</b><small>{{ s.kind }}</small></span>
            </button>
          }
        </div>

        @if (meta(); as m) {
          <div class="card detail">
            <div class="dh"><span class="ic big">{{ m.icon }}</span><div><h2>{{ m.agent }}</h2><span class="muted">{{ m.kind }} · stage <code>{{ m.name }}</code></span></div></div>
            <p class="mission">{{ m.mission }}</p>
            <div class="cols">
              <div>
                <h4>Receives</h4>
                <ul>@for (r of m.reads; track r.from) { <li><b>{{ label(r.from) }}:</b> {{ r.what }}</li> }</ul>
                <h4>Produces</h4>
                <p><b>{{ m.produces }}</b>: {{ m.producesDetail }}</p>
              </div>
              <div>
                <h4>Exit gate</h4>
                <ul>@for (g of m.gate; track $index) { <li>{{ g }}</li> }</ul>
                <h4>Control</h4>
                <ul><li>Human approval: {{ m.approval }}</li><li>Attempts allowed: {{ m.retries }}</li><li>On failure: {{ m.onFailure }}</li></ul>
              </div>
            </div>
            <h4>Real example (brownfield run)</h4>
            <div class="sample"><app-artifact-view [stage]="m.name" [artifact]="sample()" [hash]="sampleHash()" [typeName]="m.produces" [maxRows]="8" /></div>
          </div>
        }
      </div>

      <h2 id="handoffs">How agents pass information to each other</h2>
      <div class="grid5">
        <div class="card rule"><h3>1 · Typed artifacts, not chat</h3><p>Every agent returns one structured artifact (RequirementSpec, DesignDoc, Plan, ChangeSet…). The schema is enforced through structured outputs, so the next agent never parses free text.</p></div>
        <div class="card rule"><h3>2 · Checked before handover</h3><p>An artifact is only passed on after its exit gate passes. Failed outputs never reach the next agent; their reasons become feedback for a retry.</p></div>
        <div class="card rule"><h3>3 · Content-hashed and immutable</h3><p>Each artifact is stored with a SHA-256 hash and the hashes it was derived from. That is the decision lineage, and what drives re-planning.</p></div>
        <div class="card rule"><h3>4 · Need-to-know context</h3><p>An agent can only read artifacts from stages upstream of it in the graph. The coding agent sees one task at a time plus the files it owns.</p></div>
        <div class="card rule"><h3>5 · Feedback flows backwards</h3><p>Test and security results flow back to the Software Engineer as feedback, with the exact failures, after the code is rolled back.</p></div>
      </div>

      <h3>Handoff explorer</h3>
      <p class="muted">Pick a connection to see what was actually handed over in the brownfield run and how the receiver uses it.</p>
      <div class="handoffs">
        <div class="edges">
          @for (e of edges; track e.key) {
            <button [class.on]="edge() === e.key" (click)="edge.set(e.key)">{{ label(e.from) }} <span>→</span> {{ label(e.to) }}</button>
          }
        </div>
        @if (edgeInfo(); as x) {
          <div class="card">
            <div class="flowline">
              <span class="pill">{{ x.fromIcon }} {{ label(x.from) }}</span>
              <span class="pkt">{{ x.type }} #{{ (x.hash || '').slice(0, 8) }}</span>
              <span class="pill">{{ x.toIcon }} {{ label(x.to) }}</span>
            </div>
            <p><b>How it is used:</b> {{ x.use }}</p>
            @if (x.derived.length) {
              <p class="muted small">Lineage of this artifact: derived from {{ x.derived.join(', ') }}</p>
            }
            <app-artifact-view [stage]="x.from" [artifact]="x.body" [hash]="x.hash" [typeName]="x.type" [maxRows]="8" />
          </div>
        }
      </div>
      <p><a class="btn primary" routerLink="/pipeline">See the handoffs happen in the live pipeline →</a></p>
    </section>
  `,
  styles: [`
    .layout { display: grid; grid-template-columns: 260px 1fr; gap: 14px; margin-top: 14px; align-items: start; }
    .roster { display: flex; flex-direction: column; gap: 6px; }
    .agent { display: flex; gap: 10px; align-items: center; text-align: left; padding: 10px 12px; background: var(--card); border: 1px solid var(--line); border-radius: 10px; }
    .agent small { display: block; color: var(--muted); font-size: 12px; }
    .agent.on { border-color: var(--accent); box-shadow: 0 0 0 2px var(--accent) inset; }
    .ic { font-size: 22px; } .ic.big { font-size: 40px; }
    .dh { display: flex; gap: 14px; align-items: center; } .dh h2 { margin: 0; }
    .mission { font-size: 16px; line-height: 1.55; }
    .cols { display: grid; grid-template-columns: 1fr 1fr; gap: 18px; }
    h4 { margin: 14px 0 6px; font-size: 13px; text-transform: uppercase; letter-spacing: .05em; color: var(--muted); }
    ul { padding-left: 18px; margin: 0; } li { margin: 4px 0; }
    .sample { background: var(--soft); border-radius: 10px; padding: 12px; }
    .grid5 { display: grid; grid-template-columns: repeat(5, 1fr); gap: 10px; }
    .rule h3 { font-size: 15px; margin: 0 0 6px; } .rule p { margin: 0; font-size: 14px; color: var(--muted); line-height: 1.5; }
    .handoffs { display: grid; grid-template-columns: 300px 1fr; gap: 14px; align-items: start; }
    .edges { display: flex; flex-direction: column; gap: 5px; }
    .edges button { text-align: left; background: var(--card); border: 1px solid var(--line); border-radius: 8px; padding: 8px 10px; font-size: 13.5px; }
    .edges button span { color: var(--accent); font-weight: 700; }
    .edges button.on { border-color: var(--accent); box-shadow: 0 0 0 2px var(--accent) inset; }
    .flowline { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
    .pill { background: var(--soft); border: 1px solid var(--line); border-radius: 999px; padding: 6px 12px; font-weight: 600; }
    .pkt { background: var(--accent); color: #fff; border-radius: 999px; padding: 4px 12px; font-weight: 700; font-size: 13px; position: relative; }
    .pkt::before, .pkt::after { content: '⟶'; color: var(--accent); position: absolute; top: 2px; }
    .pkt::before { left: -22px; } .pkt::after { right: -22px; }
    .flowline .pkt { margin: 0 24px; }
    @media (max-width: 1100px) { .layout, .handoffs { grid-template-columns: 1fr; } .grid5 { grid-template-columns: 1fr 1fr; } .cols { grid-template-columns: 1fr; } }
  `],
})
export class Agents implements OnInit {
  private api = inject(ApiService);
  readonly stages = STAGES;
  readonly edges = EDGES.map((e) => ({ ...e, key: e.from + '>' + e.to }));
  readonly sel = signal<string>('requirements');
  readonly edge = signal<string>('requirements>design');
  private run = signal<RecordedRun | null>(null);

  readonly meta = computed(() => STAGE_BY_NAME[this.sel()]);
  readonly sampleHash = computed(() => this.run()?.detail.stages[this.sel()]?.artifactHash ?? null);
  readonly sample = computed(() => { const h = this.sampleHash(); return h ? this.run()?.artifactBodies[h] : null; });

  readonly edgeInfo = computed(() => {
    const [from, to] = this.edge().split('>');
    const r = this.run();
    const hash = r?.detail.stages[from]?.artifactHash ?? null;
    const row = r?.artifacts.find((a) => a.hash === hash);
    let derived: string[] = [];
    try { derived = (JSON.parse(row?.derivedFrom ?? '[]') as string[]).map((d) => { const [s, h] = d.split(':'); return `${this.label(s)} #${h.slice(0, 8)}`; }); } catch { /* ignore */ }
    return {
      from, to, hash, derived, type: STAGE_BY_NAME[from].produces, body: hash ? r?.artifactBodies[hash] : null,
      use: USES[this.edge()] ?? '', fromIcon: STAGE_BY_NAME[from].icon, toIcon: STAGE_BY_NAME[to].icon,
    };
  });

  label(s: string) { return STAGE_BY_NAME[s]?.agent ?? (s === 'human' ? 'Human' : s === 'workspace' ? 'Workspace' : s); }

  async ngOnInit() { this.run.set(await this.api.recorded('brownfield')); }
}
