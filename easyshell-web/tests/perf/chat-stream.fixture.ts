import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { readdir, readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import type { ServerResponse } from 'node:http';
import { extname, resolve, sep } from 'node:path';
import { performance } from 'node:perf_hooks';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import type { BrowserContext } from '@playwright/test';
import type { RecoverableChatRun } from '../../src/api/ai';
import { buildFixture, cadenceMs, prompt, runId, sessionId } from './chat-stream.scenarios';
import type { Frame, Scenario } from './chat-stream.scenarios';

const chat = '/api/v1/ai/chat';
const sessionPath = `${chat}/sessions/${sessionId}`;
const runPath = `${chat}/runs/${runId}`;
export const eventsPath = `${runPath}/events`;
export const chatUrl = `/ai/chat?session=${sessionId}`;
const dist = process.env.CHAT_PERF_DIST_DIR
  ? resolve(process.env.CHAT_PERF_DIST_DIR)
  : fileURLToPath(new URL('../../dist', import.meta.url));
const mime: Record<string, string> = {
  '.html': 'text/html; charset=utf-8', '.js': 'application/javascript', '.css': 'text/css',
  '.svg': 'image/svg+xml', '.ico': 'image/x-icon', '.png': 'image/png', '.woff2': 'font/woff2',
};

function latch() {
  let release!: () => void;
  const promise = new Promise<void>(resolve => { release = resolve; });
  return { promise, release };
}

async function hashDist(html: Buffer) {
  const hash = createHash('sha256');
  const files = (await readdir(dist, { recursive: true, withFileTypes: true }))
    .filter(entry => entry.isFile())
    .map(entry => resolve(entry.parentPath, entry.name).slice(dist.length + 1)).sort();
  for (const file of files) {
    const bytes = file === 'index.html' ? html : await readFile(resolve(dist, file));
    // Path and fixed-length file digest identify files independently of metadata and enumeration order.
    hash.update(file).update('\0').update(createHash('sha256').update(bytes).digest());
  }
  return hash.digest('hex');
}

interface CorrectnessOptions {
  theme?: 'light' | 'dark';
  build?: typeof buildFixture;
  reconnectAtCheckpoint?: boolean;
  beforeSubmitReply?: () => Promise<void>;
  beforeFrame?: (frame: Frame) => Promise<void>;
  interruptSubmission?: boolean;
  beforeStopReply?: () => Promise<void>;
}

export async function startChatFixture(context: BrowserContext, scenario: Scenario, options?: CorrectnessOptions) {
  const html = await readFile(resolve(dist, 'index.html')).catch((cause: unknown) => {
    throw new Error('Chat perf requires an existing production easyshell-web/dist/index.html (npm run build).', { cause });
  });
  const buildIdentity = {
    sourceBuildSha: process.env.CHAT_PERF_BUILD_SHA ?? null,
    productionIndexSha256: createHash('sha256').update(html).digest('hex'),
    productionDistSha256: await hashDist(html),
  };
  const fixture = (options?.build ?? buildFixture)(scenario);
  const written: { sequence: number; type: string; contentIndex?: number; atMs: number; backpressured: boolean }[] = [];
  const connections: Array<{ after: string | null; accept?: string }> = [];
  const unexpected: string[] = [];
  const runReads: Array<{ latestSequence: number; finalized: boolean; assistantMessageId?: number | null }> = [];
  const recoveryReads: Array<{
    beforeEof: boolean; latestSequence: number | null; contentBytes: number; contentEvents: number; persistedAnswer: boolean;
  }> = [];
  const persistedMessageReads: number[][] = [];
  const requestPaths: string[] = [];
  const stage = latch();
  const finish = latch();
  let submissions = 0;
  let finalized = false;
  let interrupted = false;
  let cancelled = false;
  let content = '';
  let eofAtMs: number | null = null;
  let finishedAtMs: number | null = null;
  let streamProblem: string | undefined;
  const session = { id: sessionId, title: 'Synthetic chat benchmark', workspaceClusterId: null, parentSessionId: null };
  const abort = new AbortController();
  const historyNow = () => !submissions ? fixture.history : [...fixture.history, fixture.userMessage,
    ...(finalized ? [fixture.assistantMessage] : [])];
  const historyPage = (beforeId?: string | null) => {
    const history = historyNow();
    const end = beforeId ? history.findIndex(row => row.id === Number(beforeId)) : history.length;
    if (end < 0) throw new Error('Invalid history cursor');
    const items = history.slice(Math.max(0, end - 50), end);
    return { items, revision: 0, hasMore: end > 50, nextBeforeId: end > 50 ? items[0].id : null };
  };
  const statusNow = () => cancelled ? 'CANCELLED' : interrupted ? 'INTERRUPTED' : finalized ? 'COMPLETED' : submissions ? 'RUNNING' : 'IDLE';
  const isTerminal = () => finalized || interrupted || cancelled;
  const run = (): RecoverableChatRun => {
    const events = fixture.frames.slice(Math.max(0, written.length - 512), written.length);
    const status = statusNow();
    return {
      runId, sessionId, status: status === 'IDLE' ? 'RUNNING' : status,
      finalized: isTerminal(),
      assistantMessageId: finalized ? fixture.assistantMessage.id : null,
      oldestSequence: events[0]?.sequence ?? 1, latestSequence: written.length, content,
      contentTruncated: false, recoveryScope: 'PERSISTENT',
      events: events.map(({ sequence, event }) => ({ sequence, event })),
      ...(written.length > 512 ? { presentationEvents: fixture.frames.slice(0, written.length)
        .filter(({ event }) => event.type === 'TOOL_CALL' || event.type === 'TOOL_RESULT' || event.type === 'ITERATION_START')
        .map(({ event }) => event) } : {}),
    };
  };

  async function serveStream(response: ServerResponse) {
    const timer = new AbortController();
    const signal = AbortSignal.any([abort.signal, timer.signal]);
    const clockStart = performance.now();
    const now = () => performance.now() - clockStart;
    const onAbort = () => response.destroy();
    abort.signal.addEventListener('abort', onAbort, { once: true });
    response.once('close', () => {
      if (!response.writableFinished && !abort.signal.aborted) streamProblem = 'SSE closed before normal EOF';
      timer.abort();
      abort.signal.removeEventListener('abort', onAbort);
    });
    response.once('finish', () => { finishedAtMs = now(); });
    response.socket?.setNoDelay(true);
    response.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache, no-transform',
      'X-Accel-Buffering': 'no',
    });
    response.flushHeaders();
    const write = ({ sequence, event, contentIndex }: Frame) => {
      const atMs = now();
      const backpressured = !response.write(`id: ${sequence}\ndata: ${JSON.stringify(event)}\n\n`);
      written.push({ sequence, type: event.type, contentIndex, atMs, backpressured });
      if (event.type === 'CONTENT') content += event.content;
    };
    try {
      const terminal = fixture.frames.at(-1)!;
      if (options?.beforeFrame) await options.beforeFrame(fixture.frames[0]);
      signal.throwIfAborted();
      write(fixture.frames[0]); // Control only; neither heartbeat nor ITERATION_START is a text update.
      if (scenario.firstContentDelayMs) await delay(scenario.firstContentDelayMs, undefined, { signal });
      for (let i = 1; i < fixture.frames.length - 1; i++) {
        const frame = fixture.frames[i];
        if (options?.beforeFrame) await options.beforeFrame(frame);
        signal.throwIfAborted();
        write(frame);
        if (!frame.contentIndex) continue;
        if ('checkpoint' in scenario && frame.contentIndex === scenario.checkpoint) await stage.promise;
        if (frame.contentIndex < scenario.contentFrames) await delay(cadenceMs, undefined, { signal });
      }
      // Keep HTTP open until the test sees the entire live reply. No snapshot can supply that text.
      await finish.promise;
      signal.throwIfAborted();
      write(terminal);
      finalized = true; // Publish the matching recovery snapshot and history before closing HTTP.
      eofAtMs = now();
      response.end();
    } catch (error) {
      if (!signal.aborted) {
        streamProblem = String(error);
        response.destroy();
      }
    }
  }

  const server = createServer((request, response) => {
    void (async () => {
      const url = new URL(request.url ?? '/', 'http://127.0.0.1');
      if (request.method === 'GET' && url.pathname === eventsPath) {
        const after = url.searchParams.get('after');
        // A transport retry that reaches the server after a successful stop has no live body.
        if (cancelled && request.headers.accept === 'text/event-stream') {
          response.writeHead(204).end();
          return;
        }
        connections.push({ after, accept: request.headers.accept });
        if (submissions === 1 && connections.length === 1 && url.search === '?after=0'
          && request.headers.accept === 'text/event-stream') return serveStream(response);
        if (options?.reconnectAtCheckpoint && connections.length === 2 && submissions === 1 && !isTerminal()
          && request.headers.accept === 'text/event-stream' && 'checkpoint' in scenario
          && written.at(-1)?.contentIndex === scenario.checkpoint && after === String(written.length)) {
          // A reload resumed the same run while its producer was paused.
          response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
          response.write(': heartbeat\n\n');
          return;
        }
      }
      if (url.pathname === '/api' || url.pathname.startsWith('/api/') || request.method !== 'GET') {
        unexpected.push(`unhandled HTTP ${request.method} ${url.pathname}`);
        response.writeHead(404).end();
        return;
      }
      if (url.pathname === '/' || url.pathname === '/ai/chat') {
        response.writeHead(200, { 'Content-Type': mime['.html'] }).end(html);
        return;
      }
      const filename = resolve(dist, `.${decodeURIComponent(url.pathname)}`);
      if (!filename.startsWith(`${resolve(dist)}${sep}`)) {
        response.writeHead(404).end();
        return;
      }
      const data = await readFile(filename).catch(() => undefined);
      if (!data) {
        response.writeHead(404).end();
        return;
      }
      response.writeHead(200, { 'Content-Type': mime[extname(filename)] ?? 'application/octet-stream' }).end(data);
    })().catch(() => { response.writeHead(500).end(); });
  });
  server.on('upgrade', (_request, socket) => socket.destroy());
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const addr = server.address();
  if (!addr || typeof addr === 'string') throw new Error('Expected loopback TCP fixture port');
  const origin = `http://127.0.0.1:${addr.port}`;
  const close = async () => {
    abort.abort();
    stage.release();
    finish.release();
    const closed = new Promise<void>((resolveClose, reject) => server.close(error => error ? reject(error) : resolveClose()));
    server.closeAllConnections();
    await closed;
  };
  const settings = {
    defaultAgentKey: 'expert', legacyExecutionIntegrated: true, legacyRoleMapping: {},
    slots: [{ key: 'expert', displayName: 'Synthetic assistant', systemPrompt: '', modelProvider: null,
      modelName: null, canBePrimary: true, canBeSubagent: true }],
  };
  const emptyPage = { content: [], totalPages: 0, totalElements: 0, size: 0, number: 0 };
  const emptyUsage = {
    recordedCalls: 0, calls: 0, unknownCalls: 0, unknownUsageCalls: 0, pendingCalls: 0, notSentCalls: 0,
    inputTokens: 0, outputTokens: 0, knownInputTokens: 0, knownOutputTokens: 0, complete: true,
  };
  const readMocks: Record<string, unknown> = {
    '/api/v1/setup/status': { initialized: true },
    '/api/v1/auth/me': { id: 1, username: 'chat-perf' },
    '/api/v1/system/version': { version: 'synthetic', agentVersion: 'synthetic' },
    '/api/v1/system/server-info': null,
    '/api/agents/defaults': settings,
    '/api/agents/available-providers': [],
    '/api/v1/ai/config': { defaultProvider: 'openai', providers: {} },
    '/api/v1/ai/config/readiness': { aiEnabled: true, chatReady: true },
    '/api/v1/ai/auto-approve': { mode: 'OFF', levels: [], version: 0 },
    '/api/v1/ai/config/models': [],
    '/api/v1/ai/providers/chat-catalog': { legacyDiscovery: false, groups: [] },
    '/api/v1/cluster/chat-targets': [],
    '/api/v1/host/list': [],
    '/api/v1/task/page': emptyPage,
    '/api/v1/workflow/runs': emptyPage,
    '/api/v1/workflow/approvals/pending': [],
    [`${chat}/notifications`]: { items: [], unread: 0 },
    [`${chat}/work`]: [],
    [`${chat}/sessions`]: [session],
    [`${chat}/queue`]: [],
    [sessionPath]: { session: { ...session, resourceAgentId: null }, resourceAgent: null },
    [`${sessionPath}/snapshot`]: { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: false },
    [`${sessionPath}/approvals`]: [],
    [`${sessionPath}/approval-history`]: [],
    [`${sessionPath}/evidence`]: { items: [] },
    [`${sessionPath}/shell-invocations`]: [],
    [`${sessionPath}/todos`]: [],
    [`${sessionPath}/turn-stats`]: null,
    [`${sessionPath}/compaction`]: null,
  };
  try {
    await context.addInitScript(theme => {
      sessionStorage.setItem('token', 'synthetic-local-token');
      localStorage.setItem('locale', 'zh-CN');
      localStorage.setItem('easyshell-theme-mode', theme);
    }, options?.theme ?? 'dark');
    await context.routeWebSocket('**/*', socket => socket.close());
    await context.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      const path = url.pathname;
      const method = req.method();
      if (url.origin !== origin) {
        unexpected.push(`blocked external ${method} ${url.origin}`);
        return route.abort();
      }
      if (!path.startsWith('/api/') || (method === 'GET' && path === eventsPath)) return route.fallback();
      requestPaths.push(`${method} ${path}`);
      const ok = (data: unknown) => route.fulfill({ json: { code: 200, message: 'ok', data } });
      if (method === 'POST' && path === `${chat}/runs`) {
        const body = req.postDataJSON() as { sessionId?: string; message?: string };
        if (req.headers()['idempotency-key'] && body?.sessionId === sessionId && body.message === prompt && !submissions) {
          submissions++;
          if (options?.beforeSubmitReply) await options.beforeSubmitReply();
          interrupted = options?.interruptSubmission === true;
          return ok({ status: 'ASSOCIATED', retryable: false, sessionId, runId, run: run() });
        }
      }
      if (method === 'POST' && path === `${runPath}/stop` && options?.beforeStopReply && submissions === 1 && !isTerminal()) {
        await options.beforeStopReply();
        cancelled = true;
        return ok(null);
      }
      if (method === 'GET') {
        if (path === '/api/ai/usage') return ok({
          from: url.searchParams.get('from'), to: url.searchParams.get('to'), groupBy: url.searchParams.get('groupBy'),
          timezone: 'Asia/Shanghai', coverage: 'FULL', historicalChatCovered: false, legacyChatCovered: false,
          chatCoverage: 'NONE', firstRecordedChatAt: null, totals: emptyUsage, own: emptyUsage, descendants: null,
          descendantSessionCount: 0, includeDescendants: false, items: [], page: 0, size: 0, totalGroups: 0,
        });
        if (path === `${sessionPath}/recovery`) {
          const snapshot = submissions ? run() : null;
          const { items: messages, revision, hasMore, nextBeforeId } = historyPage();
          // Initial seeded history (and the new user turn) are allowed; track only alternate sources of the live reply.
          recoveryReads.push({
            beforeEof: eofAtMs === null, latestSequence: snapshot?.latestSequence ?? null,
            contentBytes: Buffer.byteLength(snapshot?.content ?? ''),
            contentEvents: [...(snapshot?.events.map(item => item.event) ?? []), ...(snapshot?.presentationEvents ?? [])]
              .filter(event => event.type === 'CONTENT' && event.content).length,
            persistedAnswer: messages.some(message => message.id === fixture.assistantMessage.id),
          });
          return ok({ sessionId, recoveryScope: 'PERSISTENT', messages, run: snapshot, revision, hasMoreMessages: hasMore,
            nextBeforeId, responseSource: finalized ? 'MESSAGE' : snapshot ? 'RUN' : 'NONE',
            assistantMessageId: snapshot?.assistantMessageId });
        }
        if (path === `${sessionPath}/messages/page`) {
          const page = historyPage(url.searchParams.get('beforeId'));
          if (finalized) persistedMessageReads.push(page.items.map(message => message.id));
          return ok(page);
        }
        if (path === `${chat}/context/${sessionId}`) {
          const { items, revision, hasMore, nextBeforeId } = historyPage();
          return ok({ sessionId, revision, hasMore, nextBeforeId, branchSourceSessionId: null, branchFromMessageId: null,
            branchBoundary: null, canRestore: false, activeMessages: items, revertedMessages: [], externalOperationsReverted: false });
        }
        if (path === runPath && submissions) {
          const snapshot = run();
          runReads.push({ latestSequence: snapshot.latestSequence, finalized: !!snapshot.finalized, assistantMessageId: snapshot.assistantMessageId });
          return ok(snapshot);
        }
        if (path === '/api/v1/ai/workspace/status') {
          const runStatus = statusNow();
          return ok({ serverTime: '2025-01-02T04:00:00Z', sessions: [{ sessionId,
            parentSessionId: null, workspaceClusterId: null, runId: submissions ? runId : null,
            runStatus, finalized: isTerminal(), statusVersion: written.length, active: runStatus === 'RUNNING',
            activeDescendantCount: 0, aggregateRunStatus: runStatus, startedAtEpochMs: null }] });
        }
        if (Object.hasOwn(readMocks, path)) return ok(readMocks[path]);
      }
      if (method === 'POST' && path === '/api/v1/ws/ticket') return ok({ ticket: 'synthetic-local-ticket' });
      unexpected.push(`${method} ${path}`);
      return route.fulfill({ status: 501, json: { code: 501, message: 'Unhandled chat perf mock' } });
    });
  } catch (error) {
    await close();
    throw error;
  }

  return {
    origin, close, fixture, written, connections, unexpected, runReads, recoveryReads, persistedMessageReads, requestPaths,
    buildIdentity,
    resumeSmoke: stage.release, finishStream: finish.release,
    state: () => ({ submissions, finalized, eofAtMs, finishedAtMs, streamProblem }),
  };
}
