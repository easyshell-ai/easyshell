import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});
vi.mock('../../api/ai', () => ({ getInspectReports: vi.fn(), getInspectReport: vi.fn() }));
import AiReports from './reports';
import { getInspectReport, getInspectReports } from '../../api/ai';

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  window.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

describe('report detail failures', () => {
  const report = (id: number, taskName: string) => ({ id, taskName, taskType: 'inspect', status: 'SUCCESS', targetSummary: 'host', createdAt: '2026-01-01', scriptOutput: `secret ${id}` });
  const unavailable = 'The execution log is unavailable. Please retry.';

  beforeEach(() => {
    vi.mocked(getInspectReports).mockResolvedValue({ code: 200, data: { content: [report(1, 'first'), report(2, 'second')], totalElements: 2 } } as never);
  });
  it('shows saved output and the execution task without an AI analysis', async () => {
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: {
      ...report(1, 'first'), status: 'success', scheduledTaskId: 71, aiAnalysis: null, executionTaskId: 'task/1', scriptOutput: 'plain run output',
    } } as never);
    render(<MemoryRouter><AiReports /></MemoryRouter>);
    fireEvent.click(await screen.findByRole('button', { name: 'first' }));
    expect(await screen.findByText('plain run output')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Open execution task' }).getAttribute('href')).toBe('/task?taskId=task%2F1');
    expect(document.querySelector('a[href="/ai/inspection?tab=schedules&history=71&reportId=1"]')).toBeTruthy();
    expect(screen.queryByRole('heading', { name: 'AI Analysis' })).toBeNull();
  });

  it('separates failed analysis from confirmed notification acceptance', async () => {
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: {
      ...report(1, 'first'), status: 'failed', postprocessState: 'analysis_failed_notify_delivered',
    } } as never);
    render(<AiReports />);
    fireEvent.click(await screen.findByRole('button', { name: 'first' }));
    expect(await screen.findByText('AI analysis failed; the platform accepted the notification')).toBeTruthy();
    expect(screen.queryByRole('heading', { name: 'AI Analysis' })).toBeNull();
  });

  it('explains an unresolved alert decision without implying delivery or polling the terminal outcome', async () => {
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: {
      ...report(1, 'first'), postprocessState: 'decision_unknown',
    } } as never);
    render(<MemoryRouter><AiReports /></MemoryRouter>);
    const open = await screen.findByRole('button', { name: 'first' });
    vi.useFakeTimers();
    try {
      await act(async () => { fireEvent.click(open); });
      expect(screen.getByText('The system couldn’t determine whether to send an alert. No external notification was sent.')).toBeTruthy();
      expect(document.body.textContent).not.toMatch(/decision_unknown|Execution success does not mean/);
      await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
      expect(getInspectReport).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });

  it('shows an analysis section when the execution has AI results', async () => {
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: {
      ...report(1, 'first'), status: 'success', aiAnalysis: '[Stored analysis](/ai/chat) ![probe](https://images.example.test/report.png)',
    } } as never);
    render(<AiReports />);
    fireEvent.click(await screen.findByRole('button', { name: 'first' }));
    expect(await screen.findByRole('heading', { name: /AI Analysis/i })).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Stored analysis' }).getAttribute('href')).toBe('/ai/chat');
    expect(document.querySelector('.markdown-container img')).toBeNull();
    expect(screen.getByText('secret 1')).toBeTruthy();
  });

  it('follows delayed analysis for the open report and stops after its outcome is known', async () => {
    const base = report(1, 'first');
    vi.mocked(getInspectReport)
      .mockResolvedValueOnce({ code: 200, data: { ...base, postprocessState: 'processing_unknown' } } as never)
      .mockResolvedValueOnce({ code: 200, data: { ...base, postprocessState: 'completed_skipped', aiAnalysis: 'Ready' } } as never);
    render(<MemoryRouter><AiReports /></MemoryRouter>);
    const open = await screen.findByRole('button', { name: 'first' });
    vi.useFakeTimers();
    try {
      await act(async () => { fireEvent.click(open); });
      expect(screen.queryByRole('heading', { name: 'AI Analysis' })).toBeNull();
      await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
      expect(screen.getByRole('heading', { name: 'AI Analysis' })).toBeTruthy();
      await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
      expect(getInspectReport).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('shows a waiting confirmation with a link to its exact request task', async () => {
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: { ...report(1, 'waiting'), status: 'pending_confirmation', pendingTaskId: 'request/1', scriptOutput: '' } } as never);
    render(<AiReports />);
    fireEvent.click(await screen.findByRole('button', { name: 'first' }));
    expect(await screen.findByText('This scheduled run is waiting for confirmation of its exact execution intent and targets. It has not failed or been dispatched.')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Review pending confirmations' }).getAttribute('href')).toBe('/task?taskId=request%2F1');
  });

  it.each(['envelope', 'network'])('keeps %s failure visible and retries the current id', async (kind) => {
    if (kind === 'envelope') vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 403 } as never);
    else vi.mocked(getInspectReport).mockRejectedValueOnce(new Error('offline'));
    vi.mocked(getInspectReport).mockResolvedValueOnce({ code: 200, data: report(2, 'second') } as never);
    render(<AiReports />);
    fireEvent.click(await screen.findByRole('button', { name: 'second' }));
    expect(await screen.findByText(unavailable)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await screen.findByText('secret 2')).toBeTruthy();
    expect(getInspectReport).toHaveBeenNthCalledWith(2, 2);
    expect(screen.queryByText(unavailable)).toBeNull();
  });

  it('clears previous sensitive detail and ignores responses from switched or closed requests', async () => {
    let resolveSecond!: (value: never) => void;
    let resolveClosed!: (value: never) => void;
    vi.mocked(getInspectReport)
      .mockResolvedValueOnce({ code: 200, data: report(1, 'first') } as never)
      .mockImplementationOnce(() => new Promise((resolve) => { resolveSecond = resolve; }))
      .mockResolvedValueOnce({ code: 200, data: report(1, 'first') } as never)
      .mockImplementationOnce(() => new Promise((resolve) => { resolveClosed = resolve; }));
    render(<AiReports />);
    const first = await screen.findByRole('button', { name: 'first' });
    const second = screen.getByRole('button', { name: 'second' });
    fireEvent.click(first);
    expect(await screen.findByText('secret 1')).toBeTruthy();
    fireEvent.click(second);
    expect(screen.queryByText('secret 1')).toBeNull();
    fireEvent.click(first);
    expect(await screen.findByText('secret 1')).toBeTruthy();
    await act(async () => { resolveSecond({ code: 200, data: report(2, 'second') } as never); });
    expect(screen.queryByText('secret 2')).toBeNull();
    fireEvent.click(second);
    expect(screen.queryByText('secret 1')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /close/i }));
    await act(async () => { resolveClosed({ code: 200, data: report(2, 'second') } as never); });
    await waitFor(() => expect(screen.queryByText('secret 2')).toBeNull());
  });
});
beforeEach(() => vi.resetAllMocks());
afterEach(cleanup);

describe('report history failures', () => {
  it.each(['envelope', 'http', 'network'])('shows %s failure and recovers without a false empty table', async (kind) => {
    if (kind === 'envelope') vi.mocked(getInspectReports).mockResolvedValueOnce({ code: 503 } as never);
    else vi.mocked(getInspectReports).mockRejectedValueOnce(kind === 'http' ? { response: { data: { code: 503 } } } : new Error('offline'));
    vi.mocked(getInspectReports).mockResolvedValueOnce({ code: 200, data: { content: [], totalElements: 0 } } as never);
    render(<AiReports />);
    const error = kind === 'network' ? 'Unable to load data. Check your connection and retry; contact an administrator if the problem persists.' : 'Permissions or resource identity cannot currently be verified. Please contact an administrator.';
    expect((await screen.findByText(error)).closest('[role="alert"]')).toBeTruthy();
    expect(screen.queryByRole('table')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /refresh/i }));
    expect(await screen.findByRole('table')).toBeTruthy();
    expect(getInspectReports).toHaveBeenCalledTimes(2);
    expect(screen.queryByText(error)).toBeNull();
  });
});
