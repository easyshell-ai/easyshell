import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getProvisionAttempt, getProvisionAttempts } from '../../api/provision';
import { translateForTest } from '../../i18n/testTranslate';
import type { HostProvisionAttemptVO } from '../../types';
import ProvisionHistory from './ProvisionHistory';
import { attemptProgress, localHistoryDate, shouldPollAttempt } from './provisionHistoryPresentation';

vi.mock('../../api/provision', () => ({ getProvisionAttempts: vi.fn(), getProvisionAttempt: vi.fn() }));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string) => translateForTest('en-US', key),
    i18n: { resolvedLanguage: 'en-US' },
  }),
}));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const createdAt = '2026-04-03T17:20:00.736Z';
const finishedAt = '2026-04-03T17:21:00Z';
const history = vi.mocked(getProvisionAttempts);
const detail = vi.mocked(getProvisionAttempt);

function attempt(fields: Partial<HostProvisionAttemptVO> = {}): HostProvisionAttemptVO {
  return {
    id: 'attempt-a', credentialId: 1, initiatedBy: 22, actorName: 'operator', operation: 'INSTALL', targetRevision: 7,
    status: 'FAILED', summary: null, createdAt, updatedAt: finishedAt, deadlineAt: finishedAt, finishedAt,
    auditPending: false, stages: [], ...fields,
  };
}

function ok<T>(data: T) {
  return { code: 200, message: 'ok', data, timestamp: 0 };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  return { promise: new Promise<T>(done => { resolve = done; }), resolve };
}

