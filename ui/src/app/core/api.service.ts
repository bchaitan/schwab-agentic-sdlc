import { Injectable, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import {
  ArtifactRow, DecisionRow, GraphStage, RecordedRun, RunDetail, RunEvent, RunMetrics, Scenario,
} from './models';

export const RECORDED: { id: string; title: string; blurb: string }[] = [
  { id: 'greenfield', title: 'Greenfield: build a new service', blurb: 'Empty repo → 6 planned tasks, parallel stages, 26 tests passing, three human sign-offs.' },
  { id: 'brownfield', title: 'Brownfield: change existing code + fix bug #42', blurb: 'Codebase analysis, a failing test fed back to the coding agent, rollback, fix, 32 tests passing.' },
  { id: 'ambiguous', title: 'Ambiguous: "make it more reliable"', blurb: 'Blocking question, human answer, mid-run requirement change, dynamic re-plan, 33 tests passing.' },
  { id: 'greenfield-live', title: 'Live Claude run (stopped safely)', blurb: 'Real models: clarifications, model refusals served by fallback, a dependency guardrail, rollback and escalation.' },
];

export interface ProviderInfo {
  id: string; label: string; vendor: string; defaultModel: string; fallbackModel: string; suggestedModels: string[];
  envVars: string[]; keyUrl: string; keyConfigured: boolean; keySource: 'SESSION' | 'ENVIRONMENT' | 'NONE';
  lastResortModel?: string | null; implementModels?: string[]; credential?: 'apiKey' | 'cli';
}

/** Talks to the orchestrator's REST API (`./sdlc serve`) and loads recorded runs bundled with the UI. */
@Injectable({ providedIn: 'root' })
export class ApiService {
  private http = inject(HttpClient);
  private recordedCache = new Map<string, RecordedRun>();

  /** null = not checked yet */
  readonly online = signal<boolean | null>(null);
  readonly liveModeAvailable = signal(false);

  private get base(): string {
    // During UI development (ng serve on :4200) the API runs separately on :8090
    return location.port === '4200' ? 'http://localhost:8090' : '';
  }

  async checkHealth(): Promise<boolean> {
    try {
      const h = await firstValueFrom(this.http.get<{ status: string; liveModeAvailable: boolean }>(`${this.base}/api/health`));
      this.online.set(h.status === 'UP');
      this.liveModeAvailable.set(!!h.liveModeAvailable);
    } catch {
      this.online.set(false);
    }
    return !!this.online();
  }

  private get<T>(path: string): Promise<T> {
    return firstValueFrom(this.http.get<T>(`${this.base}${path}`));
  }

  private post<T>(path: string, body: unknown): Promise<T> {
    return firstValueFrom(this.http.post<T>(`${this.base}${path}`, body));
  }

  scenarios() { return this.get<Scenario[]>('/api/scenarios'); }
  graph() { return this.get<{ stages: GraphStage[]; mermaid: string }>('/api/graph'); }
  runs() { return this.get<{ id: string; scenario: string; status: string; mode: string; createdAt: number; busy: boolean }[]>('/api/runs'); }
  run(id: string) { return this.get<RunDetail>(`/api/runs/${id}`); }
  events(id: string, after: number) { return this.get<{ events: RunEvent[] }>(`/api/runs/${id}/events?after=${after}`); }
  artifacts(id: string) { return this.get<ArtifactRow[]>(`/api/runs/${id}/artifacts`); }
  artifact(id: string, hash: string) { return this.get<any>(`/api/runs/${id}/artifacts/${hash}`); }
  decisions(id: string) { return this.get<DecisionRow[]>(`/api/runs/${id}/decisions`); }
  metrics(id: string) { return this.get<RunMetrics>(`/api/runs/${id}/metrics`); }
  report(id: string) { return this.get<{ markdown: string }>(`/api/runs/${id}/report`); }
  commits(id: string) { return this.get<{ log: string }>(`/api/runs/${id}/commits`); }
  /** URL of the run's ZIP download (code, report, artifacts, audit log). */
  downloadUrl(id: string, stage?: string) { return `${this.base}/api/runs/${encodeURIComponent(id)}/download` + (stage ? `?stage=${encodeURIComponent(stage)}` : ''); }
  verifyAudit() { return this.get<{ intact: boolean; events?: number; error?: string }>('/api/audit/verify'); }

  providers() { return this.get<ProviderInfo[]>('/api/providers'); }
  saveKey(provider: string, apiKey: string, verify: boolean) {
    return this.post<{ ok: boolean; verified: boolean; models: string[] }>(`/api/providers/${provider}/key`, { apiKey, verify });
  }
  forgetKey(provider: string) { return this.post(`/api/providers/${provider}/forget`, {}); }
  providerModels(provider: string) { return this.get<{ models: string[] }>(`/api/providers/${provider}/models`); }

  startRun(body: { scenario: string; mode: string; autoApprove: string; requirement?: string }) {
    return this.post<{ runId: string }>('/api/runs', body);
  }
  approve(id: string, stage: string, by: string, note: string) { return this.post(`/api/runs/${id}/approve`, { stage, by, note }); }
  reject(id: string, stage: string, by: string, note: string) { return this.post(`/api/runs/${id}/reject`, { stage, by, note }); }
  clarify(id: string, answers: Record<string, string>) { return this.post(`/api/runs/${id}/clarify`, { answers }); }
  amend(id: string, append: string) { return this.post(`/api/runs/${id}/amend`, { append }); }
  replaceRequirement(id: string, requirement: string) { return this.post(`/api/runs/${id}/amend`, { requirement }); }
  switchModel(id: string, mode: string, by: string) { return this.post(`/api/runs/${id}/model`, { mode, by }); }
  stop(id: string) { return this.post(`/api/runs/${id}/stop`, { reason: 'operator request (web console)' }); }
  resume(id: string) { return this.post(`/api/runs/${id}/resume`, {}); }
  retry(id: string, stage: string, by: string, note: string) { return this.post(`/api/runs/${id}/retry`, { stage, by, note }); }

  async recorded(id: string): Promise<RecordedRun> {
    const hit = this.recordedCache.get(id);
    if (hit) return hit;
    const r = await firstValueFrom(this.http.get<RecordedRun>(`demo/${id}.json`));
    this.recordedCache.set(id, r);
    return r;
  }

  /** Builds the same shape as a recorded run from a run on the backend. */
  async snapshot(id: string): Promise<RecordedRun> {
    const [detail, ev, artifacts, decisions, metrics, commits, report] = await Promise.all([
      this.run(id), this.events(id, 0), this.artifacts(id), this.decisions(id), this.metrics(id), this.commits(id), this.report(id),
    ]);
    const bodies: Record<string, any> = {};
    await Promise.all(Object.values(detail.stages).filter((s) => s.artifactHash).map(async (s) => {
      bodies[s.artifactHash!] = await this.artifact(id, s.artifactHash!);
    }));
    return { label: id, exportedFrom: id, detail, events: ev.events, artifacts, artifactBodies: bodies, decisions, metrics, llm: [], commits: commits.log, report: report.markdown };
  }
}
