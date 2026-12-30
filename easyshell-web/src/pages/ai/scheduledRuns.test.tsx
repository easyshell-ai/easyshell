import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { message } from 'antd';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router-dom';
import { clearSession, getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import { loadLocale } from '../../i18n/localeResources';
import type { AiScheduleOccurrence, AiScheduledTask } from '../../types';
import AiScheduled from './scheduled';

const http = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('../../api/request', async original => ({ ...await original<typeof import('../../api/request')>(), default: http }));
vi.mock('../../i18n', () => ({ default: { language: 'en-US', t: (key: string) => key } }));
vi.mock('@uiw/react-codemirror', () => ({ default: () => null }));
vi.mock('react-js-cron', () => ({ Cron: () => null }));

const i18n = createInstance();
const script: AiScheduledTask = {
  id: 4, createdBy: 7, definitionVersion: 3, name: 'Disk check', description: '', taskType: 'disk',
  cronExpression: '0 30 1 * * ?', timeZone: 'America/New_York', targetType: 'agent', targetIds: 'h1',
  enabled: true, lastRunAt: null, nextRunAt: null, createdAt: '2026-01-01', updatedAt: '2026-01-01',
  notifyStrategy: null, notifyChannels: null, notifyAiPrompt: null, scriptTemplate: 'sensitive script', aiPrompt: null,
};
const scan = { ...script, id: 8, name: 'Scan', taskType: 'SECURITY_SCAN', scriptTemplate: null };
const base = '/v1/ai/scheduled-tasks';
const ok = (data: unknown) => ({ code: 200, message: '', data });
const occurrence = (state: AiScheduleOccurrence['state'], fields: Partial<AiScheduleOccurrence> = {}): AiScheduleOccurrence => ({
  id: state, scheduledTaskId: script.id, state, slotKey: 'cron:sensitive', definitionVersion: 2,
  scheduledFor: '2026-11-01T05:30:00Z', createdAt: '2026-11-01T05:30:03', ...fields,
});
let tasks: AiScheduledTask[];
let records: AiScheduleOccurrence[];
let compact = false;

beforeAll(async () => {
  await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: await loadLocale('en-US') } } });
  Object.defineProperty(window, 'matchMedia', {
    configurable: true,
    value: (query: string) => ({
      matches: compact && query === '(max-width: 1119px)',
      addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  tasks = [script];
  records = [];
  compact = false;
  http.get.mockImplementation(async (url: string) => {
    if (url === base) return ok(tasks);
    if (url.endsWith('/occurrences')) return ok(records);
    if (url === '/v1/ai/inspect/reports/37') return ok({ id: 37, status: 'running', taskName: script.name,
      taskType: 'disk', executionTaskId: 'exec/9', createdAt: '2026-11-01T06:30:03' });
    return ok([]);
  });
});
afterEach(() => {
  vi.restoreAllMocks();
  cleanup();
  message.destroy();
  sessionStorage.clear();
  vi.resetAllMocks();
});

function visit() {
  return render(<I18nextProvider i18n={i18n}><MemoryRouter>
    <VerifiedSessionContext.Provider value={{ userId: 7, epoch: getSessionEpoch() }}>
      <AiScheduled />
    </VerifiedSessionContext.Provider>
  </MemoryRouter></I18nextProvider>);
}

async function runAction(name = 'Run now') {
  return waitFor(() => {
    const action = screen.getByRole('button', { name });
    expect(action.hasAttribute('disabled')).toBe(false);
    return action;
  });
}

it('distinguishes every script state, both UTC instants in the repeated hour and safe skip reasons', async () => {
  const created = '2026-11-01T05:30:04.123Z';
  records = [
    occurrence('CLAIMED', { createdAtEpochMs: Date.parse(created) }),
    occurrence('WAITING', { scheduledFor: '2026-11-01T06:30:00Z', taskId: 'pending/1' }),
    occurrence('SENT', { reportId: 37, taskId: 'exec/9' }),
    occurrence('UNKNOWN', { error: 'sensitive response data' }),
    occurrence('SKIPPED', { reasonCode: 'MISSED_SLOT', skipReason: 'INVALID_SLOT: sensitive detail' }),
    occurrence('SKIPPED_OVERLAP', { skipReason: 'ACTIVE_OCCURRENCE' }),
    occurrence('FAILED', { reasonCode: 'TARGET_COVERAGE_INCOMPLETE', error: 'EMPTY_SCRIPT' }),
    occurrence('COMPLETED', { slotKey: 'slot:sensitive', scheduledFor: null, definitionVersion: null, taskId: 'old/2' }),
    occurrence('CANCELLED', { slotKey: 'manual:sensitive', reasonCode: 'CONFIRMATION_EXPIRED' }),
  ];
  visit();
  fireEvent.click(await screen.findByRole('button', { name: 'History' }));
  const history = await screen.findByRole('list', { name: 'History' });
  const rows = within(history).getAllByRole('listitem');
  expect(rows.map(row => row.querySelector('.ops-plan-state')?.textContent)).toEqual([
    'Queued', 'Awaiting approval', 'Dispatched', 'Outcome unknown', 'Skipped', 'Skipped due to overlap', 'Failed', 'Completed', 'Cancelled',
  ]);
  expect(history.querySelectorAll('[data-tone="active"]')).toHaveLength(1);
  expect(within(rows[7]).getByText('Completed').getAttribute('data-tone')).toBe('active');
  expect(history.innerHTML).not.toContain('sensitive');
  expect(within(rows[4]).getByText(/scheduled time was missed/)).toBeTruthy();
  expect(within(rows[5]).getByText(/earlier run/)).toBeTruthy();
  expect(within(rows[6]).getByText(/target hosts/i)).toBeTruthy();
  expect(within(rows[8]).getByText('Manual request')).toBeTruthy();
  expect(within(rows[8]).getByText('Confirmation expired')).toBeTruthy();
  const [planned, actual] = rows[0].querySelectorAll('time');
  expect(planned.dateTime).toBe('2026-11-01T05:30:00Z');
  expect(actual.dateTime).toBe(created);
  const repeated = rows[1].querySelector('time')!;
  expect(repeated.dateTime).toBe('2026-11-01T06:30:00Z');
  expect(repeated.textContent).not.toBe(planned.textContent);
  const localHour = String(new Date(planned.dateTime).getHours()).padStart(2, '0');
  expect(planned.textContent).toContain(` ${localHour}:`);
  expect(planned.textContent).toMatch(/UTC[+-]\d\d:\d\d/);
  expect(rows[7].querySelectorAll('time')).toHaveLength(1);
  expect(rows[7].querySelector('time')?.dateTime).toBe('2026-11-01T05:30:03Z');
  expect(within(rows[7]).getByRole('link').getAttribute('href')).toBe('/task?taskId=old%2F2');
  expect(within(rows[1]).getByRole('link', { name: /Review pending confirmations/ }).getAttribute('href')).toBe('/task?taskId=pending%2F1');
  expect(within(rows[2]).getByRole('link').getAttribute('href')).toBe('/task?taskId=exec%2F9');
  expect(http.get.mock.calls.filter(([url]) => url.endsWith('/occurrences'))).toEqual([[`${base}/4/occurrences`, { params: { limit: 30 } }]]);
  expect(http.get.mock.calls.some(([url]) => url.includes('/reports/'))).toBe(false);
  fireEvent.click(within(rows[2]).getByRole('button', { name: 'Execution logs #37' }));
  expect((await screen.findByRole('link', { name: 'Open execution task' })).getAttribute('href')).toBe('/task?taskId=exec%2F9');
});

it('refreshes a compact history in place, replacing the approval link and retaining earlier scan links', async () => {
  compact = true;
  const next = '2026-11-01T06:30:00.000Z';
  tasks = [{ ...script, nextRunAt: '2026-11-01T01:30:00', nextRunAtEpochMs: Date.parse(next) }];
  const historical = occurrence('SKIPPED_OVERLAP', {
    slotKey: 'security:4:1:v1', scanId: 45, skipReason: 'SCAN_OVERLAP (scan 41)',
  });
  records = [occurrence('WAITING', { taskId: 'pending' }), historical];
  visit();
  const open = await screen.findByRole('button', { name: 'History' });
  expect(open.closest('article')?.querySelector('time')?.dateTime).toBe(next);
  fireEvent.click(open);
  const history = await screen.findByRole('list', { name: 'History' });
  expect(within(history).getByRole('link', { name: /Review pending/ })).toBeTruthy();
  records = [occurrence('SENT', { taskId: 'approved' }), historical];
  fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Refresh' }));
  expect((await within(history).findByRole('link', { name: /approved/ })).getAttribute('href')).toBe('/task?taskId=approved');
  expect(within(history).queryByRole('link', { name: /Review pending/ })).toBeNull();
  expect(within(history).getByRole('link', { name: /occupying investigation/ }).getAttribute('href')).toBe('/security/scans/45');
  expect(history.querySelectorAll('a[href^="/security/scans/"]')).toHaveLength(1);
  expect(http.post).not.toHaveBeenCalled();
});

it('keeps old diagnostics inert and shows only a structured inactive count or overlap', async () => {
  const legacy = 'Another scan of this plan is PENDING/RUNNING/WAITING (scan 41)';
  records = [
    occurrence('SKIPPED', { id: 'legacy', slotKey: 'security:4:1:v1', skipReason: legacy }),
    occurrence('SKIPPED', { id: 'inactive', slotKey: 'security:4:2:v1', reasonCode: 'TARGET_NOT_ACTIVE',
      inactiveTargetCount: 2, skipReason: 'TARGET_NOT_ACTIVE: private,private,private' }),
    occurrence('SKIPPED_OVERLAP', { slotKey: 'security:4:3:v1' }),
    occurrence('SKIPPED', { id: 'script', skipReason: 'MISSED_SLOT: private' }),
    occurrence('SKIPPED_OVERLAP', { id: 'wrong-plan', scheduledTaskId: 99, scanId: 98 }),
  ];
  visit();
  fireEvent.click(await screen.findByRole('button', { name: 'History' }));
  const history = await screen.findByRole('list', { name: 'History' });
  expect(within(history).getAllByText('Reason unavailable.')).toHaveLength(2);
  const detail = i18n.t('security.invest.launch.clusterHostCount', { count: 2 });
  expect(within(history).getByText(i18n.t('security.schedUx.reasons.TARGET_NOT_ACTIVE', { detail }))).toBeTruthy();
  expect(within(history).getByText(/previous scan of this schedule/)).toBeTruthy();
  expect(history.innerHTML).not.toMatch(/private|scan 41/);
  expect(within(history).queryByRole('link')).toBeNull();
});

it('blocks duplicate clicks, persists one request through ambiguous retries and rotates after acknowledgement', async () => {
  let loseResponse!: (reason: Error) => void;
  http.post.mockReturnValueOnce(new Promise((_, reject) => { loseResponse = reject; }))
    .mockResolvedValueOnce({ code: 503 }).mockResolvedValue(ok(null));
  const page = visit();
  const run = await runAction();
  fireEvent.click(run);
  fireEvent.click(run);
  expect(http.post).toHaveBeenCalledExactlyOnceWith(`${base}/4/run`, { definitionVersion: 3 }, { headers: {
    'Idempotency-Key': expect.any(String),
  } });
  await act(async () => loseResponse(new Error('sensitive diagnostic')));
  expect(await screen.findByRole('button', { name: 'Retry request' })).toBeTruthy();
  expect(document.body.textContent).not.toContain('sensitive');
  expect(JSON.stringify(sessionStorage)).not.toContain('sensitive');
  page.unmount();
  visit();
  fireEvent.click(await runAction('Retry request'));
  await waitFor(() => expect(http.post).toHaveBeenCalledTimes(2));
  fireEvent.click(await runAction('Retry request'));
  expect(await screen.findByText(/Run request received/)).toBeTruthy();
  expect(screen.queryByText(/running in background/)).toBeNull();
  const newRun = await runAction();
  await act(async () => { fireEvent.click(newRun); });
  const [first, afterRemount, retry, next] = http.post.mock.calls;
  expect(afterRemount).toEqual(first);
  expect(retry).toEqual(first);
  expect(next[2].headers['Idempotency-Key']).not.toEqual(first[2].headers['Idempotency-Key']);
});

it('retains the retry key when an old session acknowledges a run after the creator returns', async () => {
  const submitted = vi.spyOn(message, 'info');
  let acknowledge!: () => void;
  http.post.mockReturnValueOnce(new Promise(resolve => { acknowledge = () => resolve(ok(null)); }))
    .mockResolvedValue(ok(null));
  const first = visit();
  fireEvent.click(await runAction());
  await act(async () => clearSession());
  expect(screen.queryByText(script.name)).toBeNull();
  first.unmount();
  visit();
  const retry = await runAction('Retry request');
  await act(async () => acknowledge());
  expect(submitted).not.toHaveBeenCalled();
  expect(http.get.mock.calls.filter(([url]) => url === base)).toHaveLength(2);
  await act(async () => { fireEvent.click(retry); });
  expect(http.post.mock.calls[1]).toEqual(http.post.mock.calls[0]);
  await runAction();
  expect(submitted).toHaveBeenCalledTimes(1);
});

it('starts a separate intent after a definition change and keeps other creators blocked', async () => {
  http.post.mockResolvedValueOnce({ code: 429 }).mockResolvedValue(ok(null));
  visit();
  fireEvent.click(await runAction());
  await runAction('Retry request');
  tasks = [{ ...script, definitionVersion: 4 }, { ...script, id: 5, createdBy: 8, name: 'Other task' }];
  fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
  const other = (await screen.findByText('Other task')).closest('tr')!;
  const own = screen.getByText(script.name).closest('tr')!;
  const blocked = within(other).getByRole('button', { name: 'Run now' });
  expect(blocked.hasAttribute('disabled')).toBe(true);
  fireEvent.click(blocked);
  await act(async () => { fireEvent.click(within(own).getByRole('button', { name: 'Run now' })); });
  expect(http.post).toHaveBeenCalledTimes(2);
  expect(http.post.mock.calls[1][2].headers['Idempotency-Key']).not.toBe(http.post.mock.calls[0][2].headers['Idempotency-Key']);
  expect(http.post.mock.calls.map(([, data]) => data.definitionVersion)).toEqual([3, 4]);
});

it('pins a stale retry to its original version and never falls back to an unkeyed scan', async () => {
  http.post.mockRejectedValueOnce(new Error('lost request'))
    .mockResolvedValueOnce({ code: 409, message: 'SCHEDULE_DEFINITION_CHANGED' });
  visit();
  fireEvent.click(await runAction());
  const retry = await runAction('Retry request');
  tasks = [{ ...scan, id: script.id, definitionVersion: 4 }];
  fireEvent.click(retry);
  expect(await screen.findByText(i18n.t('errors.VERSION_CONFLICT'))).toBeTruthy();
  expect(http.post.mock.calls[1]).toEqual(http.post.mock.calls[0]);
  expect(http.post.mock.calls[1][1].definitionVersion).toBe(3);
  fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
  await screen.findByText(scan.name);
  expect(screen.queryByRole('button', { name: 'Retry request' })).toBeNull();
  expect(http.post).toHaveBeenCalledTimes(2);
});

it('blocks both kinds of run when the displayed definition cannot be identified', async () => {
  tasks = [{ ...script, definitionVersion: null }, { ...scan, definitionVersion: null }];
  http.post.mockResolvedValue(ok(null));
  visit();
  const scanRow = (await screen.findByText(scan.name)).closest('tr')!;
  const scanAction = () => within(scanRow).getByRole('button', { name: 'Run now' });
  expect(scanAction().hasAttribute('disabled')).toBe(true);
  const scriptRow = screen.getByText(script.name).closest('tr')!;
  const blocked = within(scriptRow).getByRole('button', { name: 'Run now' });
  expect(blocked.hasAttribute('disabled')).toBe(true);
  fireEvent.click(blocked);
  await act(async () => { fireEvent.click(scanAction()); });
  expect(http.post).not.toHaveBeenCalled();
});

it('does not carry a rejected intent into another run and pins the scan to its own intent', async () => {
  tasks = [script, scan];
  http.post.mockResolvedValueOnce({ code: 403 }).mockResolvedValue(ok(null));
  visit();
  const scriptRow = (await screen.findByText(script.name)).closest('tr')!;
  const scanRow = screen.getByText(scan.name).closest('tr')!;
  const run = () => within(scriptRow).getByRole('button', { name: 'Run now' });
  await waitFor(() => expect(run().hasAttribute('disabled')).toBe(false));
  fireEvent.click(run());
  await waitFor(() => expect(run().hasAttribute('disabled')).toBe(false));
  await act(async () => {
    fireEvent.click(run());
    fireEvent.click(within(scanRow).getByRole('button', { name: 'Run now' }));
  });
  const [rejected, next, securityRun] = http.post.mock.calls;
  expect(next[2].headers['Idempotency-Key']).not.toEqual(rejected[2].headers['Idempotency-Key']);
  expect(securityRun).toEqual([`${base}/8/run`, { definitionVersion: 3 }, { headers: {
    'Idempotency-Key': expect.any(String),
  } }]);
  expect(securityRun[2].headers['Idempotency-Key']).not.toEqual(next[2].headers['Idempotency-Key']);
});