const advance = async (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

beforeEach(() => vi.resetAllMocks());
afterEach(() => { cleanup(); vi.useRealTimers(); });

describe('attempt history', () => {
  it('hides routine inspections while keeping distinct attempts even when all other fields match', async () => {
    const runnable = attempt({ operation: 'INSPECT', status: 'FRESH_INSTALL_ELIGIBLE' });
    const existing = attempt({ id: 'attempt-b', operation: 'INSPECT', status: 'EXISTING_INSTALLATION' });
    const failed = attempt({ id: 'attempt-f', operation: 'INSPECT', status: 'RECONCILIATION_INCONCLUSIVE' });
    history.mockResolvedValue(ok([runnable, { ...runnable }, { ...runnable, id: 'attempt-c' }, existing, failed]));
    render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);

    const visibleFailure = await screen.findByRole('button', { name: /Inspect target Inspection inconclusive/ });
    expect(visibleFailure.querySelector('time')?.textContent).toBe(localHistoryDate('en-US')(createdAt));
    expect(visibleFailure.textContent).not.toContain(createdAt);
    expect(screen.queryByRole('button', { name: /fresh installation/ })).toBeNull();
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show routine inspections' }));
    expect(screen.getAllByRole('button', { name: /Inspection allows fresh installation/ })).toHaveLength(2);
    expect(screen.getByRole('button', { name: /Existing installation detected/ })).toBeTruthy();
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show routine inspections' }));
    expect(screen.getAllByRole('button', { name: /Inspect target/ })).toEqual([visibleFailure]);
    expect(history).toHaveBeenCalledTimes(1);
  });

  it('keeps pagination available for hidden rows and deduplicates across pages by ID', async () => {
    const page = Array.from({ length: 20 }, (_, index) => attempt({ id: `routine-${index}`, operation: 'INSPECT', status: 'FRESH_INSTALL_ELIGIBLE' }));
    const install = attempt();
    history.mockResolvedValueOnce(ok(page)).mockResolvedValueOnce(ok([page[19], install, install, { ...install, id: 'attempt-b' }]));
    render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    await screen.findByText('Only routine inspections loaded.');
    fireEvent.click(screen.getByRole('button', { name: 'Older attempts' }));
    await screen.findAllByRole('button', { name: /Install Agent Failed/ });
    expect(history).toHaveBeenLastCalledWith(1, { limit: 20, before: 'routine-19' });
    expect(screen.getAllByRole('button', { name: /Install Agent Failed/ })).toHaveLength(2);
    fireEvent.click(screen.getByRole('checkbox', { name: 'Show routine inspections' }));
    expect(screen.getAllByRole('button', { name: /Inspect target/ })).toHaveLength(20);
  });

  it('shows one forward-only uninstall timeline and keeps technical information collapsed', async () => {
    const entry = attempt({
      operation: 'UNINSTALL', status: 'UNINSTALLED', finalizeState: 'DONE', summary: 'UNINSTALLED_CLEAN',
      stages: ['CONNECTING', 'CHECKING_TARGET', 'INSTALLING', 'CHECKING_TARGET', 'INSTALLING', 'FUTURE_STAGE', 'UNINSTALLED_CLEAN']
        .map(code => ({ code, at: createdAt })),
    });
    history.mockResolvedValue(ok([entry]));
    detail.mockResolvedValue(ok(entry));
    render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    const row = await screen.findByRole('button', { name: /Uninstall Agent Uninstalled/ });
    fireEvent.click(row);

    const progress = await screen.findByRole('progressbar', { name: 'Attempt progress' });
    expect(progress.getAttribute('aria-valuenow')).toBe('100');
    const timeline = screen.getByText('Uninstalling').closest<HTMLElement>('ul, ol');
    expect(timeline).not.toBeNull();
    expect(within(timeline!).getAllByText('Checking target')).toHaveLength(1);
    expect(within(timeline!).getAllByText('Uninstalling')).toHaveLength(1);
    expect(within(timeline!).getByText('Finished at')).toBeTruthy();
    expect(screen.queryByText('Installing')).toBeNull();
    expect(screen.queryByText(/FUTURE_STAGE|UNINSTALLED_CLEAN/)).toBeNull();
    expect(screen.getByText('Platform cleanup complete')).toBeTruthy();
    const technical = screen.getByText('Technical details').closest('details');
    expect(technical?.open).toBe(false);
    fireEvent.click(technical!.querySelector('summary')!);
    expect(technical?.open).toBe(true);
    expect(within(technical!).getByText('attempt-a')).toBeTruthy();
  });

  it('rejects a detail response with mismatched credential or attempt identity', async () => {
    history.mockResolvedValue(ok([attempt()]));
    detail.mockResolvedValue(ok(attempt({ id: 'wrong', credentialId: 2 })));
    render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    fireEvent.click(await screen.findByRole('button', { name: /Install Agent Failed/ }));
    await screen.findByRole('alert');
    expect(screen.queryByText('Technical details')).toBeNull();
  });

  it('opens the exact deep-linked attempt outside the first page, including routine inspections', async () => {
    const firstPage = Array.from({ length: 20 }, (_, index) => attempt({ id: `install-${index}` }));
    const linked = attempt({ id: 'older-inspection', operation: 'INSPECT', status: 'EXISTING_INSTALLATION' });
    history.mockResolvedValueOnce(ok(firstPage)).mockResolvedValueOnce(ok([linked]));
    detail.mockResolvedValue(ok(linked));
    render(<ProvisionHistory credentialId={1} initialAttemptId={linked.id} onClose={vi.fn()} />);

    const row = await screen.findByRole('button', { name: /Inspect target Existing installation detected/ });
    expect(row.getAttribute('aria-expanded')).toBe('true');
    expect(screen.getByText('Technical details')).toBeTruthy();
    expect(detail.mock.calls).toEqual([[1, linked.id]]);
    expect(history.mock.calls).toEqual([[1, { limit: 20, before: undefined }]]);
    fireEvent.click(await screen.findByRole('button', { name: 'Older attempts' }));
    await act(async () => {});
    expect(screen.getAllByRole('button', { name: /Inspect target/ })).toHaveLength(1);
  });

  it('never displays a mismatched deep-link response or a response from the previous link', async () => {
    const previous = deferred<ReturnType<typeof ok<HostProvisionAttemptVO>>>();
    history.mockResolvedValue(ok([attempt()]));
    detail.mockReturnValueOnce(previous.promise).mockResolvedValueOnce(ok(attempt({ id: 'other-host', credentialId: 2 })));
    const view = render(<ProvisionHistory credentialId={1} initialAttemptId="previous-link" onClose={vi.fn()} />);
    view.rerender(<ProvisionHistory credentialId={1} initialAttemptId="current-link" onClose={vi.fn()} />);
    await screen.findByRole('alert');
    await act(async () => previous.resolve(ok(attempt({ id: 'previous-link', actorName: 'previous link' }))));
    expect(detail.mock.calls).toEqual([[1, 'previous-link'], [1, 'current-link']]);
    expect(screen.queryByText('previous link')).toBeNull();
    expect(screen.queryByText('Technical details')).toBeNull();
  });

  it('ignores a previous target history after credential identity changes', async () => {
    const old = deferred<ReturnType<typeof ok<HostProvisionAttemptVO[]>>>();
    history.mockReturnValueOnce(old.promise).mockResolvedValueOnce(ok([]));
    const view = render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    await act(async () => {});
    view.rerender(<ProvisionHistory credentialId={2} onClose={vi.fn()} />);
    await screen.findByText('No attempts recorded.');
    await act(async () => old.resolve(ok([attempt({ actorName: 'previous credential' })])));
    expect(screen.queryByText(/previous credential/)).toBeNull();
  });

  it('polls the same attempt through remote completion and slow platform finalization without overlapping', async () => {
    const active = attempt({ operation: 'UNINSTALL', status: 'CONNECTING', finishedAt: null });
    const pending = { ...active, status: 'UNINSTALLED', finishedAt, finalizeState: null };
    const slow = deferred<ReturnType<typeof ok<HostProvisionAttemptVO>>>();
    history.mockResolvedValue(ok([active]));
    detail.mockResolvedValueOnce(ok(active)).mockResolvedValueOnce(ok(pending)).mockReturnValueOnce(slow.promise)
      .mockResolvedValueOnce(ok({ ...pending, finalizeState: 'FAILED', finalizeAttempts: 1 }))
      .mockResolvedValueOnce(ok({ ...pending, finalizeState: 'DONE' }));
    render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    const row = await screen.findByRole('button', { name: /Uninstall Agent Running/ });
    vi.useFakeTimers();

    await act(async () => fireEvent.click(row));
    await advance(2_000);
    expect(screen.getByText('Platform cleanup pending')).toBeTruthy();
    await advance(2_000);
    expect(detail).toHaveBeenCalledTimes(3);
    await advance(8_000);
    expect(detail).toHaveBeenCalledTimes(3);
    await act(async () => slow.resolve(ok({ ...pending, finalizeState: 'PROCESSING' })));
    expect(screen.getByText('Cleaning up on the platform')).toBeTruthy();
    await advance(2_000);
    expect(screen.getByText('Platform cleanup failed')).toBeTruthy();
    await advance(2_000);
    expect(screen.getByText('Platform cleanup complete')).toBeTruthy();
    await advance(8_000);
    expect(detail.mock.calls).toEqual(Array.from({ length: 5 }, () => [1, active.id]));
  });

  it('ignores an in-flight poll when switching attempts or credentials', async () => {
    const active = attempt({ status: 'CONNECTING', finishedAt: null });
    const other = attempt({ id: 'attempt-b', operation: 'TAKEOVER' });
    const slow = deferred<ReturnType<typeof ok<HostProvisionAttemptVO>>>();
    history.mockResolvedValueOnce(ok([active, other])).mockResolvedValueOnce(ok([]));
    detail.mockResolvedValueOnce(ok(active)).mockReturnValueOnce(slow.promise).mockResolvedValueOnce(ok(other));
    const view = render(<ProvisionHistory credentialId={1} onClose={vi.fn()} />);
    const row = await screen.findByRole('button', { name: /Install Agent Running/ });
    vi.useFakeTimers();
    await act(async () => fireEvent.click(row));
    await advance(2_000);
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /Take over existing Agent/ })));
    expect(screen.getByRole('button', { name: /Take over existing Agent/ }).getAttribute('aria-expanded')).toBe('true');
    await act(async () => slow.resolve(ok({ ...active, status: 'INSTALLED_VERIFIED', finishedAt })));
    expect(screen.queryByText('Installed and verified')).toBeNull();
    await act(async () => view.rerender(<ProvisionHistory credentialId={2} onClose={vi.fn()} />));
    await advance(8_000);
    expect(detail.mock.calls).toEqual([[1, active.id], [1, active.id], [1, other.id]]);
    expect(screen.getByText('No attempts recorded.')).toBeTruthy();
  });
});

