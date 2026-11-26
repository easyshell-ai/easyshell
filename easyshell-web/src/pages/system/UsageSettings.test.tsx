import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import request, { clearSession, setToken } from '../../api/request';
import type { UsageMetrics, UsageQuery, UsageReport } from '../../api/usage';
import UsageSettings from './UsageSettings';

const translation = vi.hoisted(() => ({
  t: (key: string) => key,
  i18n: { resolvedLanguage: 'en-US', language: 'en-US' },
}));
vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  translation.t = (key: string, options?: Record<string, unknown>) => translateForTest(translation.i18n.resolvedLanguage, key, options);
  return { useTranslation: () => translation };
});
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const metrics: UsageMetrics = {
  recordedCalls: 12, calls: 5, unknownCalls: 2, unknownUsageCalls: 3, pendingCalls: 4, notSentCalls: 1,
  knownInputTokens: 123, knownOutputTokens: 45, inputTokens: null, outputTokens: null, complete: false,
};
function report(overrides: Partial<UsageReport> = {}): UsageReport {
  return {
    from: '2026-11-01T00:00:00Z', to: '2026-11-08T00:00:00Z', timezone: 'UTC', groupBy: 'DAY',
    coverage: 'TEAM_AND_RECORDED_CHAT', legacyChatCovered: false, historicalChatCovered: false,
    chatCoverage: 'RECORDED_INVOCATIONS_ONLY', firstRecordedChatAt: '2026-11-01T01:00:00Z',
    totals: metrics, own: metrics, descendants: null, descendantSessionCount: 0, includeDescendants: false,
    items: [{ key: '2026-11-01', usage: metrics }], page: 0, size: 20, totalGroups: 24,
    ...overrides,
  };
}
function response(value = report()) { return { code: 200, data: value }; }
function deferred() {
  let resolve!: (value: ReturnType<typeof response>) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<ReturnType<typeof response>>((done, fail) => { resolve = done; reject = fail; });
  return { promise, resolve, reject };
}
const spyOnGet = () => vi.spyOn(request, 'get');
let get: ReturnType<typeof spyOnGet>;
beforeEach(() => {
  translation.i18n.resolvedLanguage = 'en-US';
  get = spyOnGet().mockResolvedValue(response());
});
afterEach(() => { cleanup(); clearSession(); vi.restoreAllMocks(); });

it('uses the real API path and shows reported subtotals when coverage is incomplete', async () => {
  render(<UsageSettings />);
  await screen.findByText('2026-11-01');
  expect(get).toHaveBeenCalledWith('/ai/usage', expect.objectContaining({
    params: expect.objectContaining({ groupBy: 'DAY', page: 0, size: 20 }), signal: expect.any(AbortSignal),
  }));
  const row = screen.getByText('2026-11-01').closest('tr')!;
  const values = within(row).getAllByRole('cell').map(cell => cell.textContent);
  expect(values).toEqual(['2026-11-01', '≥ 123', '≥ 45', '12', '5', '2', '3', '4', '1', 'Incomplete']);
  expect(screen.getByText('Reported token trend')).toBeTruthy();
  expect(screen.getByText('Call trend')).toBeTruthy();
});

it('pages groups with zero-based API pages and resets paging for grouping and quick ranges', async () => {
  render(<UsageSettings />);
  await screen.findByText('2026-11-01');
  fireEvent.click(within(screen.getByTitle('2')).getByRole('button'));
  await waitFor(() => expect(get).toHaveBeenLastCalledWith('/ai/usage', expect.objectContaining({ params: expect.objectContaining({ page: 1 }) })));
  fireEvent.change(screen.getByLabelText('Group by'), { target: { value: 'MODEL' } });
  await waitFor(() => expect(get).toHaveBeenLastCalledWith('/ai/usage', expect.objectContaining({ params: expect.objectContaining({ page: 0, groupBy: 'MODEL' }) })));
  for (const days of [1, 7, 30]) {
    fireEvent.click(screen.getByRole('button', { name: `Last ${days} ${days === 1 ? 'day' : 'days'}` }));
    await waitFor(() => {
      const params = get.mock.calls.at(-1)![1]!.params as UsageQuery;
      expect(new Date(params.to).getTime() - new Date(params.from).getTime()).toBe(days * 86_400_000);
      expect(params.page).toBe(0);
    });
  }
  for (const groupBy of ['AGENT', 'SESSION', 'DAY']) {
    fireEvent.change(screen.getByLabelText('Group by'), { target: { value: groupBy } });
    await waitFor(() => expect(get).toHaveBeenLastCalledWith('/ai/usage', expect.objectContaining({ params: expect.objectContaining({ groupBy }) })));
  }
});

