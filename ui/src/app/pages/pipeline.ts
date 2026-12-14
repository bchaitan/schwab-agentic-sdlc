import { Component, OnDestroy, OnInit, computed, inject, signal, viewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiService, ProviderInfo, RECORDED } from '../core/api.service';
import { RecordedRun, RunDetail, RunEvent, Scenario, StageStatus } from '../core/models';
import { Narration, applyEvent, effectsFor, narrate } from '../core/narrator';
import { EDGES, STAGE_BY_NAME, stageLabel } from '../core/sdlc-meta';
import { PipelineGraph } from '../shared/pipeline-graph';
import { ArtifactView } from '../shared/artifact-view';

type Source = 'recorded' | 'live';

/** Events that represent a human action. In a recorded run, playback pauses before them so the presenter can act. */
const HUMAN_ACTIONS = new Set(['APPROVAL_GRANTED', 'APPROVAL_REJECTED', 'CLARIFICATION_ANSWERED', 'REQUIREMENT_AMENDED', 'HUMAN_RETRY']);

interface HumanStep { event: RunEvent; title: string; text: string; detail: string[]; button: string; }

/** sessionStorage key holding the live run this tab is following, so leaving and returning to the page keeps it. */
const LIVE_RUN_KEY = 'sdlc.liveRun';

