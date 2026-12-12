import { Component, OnDestroy, computed, input, output, signal } from '@angular/core';
import { StageStatus } from '../core/models';
import { EDGES, FEEDBACK_EDGES, NODE_H, NODE_W, STAGES, STAGE_BY_NAME } from '../core/sdlc-meta';
import { Effect } from '../core/narrator';

interface Pt { x: number; y: number; }
interface Curve { p0: Pt; p1: Pt; p2: Pt; p3: Pt; }
interface Packet { id: number; curve: Curve; t: number; label: string; kind: 'handoff' | 'feedback'; durMs: number; start: number; }
interface Ring { id: number; x: number; y: number; start: number; }

function forwardCurve(from: string, to: string): Curve {
  const a = STAGE_BY_NAME[from], b = STAGE_BY_NAME[to];
  const p0 = { x: a.x + NODE_W / 2, y: a.y }, p3 = { x: b.x - NODE_W / 2, y: b.y };
  const dx = (p3.x - p0.x) * 0.5;
  return { p0, p1: { x: p0.x + dx, y: p0.y }, p2: { x: p3.x - dx, y: p3.y }, p3 };
}

function feedbackCurve(from: string, to: string): Curve {
  const a = STAGE_BY_NAME[from], b = STAGE_BY_NAME[to];
  if (a.y < b.y) {
    // arc above
    const p0 = { x: a.x - 30, y: a.y - NODE_H / 2 }, p3 = { x: b.x + 10, y: b.y - NODE_H / 2 };
    return { p0, p1: { x: p0.x, y: 30 }, p2: { x: p3.x, y: 60 }, p3 };
  }
  // arc below
  const p0 = { x: a.x - 30, y: a.y + NODE_H / 2 }, p3 = { x: b.x + 10, y: b.y + NODE_H / 2 };
  return { p0, p1: { x: p0.x, y: p0.y + 52 }, p2: { x: p3.x, y: p3.y + 52 }, p3 };
}

function pathOf(c: Curve): string {
  return `M ${c.p0.x} ${c.p0.y} C ${c.p1.x} ${c.p1.y}, ${c.p2.x} ${c.p2.y}, ${c.p3.x} ${c.p3.y}`;
}

function at(c: Curve, t: number): Pt {
  const u = 1 - t;
  const a = u * u * u, b = 3 * u * u * t, d = 3 * u * t * t, e = t * t * t;
  return { x: a * c.p0.x + b * c.p1.x + d * c.p2.x + e * c.p3.x, y: a * c.p0.y + b * c.p1.y + d * c.p2.y + e * c.p3.y };
}

const STATUS_LABEL: Record<string, string> = {
  PENDING: 'waiting', RUNNING: 'working', RETRYING: 'retrying', AWAITING_INPUT: 'needs input',
  AWAITING_APPROVAL: 'needs approval', SUCCEEDED: 'done', SKIPPED: 'skipped', FAILED: 'failed', STALE: 'stale', HALTED: 'halted',
};

