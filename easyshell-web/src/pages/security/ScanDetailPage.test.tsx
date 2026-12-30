import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import request, { clearSession, getSessionEpoch } from '../../api/request';
import type { SecurityScan } from '../../api/security';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import { i18nReady } from '../../i18n';
import ScanDetailPage from './ScanDetailPage';

const workbench = '/security/scans/42';
const evidence = `${workbench}?view=evidence`;
const readScan = `GET /v1${workbench}`;
const readApprovals = 'GET /v1/ai/chat/sessions/session-42/approvals';
const approve = 'POST /v1/ai/auto-approve/confirm';
const stop = `POST /v1${workbench}/stop`;
const legacyKey = 'easyshell-chat-auto-approve:user:1';
const pending = {
  id: 'pending-42', sessionId: 'session-42', name: 'Pending command',
  riskLevel: 'HIGH', approvalStatus: 'pending', canConfirm: true, source: 'ai_auto',
};
const scan: SecurityScan = {
  id: 42, actorUserId: 1, aiSessionId: 'session-42', scanType: 'MANUAL',
  status: 'WAITING', launchState: 'STARTED', canStop: true, waiting: { kind: 'RISK_CONFIRMATION' },
  objective: 'Inspect the web host', aiSummary: 'One risk recorded',
  latestStep: { kind: 'TASK_EVIDENCE', summary: 'Reviewed configuration' },
  coverage: null, requestSnapshot: {}, definitionSnapshot: {},
  targets: [{ agentId: 'web-1', generation: 4, state: 'WAITING', lastTaskId: 'task-42', lastSeenAt: null }],
  findingCount: 1, observationCount: 3, reportState: 'READY', notificationState: null,
  scheduledTaskId: 5, occurrenceId: 'occ-42', createdAt: '2026-11-22T01:00:00',
  startedAt: '2026-11-22T01:01:00', finishedAt: null, version: 1,
};

const originalAdapter = request.defaults.adapter;
beforeAll(async () => {
  await i18nReady;
  vi.stubGlobal('matchMedia', () => ({
    matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }));
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  return () => { vi.unstubAllGlobals(); };
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  request.defaults.adapter = originalAdapter;
  localStorage.removeItem(legacyKey);
});

function mount(path = evidence, overrides: Record<string, unknown> = {}) {
  localStorage.setItem(legacyKey, JSON.stringify({ enabled: true, levels: ['HIGH'], mode: 'frontend' }));
  const replies: Record<string, unknown> = {
    [readScan]: scan,
    'GET /v1/security/findings': { items: [], total: 0 },
    'GET /v1/security/scans/42/reports': [],
    'GET /v1/ai/auto-approve': { mode: 'FRONTEND', levels: ['HIGH'], version: 12 },
    [readApprovals]: [pending],
    [approve]: null,
    ...overrides,
  };
  // Record all requests, including chat reads and writes from nested components.
  const requests: string[] = [];
  const decisions: unknown[] = [];
  request.defaults.adapter = async config => {
    const key = `${config.method?.toUpperCase()} ${config.url}`;
    requests.push(key);
    if (key === approve) decisions.push(JSON.parse(config.data));
    const data = await replies[key];
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, message: '', data } };
  };
  const router = createMemoryRouter([{ path: '/security/scans/:scanId', element: <ScanDetailPage /> }], {
    initialEntries: [path],
  });
  render(
    <VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <RouterProvider router={router} />
    </VerifiedSessionContext.Provider>,
  );
  return { requests, replies, router, decisions };
}