@Component({
  selector: 'app-pipeline',
  imports: [FormsModule, PipelineGraph, ArtifactView, RouterLink],
  template: `
    <section class="page">
      <header class="page-head">
        <div>
          <h1>Live pipeline</h1>
          <p class="lede">Watch the agents work, hand artifacts to each other, get checked by gates, and stop for people at the checkpoints.</p>
        </div>
        <div class="seg">
          <button [class.on]="source() === 'recorded'" (click)="setSource('recorded')">Recorded runs</button>
          <button [class.on]="source() === 'live'" (click)="setSource('live')" [disabled]="api.online() === false"
                  [title]="api.online() === false ? 'Start the backend with ./sdlc serve to run live' : ''">Run it live</button>
        </div>
      </header>

      @if (source() === 'recorded') {
        <div class="cards4">
          @for (r of recordedList; track r.id) {
            <button class="pick" [class.on]="recordedId() === r.id" (click)="loadRecorded(r.id)">
              <b>{{ r.title }}</b><span>{{ r.blurb }}</span>
            </button>
          }
        </div>
      } @else {
        <div class="card live-form">
          @if (!liveRunId()) {
            <div class="row">
              <label>Start from
                <select [ngModel]="form.scenario" (ngModelChange)="pickScenario($event)">
                  @for (s of scenarios(); track s.name) { <option [value]="s.name">{{ scenarioLabel(s.name) }}</option> }
                </select>
              </label>
              <label>Agents run on
                <select [ngModel]="form.mode" (ngModelChange)="pickProvider($event)">
                  <option value="fixture">Reference replay (fast, no API key)</option>
                  @for (p of providers(); track p.id) {
                    <option [value]="p.id">{{ p.label }}{{ p.credential === 'cli' ? (p.keyConfigured ? ' ✓ Copilot CLI found' : ' (needs the Copilot CLI)') : (p.keyConfigured ? ' ✓ key set' : ' (needs API key)') }}</option>
                  }
                </select>
              </label>
              <label>Auto-approve up to
                <select [(ngModel)]="form.autoApprove">
                  <option value="none">Nothing (every checkpoint asks)</option>
                  <option value="low">LOW risk</option>
                  <option value="medium">MEDIUM risk</option>
                  <option value="high">HIGH risk (release still asks)</option>
                </select>
              </label>
              <button class="primary" (click)="startLive()" [disabled]="busyAction() || !canStart()">▶ Start run</button>
            </div>
            @if (currentProvider(); as p) {
              <div class="provpanel">
                <div class="provrow">
                  <span class="muted small">Models used: <code>{{ p.defaultModel }}</code>, falling back to <code>{{ p.fallbackModel }}</code>@if (p.lastResortModel) { and <code>{{ p.lastResortModel }}</code>} if a call fails or is declined.
                    @if (p.implementModels?.length) { The Software Engineer's tasks and fixes use <code>{{ p.implementModels![0] }}</code>@if (p.implementModels!.length > 1) {, falling back to <code>{{ p.implementModels![1] }}</code>}. }</span>
                </div>
                @if (p.credential === 'cli') {
                  <div class="provrow" [class.keyok]="p.keyConfigured">
                    @if (p.keyConfigured) {
                      <span>✓ GitHub Copilot CLI found. Runs use the Copilot subscription it is signed in with{{ p.keySource === 'SESSION' ? ' (or the GitHub token entered in this console session)' : '' }}.</span>
                      <button class="link" (click)="loadModels(p.id)">Check sign-in and list models</button>
                    } @else {
                      <span>The GitHub Copilot CLI is not installed. Install it with <code>npm install -g &#64;github/copilot</code>, run <code>copilot</code> once and sign in with <code>/login</code>, then restart the console.
                        <a [href]="p.keyUrl" target="_blank" rel="noopener">Install guide</a></span>
                    }
                  </div>
                  <div class="provrow">
                    <label class="grow">Optional: GitHub token (instead of the CLI's sign-in)
                      <input type="password" autocomplete="off" [(ngModel)]="keyInput" placeholder="Fine-grained token with the Copilot Requests permission" />
                    </label>
                    <button (click)="saveKey(p.id)" [disabled]="busyAction() || !keyInput.trim()">{{ skipCheck ? 'Save token' : 'Check and save token' }}</button>
                  </div>
                } @else {
                @if (p.keyConfigured && !replacingKey()) {
                  <div class="provrow keyok">
                    <span>✓ {{ p.vendor }} API key is set
                      {{ p.keySource === 'SESSION' ? '(entered in this console session)' : '(from ' + p.envVars.join(' / ') + ' in the environment)' }}</span>
                    <button class="link" (click)="replacingKey.set(true)">Use a different key</button>
                    @if (p.keySource === 'SESSION') { <button class="link" (click)="forgetKey(p.id)">Forget this key</button> }
                    <button class="link" (click)="loadModels(p.id)">List models this key can use</button>
                  </div>
                } @else {
                  <div class="provrow">
                    <label class="grow">{{ p.vendor }} API key
                      <input type="password" autocomplete="off" [(ngModel)]="keyInput" [placeholder]="'Paste your ' + p.vendor + ' API key'" />
                    </label>
                    <label class="chk"><input type="checkbox" [(ngModel)]="skipCheck" /> Save without checking</label>
                    <button class="primary" (click)="saveKey(p.id)" [disabled]="busyAction() || !keyInput.trim()">{{ skipCheck ? 'Save key' : 'Check and save key' }}</button>
                    @if (replacingKey()) { <button (click)="replacingKey.set(false); keyInput = ''">Cancel</button> }
                  </div>
                  <p class="muted small">No key? <a [href]="p.keyUrl" target="_blank" rel="noopener">Create one at {{ p.vendor }}</a>.
                    The key is checked with a free "list models" call, then held only in the memory of the console server on this computer.
                    It is never written to disk, the run history, the audit log or the screen, and it is cleared when you stop <code>./sdlc serve</code>.
                    You can also set <code>{{ p.envVars[0] }}</code> before starting the console.</p>
                }
                }
                @if (keyMsg()) { <p class="small" [class.err]="keyMsg()!.startsWith('✗')">{{ keyMsg() }}</p> }
              </div>
            }
            <div class="reqpick">
              <div class="reqpick-title">Requirement for this run <span class="muted small">Check it, then use it as-is or define your own.</span></div>
              <div class="choices">
                <label class="choice" [class.on]="form.reqChoice === 'existing'">
                  <input type="radio" name="reqChoice" value="existing" [ngModel]="form.reqChoice" (ngModelChange)="chooseReq('existing')" />
                  <b>Use the existing requirement</b><span>The "{{ scenarioLabel(form.scenario) }}" requirement, shown below for review.</span>
                </label>
                <label class="choice" [class.on]="form.reqChoice === 'new'">
                  <input type="radio" name="reqChoice" value="new" [ngModel]="form.reqChoice" (ngModelChange)="chooseReq('new')" />
                  <b>Define a new requirement</b><span>Write your own feature, change or fix. Needs a live AI provider.</span>
                </label>
              </div>
              @if (form.reqChoice === 'existing') {
                <div class="reqreview">
                  <div class="muted small">Requirement that will be submitted to the Requirements Analyst:</div>
                  <div class="reqbody">{{ selectedScenario()?.requirement || 'Loading…' }}</div>
                  <button class="link" (click)="editCopy()">✎ Edit a copy of this requirement</button>
                </div>
              } @else {
                <label class="reqlabel">Your requirement
                  <textarea rows="5" [(ngModel)]="form.requirement" placeholder="Example: Add an expiry date to short links. Expired links return 410 Gone and are excluded from the stats endpoint."></textarea>
                </label>
                <div class="row small">
                  <button class="link" (click)="form.requirement = selectedScenario()?.requirement ?? ''">Start from the existing text</button>
                  <button class="link" (click)="form.requirement = ''">Clear</button>
                  @if (!form.requirement.trim()) { <span class="muted">Write a requirement to enable Start.</span> }
                </div>
              }
            </div>
            @if (customized() && form.mode === 'fixture') {
              <p class="warnmsg">Your own requirement needs a live AI provider (Claude, OpenAI, Gemini or GitHub Copilot). Reference replay can only return the recorded URL-shortener outputs.
                Pick a provider under <b>Agents run on</b> and enter its API key.</p>
            }
            @if (customized() && form.mode !== 'fixture') {
              <p class="muted small">The agents target Java 17 / Spring Boot / Maven. "{{ scenarioLabel(form.scenario) }}" decides the starting code.
                A live run makes one AI call per stage and per task, so expect 20–60 minutes and some API cost.</p>
            }
          } @else {
            <div class="row">
              <span>Run <code>{{ liveRunId() }}</code> · <b>{{ liveDetail()?.run?.status }}</b>{{ liveDetail()?.busy ? ' · executing' : '' }}</span>
              <span class="grow"></span>
              <button (click)="stopLive()" [disabled]="!liveDetail()?.busy">⏹ Safe-stop</button>
              <a class="btn" [routerLink]="['/results']" [queryParams]="{ run: liveRunId() }">Results</a>
              <a class="btn" [class.primary]="liveDetail()?.run?.status === 'COMPLETED'" [href]="api.downloadUrl(liveRunId()!)" download
                 title="Code, report, every artifact version, decisions, approvals, model calls and audit log">⬇ {{ liveDetail()?.run?.status === 'COMPLETED' ? 'Download ZIP' : 'Download artifacts so far' }}</a>
              <button (click)="newLive()">New run</button>
            </div>
            @if (liveDetail()?.run?.mode && liveDetail()?.run?.mode !== 'fixture' && liveDetail()?.run?.mode !== 'hybrid') {
              <div class="row switch">
                <span>Provider: <code>{{ liveDetail()?.run?.mode }}</code></span>
                <span class="grow"></span>
                <select [(ngModel)]="switchProvider" title="Provider">
                  @for (p of providers(); track p.id) { <option [value]="p.id" [disabled]="!p.keyConfigured">{{ p.label }}{{ p.keyConfigured ? '' : (p.credential === 'cli' ? ' (no Copilot CLI)' : ' (no key)') }}</option> }
                </select>
                <button (click)="switchLive()"
                        title="The next model call uses this provider's models. A call already running finishes first.">⇄ Switch provider</button>
              </div>
            }
          }
          @if (error()) { <p class="err">{{ error() }}</p> }
        </div>
      }

      @if (loaded() && reqText()) {
        <div class="card reqcard" [class.amended]="reqRev() > 0">
          <div class="reqhead"><span class="ri">📥</span><b>Requirement submitted</b>
            @if (reqRev() > 0) { <span class="tagx">amended mid-run</span> }
            @if (answerList().length) { <span class="tagx h">{{ answerList().length }} clarification(s) answered</span> }
            <span class="grow"></span>
            @if (canChangeReq() && !changeOpen) { <button class="small-btn" (click)="openChange()">✎ Modify requirement</button> }</div>
          <div class="reqbody">{{ reqOriginal() }}</div>
          @if (reqRev() > 0) {
            @if (replaced()) { <div class="reqadd"><b>Rewritten by the reviewer:</b> {{ reqText() }}</div> }
            @else { <div class="reqadd"><b>Added by the reviewer:</b> {{ amendment() }}</div> }
          }
          @if (changeOpen) {
            <div class="reqchange">
              <div class="choices">
                <label class="choice" [class.on]="changeHow === 'append'"><input type="radio" name="changeHow" [checked]="changeHow === 'append'" (change)="setChangeHow('append')" />
                  <b>Add to the requirement</b><span>Keep the current text and append a new rule.</span></label>
                <label class="choice" [class.on]="changeHow === 'replace'"><input type="radio" name="changeHow" [checked]="changeHow === 'replace'" (change)="setChangeHow('replace')" />
                  <b>Rewrite the requirement</b><span>Edit the full text. Replaces what the agents work from.</span></label>
              </div>
              <textarea rows="4" [(ngModel)]="changeText" [placeholder]="changeHow === 'append' ? 'Example: Short links must expire after 30 days.' : ''"></textarea>
              <p class="muted small">The orchestrator marks Requirements stale and re-runs only the stages whose inputs change.
                @if (liveDetail()?.run?.mode === 'fixture') { In reference replay only the recorded amendment produces matching outputs; use a live AI provider for any other change. }</p>
              <div class="row">
                <button class="primary" (click)="submitChange()" [disabled]="busyAction() || !changeText.trim()">Apply change and re-plan</button>
                <button (click)="changeOpen = false">Cancel</button>
              </div>
            </div>
          }
          @if (answerList().length) {
            <ul class="answers">@for (a of answerList(); track a.id) { <li><b>{{ a.id }}:</b> {{ a.text }}</li> }</ul>
          }
        </div>
      }

      @if (loaded()) {
        <div class="card graph-card">
          <div class="toolbar">
            <button class="primary" (click)="togglePlay()" [disabled]="!!human()">{{ playing() ? '⏸ Pause' : '▶ Play' }}</button>
            <button (click)="step()" [disabled]="!!human() || atEnd()">⏭ Step</button>
            @if (source() === 'recorded') {
              <button (click)="restart()">⟲ Restart</button>
              <button (click)="toEnd()">⏩ Jump to end</button>
            }
            <label class="speed">Speed
              <select [ngModel]="speed()" (ngModelChange)="speed.set(+$event)">
                <option [value]="0.5">0.5×</option><option [value]="1">1×</option><option [value]="2">2×</option><option [value]="4">4×</option>
              </select>
            </label>
            <span class="grow"></span>
            <span class="progress">{{ processedCount() }} / {{ totalCount() }} events</span>
          </div>
          <app-pipeline-graph #graph [statuses]="statuses()" [attempts]="attempts()" [selected]="selected()" (nodeClick)="select($event)" />
          <p class="hint">Click any agent to inspect what it received and what it handed over.</p>
        </div>

        @if (human(); as h) {
          <div class="human card">
            <div class="human-icon">👤</div>
            <div class="grow">
              <h3>{{ h.title }}</h3>
              <p>{{ h.text }}</p>
              @if (h.detail.length) { <ul>@for (d of h.detail; track $index) { <li>{{ d }}</li> }</ul> }
              <p class="muted small">Recorded run: this is what the reviewer did. Click to perform it and continue.</p>
            </div>
            <button class="primary big" (click)="continueHuman()">{{ h.button }}</button>
          </div>
        }

        @if (liveAction(); as a) {
          <div class="human card">
            <div class="human-icon">👤</div>
            <div class="grow">
              @switch (a.kind) {
                @case ('approval') {
                  <h3>{{ stageLabel(a.stage) }} needs your approval (risk {{ a.risk }})</h3>
                  <ul>@for (r of a.reasons; track $index) { <li>{{ r }}</li> }</ul>
                  <p class="muted small">Inspect the artifact on the right before deciding. Reject sends your note back to the agent.
                    <a class="btn small-btn" [href]="api.downloadUrl(liveRunId()!, a.stage)" download
                       title="The artifact under review plus everything produced so far: code, earlier artifacts, decisions, report and audit log">⬇ Download artifacts for review</a></p>
                  <div class="row">
                    <input [(ngModel)]="approver" placeholder="Your name" class="w140" />
                    <input [(ngModel)]="note" placeholder="Note (required to reject)" class="grow" />
                    <button class="ok" (click)="approveLive(a.stage)" [disabled]="busyAction()">✔ Approve</button>
                    <button class="bad" (click)="rejectLive(a.stage)" [disabled]="busyAction() || !note.trim()">↺ Reject with feedback</button>
                  </div>
                  @if (a.stage === 'plan') {
                    <details class="amend" [open]="suggestAmend()"><summary>Or change the requirement now (dynamic re-plan)</summary>
                      @if (suggestAmend()) {
                        <p class="small">Suggested for this demo: the agents assumed lost click events are acceptable. Overrule that assumption and watch only the affected stages re-plan.
                          (The replay data for this scenario is recorded for this path.)</p>
                      }
                      <div class="row"><input [(ngModel)]="amendText" class="grow" /><button (click)="amendLive()" [disabled]="busyAction() || !amendText.trim()">Amend requirement</button></div>
                    </details>
                  }
                }
                @case ('input') {
                  <h3>The Requirements Analyst needs an answer</h3>
                  @for (q of a.questions; track q.id) {
                    <label class="qa"><b>{{ q.id }}</b> {{ q.text }}
                      <textarea rows="2" [(ngModel)]="answers[q.id]" placeholder="Your answer"></textarea></label>
                  }
                  <button class="primary" (click)="clarifyLive()" [disabled]="busyAction()">Send answers</button>
                }
                @case ('failed') {
                  <h3>{{ stageLabel(a.stage) }} failed and escalated to you</h3>
                  <pre class="errfull">{{ a.error }}</pre>
                  <div class="row">
                    <input [(ngModel)]="note" placeholder="Guidance for the agent" class="grow" />
                    <button class="primary" (click)="retryLive(a.stage)" [disabled]="busyAction()">↻ Retry with guidance</button>
                  </div>
                }
                @case ('halted') {
                  <h3>Run halted safely</h3>
                  <button class="primary" (click)="resumeLive()" [disabled]="busyAction()">▶ Resume</button>
                }
              }
            </div>
          </div>
        }

        <div class="split">
          <div class="card narrator">
            <h2>What is happening</h2>
            @if (current(); as n) {
              <div class="now" [class]="'now tone-' + n.tone">
                <div class="now-title">{{ n.title }}</div>
                <div class="now-text">{{ n.text }}</div>
                @if (n.detail?.length) { <ul>@for (d of n.detail; track $index) { <li>{{ d }}</li> }</ul> }
              </div>
            } @else {
              <p class="muted">Press Play to start.</p>
            }
            <h4>Timeline</h4>
            <ol class="timeline">
              @for (n of narrations(); track n.seq) {
                <li [class]="'tone-' + n.tone" (click)="toggleNarration(n.seq); n.stage && select(n.stage)" title="Click for details">
                  <div class="tl-head"><span class="t">{{ n.title }}</span>
                  @if (n.stage) { <span class="who">{{ stageName(n.stage) }}</span> }</div>
                  @if (openSeq() === n.seq) {
                    <div class="tl-body">{{ n.text }}
                      @if (n.detail?.length) { <ul>@for (d of n.detail; track $index) { <li>{{ d }}</li> }</ul> }</div>
                  }
                </li>
              }
            </ol>
          </div>

          <div class="card inspector">
            @if (selectedMeta(); as m) {
              <div class="insp-head"><span class="big-icon">{{ m.icon }}</span>
                <div><h2>{{ m.agent }}</h2><span class="kind">{{ m.kind }} · <code>{{ m.name }}</code></span></div></div>
              <p>{{ m.mission }}</p>
              <h4>Received from</h4>
              <ul class="io">
                @for (r of m.reads; track r.from) {
                  <li><span class="from">{{ stageName(r.from) }}</span> {{ r.what }}
                    @if (hashOf(r.from); as h) { <code>#{{ h.slice(0, 8) }}</code> }</li>
                }
              </ul>
              <h4>Handed over</h4>
              <app-artifact-view [stage]="m.name" [artifact]="selectedArtifact()" [hash]="hashOf(m.name)" [typeName]="m.produces" [maxRows]="6" />
              <h4>Checked by the gate</h4>
              <ul>@for (g of m.gate; track $index) { <li>{{ g }}</li> }</ul>
              <p class="small muted">Approval: {{ m.approval }} · attempts allowed: {{ m.retries }} · on failure: {{ m.onFailure }}</p>
            } @else {
              <p class="muted">Select an agent in the graph.</p>
            }
          </div>
        </div>
      } @else if (source() === 'recorded') {
        <div class="card empty-state">Choose a recorded run above to replay it step by step.</div>
      }
    </section>
  `,
  styles: [`
    .page-head { display: flex; justify-content: space-between; align-items: flex-end; gap: 16px; flex-wrap: wrap; }
    .seg { display: inline-flex; border: 1px solid var(--line); border-radius: 10px; overflow: hidden; }
    .seg button { border: 0; border-radius: 0; padding: 10px 16px; background: var(--card); }
    .seg button.on { background: var(--accent); color: #fff; }
    .cards4 { display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin: 16px 0; }
    .pick { text-align: left; padding: 14px; display: flex; flex-direction: column; align-items: flex-start; justify-content: flex-start; gap: 6px; border-radius: 12px; background: var(--card); border: 1px solid var(--line); }
    .pick span { color: var(--muted); font-size: 13.5px; line-height: 1.4; }
    .pick.on { border-color: var(--accent); box-shadow: 0 0 0 2px var(--accent) inset; }
    .live-form { margin: 16px 0; }
    .row { display: flex; gap: 10px; align-items: flex-end; flex-wrap: wrap; }
    .row label { display: flex; flex-direction: column; gap: 4px; font-size: 13px; color: var(--muted); }
    .req { margin: 10px 0 0; font-size: 14px; white-space: pre-wrap; }
    .err { color: var(--bad); margin: 8px 0 0; }
    .reqlabel { display: flex; flex-direction: column; gap: 4px; margin-top: 12px; font-weight: 600; font-size: 14px; }
    .reqlabel textarea { width: 100%; font-weight: 400; }
    .link { background: none; border: 0; color: var(--accent); padding: 4px 0; margin-right: 16px; font-size: 13px; }
    .warnmsg { background: var(--warn-bg); border-left: 4px solid var(--warn); padding: 8px 12px; border-radius: 6px; font-size: 14px; }
    .provpanel { margin-top: 12px; padding: 10px 12px; border: 1px solid var(--line, #ddd); border-radius: 8px; }
    .provrow { display: flex; gap: 12px; align-items: flex-end; flex-wrap: wrap; margin-bottom: 6px; }
    .provrow label { display: flex; flex-direction: column; gap: 4px; font-size: 13px; }
    .provrow .chk { flex-direction: row; align-items: center; }
    .keyok { align-items: center; color: var(--ok, #1a7f37); }
    .w240 { width: 240px; }
    .reqpick { margin-top: 14px; border-top: 1px solid var(--line, #ddd); padding-top: 12px; }
    .reqpick-title { font-weight: 700; font-size: 15px; margin-bottom: 8px; display: flex; gap: 10px; align-items: baseline; flex-wrap: wrap; }
    .choices { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; margin-bottom: 10px; }
    .choice { display: grid; grid-template-columns: auto 1fr; column-gap: 8px; row-gap: 2px; align-items: start; padding: 10px 12px; border: 2px solid var(--line, #ccc); border-radius: 8px; cursor: pointer; font-size: 14px; }
    .choice input { grid-row: span 2; margin-top: 3px; }
    .choice span { font-size: 13px; opacity: .8; }
    .choice.on { border-color: var(--accent); background: color-mix(in srgb, var(--accent) 8%, transparent); }
    .reqreview { border-left: 4px solid var(--accent); padding: 8px 12px; border-radius: 6px; background: color-mix(in srgb, var(--accent) 5%, transparent); }
    .reqchange { margin-top: 12px; border-top: 1px dashed var(--line, #ccc); padding-top: 10px; }
    .reqchange textarea { width: 100%; }
    .small-btn { font-size: 13px; padding: 4px 10px; }
    .reqcard { margin-top: 12px; border-left: 5px solid var(--accent); }
    .reqcard.amended { border-left-color: var(--human); }
    .reqhead { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin-bottom: 6px; }
    .ri { font-size: 20px; }
    .reqbody { white-space: pre-wrap; font-size: 15.5px; line-height: 1.5; }
    .reqadd { margin-top: 8px; padding: 8px 12px; background: var(--human-bg); border-radius: 8px; font-size: 14.5px; }
    .answers { margin: 8px 0 0; font-size: 14px; color: var(--muted); }
    .tagx { background: var(--human-bg); color: var(--human); border-radius: 999px; padding: 1px 10px; font-size: 12px; font-weight: 700; }
    .graph-card { margin-top: 12px; }
    .toolbar { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin-bottom: 6px; }
    .speed { display: inline-flex; align-items: center; gap: 6px; color: var(--muted); font-size: 13px; margin-left: 6px; }
    .progress { color: var(--muted); font-size: 13px; }
    .hint { color: var(--muted); font-size: 13px; margin: 4px 0 0; }
    .grow { flex: 1; }
    .human { display: flex; gap: 16px; align-items: flex-start; margin-top: 12px; border: 2px solid var(--human); background: var(--human-bg); }
    .human h3 { margin: 0 0 6px; } .human ul { margin: 6px 0; }
    .human-icon { font-size: 34px; }
    .big { padding: 14px 22px; font-size: 16px; align-self: center; }
    .qa { display: block; margin: 8px 0; } .qa textarea { width: 100%; margin-top: 4px; }
    .w140 { width: 140px; }
    .switch { margin-top: 8px; gap: 6px; } .switch select, .switch input { font-size: 13px; }
    .amend { margin-top: 10px; } .amend summary { cursor: pointer; color: var(--accent); }
    .split { display: grid; grid-template-columns: 1.05fr 1fr; gap: 12px; margin-top: 12px; }
    .errfull { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 260px; overflow: auto; font-size: 13px; background: var(--soft); padding: 8px 10px; border-radius: 6px; }
    .now li { overflow-wrap: anywhere; }
    .narrator h2, .inspector h2 { margin: 0 0 10px; font-size: 20px; }
    .now { border-left: 5px solid var(--accent); padding: 10px 14px; border-radius: 8px; background: var(--soft); }
    .now-title { font-weight: 700; font-size: 18px; margin-bottom: 4px; }
    .now-text { font-size: 15.5px; line-height: 1.5; }
    .now ul { margin: 8px 0 0; font-size: 13.5px; color: var(--muted); }
    .tone-ok { border-color: var(--ok) !important; } .tone-warn { border-color: var(--warn) !important; }
    .tone-bad { border-color: var(--bad) !important; } .tone-human { border-color: var(--human) !important; }
    .tone-handoff { border-color: var(--accent) !important; }
    h4 { margin: 16px 0 6px; font-size: 13px; text-transform: uppercase; letter-spacing: .05em; color: var(--muted); }
    .timeline { list-style: none; padding: 0; margin: 0; max-height: 340px; overflow: auto; }
    .tl-head { display: flex; gap: 8px; justify-content: space-between; width: 100%; }
    .tl-body { margin-top: 6px; font-size: 13px; overflow-wrap: anywhere; cursor: text; }
    .tl-body li { display: list-item; border: 0; background: none; padding: 2px 0; margin: 0; cursor: text; }
    .timeline li { display: flex; flex-direction: column; gap: 8px; justify-content: space-between; padding: 6px 10px; border-left: 4px solid var(--line); margin: 3px 0; background: var(--soft); border-radius: 6px; cursor: pointer; font-size: 14px; }
    .timeline .who { color: var(--muted); font-size: 12.5px; white-space: nowrap; }
    .insp-head { display: flex; gap: 12px; align-items: center; }
    .big-icon { font-size: 36px; }
    .kind { color: var(--muted); font-size: 13px; }
    .io { padding-left: 18px; } .io li { margin: 4px 0; }
    .from { font-weight: 600; margin-right: 4px; }
    .io code { font-size: 12px; color: var(--muted); margin-left: 4px; }
    .empty-state { margin-top: 16px; text-align: center; color: var(--muted); padding: 40px; }
    @media (max-width: 1100px) { .split { grid-template-columns: 1fr; } .cards4 { grid-template-columns: 1fr 1fr; } }
  `],
})
export class Pipeline implements OnInit, OnDestroy {
  readonly api = inject(ApiService);
  private route = inject(ActivatedRoute);
  private router = inject(Router);
  readonly graph = viewChild<PipelineGraph>('graph');