it('validates UTC custom ranges and sends the exclusive end unchanged', async () => {
  render(<UsageSettings />);
  await screen.findByText('2026-11-01');
  fireEvent.change(screen.getByLabelText('From (UTC)'), { target: { value: '2026-10-01T12:00' } });
  fireEvent.change(screen.getByLabelText('To (UTC)'), { target: { value: '2026-11-02T12:00' } });
  fireEvent.click(screen.getByRole('button', { name: 'Apply range' }));
  await screen.findByText(/Choose a valid UTC range/);
  expect(get).toHaveBeenCalledTimes(1);
  fireEvent.change(screen.getByLabelText('To (UTC)'), { target: { value: '2026-10-02T12:00' } });
  fireEvent.click(screen.getByRole('button', { name: 'Apply range' }));
  await waitFor(() => expect(get).toHaveBeenLastCalledWith('/ai/usage', expect.objectContaining({ params: expect.objectContaining({ from: '2026-10-01T12:00:00.000Z', to: '2026-10-02T12:00:00.000Z' }) })));
});

it('aborts superseded requests and ignores late success after a newer failure', async () => {
  const old = deferred();
  get.mockReturnValueOnce(old.promise as never).mockRejectedValueOnce(new Error('offline'));
  const view = render(<UsageSettings />);
  const signal = get.mock.calls[0][1]!.signal!;
  fireEvent.click(screen.getByRole('button', { name: 'Last 1 day' }));
  await screen.findByText('Unable to load usage. Retry or narrow the time range.');
  expect(signal.aborted).toBe(true);
  await act(async () => old.resolve(response(report({ items: [{ key: 'stale-model', usage: metrics }] }))));
  expect(screen.queryByText('stale-model')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
  await screen.findByText('2026-11-01');
  const latestSignal = get.mock.calls.at(-1)![1]!.signal!;
  view.unmount();
  expect(latestSignal.aborted).toBe(true);
});

it('immediately clears old account data on epoch changes and rejects late old responses', async () => {
  const old = deferred();
  get.mockResolvedValueOnce(response(report({ items: [{ key: 'old-account', usage: metrics }] })) as never)
    .mockReturnValueOnce(old.promise as never).mockRejectedValueOnce(new Error('new account denied'));
  render(<UsageSettings />);
  await screen.findByText('old-account');
  fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
  expect(screen.queryByText('old-account')).toBeNull();
  const oldSignal = get.mock.calls.at(-1)![1]!.signal!;
  act(() => setToken('replacement-test-token'));
  expect(oldSignal.aborted).toBe(true);
  await screen.findByText('Unable to load usage. Retry or narrow the time range.');
  await act(async () => old.resolve(response(report({ items: [{ key: 'leaked-account', usage: metrics }] }))));
  expect(screen.queryByText('leaked-account')).toBeNull();
  expect(screen.queryByText('old-account')).toBeNull();
});

it('removes an already visible report synchronously when the account changes', async () => {
  const replacement = deferred();
  get.mockResolvedValueOnce(response(report({ items: [{ key: 'visible-old-account', usage: metrics }] })) as never)
    .mockReturnValueOnce(replacement.promise as never);
  render(<UsageSettings />);
  await screen.findByText('visible-old-account');
  act(() => setToken('another-test-session'));
  expect(screen.queryByText('visible-old-account')).toBeNull();
  expect(screen.getByRole('status', { name: 'Loading usage' })).toBeTruthy();
  await act(async () => replacement.reject(new Error('denied')));
  await screen.findByText('Unable to load usage. Retry or narrow the time range.');
  expect(screen.queryByText('visible-old-account')).toBeNull();
});

it('shows complete zero usage honestly, empty groups, and actionable dense-range errors', async () => {
  const zero: UsageMetrics = { recordedCalls: 0, calls: 0, unknownCalls: 0, unknownUsageCalls: 0, pendingCalls: 0, notSentCalls: 0, knownInputTokens: 0, knownOutputTokens: 0, inputTokens: 0, outputTokens: 0, complete: true };
  get.mockResolvedValueOnce(response(report({ totals: zero, items: [], totalGroups: 0 })) as never)
    .mockResolvedValueOnce({ code: 400, message: 'USAGE_RANGE_TOO_DENSE_NARROW_RANGE', data: null } as never);
  render(<UsageSettings />);
  await screen.findAllByText('No recorded usage in this range.');
  expect(screen.getByText('Complete')).toBeTruthy();
  expect(screen.queryByText('—')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
  await screen.findByText('Too many records. Narrow the time range to load usage.');
  expect(screen.queryByText('Complete')).toBeNull();
});

it('uses the Chinese locale bundle for usage copy', async () => {
  translation.i18n.resolvedLanguage = 'zh-CN';
  render(<UsageSettings />);
  await screen.findByText('2026-11-01');
  expect(screen.getByRole('heading', { name: '用量' })).toBeTruthy();
  expect(screen.getAllByText('不完整').length).toBe(2);
});