describe('attempt presentation', () => {
  it('uses the browser timezone, follows the active language, and skips invalid dates', () => {
    expect(localHistoryDate('en-US')(createdAt)).toBe(new Intl.DateTimeFormat('en-US', { dateStyle: 'short', timeStyle: 'short' }).format(new Date(createdAt)));
    expect(localHistoryDate('de-DE')(createdAt)).not.toBe(localHistoryDate('en-US')(createdAt));
    expect(localHistoryDate('en-US')('not-a-date')).toBeNull();
    expect(localHistoryDate('en-US')(null)).toBeNull();
  });

  it('stays at the furthest recorded stage and uses operation-specific progress', () => {
    const active = attempt({ status: 'CHECKING_TARGET', finishedAt: null, stages: [
      { code: 'VERIFYING', at: createdAt }, { code: 'UPLOADING', at: finishedAt }, { code: 'VERIFYING', at: finishedAt },
    ] });
    expect(attemptProgress(active)).toMatchObject({ currentKey: 'status.provision.verifying', status: 'active', events: [{ code: 'VERIFYING', at: createdAt }] });
    const inspecting = attempt({ operation: 'INSPECT', status: 'CHECKING_TARGET', finishedAt: null });
    expect(attemptProgress(inspecting).percent).toBeGreaterThan(attemptProgress({ ...inspecting, operation: 'INSTALL' }).percent);
    expect(attemptProgress({ ...inspecting, status: 'FRESH_INSTALL_ELIGIBLE', finishedAt }).percent).toBe(100);
    expect(attemptProgress({ ...active, status: 'QUEUED', stages: [] })).toMatchObject({ percent: 0, status: 'normal' });
  });

  it('does not present finished, failed, or interrupted remote work as active', () => {
    expect(attemptProgress(attempt({ status: 'INSTALLED_UNVERIFIED' }))).toMatchObject({ percent: 100, status: 'normal' });
    expect(attemptProgress(attempt({ status: 'INTERRUPTED_UNKNOWN' })).status).toBe('normal');
    expect(attemptProgress(attempt()).status).toBe('exception');
    expect(attemptProgress(attempt({ status: 'VERIFYING' })).currentKey).toBeUndefined();
    expect(shouldPollAttempt(attempt({ status: 'VERIFYING' }))).toBe(false);
    expect(shouldPollAttempt(attempt({ operation: 'UNINSTALL', status: 'UNINSTALLED', finalizeState: 'FAILED', finalizeAttempts: 5 }))).toBe(false);
  });

  it('does not report a legacy finalizing summary once platform cleanup is complete', () => {
    const finalized = attempt({ operation: 'UNINSTALL', status: 'UNINSTALLED', summary: 'UNINSTALL_FINALIZING', finalizeState: 'DONE' });
    expect(attemptProgress(finalized).summaryKey).toBeUndefined();
    expect(shouldPollAttempt(finalized)).toBe(false);
  });
});
