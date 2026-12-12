import { Routes } from '@angular/router';
import { Home } from './pages/home';
import { Setup } from './pages/setup';
import { Agents } from './pages/agents';
import { Pipeline } from './pages/pipeline';
import { Results } from './pages/results';

export const routes: Routes = [
  { path: '', component: Home, title: 'Agentic SDLC · Overview' },
  { path: 'setup', component: Setup, title: 'Agentic SDLC · Build and run' },
  { path: 'agents', component: Agents, title: 'Agentic SDLC · Agents' },
  { path: 'pipeline', component: Pipeline, title: 'Agentic SDLC · Live pipeline' },
  { path: 'results', component: Results, title: 'Agentic SDLC · Results' },
  { path: '**', redirectTo: '' },
];