  readonly recordedList = RECORDED;
  readonly stageLabel = stageLabel;
  readonly source = signal<Source>('recorded');
  readonly recordedId = signal<string | null>(null);
  private recordedRun = signal<RecordedRun | null>(null);

  // player state
  private events: RunEvent[] = [];
  private cursor = 0;
  readonly processedCount = signal(0);
  readonly totalCount = signal(0);
  readonly playing = signal(false);
  readonly speed = signal(1);
  readonly statuses = signal<Record<string, StageStatus>>({});
  readonly attempts = signal<Record<string, number>>({});
  readonly narrations = signal<Narration[]>([]);
  readonly current = signal<Narration | null>(null);
  readonly selected = signal<string | null>('requirements');
  readonly human = signal<HumanStep | null>(null);
  readonly loaded = signal(false);
  private latestHash = signal<Record<string, string>>({});
  private bodies = signal<Record<string, any>>({});
  private timer: any = null;

  // live state
  readonly scenarios = signal<Scenario[]>([]);
  readonly liveRunId = signal<string | null>(null);
  readonly liveDetail = signal<RunDetail | null>(null);
  readonly busyAction = signal(false);
  readonly error = signal<string | null>(null);
  form = { model: '', scenario: 'brownfield', mode: 'fixture', autoApprove: 'none', requirement: '', reqChoice: 'existing' as 'existing' | 'new' };

