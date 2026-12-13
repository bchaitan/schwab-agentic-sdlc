/**
 * Renders a stage artifact as a readable Markdown document.
 * Mirrors dev.agentic.sdlc.report.ArtifactMarkdown on the server, so the console and the ZIP downloads show the same document.
 */

const TITLES: Record<string, string> = {
  requirements: 'Requirements specification', impact_analysis: 'Impact analysis', design: 'Design document',
  plan: 'Implementation plan', implement: 'Code change set', test: 'Test report', security_review: 'Security report',
  docs: 'Documentation change set', release_review: 'Release readiness report',
};

const LANG: Record<string, string> = {
  java: 'java', md: 'markdown', xml: 'xml', yml: 'yaml', yaml: 'yaml', json: 'json', properties: 'properties',
  py: 'python', ts: 'typescript', js: 'javascript', sh: 'bash', sql: 'sql', html: 'html',
};

const isVal = (v: any) => v === null || ['string', 'number', 'boolean'].includes(typeof v);
const str = (v: any) => (v === null || v === undefined ? '' : String(v));
const isLong = (v: any) => typeof v === 'string' && (v.length > 120 || v.includes('\n'));
const oneLine = (s: any) => str(s).trim().replace(/\r/g, '').replace(/\n/g, ' ');
const cell = (s: any) => oneLine(s).replace(/\|/g, '\\|');
const join = (a: any, empty: string) => (Array.isArray(a) && a.length ? a.map(str).join(', ') : empty);
const deeper = (h: string) => (h.trim().length < 6 ? h.trim() + '#' : h.trim()) + ' ';

/** Turns a JSON field name into a heading, e.g. outOfScope → "Out of scope". */
export function label(key: string): string {
  if (key === 'nonFunctional') return 'Non-functional requirements';
  if (key === 'functional') return 'Functional requirements';
  if (key === 'impactedApis') return 'Impacted APIs';
  const s = key.replace(/([a-z0-9])([A-Z])/g, '$1 $2').replace(/_/g, ' ').toLowerCase();
  return s ? s[0].toUpperCase() + s.slice(1) : key;
}

/** Title for a stage's artifact. */
export function artifactTitle(stage: string): string {
  return TITLES[stage] ?? label(stage);
}

