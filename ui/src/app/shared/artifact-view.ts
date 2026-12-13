import { Component, computed, input, signal } from '@angular/core';
import { artifactToMarkdown } from './artifact-markdown';
import { markdownToHtml } from './markdown';

interface Section { title: string; rows: string[]; }

const arr = (v: any): any[] => (Array.isArray(v) ? v : []);
const cut = (s: any, n = 220) => { const t = String(s ?? ''); return t.length > n ? t.slice(0, n - 1) + '…' : t; };

/** Short summary of an artifact passed between agents (the Summary view; the Document view shows the full Markdown). */
export function summarize(stage: string, a: any): Section[] {
  if (!a) return [];
  const decisions = (): Section => ({ title: 'Decisions (with rationale)', rows: arr(a.decisions).map((d: any) => `${d.id}${d.assumption ? ' [assumption]' : ''}: ${cut(d.statement, 140)} — why: ${cut(d.rationale, 140)}`) });
  switch (stage) {
    case 'requirements':
      return [
        { title: 'Problem', rows: [cut(a.problemStatement ?? a.title, 400)] },
        { title: 'Functional requirements', rows: arr(a.functional).map((r: any) => `${r.id} [${r.priority}] ${cut(r.text ?? r.description ?? r.statement, 180)}`) },
        { title: 'Non-functional requirements', rows: arr(a.nonFunctional).map((r: any) => `${r.id} [${r.priority}] ${cut(r.text ?? r.description ?? r.statement, 180)}`) },
        { title: 'Ambiguities', rows: arr(a.ambiguities).map((x: any) => `${x.id} ${x.severity}: ${cut(x.question, 200)}${x.proposedAssumption ? ` → assume: ${cut(x.proposedAssumption, 120)}` : ''}`) },
        { title: 'Acceptance criteria', rows: arr(a.acceptanceCriteria).map((x: any) => cut(x, 200)) },
        decisions(),
      ];
    case 'impact_analysis':
      return [
        { title: 'Impacted modules', rows: arr(a.impactedModules).map((m: any) => `${m.changeType ?? ''} ${m.path}: ${cut(m.reason, 160)}`) },
        { title: 'Impacted APIs', rows: arr(a.impactedApis).map((x: any) => cut(x, 200)) },
        { title: 'Risks', rows: arr(a.risks).map((x: any) => cut(x, 200)) },
        decisions(),
      ];
    case 'design':
      return [
        { title: 'Summary', rows: [cut(a.summary, 500)] },
        { title: 'Components', rows: arr(a.components).map((c: any) => typeof c === 'string' ? cut(c) : `${c.name}: ${cut(c.responsibility ?? c.description, 160)}`) },
        { title: 'Endpoints', rows: arr(a.endpoints).map((e: any) => `${e.method} ${e.path} — ${cut(e.description ?? e.purpose, 120)}`) },
        { title: 'Data model', rows: arr(a.dataModel).map((x: any) => cut(x, 200)) },
        { title: 'Risks', rows: arr(a.risks).map((x: any) => cut(x, 200)) },
        decisions(),
      ];
    case 'plan':
      return [
        { title: 'Tasks', rows: arr(a.tasks).map((t: any) => `${t.id} [${t.risk}]${arr(t.dependsOn).length ? ' after ' + arr(t.dependsOn).join(', ') : ''}: ${cut(t.title, 120)} (${arr(t.files).length} files)`) },
        decisions(),
      ];
    case 'implement':
    case 'docs':
      return [
        { title: 'Summary', rows: String(a.summary ?? '').split('\n').filter(Boolean).map((s) => cut(s, 220)) },
        { title: 'Files written', rows: arr(a.files).map((f: any) => `${f.path} (${String(f.content ?? '').split('\n').length} lines)`) },
        decisions(),
      ];
    case 'test':
      return [
        { title: 'Result', rows: [`${a.passed} of ${a.total} tests passed · ${a.failed} failed · ${a.errors} errors · ${Math.round((a.durationMs ?? 0) / 100) / 10}s`] },
        { title: 'Failures', rows: arr(a.failures).map((f: any) => cut(f, 260)) },
      ];
    case 'security_review':
      return [
        { title: 'Checks run', rows: [arr(a.checksRun).join(', ')] },
        { title: 'Findings', rows: arr(a.findings).length ? arr(a.findings).map((f: any) => `${f.severity} ${f.rule} ${f.path}:${f.line} ${cut(f.message, 140)}`) : ['No findings'] },
      ];
    case 'release_review':
      return [
        { title: 'Recommendation', rows: [`${a.recommendation} (overall risk ${a.overallRisk})`] },
        { title: 'Checklist', rows: arr(a.checklist).map((c: any) => `${c.ok ? '✔' : '✖'} ${c.item}${c.evidence ? ' — ' + cut(c.evidence, 120) : ''}`) },
        { title: 'Open assumptions', rows: arr(a.openAssumptions).map((x: any) => cut(x, 200)) },
        { title: 'Diff', rows: [cut(a.diffStat, 300)] },
      ];
    default:
      return [{ title: 'Content', rows: [cut(JSON.stringify(a), 600)] }];
  }
}