/** The agent graph: nodes coloured by status, artifacts travelling along the edges as they are handed over. */
@Component({
  selector: 'app-pipeline-graph',
  template: `
    <svg [attr.viewBox]="'0 0 1330 ' + height()" class="graph" role="img" aria-label="Agent pipeline graph">
      <defs>
        <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path d="M 0 0 L 10 5 L 0 10 z" class="arrowhead" />
        </marker>
        <marker id="arrow-fb" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path d="M 0 0 L 10 5 L 0 10 z" class="arrowhead fb" />
        </marker>
        <filter id="glow" x="-50%" y="-50%" width="200%" height="200%">
          <feGaussianBlur stdDeviation="4" result="b" /><feMerge><feMergeNode in="b" /><feMergeNode in="SourceGraphic" /></feMerge>
        </filter>
      </defs>

      @for (e of edges; track e.key) {
        <path [attr.d]="e.d" class="edge" [class.hl]="isHl(e.from, e.to)" [class.dim]="dimEdge(e.from, e.to)" marker-end="url(#arrow)" />
      }
      @for (e of fbEdges; track e.key) {
        <path [attr.d]="e.d" class="edge fb" [class.hl]="isHl(e.from, e.to)" [class.dim]="dimEdge(e.from, e.to)" marker-end="url(#arrow-fb)" />
        <text [attr.x]="e.lx" [attr.y]="e.ly" class="fb-label" text-anchor="middle">feedback</text>
      }

      @for (n of nodes(); track n.name) {
        <g class="node" [class]="'node st-' + n.status" [class.sel]="selected() === n.name" [class.dim]="dimNode(n.name)"
           (click)="nodeClick.emit(n.name)" [attr.transform]="'translate(' + (n.x - W / 2) + ',' + (n.y - H / 2) + ')'">
          <rect [attr.width]="W" [attr.height]="H" rx="12" class="box" />
          <text x="14" y="27" class="icon">{{ n.icon }}</text>
          <text x="46" y="25" class="title">{{ n.agent }}</text>
          <text x="46" y="44" class="sub">{{ n.name }}</text>
          <g [attr.transform]="'translate(' + (W - 8) + ',' + (H - 9) + ')'">
            @if (showStatus()) { <text class="badge" text-anchor="end">{{ statusLabel(n.status) }}{{ n.attempts > 1 ? ' · try ' + n.attempts : '' }}</text> }
          </g>
          @if (n.hitl) {
            <g [attr.transform]="'translate(' + (W - 16) + ', -10)'" class="hitl"><circle r="11" /><text y="4" text-anchor="middle">👤</text></g>
          }
        </g>
      }

      @for (r of rings(); track r.id) {
        <circle [attr.cx]="r.x" [attr.cy]="r.y" [attr.r]="ringR(r)" class="ring" [attr.opacity]="ringO(r)" />
      }
      @for (p of packets(); track p.id) {
        <g [attr.transform]="'translate(' + pos(p).x + ',' + pos(p).y + ')'" class="packet" [class.fb]="p.kind === 'feedback'" filter="url(#glow)">
          <rect x="-48" y="-12" width="96" height="24" rx="12" />
          <text y="4" text-anchor="middle">{{ p.label }}</text>
        </g>
      }
    </svg>
    @if (legend()) {
      <div class="legend">
        <span><i class="sw st-RUNNING"></i>working</span><span><i class="sw st-SUCCEEDED"></i>done</span>
        <span><i class="sw st-AWAITING_APPROVAL"></i>waiting for a human</span><span><i class="sw st-RETRYING"></i>retrying / feedback</span>
        <span><i class="sw st-FAILED"></i>failed</span><span><i class="sw st-STALE"></i>stale (re-plan)</span>
        <span>👤 human checkpoint</span><span class="pk">artifact handoff</span>
      </div>
    }
  `,
  styles: [`
    :host { display: block; }
    .graph { width: 100%; height: auto; display: block; user-select: none; }
    .edge { fill: none; stroke: var(--edge); stroke-width: 2; transition: opacity .3s, stroke .3s; }
    .edge.fb { stroke: var(--bad); stroke-dasharray: 6 5; opacity: .55; }
    .edge.hl { stroke: var(--accent); stroke-width: 3.5; opacity: 1; }
    .edge.fb.hl { stroke: var(--bad); }
    .edge.dim { opacity: .15; }
    .arrowhead { fill: var(--edge); } .arrowhead.fb { fill: var(--bad); }
    .fb-label { font-size: 12px; fill: var(--bad); opacity: .8; }
    .node { cursor: pointer; transition: opacity .3s; }
    .node.dim { opacity: .3; }
    .node .box { fill: var(--node-bg); stroke: var(--node-stroke); stroke-width: 2; transition: fill .4s, stroke .4s; }
    .node.sel .box { stroke: var(--accent); stroke-width: 3.5; }
    .node .icon { font-size: 22px; }
    .node .title { font-size: 13.5px; font-weight: 700; fill: var(--fg); }
    .node .sub { font-size: 11.5px; fill: var(--muted); font-family: ui-monospace, Menlo, monospace; }
    .node .badge { font-size: 11px; font-weight: 600; fill: var(--muted); text-transform: uppercase; letter-spacing: .04em; }
    .st-RUNNING .box, .st-RETRYING .box { animation: pulse 1.1s ease-in-out infinite; }
    .st-RUNNING .box { fill: var(--run-bg); stroke: var(--run); }
    .st-RETRYING .box { fill: var(--warn-bg); stroke: var(--warn); }
    .st-SUCCEEDED .box { fill: var(--ok-bg); stroke: var(--ok); }
    .st-SKIPPED .box { fill: var(--node-bg); stroke: var(--node-stroke); stroke-dasharray: 5 4; }
    .st-AWAITING_APPROVAL .box, .st-AWAITING_INPUT .box { fill: var(--human-bg); stroke: var(--human); animation: pulse 1.6s ease-in-out infinite; }
    .st-FAILED .box, .st-HALTED .box { fill: var(--bad-bg); stroke: var(--bad); }
    .st-STALE .box { fill: var(--node-bg); stroke: var(--warn); stroke-dasharray: 3 3; }
    .st-SUCCEEDED .badge { fill: var(--ok); } .st-FAILED .badge { fill: var(--bad); }
    .st-AWAITING_APPROVAL .badge, .st-AWAITING_INPUT .badge { fill: var(--human); }
    .st-RUNNING .badge { fill: var(--run); } .st-RETRYING .badge, .st-STALE .badge { fill: var(--warn); }
    @keyframes pulse { 0%,100% { stroke-width: 2; } 50% { stroke-width: 5; } }
    .hitl circle { fill: var(--human-bg); stroke: var(--human); stroke-width: 1.5; } .hitl text { font-size: 12px; }
    .packet rect { fill: var(--accent); } .packet text { fill: #fff; font-size: 11.5px; font-weight: 700; }
    .packet.fb rect { fill: var(--bad); }
    .ring { fill: none; stroke: var(--human); stroke-width: 3; }
    .legend { display: flex; flex-wrap: wrap; gap: 6px 18px; font-size: 13px; color: var(--muted); padding: 6px 4px 0; }
    .legend span { display: inline-flex; align-items: center; gap: 6px; }
    .sw { width: 14px; height: 14px; border-radius: 4px; border: 2px solid; display: inline-block; }
    .sw.st-RUNNING { background: var(--run-bg); border-color: var(--run); } .sw.st-SUCCEEDED { background: var(--ok-bg); border-color: var(--ok); }
    .sw.st-AWAITING_APPROVAL { background: var(--human-bg); border-color: var(--human); } .sw.st-RETRYING { background: var(--warn-bg); border-color: var(--warn); }
    .sw.st-FAILED { background: var(--bad-bg); border-color: var(--bad); } .sw.st-STALE { border-color: var(--warn); border-style: dashed; }
    .pk { background: var(--accent); color: #fff; border-radius: 999px; padding: 0 10px; font-weight: 600; font-size: 12px; }
  `],
})
export class PipelineGraph implements OnDestroy {
  readonly statuses = input<Record<string, StageStatus>>({});
  readonly attempts = input<Record<string, number>>({});
  readonly selected = input<string | null>(null);
  /** When set, only edges touching this stage are emphasised (Agents page). */
  readonly focus = input<string | null>(null);
  readonly legend = input(true);
  readonly showStatus = input(true);
  readonly height = input(500);
  readonly nodeClick = output<string>();

