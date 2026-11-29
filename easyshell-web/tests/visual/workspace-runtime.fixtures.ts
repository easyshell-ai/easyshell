import type { Page } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import type { WorkspaceAgentSettings } from '../../src/api/agent';
import type { ChatRunSnapshot } from '../../src/pages/ai/chat/types';
import { bootstrap } from './helpers';
import { fallbackFor } from './fixtures';

/** Browser contract only: no provider, host, dispatch service or operational side effects. */
export async function mockWorkspaceRuntime(page: Page) {
  await bootstrap(page, 'dark');
  // Vite serves source modules under /src/api/: only intercept actual API paths.
  await page.unroute('**/api/**');
  const requests: Array<{ method: string; path: string; body: unknown; key?: string }> = [];
  const uploads: string[] = [];
  const unexpected: string[] = [];
  const settings: WorkspaceAgentSettings = {
    defaultAgentKey: 'expert', legacyExecutionIntegrated: true, legacyRoleMapping: {},
    slots: ['expert', 'operations', 'security'].map(key => ({
      key: key as 'expert' | 'operations' | 'security',
      displayName: `契约-${key}`, systemPrompt: `mock ${key} responsibility`,
      modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true,
    })),
  };
  const host = { id: 'mock-host', hostname: 'mock-only-host', ip: '192.0.2.10', status: 1 };
  const clusters = [71, 72].map(id => ({ id, name: `契约集群-${id}`, agents: [host] }));
  const sessions = [
    { id: 'parent-contract', title: '契约主会话', workspaceClusterId: 71, parentSessionId: null },
    { id: 'child-contract', title: '契约子任务', workspaceClusterId: 71, parentSessionId: 'parent-contract', agentName: '契约-security' },
    { id: 'other-contract', title: '其他集群会话', workspaceClusterId: 72, parentSessionId: null },
    { id: 'global-contract', title: '全局会话', workspaceClusterId: null, parentSessionId: null },
  ];
  const attachment = {
    id: 'attachment-contract', originalName: 'contract.log', contentType: 'text/plain',
    sizeBytes: 25, parseStatus: 'TEXT_EXTRACTED', extractedText: 'mock attachment evidence',
  };
  const state = { dispatches: 0, created: false, complete: false, stoppedChild: false, workspaceClusterId: 71 as number | null,
    losePostResponse: false, unknown: false, submissionKey: '' };
  const run = (child = false): ChatRunSnapshot => ({
    runId: child ? 'child-run-contract' : state.dispatches > 1 ? `run-contract-${state.dispatches}` : 'run-contract',
    sessionId: child ? 'child-contract' : 'parent-contract',
    status: child && state.stoppedChild ? 'STOPPING' : !child && state.complete ? 'COMPLETED' : 'RUNNING',
    oldestSequence: 1, latestSequence: 1, content: child ? 'mock child provider content' : 'mock provider content',
    contentTruncated: false, recoveryScope: 'PERSISTENT',
    events: [{ sequence: 1, event: { type: 'CONTENT', content: child ? 'mock child provider content' : 'mock provider content' } }],
  });
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const req = route.request();
    const url = new URL(req.url());
    const path = url.pathname;
    const method = req.method();
    let body: unknown = req.postData();
    if (req.headers()['content-type']?.includes('application/json')) body = req.postDataJSON();
    requests.push({ method, path, body, key: req.headers()['idempotency-key'] });
    const ok = (data: unknown) => route.fulfill({ json: { code: 200, message: 'ok', data } });
    if (path === '/api/agents/defaults') return ok(settings);
    if (path === '/api/agents/default-selection' && method === 'PUT') {
      settings.defaultAgentKey = (body as { key: WorkspaceAgentSettings['defaultAgentKey'] }).key;
      return ok(null);
    }
    if (path.startsWith('/api/agents/defaults/') && method === 'PUT') {
      const slot = settings.slots.find(item => item.key === path.split('/').at(-1))!;
      Object.assign(slot, body);
      return ok(slot);
    }
    if (path === '/api/agents/available-providers') return ok([{ key: 'openai', configured: true, model: 'mock-model' }]);
    if (path === '/api/v1/ai/config') return ok({ defaultProvider: 'openai', providers: { openai: { model: 'mock-model', apiKey: '***' } } });
    if (path === '/api/v1/ai/config/models') return ok([{ id: 'mock-model', name: 'Mock model' }]);
    if (path === '/api/v1/host/list') return ok([host]);
    if (path === '/api/v1/cluster/list') return ok(clusters);
    if (/^\/api\/v1\/cluster\/\d+$/.test(path)) return ok(clusters.find(item => item.id === Number(path.split('/').at(-1))));
    if (path === '/api/v1/ai/chat/sessions') return ok(sessions.map(item => item.id === 'parent-contract' ? { ...item, workspaceClusterId: state.workspaceClusterId } : item));
    const workMatch = path.match(/^\/api\/v1\/ai\/chat\/sessions\/([^/]+)\/work$/);
    if (workMatch && method === 'POST') return ok(null);
    const sessionMatch = path.match(/^\/api\/v1\/ai\/chat\/sessions\/([^/]+)(?:\/(recovery|messages))?$/);
    if (sessionMatch && method === 'GET') {
      const session = sessions.find(item => item.id === sessionMatch[1]);
      if (sessionMatch[2] === 'messages') return ok([]);
      if (sessionMatch[2] === 'recovery') return ok({ sessionId: sessionMatch[1], recoveryScope: 'PERSISTENT', messages: [],
        run: sessionMatch[1] === 'child-contract' ? run(true) : state.created && sessionMatch[1] === 'parent-contract' ? run() : null });
      return ok({ session: { ...session, resourceAgentId: null }, resourceAgent: null });
    }
    if (path === '/api/v1/ai/chat/attachments' && method === 'POST') {
      uploads.push(req.postDataBuffer()?.toString('utf8') || '');
      return ok(attachment);
    }
    if (path === '/api/v1/ai/chat/runs' && method === 'POST') {
      const key = req.headers()['idempotency-key'];
      if (!key) return route.fulfill({ status: 400, json: { code: 400, message: 'Idempotency-Key required' } });
      state.submissionKey = key;
      state.dispatches++;
      state.created = true;
      state.complete = false;
      const data = body as { workspaceClusterId?: number | null };
      if ('workspaceClusterId' in data) state.workspaceClusterId = data.workspaceClusterId ?? null;
      if (state.losePostResponse) return route.abort('connectionreset');
      return ok({ status: 'ASSOCIATED', retryable: false, runId: run().runId, sessionId: 'parent-contract', run: { ...run(), content: '', latestSequence: 0, events: [] } });
    }
    if (path === '/api/v1/ai/chat/runs/submission' && method === 'GET') {
      if (req.headers()['idempotency-key'] !== state.submissionKey) return route.fulfill({ status: 404, json: { code: 404, message: 'not found' } });
      return ok(state.unknown ? { status: 'UNKNOWN', retryable: false, runId: null, sessionId: null, run: null }
        : { status: 'ASSOCIATED', retryable: false, runId: run().runId, sessionId: 'parent-contract', run: run() });
    }
    const runMatch = path.match(/^\/api\/v1\/ai\/chat\/runs\/(run-contract(?:-\d+)?|child-run-contract)(?:\/(events|stop))?$/);
    if (runMatch) {
      const child = runMatch[1] === 'child-run-contract';
      if (runMatch[2] === 'stop' && method === 'POST') {
        if (child) state.stoppedChild = true;
        else state.complete = true;
        return ok(null);
      }
      if (method === 'GET' && runMatch[2] === 'events') {
        const snapshot = run(child);
        const after = Number(url.searchParams.get('after') || 0);
        return route.fulfill({ contentType: 'text/event-stream', body: snapshot.events.filter(item => item.sequence > after)
          .map(item => `id: ${item.sequence}\ndata: ${JSON.stringify(item.event)}\n\n`).join('') });
      }
      if (method === 'GET') return ok(run(child));
    }
    if (method !== 'GET') {
      unexpected.push(`${method} ${path}`);
      return route.fulfill({ status: 501, json: { code: 501, message: 'Unexpected mock mutation' } });
    }
    if (path === '/api/v1/setup/status') return ok({ initialized: true });
    try {
      const file = new URL(`../fixtures/api/${path.replace(/^\/api\/v1\//, '')}.json`, import.meta.url);
      return route.fulfill({ json: JSON.parse(await readFile(file, 'utf8')) });
    } catch { return route.fulfill({ json: fallbackFor(path) }); }
  });
  return { requests, uploads, unexpected, settings, state };
}
