import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { ApiService } from './core/api.service';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  template: `
    <header class="top">
      <a class="brand" routerLink="/"><span class="logo">◆</span> Agentic SDLC <small>console</small></a>
      <nav>
        <a routerLink="/" routerLinkActive="on" [routerLinkActiveOptions]="{ exact: true }"><span>1</span> Overview</a>
        <a routerLink="/setup" routerLinkActive="on"><span>2</span> Build &amp; run</a>
        <a routerLink="/agents" routerLinkActive="on"><span>3</span> Agents</a>
        <a routerLink="/pipeline" routerLinkActive="on"><span>4</span> Live pipeline</a>
        <a routerLink="/results" routerLinkActive="on"><span>5</span> Results</a>
      </nav>
      <span class="grow"></span>
      <span class="conn" [class.up]="api.online()" [title]="api.online() ? 'Connected to ./sdlc serve' : 'Backend not running: recorded runs only'">
        <i></i>{{ api.online() === null ? 'checking…' : api.online() ? 'backend connected' + (api.liveModeAvailable() ? ' · AI provider ready' : '') : 'offline: recorded runs' }}
      </span>
      <button class="theme" (click)="toggleTheme()" title="Toggle light/dark">{{ dark() ? '☀️' : '🌙' }}</button>
    </header>
    <main><router-outlet /></main>
  `,
  styles: [`
    .top { position: sticky; top: 0; z-index: 10; display: flex; align-items: center; gap: 18px; padding: 10px 24px; background: var(--card); border-bottom: 1px solid var(--line); }
    .brand { font-weight: 800; font-size: 17px; color: var(--fg); text-decoration: none; white-space: nowrap; }
    .brand small { font-weight: 500; color: var(--muted); }
    .logo { color: var(--accent); }
    nav { display: flex; gap: 4px; flex-wrap: wrap; }
    nav a { color: var(--muted); text-decoration: none; padding: 7px 12px; border-radius: 8px; font-weight: 600; font-size: 14.5px; display: inline-flex; gap: 6px; align-items: center; }
    nav a span { display: inline-flex; width: 20px; height: 20px; border-radius: 50%; background: var(--soft); align-items: center; justify-content: center; font-size: 12px; }
    nav a.on { color: var(--accent); background: var(--accent-soft); } nav a.on span { background: var(--accent); color: #fff; }
    .grow { flex: 1; }
    .conn { font-size: 12.5px; color: var(--muted); display: inline-flex; align-items: center; gap: 6px; white-space: nowrap; }
    .conn i { width: 9px; height: 9px; border-radius: 50%; background: var(--warn); display: inline-block; }
    .conn.up i { background: var(--ok); }
    .theme { background: none; border: 0; font-size: 18px; padding: 4px; }
    main { max-width: 1440px; margin: 0 auto; padding: 18px 24px 80px; }
  `],
})
export class App implements OnInit {
  readonly api = inject(ApiService);
  readonly dark = signal(false);

  ngOnInit() {
    const saved = localStorage.getItem('theme');
    this.dark.set(saved ? saved === 'dark' : matchMedia('(prefers-color-scheme: dark)').matches);
    document.documentElement.dataset['theme'] = this.dark() ? 'dark' : 'light';
    this.api.checkHealth();
  }

  toggleTheme() {
    this.dark.set(!this.dark());
    document.documentElement.dataset['theme'] = this.dark() ? 'dark' : 'light';
    localStorage.setItem('theme', this.dark() ? 'dark' : 'light');
  }
}