  // requirement as submitted, updated as the run progresses (clarifications, amendments)
  readonly reqText = signal('');
  readonly reqOriginal = signal('');
  readonly reqRev = signal(0);
  readonly reqAnswers = signal<Record<string, string>>({});
  approver = 'Presenter';
  note = '';
  amendText = 'Click events must not be silently lost: buffer failed analytics writes and retry them; if anything must be dropped, count it and expose it.';
  answers: Record<string, string> = {};
  private poll: any = null;
  private lastSeq = 0;

  readonly answerList = computed(() => Object.entries(this.reqAnswers()).map(([id, text]) => ({ id, text })));
  readonly amendment = computed(() => {
    const cur = this.reqText(), orig = this.reqOriginal();
    return cur.startsWith(orig) ? cur.slice(orig.length).trim() : cur;
  });
  readonly openSeq = signal<number | null>(null);
  toggleNarration(seq: number) { this.openSeq.update((s) => (s === seq ? null : seq)); }
  readonly replaced = computed(() => this.reqRev() > 0 && !this.reqText().startsWith(this.reqOriginal()));
  readonly selectedMeta = computed(() => (this.selected() ? STAGE_BY_NAME[this.selected()!] : null));
  readonly selectedArtifact = computed(() => {
    const s = this.selected();
    const h = s ? this.latestHash()[s] : null;
    return h ? this.bodies()[h] ?? null : null;
  });
  selectedScenario() { return this.scenarios().find((s) => s.name === this.form.scenario); }
  readonly suggestAmend = computed(() => {
    const r = this.liveDetail()?.run;
    return !!r && r.scenario === 'ambiguous' && r.mode === 'fixture' && r.requirementRev < 2;
  });
  customized() {
    if (this.form.reqChoice !== 'new') return false;
    const s = this.selectedScenario();
    return !s || this.form.requirement.trim() !== s.requirement.trim();
  }
  canStart() {
    const p = this.currentProvider();
    if (p && !p.keyConfigured) return false;
    if (this.form.reqChoice === 'existing') return !!this.selectedScenario();
    if (!this.form.requirement.trim()) return false;
    return !(this.customized() && this.form.mode === 'fixture');
  }
  pickScenario(name: string) {
    this.form.scenario = name;
    if (this.form.reqChoice === 'existing') this.form.requirement = this.scenarios().find((s) => s.name === name)?.requirement ?? '';
  }
  chooseReq(c: 'existing' | 'new') {
    this.form.reqChoice = c;
    this.form.requirement = c === 'existing' ? this.selectedScenario()?.requirement ?? '' : '';
    if (c === 'new' && this.form.mode === 'fixture') this.pickProvider(this.defaultLiveProvider());
  }
  editCopy() {
    this.form.reqChoice = 'new';
    this.form.requirement = this.selectedScenario()?.requirement ?? '';
    if (this.form.mode === 'fixture') this.pickProvider(this.defaultLiveProvider());
  }
  // ---- AI provider choice and API keys
  readonly providers = signal<ProviderInfo[]>([]);
  readonly providerModels = signal<Record<string, string[]>>({});
  readonly replacingKey = signal(false);
  readonly keyMsg = signal<string | null>(null);
  keyInput = '';
  skipCheck = false;
  currentProvider() {
    return this.providers().find((p) => p.id === this.form.mode) ?? null;
  }
  defaultLiveProvider() {
    return this.providers().find((p) => p.keyConfigured)?.id ?? 'claude';
  }
  pickProvider(id: string) {
    this.form.mode = id;
    this.keyMsg.set(null);
    this.keyInput = '';
    this.replacingKey.set(false);
    const p = this.providers().find((x) => x.id === id);
  }
  async refreshProviders() {
    try { this.providers.set(await this.api.providers()); } catch { /* backend offline */ }
    this.api.checkHealth();
  }
  async saveKey(id: string) {
    this.busyAction.set(true);
    this.keyMsg.set(this.skipCheck ? null : 'Checking the key…');
    try {
      const r = await this.api.saveKey(id, this.keyInput.trim(), !this.skipCheck);
      this.keyInput = '';
      this.replacingKey.set(false);
      if (r.models?.length) this.providerModels.update((m) => ({ ...m, [id]: r.models }));
      this.keyMsg.set(r.verified ? `✓ Key accepted. ${r.models.length} models available to it.` : '✓ Key saved (not checked).');
      await this.refreshProviders();
    } catch (e: any) {
      this.keyMsg.set('✗ ' + (e?.error?.error ?? String(e?.message ?? e)));
    } finally {
      this.busyAction.set(false);
    }
  }
  async forgetKey(id: string) {
    await this.api.forgetKey(id);
    this.keyMsg.set('Key removed from the console server.');
    await this.refreshProviders();
  }
  async loadModels(id: string) {
    this.keyMsg.set('Asking the provider for models…');
    try {
      const r = await this.api.providerModels(id);
      this.providerModels.update((m) => ({ ...m, [id]: r.models }));
      this.keyMsg.set(`${r.models.length} models available. Pick one in the Model box.`);
      await this.refreshProviders();   // Copilot: the chain shown now uses the models this plan offers
    } catch (e: any) {
      this.keyMsg.set('✗ ' + (e?.error?.error ?? String(e?.message ?? e)));
    }
  }
  // change the requirement of an attached live run (dynamic re-plan)
  changeOpen = false;
  changeHow: 'append' | 'replace' = 'append';
  changeText = '';
  canChangeReq() {
    const d = this.liveDetail();
    return this.source() === 'live' && !!d && !d.busy && !['COMPLETED', 'HALTED'].includes(d.run.status);
  }
  openChange() {
    this.changeOpen = true;
    this.changeHow = 'append';
    this.changeText = '';
  }
  setChangeHow(h: 'append' | 'replace') {
    this.changeHow = h;
    this.changeText = h === 'replace' ? this.reqText() : '';
  }
  submitChange() {
    const t = this.changeText.trim();
    if (!t) return;
    this.act(() => this.changeHow === 'replace' ? this.api.replaceRequirement(this.liveRunId()!, t) : this.api.amend(this.liveRunId()!, t))
      .then((ok) => { if (ok) this.changeOpen = false; });
  }
  scenarioLabel(name: string) {
    const m: Record<string, string> = {
      greenfield: 'Empty repository (greenfield)', brownfield: 'Existing URL shortener code (brownfield)',
      ambiguous: 'Existing URL shortener code (ambiguous demo)',
    };
    return m[name] ?? name;
  }
  readonly atEnd = computed(() => this.processedCount() >= this.totalCount());