@Component({
  selector: 'app-artifact-view',
  template: `
    @if (artifact()) {
      <div class="head">
        <span class="type">{{ typeName() }}</span>
        @if (hash()) { <code title="Content hash: any change produces a new hash">#{{ hash()!.slice(0, 12) }}</code> }
        <span class="views">
          <button class="link" [class.on]="view() === 'doc'" (click)="view.set('doc')" title="The artifact as a readable Markdown document">Document</button>
          <button class="link" [class.on]="view() === 'summary'" (click)="view.set('summary')">Summary</button>
          <button class="link" [class.on]="view() === 'json'" (click)="view.set('json')" title="What the next agent receives">JSON</button>
          <a class="link" [href]="mdHref()" [attr.download]="stage() + '.md'" title="Download this artifact as Markdown">⬇ .md</a>
        </span>
      </div>
      @if (view() === 'json') {
        <pre class="raw">{{ pretty() }}</pre>
      } @else if (view() === 'doc') {
        <div class="doc" [innerHTML]="docHtml()"></div>
      } @else {
        @for (s of sections(); track s.title) {
          @if (s.rows.length && s.rows.join('').trim()) {
            <h5>{{ s.title }}</h5>
            <ul>@for (r of s.rows.slice(0, maxRows()); track $index) { <li>{{ r }}</li> }
              @if (s.rows.length > maxRows()) { <li class="more">… {{ s.rows.length - maxRows() }} more</li> }</ul>
          }
        }
      }
    } @else {
      <p class="empty">No artifact yet. It appears once this agent hands over its output.</p>
    }
  `,
  styles: [`
    .head { display: flex; align-items: center; gap: 10px; margin-bottom: 6px; flex-wrap: wrap; }
    .type { font-weight: 700; color: var(--accent); }
    code { font-size: 12px; color: var(--muted); }
    .views { margin-left: auto; display: flex; gap: 10px; align-items: center; }
    .link { background: none; border: 0; color: var(--accent); cursor: pointer; font-size: 13px; padding: 0; text-decoration: none; }
    .link.on { font-weight: 700; text-decoration: underline; }
    .doc { max-height: 520px; overflow: auto; font-size: 14px; line-height: 1.5; padding-right: 4px; }
    .doc :is(h2, h3, h4, h5, h6) { margin: 14px 0 6px; } .doc h2 { font-size: 18px; } .doc h3 { font-size: 15px; } .doc :is(h4, h5, h6) { font-size: 14px; }
    .doc pre { background: var(--code-bg); color: var(--code-fg); padding: 10px; border-radius: 8px; font-size: 12px; overflow: auto; max-height: 360px; }
    .doc table { border-collapse: collapse; font-size: 13px; margin: 6px 0; } .doc :is(th, td) { border: 1px solid var(--line, #ddd); padding: 4px 8px; text-align: left; vertical-align: top; }
    .doc ul { padding-left: 18px; }
    h5 { margin: 12px 0 4px; font-size: 13px; text-transform: uppercase; letter-spacing: .05em; color: var(--muted); }
    ul { margin: 0; padding-left: 18px; } li { margin: 3px 0; font-size: 14px; line-height: 1.45; }
    .more { color: var(--muted); list-style: none; margin-left: -18px; }
    .raw { max-height: 420px; overflow: auto; background: var(--code-bg); color: var(--code-fg); padding: 12px; border-radius: 8px; font-size: 12px; }
    .empty { color: var(--muted); font-style: italic; }
  `],
})
export class ArtifactView {
  readonly stage = input.required<string>();
  readonly artifact = input<any>(null);
  readonly hash = input<string | null>(null);
  readonly typeName = input('');
  readonly maxRows = input(12);
  /** Which view is shown: the Markdown document (default), the short summary or the raw JSON. */
  readonly view = signal<'doc' | 'summary' | 'json'>('doc');
  readonly markdown = computed(() => (this.artifact() ? artifactToMarkdown(this.stage(), this.artifact(), this.hash()) : ''));
  readonly docHtml = computed(() => markdownToHtml(this.markdown()));
  readonly mdHref = computed(() => 'data:text/markdown;charset=utf-8,' + encodeURIComponent(this.markdown()));
  readonly sections = computed(() => summarize(this.stage(), this.artifact()));
  readonly pretty = computed(() => {
    const a = this.artifact();
    if (!a) return '';
    // keep file contents readable but bounded
    const clone = JSON.parse(JSON.stringify(a));
    for (const f of arr(clone.files)) if (typeof f.content === 'string' && f.content.length > 1500) f.content = f.content.slice(0, 1500) + '\n… (truncated)';
    return JSON.stringify(clone, null, 2);
  });
}