  readonly W = NODE_W;
  readonly H = NODE_H;
  readonly edges = EDGES.map((e) => ({ ...e, key: e.from + '>' + e.to, d: pathOf(forwardCurve(e.from, e.to)) }));
  readonly fbEdges = FEEDBACK_EDGES.map((e) => {
    const c = feedbackCurve(e.from, e.to);
    const m = at(c, 0.5);
    return { ...e, key: e.from + '>>' + e.to, d: pathOf(c), lx: m.x, ly: m.y + (STAGE_BY_NAME[e.from].y < STAGE_BY_NAME[e.to].y ? -6 : 16) };
  });

  readonly nodes = computed(() => STAGES.map((s) => ({
    name: s.name, agent: s.agent, icon: s.icon, x: s.x, y: s.y,
    status: this.statuses()[s.name] ?? 'PENDING',
    attempts: this.attempts()[s.name] ?? 0,
    hitl: s.name === 'plan' || s.name === 'implement' || s.name === 'release_review',
  })));

  private seq = 0;
  private now = signal(performance.now());
  readonly packets = signal<Packet[]>([]);
  readonly rings = signal<Ring[]>([]);
  private raf = 0;

  statusLabel(s: string) { return STATUS_LABEL[s] ?? s.toLowerCase(); }

  isHl(from: string, to: string) { const f = this.focus(); return !!f && (from === f || to === f); }
  dimEdge(from: string, to: string) { const f = this.focus(); return !!f && from !== f && to !== f; }
  dimNode(n: string) {
    const f = this.focus();
    if (!f) return false;
    if (n === f) return false;
    return ![...EDGES, ...FEEDBACK_EDGES].some((e) => (e.from === f && e.to === n) || (e.to === f && e.from === n));
  }

  /** Plays visual effects for an event. durMs is the travel time of a handoff packet. */
  play(effects: Effect[], durMs = 1100) {
    const t0 = performance.now();
    for (const fx of effects) {
      if ((fx.kind === 'handoff' || fx.kind === 'feedback') && fx.from && fx.to && STAGE_BY_NAME[fx.from] && STAGE_BY_NAME[fx.to]) {
        const curve = fx.kind === 'handoff' ? forwardCurve(fx.from, fx.to) : feedbackCurve(fx.from, fx.to);
        this.packets.update((ps) => [...ps, { id: ++this.seq, curve, t: 0, label: fx.label ?? '', kind: fx.kind as 'handoff' | 'feedback', durMs, start: t0 }]);
      } else if (fx.kind === 'pulse' && fx.stage && STAGE_BY_NAME[fx.stage]) {
        const s = STAGE_BY_NAME[fx.stage];
        this.rings.update((rs) => [...rs, { id: ++this.seq, x: s.x, y: s.y, start: t0 }]);
      }
    }
    this.loop();
  }

  clear() { this.packets.set([]); this.rings.set([]); }

  pos(p: Packet): Pt {
    this.now();
    return at(p.curve, p.t);
  }

  ringR(r: Ring) { return 40 + Math.max(0, (this.now() - r.start) / 900) * 70; }
  ringO(r: Ring) { return Math.min(1, Math.max(0, 1 - (this.now() - r.start) / 900)); }

  private loop() {
    if (this.raf) return;
    const tick = () => {
      const now = performance.now();
      this.now.set(now);
      this.packets.update((ps) => ps.map((p) => ({ ...p, t: Math.min(1, (now - p.start) / p.durMs) })).filter((p) => now - p.start < p.durMs + 150));
      this.rings.update((rs) => rs.filter((r) => now - r.start < 900));
      if (this.packets().length || this.rings().length) this.raf = requestAnimationFrame(tick);
      else this.raf = 0;
    };
    this.raf = requestAnimationFrame(tick);
  }

  ngOnDestroy() { if (this.raf) cancelAnimationFrame(this.raf); }
}
