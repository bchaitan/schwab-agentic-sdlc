import { Component, OnInit, computed, inject, signal } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { ApiService, RECORDED } from '../core/api.service';
import { RecordedRun } from '../core/models';
import { STAGES, STAGE_BY_NAME } from '../core/sdlc-meta';
import { markdownToHtml } from '../shared/markdown';

type Tab = 'metrics' | 'lineage' | 'approvals' | 'audit' | 'code' | 'report';

@Component({
  selector: 'app-results',
  template: `
    <section class="page">
      <h1>Results and evidence</h1>
      <p class="lede">What a reviewer gets at the end of a run: reliability metrics, why every decision was made, who approved what,
        a tamper-evident audit trail, the generated code history and the full engineering report.</p>

      <div class="picker">
        <label>Run
          <select (change)="load($any($event.target).value)">
            <optgroup label="Recorded runs">
              @for (r of recorded; track r.id) { <option [value]="'rec:' + r.id" [selected]="key() === 'rec:' + r.id">{{ r.title }}</option> }
            </optgroup>
            @if (backendRuns().length) {
              <optgroup label="Runs on this machine">
                @for (r of backendRuns(); track r.id) { <option [value]="'live:' + r.id" [selected]="key() === 'live:' + r.id">{{ r.id }} · {{ r.status }}</option> }
              </optgroup>
            }
          </select>
        </label>
        @if (liveId(); as id) {
          <a class="btn primary" [href]="api.downloadUrl(id)" download title="Code, report, every artifact version, decisions, approvals, model calls and audit log">⬇ Download ZIP</a>
          <span class="muted small">Everything this run produced, including the generated code.</span>
        } @else {
          <span class="muted small">ZIP download is available for runs on this machine (start one under Live pipeline).</span>
        }
      </div>

      @if (run(); as r) {
        <div class="card reqcard">
          <b>📥 Requirement</b>@if (r.detail.run.requirementRev > 0) { <span class="muted small"> · revision {{ r.detail.run.requirementRev }} (clarified or amended during the run)</span> }
          <div class="reqbody">{{ r.detail.run.requirement }}</div>
          @if (answers(r).length) { <ul class="answers">@for (a of answers(r); track a[0]) { <li><b>{{ a[0] }}:</b> {{ a[1] }}</li> }</ul> }
        </div>
        <div class="tiles">
          <div class="tile"><span>Status</span><b [class]="'st ' + r.metrics.status">{{ r.metrics.status }}</b></div>
          <div class="tile"><span>Stage success</span><b>{{ pct(r.metrics.stageSuccessRate) }}</b><small>{{ r.metrics.succeeded }} done · {{ r.metrics.skipped }} skipped</small></div>
          <div class="tile"><span>First-pass yield</span><b>{{ pct(r.metrics.firstPassYield) }}</b><small>stages right first time</small></div>
          <div class="tile"><span>Retries · rollbacks</span><b>{{ r.metrics.retries }} · {{ r.metrics.rollbacks }}</b><small>{{ r.metrics.feedbackLoops }} feedback loop(s)</small></div>
          <div class="tile"><span>Re-plans</span><b>{{ r.metrics.replans }}</b><small>after requirement changes</small></div>
          <div class="tile"><span>MTTR</span><b>{{ dur(r.metrics.mttrMs) }}</b><small>failure → recovery</small></div>
          <div class="tile"><span>End-to-end</span><b>{{ dur(r.metrics.endToEndMs) }}</b><small>{{ dur(r.metrics.humanWaitMs) }} waiting on people</small></div>
          <div class="tile"><span>Model calls</span><b>{{ r.metrics.llmCalls }}</b><small>{{ r.metrics.llmFallbacks }} served by fallback · {{ tokens(r) }}</small></div>
        </div>

        <div class="tabs">
          @for (t of tabs; track t.id) { <button [class.on]="tab() === t.id" (click)="tab.set(t.id)">{{ t.label }}</button> }
        </div>

        <div class="card">
          @switch (tab()) {
            @case ('metrics') {
              <h3>Time per stage (last successful attempt)</h3>
              <div class="bars">
                @for (s of latency(); track s.name) {
                  <div class="bar-row"><span class="bl">{{ s.label }}</span>
                    <span class="bar"><i [style.width.%]="s.pct"></i></span><span class="bv">{{ dur(s.ms) }}</span></div>
                }
              </div>
              <p class="muted small">The Test stage dominates because it builds the generated project and runs its real test suite.</p>
            }
            @case ('lineage') {
              <p class="muted">Every decision an agent made, with its rationale. Assumptions are flagged so a reviewer can challenge them.</p>
              @for (g of lineage(); track g.stage) {
                <h3>{{ g.icon }} {{ g.agent }}</h3>
                <ul class="dec">
                  @for (d of g.items; track d.decisionId + $index) {
                    <li><b>{{ d.decision.id }}</b> @if (d.decision.assumption) { <span class="tag">assumption</span> }
                      {{ d.decision.statement }}<div class="why">Why: {{ d.decision.rationale }}</div>
                      @if (d.decision.alternatives?.length) { <div class="why">Rejected: {{ d.decision.alternatives.join('; ') }}</div> }</li>
                  }
                </ul>
              }
            }
            @case ('approvals') {
              <table>
                <tr><th>Stage</th><th>Risk</th><th>Why it needed a person</th><th>Decision</th><th>By</th><th>Note</th></tr>
                @for (a of r.detail.approvals; track a.id) {
                  <tr><td>{{ label(a.stage) }}</td><td>{{ a.risk }}</td><td class="small">{{ reasons(a.reasons) }}</td>
                    <td><b>{{ a.status }}</b></td><td>{{ a.approver ?? '' }}</td><td>{{ a.note ?? '' }}</td></tr>
                }
              </table>
            }
            @case ('audit') {
              <div class="row">
                <p class="grow">Every event is appended to a hash chain: each entry includes the hash of the previous one, so editing or deleting history breaks the chain.</p>
                @if (api.online()) { <button class="primary" (click)="verify()">Verify audit chain</button> }
              </div>
              @if (audit(); as a) { <p [class]="a.intact ? 'okmsg' : 'badmsg'">{{ a.intact ? '✔ Audit chain intact (' + a.events + ' events checked)' : '✖ ' + a.error }}</p> }
              <table class="audit">
                <tr><th>#</th><th>Time</th><th>Event</th><th>Stage</th><th>Hash</th></tr>
                @for (e of r.events; track e.seq) {
                  <tr><td>{{ e.seq }}</td><td>{{ time(e.ts) }}</td><td>{{ e.type }}</td><td>{{ e.stage ?? '' }}</td><td><code>{{ e.hash.slice(0, 16) }}</code></td></tr>
                }
              </table>
            }
            @case ('code') {
              <p class="muted">The generated project is a git repository with one commit per code-changing stage, and a release tag.</p>
              <pre class="log">{{ r.commits }}</pre>
            }
            @case ('report') {
              <div class="md" [innerHTML]="reportHtml()"></div>
            }
          }
        </div>
      } @else {
        <p class="muted">Loading…</p>
      }
    </section>
  `,
  styles: [`
    .picker { display: flex; gap: 14px; align-items: flex-end; flex-wrap: wrap; }
    .picker select { min-width: 380px; }
    .picker label { display: inline-flex; flex-direction: column; gap: 4px; color: var(--muted); font-size: 13px; }
    .reqcard { margin-top: 14px; border-left: 5px solid var(--accent); }
    .reqbody { white-space: pre-wrap; margin-top: 6px; font-size: 15px; }
    .answers { margin: 8px 0 0; color: var(--muted); font-size: 14px; }
    .tiles { display: grid; grid-template-columns: repeat(4, 1fr); gap: 10px; margin: 16px 0; }
    .tile { background: var(--card); border: 1px solid var(--line); border-radius: 12px; padding: 12px 14px; display: flex; flex-direction: column; }
    .tile span { color: var(--muted); font-size: 12.5px; text-transform: uppercase; letter-spacing: .05em; }
    .tile b { font-size: 26px; margin-top: 2px; } .tile small { color: var(--muted); font-size: 12.5px; }
    .st.COMPLETED { color: var(--ok); } .st.FAILED { color: var(--bad); } .st.AWAITING_HUMAN { color: var(--human); }
    .tabs { display: flex; gap: 4px; flex-wrap: wrap; margin-bottom: 8px; }
    .tabs button { border-radius: 8px; } .tabs button.on { background: var(--accent); color: #fff; border-color: var(--accent); }
    .bars { display: flex; flex-direction: column; gap: 6px; }
    .bar-row { display: grid; grid-template-columns: 180px 1fr 70px; gap: 10px; align-items: center; }
    .bar { background: var(--soft); border-radius: 6px; height: 16px; overflow: hidden; } .bar i { display: block; height: 100%; background: var(--accent); border-radius: 6px; min-width: 2px; }
    .bv { text-align: right; font-variant-numeric: tabular-nums; color: var(--muted); font-size: 13px; }
    .dec { padding-left: 18px; } .dec li { margin: 8px 0; } .why { color: var(--muted); font-size: 13.5px; }
    .tag { background: var(--warn-bg); color: var(--warn); border-radius: 999px; padding: 0 8px; font-size: 12px; font-weight: 700; }
    .audit { font-size: 13px; } .audit code { font-size: 12px; }
    .row { display: flex; gap: 12px; align-items: center; } .grow { flex: 1; }
    .okmsg { color: var(--ok); font-weight: 700; } .badmsg { color: var(--bad); font-weight: 700; }
    .log { max-height: 520px; overflow: auto; }
    .md :is(h2, h3, h4) { margin: 18px 0 6px; } .md table { font-size: 13.5px; }
    @media (max-width: 1000px) { .tiles { grid-template-columns: 1fr 1fr; } }
  `],
})
export class Results implements OnInit {
  readonly api = inject(ApiService);
  private route = inject(ActivatedRoute);
  readonly recorded = RECORDED;
  readonly tabs: { id: Tab; label: string }[] = [
    { id: 'metrics', label: 'Metrics' }, { id: 'lineage', label: 'Decision lineage' }, { id: 'approvals', label: 'Approvals' },
    { id: 'audit', label: 'Audit trail' }, { id: 'code', label: 'Generated code history' }, { id: 'report', label: 'Engineering report' },
  ];
  readonly tab = signal<Tab>('metrics');
  readonly key = signal('rec:brownfield');
  readonly run = signal<RecordedRun | null>(null);
  readonly backendRuns = signal<{ id: string; status: string }[]>([]);
  readonly audit = signal<{ intact: boolean; events?: number; error?: string } | null>(null);