  readonly liveAction = computed(() => {
    const d = this.liveDetail();
    if (this.source() !== 'live' || !d || d.busy || this.processedCount() < this.totalCount()) return null;
    for (const [name, s] of Object.entries(d.stages)) {
      if (s.status === 'AWAITING_APPROVAL') {
        const ap = [...d.approvals].reverse().find((a) => a.stage === name && a.status === 'PENDING');
        let reasons: string[] = [];
        try { reasons = JSON.parse(ap?.reasons ?? '[]'); } catch { /* ignore */ }
        return { kind: 'approval' as const, stage: name, risk: s.risk ?? ap?.risk ?? '', reasons, questions: [], error: '' };
      }
      if (s.status === 'AWAITING_INPUT') {
        const questions = d.pendingQuestions.map((q) => {
          const m = /^([A-Z]+-\d+):\s*(.*)$/s.exec(q);
          return m ? { id: m[1], text: m[2] } : { id: 'AMB-1', text: q };
        });
        return { kind: 'input' as const, stage: name, risk: '', reasons: [], questions, error: '' };
      }
      if (s.status === 'FAILED') return { kind: 'failed' as const, stage: name, risk: '', reasons: [], questions: [], error: s.lastError ?? '' };
    }
    if (d.run.status === 'HALTED') return { kind: 'halted' as const, stage: '', risk: '', reasons: [], questions: [], error: '' };
    return null;
  });