/** The artifact as a Markdown document. */
export function artifactToMarkdown(stage: string, a: any, hash?: string | null): string {
  const md: string[] = [`# ${artifactTitle(stage)}\n\n*Stage:* \`${stage}\`${hash ? ` · *content hash:* \`${hash.slice(0, 12)}\`` : ''}\n\n`];
  if (!a || typeof a !== 'object' || Array.isArray(a)) return md.join('') + '```json\n' + JSON.stringify(a, null, 2) + '\n```\n';
  const facts = Object.entries(a).filter(([, v]) => isVal(v) && !isLong(v));
  if (facts.length) md.push('| Field | Value |\n|---|---|\n' + facts.map(([k, v]) => `| ${cell(label(k))} | ${cell(v)} |`).join('\n') + '\n\n');
  for (const [k, v] of Object.entries(a)) if (!(isVal(v) && !isLong(v))) section(md, '## ', k, v);
  return md.join('');
}

function section(md: string[], level: string, key: string, v: any): void {
  md.push(`${level}${label(key)}\n\n`);
  if (isVal(v)) {
    const s = str(v).trim();
    md.push(key.toLowerCase().includes('output') || key === 'diffStat' ? '```\n' + s + '\n```\n\n' : s + '\n\n');
  } else if (Array.isArray(v) && !v.length) {
    md.push('*None.*\n\n');
  } else if (Array.isArray(v) && v.every(isVal)) {
    md.push(v.map((x) => `- ${oneLine(x)}`).join('\n') + '\n\n');
  } else if (Array.isArray(v) && key === 'decisions') {
    v.forEach((d) => decision(md, d));
  } else if (Array.isArray(v) && key === 'files' && v.some((f) => f && 'content' in f)) {
    v.forEach((f) => fileChange(md, f));
  } else if (Array.isArray(v) && key === 'tasks') {
    v.forEach((t) => task(md, t));
  } else if (Array.isArray(v) && v.every(flatObject)) {
    table(md, v);
  } else if (Array.isArray(v)) {
    const sub = deeper(level);
    v.forEach((x, i) => { md.push(`${sub}${label(key)} ${i + 1}\n\n`); object(md, x, deeper(sub)); });
  } else {
    object(md, v, deeper(level));
  }
}

function object(md: string[], o: any, level: string): void {
  if (!o || typeof o !== 'object') { md.push(oneLine(o) + '\n\n'); return; }
  const e = Object.entries(o);
  md.push(e.filter(([, v]) => isVal(v) && !isLong(v)).map(([k, v]) => `- **${label(k)}:** ${oneLine(v)}`).join('\n') + '\n\n');
  for (const [k, v] of e) if (!(isVal(v) && !isLong(v))) section(md, level, k, v);
}

function decision(md: string[], d: any): void {
  md.push(`### ${str(d.id)}: ${oneLine(d.statement)}\n\n`);
  if (str(d.rationale).trim()) md.push(`**Why:** ${str(d.rationale).trim()}\n\n`);
  if (Array.isArray(d.alternatives) && d.alternatives.length) md.push('**Alternatives considered:**\n\n' + d.alternatives.map((x: any) => `- ${oneLine(x)}`).join('\n') + '\n\n');
  const extra = Object.entries(d).filter(([k, v]) => !['id', 'statement', 'rationale', 'alternatives'].includes(k) && isVal(v));
  if (extra.length) md.push(extra.map(([k, v]) => `- **${label(k)}:** ${oneLine(v)}`).join('\n') + '\n\n');
}

function task(md: string[], t: any): void {
  md.push(`### ${str(t.id)}: ${oneLine(t.title)}\n\n`);
  if (str(t.description).trim()) md.push(str(t.description).trim() + '\n\n');
  md.push((t.risk ? `- **Risk:** ${t.risk}\n` : '') + `- **Depends on:** ${join(t.dependsOn, 'none')}\n- **Files:** ${join(t.files, 'none')}\n\n`);
  if (Array.isArray(t.acceptanceCriteria) && t.acceptanceCriteria.length) md.push('**Acceptance criteria:**\n\n' + t.acceptanceCriteria.map((x: any) => `- ${oneLine(x)}`).join('\n') + '\n\n');
  if (Array.isArray(t.provides) && t.provides.length) md.push('**Provides (contract):**\n\n' + t.provides.map((x: any) => '- `' + oneLine(x).replace(/`/g, "'") + '`').join('\n') + '\n\n');
}

function fileChange(md: string[], f: any): void {
  const path = str(f.path);
  md.push(`### \`${path}\` (${str(f.action)})\n\n`);
  const content = str(f.content);
  if (!content) { md.push('*No content (deleted).*\n\n'); return; }
  const fence = content.includes('```') ? '~~~~' : '```';
  const ext = path.toLowerCase().includes('.') ? path.toLowerCase().split('.').pop()! : '';
  md.push(`${fence}${LANG[ext] ?? ''}\n${content}${content.endsWith('\n') ? '' : '\n'}${fence}\n\n`);
}

function flatObject(x: any): boolean {
  return !!x && typeof x === 'object' && !Array.isArray(x) &&
    Object.values(x).every((v) => (isVal(v) && !str(v).includes('\n')) || (Array.isArray(v) && v.every(isVal)));
}

function table(md: string[], rows: any[]): void {
  const cols = [...new Set(rows.flatMap((r) => Object.keys(r)))];
  md.push(`| ${cols.map((c) => cell(label(c))).join(' | ')} |\n|${cols.map(() => '---|').join('')}\n` +
    rows.map((r) => `| ${cols.map((c) => cell(Array.isArray(r[c]) ? join(r[c], '') : r[c])).join(' | ')} |`).join('\n') + '\n\n');
}