  readonly latency = computed(() => {
    const m = this.run()?.metrics.stageLatencyMs ?? {};
    const max = Math.max(1, ...Object.values(m));
    return STAGES.filter((s) => m[s.name] != null).map((s) => ({ name: s.name, label: s.agent, ms: m[s.name], pct: (m[s.name] / max) * 100 }));
  });

  readonly lineage = computed(() => {
    const r = this.run();
    if (!r) return [];
    return STAGES.map((s) => ({ stage: s.name, agent: s.agent, icon: s.icon, items: r.decisions.filter((d) => d.stage === s.name) }))
      .filter((g) => g.items.length);
  });

  readonly reportHtml = computed(() => markdownToHtml(this.run()?.report ?? ''));

  async ngOnInit() {
    await this.api.checkHealth();
    if (this.api.online()) this.api.runs().then((r) => this.backendRuns.set(r)).catch(() => {});
    const q = this.route.snapshot.queryParamMap.get('run');
    this.load(q && this.api.online() ? 'live:' + q : 'rec:brownfield');
  }

  async load(key: string) {
    this.key.set(key);
    this.audit.set(null);
    this.run.set(null);
    const [kind, id] = [key.slice(0, key.indexOf(':')), key.slice(key.indexOf(':') + 1)];
    this.run.set(kind === 'rec' ? await this.api.recorded(id) : await this.api.snapshot(id));
  }

  liveId() {
    const k = this.key();
    return k.startsWith('live:') ? k.slice(5) : null;
  }

  async verify() { this.audit.set(await this.api.verifyAudit()); }

  label(s: string) { return STAGE_BY_NAME[s]?.agent ?? s; }
  pct(v: number) { return Math.round((v ?? 0) * 100) + '%'; }
  dur(ms: number) {
    if (!ms) return '0 s';
    if (ms < 1000) return ms + ' ms';
    if (ms < 60000) return (ms / 1000).toFixed(1) + ' s';
    return (ms / 60000).toFixed(1) + ' min';
  }
  tokens(r: RecordedRun) {
    const t = (r.metrics.llmInputTokens ?? 0) + (r.metrics.llmOutputTokens ?? 0);
    return t ? `${Math.round(t / 1000)}K tokens` : 'replayed (no tokens)';
  }
  time(ts: number) { return new Date(ts).toLocaleTimeString(); }
  answers(r: RecordedRun) { return Object.entries(r.detail.run.clarifications ?? {}); }
  reasons(r: string) { try { return (JSON.parse(r) as string[]).join('; '); } catch { return r; } }
}