  async ngOnInit() {
    await this.api.checkHealth();
    if (this.api.online()) {
      this.api.scenarios().then((s) => { this.scenarios.set(s); this.pickScenario(this.form.scenario); }).catch(() => {});
      this.refreshProviders();
    }
    const q = this.route.snapshot.queryParamMap;
    // the menu links to /pipeline without ?run=, so coming back from another page re-attaches to the run in progress
    const runId = q.get('run') ?? (q.get('recorded') ? null : sessionStorage.getItem(LIVE_RUN_KEY));
    if (runId && this.api.online()) {
      this.source.set('live');
      this.attachLive(runId, !q.get('run'));
    } else {
      this.loadRecorded(q.get('recorded') ?? 'brownfield', false);
    }
  }

  ngOnDestroy() { this.stopTimer(); this.stopPoll(); }

  stageName(s: string) { return STAGE_BY_NAME[s]?.agent ?? (s === 'human' ? 'Human' : s === 'workspace' ? 'Workspace' : s); }
  hashOf(stage: string): string | null { return this.latestHash()[stage] ?? null; }
  select(s: string) { this.selected.set(s); this.ensureBody(this.latestHash()[s]); }

  setSource(s: Source) {
    if (this.source() === s) return;
    this.source.set(s);
    this.resetPlayer();
    this.stopPoll();
    this.liveRunId.set(null);
    this.liveDetail.set(null);
    this.error.set(null);
    sessionStorage.removeItem(LIVE_RUN_KEY);
    if (s === 'recorded') this.loadRecorded(this.recordedId() ?? 'brownfield', false);
    else this.loaded.set(false);
  }

