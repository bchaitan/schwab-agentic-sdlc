import { Component, signal } from '@angular/core';
import { RouterLink } from '@angular/router';

interface Step { title: string; why: string; cmds: string[]; expect?: string; notes?: string[]; }

@Component({
  selector: 'app-setup',
  imports: [RouterLink],
  template: `
    <section class="page">
      <h1>Build it and run it</h1>
      <p class="lede">Eight steps from a clean Mac to a running demo. Each step shows the command, why it matters and what you should see.</p>

      <div class="os">
        @for (o of oses; track o) { <button [class.on]="os() === o" (click)="os.set(o)">{{ o }}</button> }
      </div>

      <div class="stepper">
        <ol class="rail">
          @for (s of steps(); track $index) {
            <li [class.on]="i() === $index" [class.done]="$index < i()" (click)="i.set($index)"><span>{{ $index + 1 }}</span>{{ s.title }}</li>
          }
        </ol>
        @if (steps()[i()]; as s) {
          <div class="card body">
            <p class="eyebrow">Step {{ i() + 1 }} of {{ steps().length }}</p>
            <h2>{{ s.title }}</h2>
            <p>{{ s.why }}</p>
            @for (c of s.cmds; track $index) {
              <div class="cmd"><pre>{{ c }}</pre><button (click)="copy(c, $index)">{{ copied() === $index ? 'Copied' : 'Copy' }}</button></div>
            }
            @if (s.expect) { <h4>You should see</h4><pre class="out">{{ s.expect }}</pre> }
            @if (s.notes?.length) { <ul class="notes">@for (n of s.notes; track $index) { <li>{{ n }}</li> }</ul> }
            <div class="nav">
              <button (click)="i.set(i() - 1)" [disabled]="i() === 0">← Back</button>
              @if (i() < steps().length - 1) { <button class="primary" (click)="i.set(i() + 1)">Next →</button> }
              @else { <a class="btn primary" routerLink="/pipeline">Go to the live pipeline →</a> }
            </div>
          </div>
        }
      </div>

      <h2>Command cheat sheet</h2>
      <table>
        <tr><th>Goal</th><th>Command</th></tr>
        <tr><td>Start the web console</td><td><code>./sdlc serve</code> then open <code>http://localhost:8090</code></td></tr>
        <tr><td>Run all three scenarios in the terminal</td><td><code>./demo.sh</code></td></tr>
        <tr><td>Start one run</td><td><code>./sdlc run brownfield --mode fixture</code></td></tr>
        <tr><td>Approve / reject a checkpoint</td><td><code>./sdlc approve &lt;run&gt; plan --by Name</code> · <code>./sdlc reject &lt;run&gt; implement --by Name --note "…"</code></td></tr>
        <tr><td>Answer a question / change the requirement</td><td><code>./sdlc clarify &lt;run&gt; AMB-1="…"</code> · <code>./sdlc amend &lt;run&gt; --append "…"</code></td></tr>
        <tr><td>Inspect</td><td><code>./sdlc status &lt;run&gt;</code> · <code>lineage</code> · <code>audit --verify-only</code> · <code>metrics</code></td></tr>
        <tr><td>Live mode (Claude, OpenAI, Gemini or GitHub Copilot)</td><td>Enter the key in the console, or <code>export ANTHROPIC_API_KEY / OPENAI_API_KEY / GEMINI_API_KEY</code> before <code>./sdlc serve</code>. Copilot: install the Copilot CLI and sign in. CLI: <code>run … --mode claude | openai | gemini | copilot[:model]</code></td></tr>
      </table>
      <p class="muted small">Full details: <code>docs/USER_GUIDE.html</code> in the project.</p>
    </section>
  `,
  styles: [`
    .os { display: inline-flex; border: 1px solid var(--line); border-radius: 10px; overflow: hidden; margin: 8px 0 16px; }
    .os button { border: 0; border-radius: 0; padding: 8px 16px; background: var(--card); }
    .os button.on { background: var(--accent); color: #fff; }
    .stepper { display: grid; grid-template-columns: 290px 1fr; gap: 16px; align-items: start; }
    .rail { list-style: none; margin: 0; padding: 0; }
    .rail li { display: flex; gap: 10px; align-items: center; padding: 10px 12px; border-radius: 10px; cursor: pointer; color: var(--muted); }
    .rail li span { width: 28px; height: 28px; border-radius: 50%; border: 2px solid var(--line); display: flex; align-items: center; justify-content: center; font-weight: 700; flex: none; }
    .rail li.on { background: var(--card); color: var(--fg); font-weight: 600; box-shadow: 0 0 0 1px var(--line); }
    .rail li.on span { border-color: var(--accent); background: var(--accent); color: #fff; }
    .rail li.done span { border-color: var(--ok); color: var(--ok); }
    .body h2 { margin: 0 0 8px; }
    .eyebrow { text-transform: uppercase; letter-spacing: .1em; font-size: 12px; color: var(--accent); font-weight: 700; margin: 0; }
    .cmd { position: relative; } .cmd pre { padding-right: 80px; }
    .cmd button { position: absolute; top: 8px; right: 8px; font-size: 12px; padding: 4px 10px; }
    .notes li { margin: 4px 0; }
    .nav { display: flex; justify-content: space-between; margin-top: 18px; }
    h4 { margin: 14px 0 4px; font-size: 13px; text-transform: uppercase; letter-spacing: .05em; color: var(--muted); }
    @media (max-width: 900px) { .stepper { grid-template-columns: 1fr; } }
  `],
})
export class Setup {
  readonly oses = ['macOS', 'Windows', 'Linux'] as const;
  readonly os = signal<'macOS' | 'Windows' | 'Linux'>('macOS');
  readonly i = signal(0);
  readonly copied = signal<number | null>(null);