describe('security scan evidence', () => {
  it.each([workbench, evidence])('renders report sections and literal command output without loading external images on %s', async path => {
    const aiSummary = 'Evidence/scope:\n- Ran `df -P /`:\n  Filesystem Used\n  /dev/root 89%\n\nResult: **Verified**\n\n![remote](https://example.org/pixel)';
    mount(path, { [readScan]: { ...scan, aiSummary } });
    expect(await screen.findByRole('heading', { name: 'Evidence/scope:' })).toBeTruthy();
    expect(screen.getByText('df -P /', { selector: 'code' })).toBeTruthy();
    expect(document.querySelector('.security-investigation-summary pre code')?.textContent).toBe('Filesystem Used\n/dev/root 89%\n');
    expect(screen.getByText('Verified', { selector: 'strong' })).toBeTruthy();
    expect(document.querySelector('.security-investigation-summary img')).toBeNull();
  });

  it('shows local expiry and status without interpreting the task name as a result', async () => {
    const expiresAt = '2026-11-22T01:02:03+08:00';
    const local = new Date(expiresAt);
    const pad = (n: number) => String(n).padStart(2, '0');
    const time = `${local.getFullYear()}-${pad(local.getMonth() + 1)}-${pad(local.getDate())} ${pad(local.getHours())}:${pad(local.getMinutes())}:03`;
    mount(evidence, { [readScan]: { ...scan, waiting: { kind: 'REPEATED_CALL', expiresAt },
      latestStep: { kind: 'HOST_TASK', summary: 'Success', status: 4 } } });
    expect(await screen.findByText(`Waiting for confirmation to repeat a tool call · Expires at ${time}`)).toBeTruthy();
    expect(screen.getByText('Host task: Success · Failed')).toBeTruthy();
  });

  it('shows the AI record and omits invalid expiry without dropping the wait reason', async () => {
    mount(evidence, { [readScan]: { ...scan, waiting: { kind: 'QUESTION', expiresAt: 'invalid' },
      latestStep: { kind: 'AI_RECORD', summary: 'Manual review', status: null } } });
    expect(await screen.findByText('Waiting for an answer to the investigation question')).toBeTruthy();
    expect(screen.getByText('AI record: Manual review')).toBeTruthy();
  });

  it('keeps an unbound submission out of chat, approval and launch controls', async () => {
    const { requests } = mount(workbench, {
      [readScan]: { ...scan, launchState: 'UNKNOWN', status: 'PENDING', canStart: true, canStop: true, aiRunId: null },
    });
    await screen.findByText('Inspect the web host');
    expect(screen.queryByTestId('security-scan-start-btn')).toBeNull();
    expect(screen.queryByTestId('security-scan-stop-btn')).toBeNull();
    expect(screen.queryByTestId('security-scan-auto-approve')).toBeNull();
    expect(requests.filter(method => method.includes('/v1/ai/') || method.startsWith('POST'))).toEqual([]);
  });

  it('only retries the exact failed run on an explicit owner action', async () => {
    const resume = `POST /v1${workbench}/resume`;
    const { requests } = mount(workbench, {
      [readScan]: { ...scan, status: 'FAILED', canStop: false, canResume: true, aiRunId: 'failed-42', scheduledTaskId: null },
      [readApprovals]: [],
      [resume]: { ...scan, status: 'RUNNING', aiRunId: 'retry-42' },
    });
    const post = vi.spyOn(request, 'post');
    try {
      const button = await screen.findByRole('button', { name: 'Retry investigation' });
      expect(requests.filter(method => method.startsWith('POST'))).toEqual([]);
      fireEvent.click(button);
      await screen.findByTestId('security-scan-stop-btn');
      expect(post).toHaveBeenCalledWith('/v1/security/scans/42/resume', { expectedRunId: 'failed-42' });
      expect(requests.filter(method => method.startsWith('POST'))).toEqual([resume]);
      expect(screen.queryByRole('button', { name: 'Retry investigation' })).toBeNull();
    } finally {
      post.mockRestore();
    }
  });

  it('only reads the scan, including while idle, inspecting targets and refreshing a completed record', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const { requests, replies } = mount();
    expect(await screen.findByText('Read-only evidence')).toBeTruthy();
    expect(screen.getByText('Waiting for confirmation of command risks')).toBeTruthy();
    expect(screen.getByText('One risk recorded')).toBeTruthy();
    expect(screen.getByText('Task evidence: Reviewed configuration')).toBeTruthy();
    expect(screen.getByText('Generated')).toBeTruthy();
    const refresh = screen.getByRole('button', { name: /Refresh/ });
    const details = screen.getByRole('button', { name: /Technical details/ });
    expect(screen.getAllByRole('button')).toEqual([refresh, details]);
    fireEvent.click(details);
    expect(screen.getByText(/task-42/)).toBeTruthy();
    await act(async () => { await vi.advanceTimersByTimeAsync(16000); });
    expect(requests).toEqual([readScan]);

    replies[readScan] = { ...scan, status: 'COMPLETED', canStop: false, aiSummary: 'Final summary' };
    fireEvent.click(refresh);
    expect(await screen.findByText('Final summary')).toBeTruthy();
    expect(screen.queryByTestId('security-report-generate')).toBeNull();
    expect(screen.queryByTestId('security-finding-filters')).toBeNull();
    expect(screen.queryByText('Edit history')).toBeNull();
    expect(requests).toEqual([readScan, readScan]);
  });

  it('applies the actor’s policy only after following the described link to the ordinary workbench', async () => {
    const { requests, router, decisions } = mount();
    const link = await screen.findByRole('link', {
      name: 'Open investigation controls', description: /automatically approve pending commands/,
    });
    expect(link.getAttribute('href')).toBe(workbench);
    link.focus();
    expect(document.activeElement).toBe(link);
    expect(router.state.location.search).toBe('?view=evidence');
    expect(requests).toEqual([readScan]);

    fireEvent.click(link);
    await waitFor(() => expect(requests).toContain(approve));
    expect(router.state.location.search).toBe('');
    expect(screen.getByTestId('security-scan-stop-btn')).toBeTruthy();
    expect(screen.getByTestId('security-scan-auto-approve')).toBeTruthy();
    expect(requests.filter(method => method.startsWith('POST'))).toEqual([approve]);
    expect(decisions).toEqual([{ sessionId: 'session-42', taskId: 'pending-42', version: 12 }]);
  });

  it.each([
    { mode: 'OFF', levels: [], version: 12 },
    { mode: 'FRONTEND', levels: ['HIGH'] },
    { mode: 'BACKEND', levels: ['HIGH'], version: 12 },
  ])('keeps pending requests manual on the page for $mode despite legacy browser consent', async policy => {
    const { requests } = mount(workbench, { 'GET /v1/ai/auto-approve': policy });
    expect(await screen.findByText('Pending command')).toBeTruthy();
    expect(requests.filter(method => method.startsWith('POST'))).toEqual([]);
  });

  it.each([
    { sessionId: 'child' }, { source: 'security_script' }, { source: 'ai_ops' }, { source: 'ai_ops_collector' },
    { expiresAt: '2020-01-01T00:00:00Z' }, { confirmationStatus: 'invalid' }, { dispatchedTaskId: 'other' },
  ])('excludes pending tasks outside the active investigation decision: %j', async other => {
    const { requests } = mount(workbench, { [readApprovals]: [{ ...pending, ...other }] });
    await screen.findByText('Pending command');
    await screen.findByTestId('security-scan-auto-approve');
    expect(requests.filter(method => method.startsWith('POST'))).toEqual([]);
  });

  it('waits for fresh scan state on tab return even if the policy and pending command arrived first', async () => {
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    try {
      const { requests, replies } = mount(workbench);
      await screen.findByText('Pending command');
      await screen.findByTestId('security-scan-auto-approve');
      let finish!: (value: SecurityScan) => void;
      replies[readScan] = new Promise(resolve => { finish = resolve; });
      hidden.mockReturnValue(false);
      await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
      expect(requests.filter(method => method === readApprovals)).toHaveLength(2);
      expect(requests.filter(method => method.startsWith('POST'))).toEqual([]);
      await act(async () => { finish({ ...scan, status: 'COMPLETED', canStop: false }); });
      expect(screen.queryByText('Pending command')).toBeNull();
      expect(requests.filter(method => method.startsWith('POST'))).toEqual([]);
    } finally {
      hidden.mockRestore();
    }
  });

  it.each(['poll-first', 'stop-first'])('keeps a stop request authoritative across a delayed read: %s', async order => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    let finishStop!: (value: SecurityScan) => void;
    let finishRead!: (value: SecurityScan) => void;
    const { requests, replies, decisions } = mount(workbench, {
      [readApprovals]: [],
      [stop]: new Promise(resolve => { finishStop = resolve; }),
    });
    await screen.findByTestId('security-scan-auto-approve');
    replies[readScan] = new Promise(resolve => { finishRead = resolve; });
    replies[readApprovals] = [pending];
    const tick = () => act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    await tick();
    expect(requests.filter(key => key === readScan)).toHaveLength(2);
    expect(decisions).toEqual([]);
    fireEvent.click(screen.getByTestId('security-scan-stop-btn'));
    fireEvent.click(await screen.findByText('Confirm stop'));
    await waitFor(() => expect(requests).toContain(stop));
    await tick();
    expect(requests.filter(key => key === readScan)).toHaveLength(2);
    const stale = { ...scan, aiSummary: 'Before cancellation' };
    if (order === 'poll-first') await act(async () => { finishRead(stale); });
    await act(async () => { finishStop({ ...scan, aiSummary: 'Stopping', version: 2 }); });
    if (order === 'stop-first') await act(async () => { finishRead(stale); });
    expect(screen.queryByText('Before cancellation')).toBeNull();
    expect(screen.getByText(/Stop requested;/)).toBeTruthy();
    replies[readScan] = { ...scan, version: 3 };
    await tick();
    expect(screen.getByText(/Stop requested;/)).toBeTruthy();
    expect((screen.getByTestId('security-scan-stop-btn') as HTMLButtonElement).disabled).toBe(true);
    replies[readScan] = { ...scan, status: 'CANCELLED', canStop: false, version: 4 };
    await tick();
    expect(screen.queryByText(/Stop requested;/)).toBeNull();
    expect(screen.queryByTestId('security-scan-stop-btn')).toBeNull();
    expect(decisions).toEqual([]);
    expect(requests.filter(key => key.startsWith('POST'))).toEqual([stop]);
  });

  it('waits for an authoritative read and fresh approvals after a mismatched stop reply', async () => {
    let finish!: (value: SecurityScan) => void;
    const { requests, replies, decisions } = mount(workbench, {
      [readApprovals]: [], [stop]: { ...scan, id: 43, aiSummary: 'Wrong investigation' },
    });
    await screen.findByTestId('security-scan-auto-approve');
    replies[readScan] = new Promise(resolve => { finish = resolve; });
    replies[readApprovals] = [pending];
    fireEvent.click(screen.getByTestId('security-scan-stop-btn'));
    fireEvent.click(await screen.findByText('Confirm stop'));
    await waitFor(() => expect(requests.filter(key => key === readScan)).toHaveLength(2));
    expect(screen.queryByText('Wrong investigation')).toBeNull();
    expect(decisions).toEqual([]);
    await act(async () => { finish({ ...scan, status: 'CANCELLED', canStop: false }); });
    expect(requests.filter(key => key === readApprovals)).toHaveLength(2);
    expect(decisions).toEqual([]);
  });

  it.each(['timeout', 'wrong-scan'])('keeps auto-approval suspended while an ambiguous stop drains: %s', async failure => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const running: SecurityScan = { ...scan, status: 'RUNNING', aiRunId: 'running-42' };
    let settleStop!: () => void;
    let reconcile!: (value: SecurityScan) => void;
    const { requests, replies, decisions } = mount(workbench, {
      [readScan]: running,
      [readApprovals]: [],
      [stop]: new Promise((resolve, reject) => {
        settleStop = () => {
          if (failure === 'timeout') reject(Object.assign(new Error('timeout'), { code: 'ECONNABORTED' }));
          else resolve({ ...running, id: 43, status: 'CANCELLED' });
        };
      }),
    });
    await screen.findByTestId('security-scan-auto-approve');
    replies[readApprovals] = [pending];
    replies[readScan] = new Promise(resolve => { reconcile = resolve; });
    fireEvent.click(screen.getByTestId('security-scan-stop-btn'));
    fireEvent.click(await screen.findByText('Confirm stop'));
    await waitFor(() => expect(requests).toContain(stop));
    await act(async () => { settleStop(); });
    expect(requests.filter(key => key === readScan)).toHaveLength(2);
    await act(async () => { reconcile(running); });
    expect(decisions).toEqual([]);
    expect((screen.getByTestId('security-scan-stop-btn') as HTMLButtonElement).disabled).toBe(false);

    // Neither a later version nor a visibility-triggered policy refresh proves cancellation is over.
    replies[readScan] = { ...running, status: 'WAITING', version: 2, aiSummary: 'Draining' };
    await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    expect(screen.getByText('Draining')).toBeTruthy();
    await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
    expect(requests.filter(key => key === readApprovals)).toHaveLength(1);
    expect(decisions).toEqual([]);

    replies[readScan] = { ...running, status: 'CANCELLED', version: 3, canStop: false };
    await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    expect(screen.queryByTestId('security-scan-stop-btn')).toBeNull();
    expect(requests.filter(key => key === readApprovals)).toHaveLength(2);
    expect(requests.filter(key => key.startsWith('POST'))).toEqual([stop]);
  });

  it.each(['route', 'epoch'])('ignores a late stop response after a change of %s', async change => {
    let finish!: (value: SecurityScan) => void;
    const { router, requests } = mount(workbench, {
      [readApprovals]: [], [stop]: new Promise(resolve => { finish = resolve; }),
      'GET /v1/security/scans/43': { ...scan, id: 43, actorUserId: 2, aiSummary: 'Another scan' },
    });
    fireEvent.click(await screen.findByTestId('security-scan-stop-btn'));
    fireEvent.click(await screen.findByText('Confirm stop'));
    await waitFor(() => expect(requests).toContain(stop));
    await act(async () => {
      if (change === 'epoch') clearSession();
      else await router.navigate('/security/scans/43');
    });
    const before = requests.length;
    await act(async () => { finish({ ...scan, aiSummary: 'Previous account response' }); });
    expect(screen.queryByText('Previous account response')).toBeNull();
    expect(screen.queryByText(/Stop requested;/)).toBeNull();
    expect(screen.queryByTestId('security-scan-stop-btn')).toBeNull();
    expect(requests).toHaveLength(before);
  });

  it.each([2, null])('keeps shared evidence passive for scan actor %s', async actorUserId => {
    const { requests } = mount(`${workbench}?view=other&view=evidence`, {
      [readScan]: { ...scan, actorUserId, canStart: true, canStop: false },
    });
    expect(await screen.findByText('One risk recorded')).toBeTruthy();
    expect(screen.queryByRole('link')).toBeNull();
    expect(screen.queryByTestId('security-scan-start-btn')).toBeNull();
    expect(requests).toEqual([readScan]);
  });

  it('revokes the controls link when the verified session expires', async () => {
    mount();
    await screen.findByRole('link');
    await act(async () => { clearSession(); });
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('drops a pending workbench approval when only the query changes', async () => {
    let release!: (value: typeof pending[]) => void;
    const { router, requests } = mount(workbench, {
      [readApprovals]: new Promise(resolve => { release = resolve; }),
    });
    await screen.findByTestId('security-scan-auto-approve');
    expect(requests).toContain(readApprovals);
    const before = requests.length;
    await act(async () => { await router.navigate(evidence); });
    expect(await screen.findByText('Read-only evidence')).toBeTruthy();
    await act(async () => { release([pending]); });
    expect(screen.queryByText('Pending command')).toBeNull();
    expect(requests.slice(before)).toEqual([readScan]);
  });

  it('does not restart workbench requests when a prior decision settles after navigating to evidence', async () => {
    let release!: () => void;
    const { router, requests } = mount(workbench, {
      [approve]: new Promise<void>(resolve => { release = resolve; }),
      'GET /v1/security/scans/43': { ...scan, id: 43, aiSessionId: 'session-43' },
    });
    await waitFor(() => expect(requests).toContain(approve));
    const before = requests.length;
    await act(async () => { await router.navigate('/security/scans/43?view=evidence'); });
    expect((await screen.findByRole('link')).getAttribute('href')).toBe('/security/scans/43');
    await act(async () => { release(); });
    expect(requests.slice(before)).toEqual(['GET /v1/security/scans/43']);
  });

  it('does not restore the previous actor or summary when an earlier scan resolves late', async () => {
    let release!: (value: SecurityScan) => void;
    const { router, requests } = mount(evidence, {
      [readScan]: new Promise(resolve => { release = resolve; }),
      'GET /v1/security/scans/43': { ...scan, id: 43, actorUserId: 2, aiSummary: 'Shared scan' },
    });
    expect(requests).toEqual([readScan]);
    await act(async () => { await router.navigate('/security/scans/43?view=evidence'); });
    await screen.findByText('Shared scan');
    await act(async () => { release(scan); });
    expect(screen.queryByText('One risk recorded')).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
    expect(requests).toEqual([readScan, 'GET /v1/security/scans/43']);
  });

  it.each([evidence, workbench])('rejects a scan response for the wrong ID at %s', async path => {
    const { requests } = mount(path, { [readScan]: { ...scan, id: 43 } });
    expect(await screen.findByText('Failed to load the scan detail')).toBeTruthy();
    expect(screen.queryByText('One risk recorded')).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
    expect(requests).not.toContain(readApprovals);
    expect(requests).not.toContain(approve);
  });

  it('does not round a large evidence ID into another scan', () => {
    const { requests } = mount('/security/scans/9007199254740993?view=evidence');
    expect(screen.getByText('Invalid investigation ID')).toBeTruthy();
    expect(requests).toEqual([]);
  });
});