  // ------------------------------------------------------------------ recorded runs

  async loadRecorded(id: string, autoplay = true) {
    this.recordedId.set(id);
    this.router.navigate([], { queryParams: { recorded: id }, replaceUrl: true });
    const r = await this.api.recorded(id);
    this.recordedRun.set(r);
    this.resetPlayer();
    this.events = r.events;
    this.totalCount.set(r.events.length);
    this.bodies.set(r.artifactBodies);
    this.initRequirement(r.events, r.detail.run.requirement);
    this.loaded.set(true);
    if (autoplay) this.play();
  }

  restart() {
    const r = this.recordedRun();
    if (!r) return;
    this.resetPlayer();
    this.events = r.events;
    this.totalCount.set(r.events.length);
    this.initRequirement(r.events, r.detail.run.requirement);
    this.loaded.set(true);
  }

  private initRequirement(events: RunEvent[], fallback: string) {
    const created = events.find((e) => e.type === 'RUN_CREATED');
    const req = created?.payload?.requirement ?? fallback ?? '';
    this.reqText.set(req);
    this.reqOriginal.set(req);
  }

  toEnd() {
    this.stopTimer();
    this.playing.set(false);
    this.human.set(null);
    while (this.cursor < this.events.length) this.apply(this.events[this.cursor++], false);
    this.processedCount.set(this.cursor);
  }

  // ------------------------------------------------------------------ player

  private resetPlayer() {
    this.stopTimer();
    this.events = [];
    this.cursor = 0;
    this.processedCount.set(0);
    this.totalCount.set(0);
    this.playing.set(false);
    this.statuses.set({});
    this.attempts.set({});
    this.narrations.set([]);
    this.current.set(null);
    this.human.set(null);
    this.latestHash.set({});
    this.reqText.set('');
    this.reqOriginal.set('');
    this.reqRev.set(0);
    this.reqAnswers.set({});
    this.lastSeq = 0;
    this.graph()?.clear();
  }

  togglePlay() { this.playing() ? this.pause() : this.play(); }

  play() {
    this.playing.set(true);
    this.schedule(50);
  }

  pause() {
    this.playing.set(false);
    this.stopTimer();
  }

  step() {
    this.pause();
    this.next();
  }

  private stopTimer() { if (this.timer) { clearTimeout(this.timer); this.timer = null; } }

  private schedule(ms: number) {
    this.stopTimer();
    this.timer = setTimeout(() => {
      this.timer = null;
      if (!this.playing()) return;
      const delay = this.next();
      if (delay >= 0 && this.playing()) this.schedule(delay);
    }, ms);
  }

  /** Processes the next event; returns the delay before the following one, or -1 to stop. */
  private next(): number {
    if (this.human()) return -1;
    if (this.cursor >= this.events.length) {
      if (this.source() === 'recorded') this.playing.set(false);
      return this.source() === 'live' ? 400 : -1;
    }
    const e = this.events[this.cursor];
    if (this.source() === 'recorded' && HUMAN_ACTIONS.has(e.type)) {
      this.human.set(this.humanStep(e));
      return -1;
    }
    this.cursor++;
    this.processedCount.set(this.cursor);
    return this.apply(e, true);
  }

  continueHuman() {
    const h = this.human();
    if (!h) return;
    this.human.set(null);
    this.cursor++;
    this.processedCount.set(this.cursor);
    this.apply(h.event, true);
    this.play();
  }

  private apply(e: RunEvent, animate: boolean): number {
    this.statuses.update((s) => applyEvent(s, e));
    if (e.type === 'RUN_CREATED' && e.payload?.requirement) { this.reqText.set(e.payload.requirement); this.reqOriginal.set(e.payload.requirement); }
    if (e.type === 'REQUIREMENT_AMENDED') { this.reqText.set(String(e.payload?.requirement ?? '')); this.reqRev.update((r) => r + 1); }
    if (e.type === 'CLARIFICATION_ANSWERED') this.reqAnswers.update((a) => ({ ...a, ...(e.payload?.answers ?? {}) }));
    if (e.type === 'STAGE_STARTED' && e.stage) this.attempts.update((a) => ({ ...a, [e.stage!]: e.payload?.attempt ?? 1 }));
    if (e.type === 'STAGE_OUTPUT' && e.stage && e.payload?.artifact) {
      this.latestHash.update((m) => ({ ...m, [e.stage!]: e.payload.artifact }));
      this.ensureBody(e.payload.artifact);
      if (animate) this.selected.set(e.stage);
    }
    // A failed model call is followed by the fallback model; the story shows only the fallback (full detail stays in the audit log)
    if (e.type === 'LLM_CALL_FAILED') return 0;
    const n = narrate(e);
    this.current.set(n);
    this.narrations.update((l) => [n, ...l].slice(0, 200));
    const sp = this.speed();
    if (animate) this.graph()?.play(effectsFor(e), 1100 / sp);
    const base: Record<string, number> = {
      STAGE_OUTPUT: 1900, STAGE_STARTED: 1100, TASK_COMPLETED: 700, TASK_CHECK: 900, TARGETED_RETRY: 2200, TASK_FIXED: 900, UNSEEN_EDIT_BLOCKED: 1400, MODEL_SWITCHED: 1400, TASK_CONTEXT: 700, FEEDBACK_LOOP: 2600, ROLLBACK: 1800, REPLANNED: 2600,
      GATE_FAILED: 2200, APPROVAL_REQUESTED: 1600, RUN_CREATED: 1800, CLARIFICATION_REQUESTED: 2200, LLM_CALL_FAILED: 1200, LLM_FALLBACK_USED: 1400,
    };
    return (base[e.type] ?? 1000) / sp;
  }