  readonly steps = () => {
    const o = this.os();
    const java: Step = o === 'macOS'
      ? { title: 'Install Java 21 and git', why: 'The orchestrator and the generated services are Java 17+ applications; git provides checkpoints and rollback. Homebrew is the simplest installer on a Mac.',
          cmds: ['/bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"', 'brew install --cask temurin@21\nbrew install git'],
          notes: ['Skip Homebrew if "brew --version" already works.', 'Alternative: the .pkg installer from adoptium.net (aarch64 for Apple silicon, x64 for Intel).'] }
      : o === 'Windows'
      ? { title: 'Install Java 21 and git', why: 'The scripts are bash scripts, so on Windows use WSL (Ubuntu) or Git Bash.',
          cmds: ['wsl --install', 'winget install EclipseAdoptium.Temurin.21.JDK\nwinget install Git.Git'],
          notes: ['With WSL, follow the Linux tab inside the Ubuntu terminal instead.'] }
      : { title: 'Install Java 21 and git', why: 'The orchestrator and the generated services are Java 17+ applications; git provides checkpoints and rollback.',
          cmds: ['sudo apt update && sudo apt install -y openjdk-21-jdk git curl'], notes: ['Fedora/RHEL: sudo dnf install -y java-21-openjdk-devel git curl'] };
    return [
      { title: 'Open a terminal', why: 'Everything is driven from the command line; the web console is started from there too.',
        cmds: [o === 'macOS' ? 'Press ⌘ Space, type "Terminal", press Enter' : o === 'Windows' ? 'Start menu → "Ubuntu" (WSL) or "Git Bash"' : 'Open your terminal application'] },
      { title: 'Check what is installed', why: 'You need Java 17 or newer (21 recommended) and git. Maven is not needed: the project includes a wrapper that downloads it.',
        cmds: ['java -version\ngit --version'], expect: 'openjdk version "21.0.x" …\ngit version 2.x', notes: ['If Java is missing or older than 17, do the next step; otherwise skip it.'] },
      java,
      { title: 'Go to the project', why: 'All commands run from the project folder (the one with pom.xml, sdlc and demo.sh).',
        cmds: ['cd ~/learning/learn_AI/schwab-agentic-sdlc\nchmod +x sdlc demo.sh mvnw'], notes: ['Once it is on GitHub: git clone <repo-url> && cd schwab-agentic-sdlc'] },
      { title: 'Build and run the tests', why: 'Proves the orchestrator works on your machine. The first run downloads Maven and libraries (needs internet, 2–5 minutes).',
        cmds: ['./mvnw test', './mvnw -q package -DskipTests'], expect: 'Tests run: 20, Failures: 0, Errors: 0, Skipped: 0\nBUILD SUCCESS' },
      { title: 'Run the terminal demo (optional)', why: 'Runs all three scenarios end to end with every human checkpoint, in about a minute.',
        cmds: ['./demo.sh'], expect: 'runs: 3 · completed: 3 (100%) · retries: 1 · rollbacks: 1 · feedback loops: 1 · re-plans: 1\naudit chain: intact' },
      { title: 'Start the web console', why: 'Starts the REST API and this UI on your machine. Leave the terminal open while you present.',
        cmds: ['./sdlc serve'], expect: 'Agentic SDLC console: http://localhost:8090/', notes: ['Open http://localhost:8090 in Chrome, Safari or Edge.', 'Use --port 9000 if 8090 is taken.', 'Without the backend, the console still replays the recorded runs.'] },
      { title: 'Optional: live mode with an AI provider', why: 'Agents call a real model (Anthropic Claude, OpenAI GPT, Google Gemini or GitHub Copilot) instead of replaying reference outputs. Runs take 30–60 minutes and use API credits, so recorded runs are better for a short meeting.',
        cmds: ["# either enter the key in the console, or before starting it:\nexport ANTHROPIC_API_KEY='…'   # or OPENAI_API_KEY / GEMINI_API_KEY\n# GitHub Copilot: npm install -g @github/copilot, then run copilot and /login\n./sdlc serve"], notes: ['In the console: Live pipeline → Run it live → Agents run on → pick a provider, choose a model, paste the API key.', 'A key entered in the console is held in memory only and cleared when the console stops.', 'Never put a key in a file inside the repository.'] },
    ] as Step[];
  };

  copy(text: string, idx: number) {
    navigator.clipboard?.writeText(text).then(() => {
      this.copied.set(idx);
      setTimeout(() => this.copied.set(null), 1200);
    });
  }
}
