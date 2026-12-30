import { afterEach, expect, it, vi } from 'vitest';
import { act, cleanup, render, screen } from '@testing-library/react';
import { getActualUsage } from '../../../api/usage';
import { getTurnStats } from '../../../api/turnStats';
import { clearSession } from '../../../api/request';
import SessionInfoPanel from './SessionInfoPanel';
import type { AiChatCompaction } from './types';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../api/usage', () => ({
  getActualUsage: vi.fn().mockResolvedValue({ code: 200, data: null }),
}));
vi.mock('../../../api/turnStats', () => ({
  getTurnStats: vi.fn().mockResolvedValue({ code: 200, data: null }),
}));
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.clearAllMocks();
});

it('shows the last verified reply model without borrowing a previous reply or a different session', async () => {
  const reply = { id: 5, sessionId: 's', role: 'assistant' as const, content: 'Done', createdAt: '', actualModel: 'observed' };
  const view = render(<SessionInfoPanel sessionId="s" isStreaming={false} messages={[reply]} />);
  expect(screen.getByText('observed')).toBeTruthy();
  view.rerender(<SessionInfoPanel sessionId="s" isStreaming={false}
    messages={[reply, { ...reply, id: 6, actualModel: null }]} />);
  expect(screen.queryByText('observed')).toBeNull();
  view.rerender(<SessionInfoPanel sessionId="next" isStreaming={false} messages={[reply]} />);
  expect(screen.queryByText('observed')).toBeNull();
  await act(async () => {});
});

it('pauses both reads when hidden and reconciles once on returning', async () => {
  vi.useFakeTimers();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
  render(<SessionInfoPanel sessionId="active" isStreaming />);
  await act(() => vi.advanceTimersByTimeAsync(20000));
  expect(getTurnStats).not.toHaveBeenCalled();
  expect(getActualUsage).not.toHaveBeenCalled();
  hidden.mockReturnValue(false);
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    document.dispatchEvent(new Event('visibilitychange'));
  });
  expect(getTurnStats).toHaveBeenCalledTimes(1);
  expect(getActualUsage).toHaveBeenCalledTimes(1);
});

it('does not subscribe the next account to the previous session on a foreground wake', async () => {
  vi.useFakeTimers();
  const view = render(<SessionInfoPanel sessionId="prior" isStreaming />);
  await act(async () => {});
  act(() => clearSession());
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    await vi.advanceTimersByTimeAsync(15000);
  });
  expect(getTurnStats).toHaveBeenCalledOnce();
  expect(getActualUsage).toHaveBeenCalledOnce();
  view.rerender(<SessionInfoPanel sessionId={null} isStreaming={false} />);
  view.rerender(<SessionInfoPanel sessionId="prior" isStreaming={false} />);
  await act(async () => {});
  expect(getTurnStats).toHaveBeenCalledTimes(2);
  expect(getActualUsage).toHaveBeenCalledTimes(2);
});

it('discards a late reply from another session while retaining the current metrics', async () => {
  let release!: () => void;
  vi.mocked(getTurnStats).mockImplementationOnce(() => new Promise(resolve => {
    release = () => resolve({ code: 200, data: { sessionId: 'old', steps: 999 } } as never);
  })).mockResolvedValueOnce({ code: 200, data: { sessionId: 'new', steps: 321 } } as never);
  const view = render(<SessionInfoPanel sessionId="old" isStreaming />);
  await act(async () => {});
  view.rerender(<SessionInfoPanel sessionId="new" isStreaming={false} />);
  expect(vi.mocked(getTurnStats).mock.calls[0][1]?.aborted).toBe(true);
  expect(await screen.findByText('321')).toBeTruthy();
  await act(async () => release());
  expect(screen.queryByText('999')).toBeNull();
  expect(screen.getByText('321')).toBeTruthy();
});

it('aborts both outstanding reads and hides previous metadata on withdrawn access', async () => {
  vi.mocked(getTurnStats).mockImplementationOnce(() => new Promise(() => {}));
  vi.mocked(getActualUsage).mockImplementationOnce(() => new Promise(() => {}));
  const view = render(<SessionInfoPanel sessionId="session" compaction={compaction} isStreaming />);
  await act(async () => {});
  view.rerender(<SessionInfoPanel sessionId={null} compaction={compaction} isStreaming={false} />);
  expect(vi.mocked(getTurnStats).mock.calls[0][1]?.aborted).toBe(true);
  expect(vi.mocked(getActualUsage).mock.calls[0][1]?.aborted).toBe(true);
  expect(screen.queryByText('workspace.compaction.completedTitle')).toBeNull();
});

const compaction: AiChatCompaction = {
  id: 3, sessionId: 'session', status: 'COMPLETED', reason: 'MANUAL',
  summary: 'Earlier context', keepFromMessageId: 4, coveredToMessageId: 3,
  provider: 'openai', model: 'gpt', tokensBefore: 1200, tokensAfter: 300, error: null,
  createdAt: '2026-11-27T10:00:00', updatedAt: '2026-11-27T10:00:01',
};

it('shows the read-only checkpoint status without a manual compaction action', () => {
  const view = render(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={compaction} />);
  expect(screen.getByText('workspace.compaction.completedTitle')).toBeTruthy();
  expect(screen.getByText(/workspace\.compaction\.tokens/)).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'workspace.compaction.compact' })).toBeNull();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();

  view.rerender(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={{ ...compaction, status: 'RUNNING', summary: null }} />);
  expect(screen.getByText('workspace.compaction.running')).toBeTruthy();
});

it('renders failed checkpoints without a retry action or hiding history controls', () => {
  render(<SessionInfoPanel sessionId="session" isStreaming={false}
    compaction={{ ...compaction, status: 'FAILED', error: 'provider timeout' }} />);
  expect(screen.getByText('workspace.compaction.failed')).toBeTruthy();
  expect(screen.getByText('provider timeout')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();
});