  private humanStep(e: RunEvent): HumanStep {
    const p = e.payload ?? {};
    const who = stageLabel(e.stage);
    switch (e.type) {
      case 'APPROVAL_GRANTED':
        return { event: e, title: `Checkpoint: approve ${who}?`, text: `The run is paused for a human decision. Inspect the artifact on the right, then approve.`, detail: p.note ? [`Reviewer note: "${p.note}"`] : [], button: '✔ Approve' };
      case 'APPROVAL_REJECTED':
        return { event: e, title: `Checkpoint: reject ${who} with feedback`, text: 'The reviewer sends the work back with a note the agent will use.', detail: [`"${p.note}"`], button: '↺ Reject with feedback' };
      case 'CLARIFICATION_ANSWERED':
        return { event: e, title: 'Answer the clarifying question', text: 'The run waits for a person instead of guessing.', detail: Object.entries(p.answers ?? {}).map(([k, v]) => `${k}: ${v}`), button: 'Send answer' };
      case 'REQUIREMENT_AMENDED':
        return { event: e, title: 'Reviewer changes the requirement mid-run', text: 'Watch the orchestrator re-plan only the affected stages.', detail: [String(p.requirement ?? '').split('\n').slice(1).join(' ') || String(p.requirement ?? '')], button: 'Amend requirement' };
      default:
        return { event: e, title: `Human step: ${e.type}`, text: '', detail: p.note ? [String(p.note)] : [], button: 'Continue' };
    }
  }

  private async ensureBody(hash: string | undefined) {
    if (!hash || this.bodies()[hash]) return;
    if (this.source() === 'live' && this.liveRunId()) {
      try {
        const b = await this.api.artifact(this.liveRunId()!, hash);
        this.bodies.update((m) => ({ ...m, [hash]: b }));
      } catch { /* not available */ }
    }
  }

  // ------------------------------------------------------------------ live runs

  async startLive() {
    this.error.set(null);
    this.busyAction.set(true);
    try {
      const mode = this.form.mode; // provider only: the server picks its default model and fallbacks
      const { runId } = await this.api.startRun({ scenario: this.form.scenario, mode, autoApprove: this.form.autoApprove,
        requirement: this.customized() ? this.form.requirement.trim() : undefined });
      this.attachLive(runId);
    } catch (e: any) {
      this.error.set(e?.error?.error ?? String(e?.message ?? e));
    } finally {
      this.busyAction.set(false);
    }
  }

  newLive() {
    this.stopPoll();
    this.resetPlayer();
    this.liveRunId.set(null);
    this.liveDetail.set(null);
    this.loaded.set(false);
    sessionStorage.removeItem(LIVE_RUN_KEY);
    this.router.navigate([], { queryParams: {}, replaceUrl: true });
  }

  /**
   * Follows a live run: polls its status and events and plays them in the pipeline view.
   * @param catchUp true when returning to a run already in progress: show its current state at once instead of
   *                replaying every event from the start
   */
  private attachLive(runId: string, catchUp = false) {
    sessionStorage.setItem(LIVE_RUN_KEY, runId);
    this.resetPlayer();
    this.bodies.set({});
    this.liveRunId.set(runId);
    this.router.navigate([], { queryParams: { run: runId }, replaceUrl: true });
    this.loaded.set(true);
    this.answers = {};
    this.play();
    this.stopPoll();
    const tick = async () => {
      try {
        const [d, ev] = await Promise.all([this.api.run(runId), this.api.events(runId, this.lastSeq)]);
        if (ev.events.length) {
          this.events.push(...ev.events);
          this.lastSeq = ev.events[ev.events.length - 1].seq;
          this.totalCount.set(this.events.length);
          if (catchUp) { catchUp = false; this.toEnd(); }
          else if (!this.playing() && !this.timer) this.play();
        }
        this.liveDetail.set(d);
        if (!this.reqText()) { this.reqText.set(d.run.requirement); this.reqOriginal.set(d.run.requirement); }
      } catch (e: any) {
        if (e?.status === 404) { this.newLive(); return; } // the remembered run no longer exists (e.g. a fresh database)
        this.error.set('Lost contact with the backend: ' + (e?.message ?? e));
      }
    };
    tick();
    this.poll = setInterval(tick, 900);
  }

  private stopPoll() { if (this.poll) { clearInterval(this.poll); this.poll = null; } }

  private async act(fn: () => Promise<unknown>): Promise<boolean> {
    this.error.set(null);
    this.busyAction.set(true);
    try {
      await fn();
      this.note = '';
      // the backend flips to "busy" immediately; refresh so the action card disappears
      this.liveDetail.set(await this.api.run(this.liveRunId()!));
      return true;
    } catch (e: any) {
      this.error.set(e?.error?.error ?? String(e?.message ?? e));
      return false;
    } finally {
      this.busyAction.set(false);
    }
  }

  approveLive(stage: string) { this.act(() => this.api.approve(this.liveRunId()!, stage, this.approver || 'Presenter', this.note)); }
  rejectLive(stage: string) { this.act(() => this.api.reject(this.liveRunId()!, stage, this.approver || 'Presenter', this.note)); }
  clarifyLive() { this.act(() => this.api.clarify(this.liveRunId()!, this.answers)); }
  amendLive() { this.act(() => this.api.amend(this.liveRunId()!, this.amendText)); }
  retryLive(stage: string) { this.act(() => this.api.retry(this.liveRunId()!, stage, this.approver || 'Presenter', this.note)); }
  resumeLive() { this.act(() => this.api.resume(this.liveRunId()!)); }
  stopLive() { this.act(() => this.api.stop(this.liveRunId()!)); }
  switchProvider = 'claude';
  switchLive() { this.act(() => this.api.switchModel(this.liveRunId()!, this.switchProvider, this.approver || 'Presenter')); }

  // for templates
  protected readonly EDGES = EDGES;
}
