import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import SessionTodoStrip from './SessionTodoStrip';
import { getSessionTodos } from '../../../api/sessionTodos';

const account = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>() }));
vi.mock('../../../api/request', () => ({
  getSessionEpoch: () => account.epoch,
  subscribeSessionEpoch: (listener: () => void) => {
    account.listeners.add(listener);
    return () => { account.listeners.delete(listener); };
  },
}));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }),
}));
vi.mock('../../../api/sessionTodos', () => ({ getSessionTodos: vi.fn() }));

const todos = [
  { id: '1', text: '检查磁盘', state: 'COMPLETED' as const, position: 0 },
  { id: '2', text: '处理告警', state: 'IN_PROGRESS' as const, position: 1 },
  { id: '3', text: '总结结果', state: 'PENDING' as const, position: 2 },
];

const response = (text: string) => ({
  code: 200, message: '', data: [{ ...todos[1], text, createdAt: '', updatedAt: '' }],
});

function delayRead() {
  let resolve!: (result: ReturnType<typeof response>) => void;
  let reject!: (error: Error) => void;
  vi.mocked(getSessionTodos).mockReturnValueOnce(new Promise((done, fail) => {
    resolve = done;
    reject = fail;
  }));
  return { resolve, reject };
}

describe('session todo strip', () => {
  beforeEach(() => {
    account.epoch = 0;
    vi.mocked(getSessionTodos).mockReset().mockResolvedValue({ code: 200, data: todos } as never);
  });
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it.each([
    ['success', 'b'], ['failure', 'b'], ['success', 'a'], ['failure', 'a'],
  ])('ignores late A %s after switching through B to %s', async (result, target) => {
    const first = delayRead();
    vi.mocked(getSessionTodos).mockResolvedValueOnce(response('new B')).mockResolvedValueOnce(response('new A'));
    const { rerender } = render(<SessionTodoStrip sessionId="a" isStreaming={false} />);
    await act(async () => {});
    rerender(<SessionTodoStrip sessionId="b" isStreaming={false} />);
    const summary = await screen.findByRole('button', { expanded: false });
    expect(summary.textContent).toContain('new B');
    if (target === 'a') {
      fireEvent.click(summary);
      rerender(<SessionTodoStrip sessionId="a" isStreaming={false} />);
      expect(screen.queryByText('new B')).toBeNull();
      expect(await screen.findByText('new A')).toBeTruthy();
    }
    await act(async () => {
      if (result === 'success') first.resolve(response('old A'));
      else first.reject(new Error('old request failed'));
    });
    expect(screen.getByRole('button', { expanded: false }).textContent).toContain(`new ${target.toUpperCase()}`);
    expect(screen.queryByText('old A')).toBeNull();
  });

  it('drops the prior account and its in-flight refresh even if the next account opens the same id', async () => {
    vi.mocked(getSessionTodos).mockResolvedValueOnce(response('prior account'));
    const oldRefresh = delayRead();
    const { rerender } = render(<SessionTodoStrip sessionId="a" isStreaming={false} />);
    fireEvent.click(await screen.findByRole('button', { expanded: false }));
    fireEvent.click(screen.getByRole('button', { name: 'common.refresh' }));
    act(() => { account.epoch++; account.listeners.forEach(listener => listener()); });
    expect(screen.queryByText('prior account')).toBeNull();
    expect(getSessionTodos).toHaveBeenCalledTimes(2);
    rerender(<SessionTodoStrip sessionId={null} isStreaming={false} />);
    vi.mocked(getSessionTodos).mockResolvedValueOnce(response('current account'));
    rerender(<SessionTodoStrip sessionId="a" isStreaming={false} />);
    expect(await screen.findByText('current account')).toBeTruthy();
    await act(async () => { oldRefresh.resolve(response('stale')); });
    expect(screen.getByText('current account')).toBeTruthy();
    expect(screen.queryByText('stale')).toBeNull();
  });

  it('serializes streaming polls and ignores the pre-hide response on foreground reconciliation', async () => {
    vi.useFakeTimers();
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    const slow = delayRead();
    vi.mocked(getSessionTodos).mockResolvedValueOnce(response('fresh'));
    render(<SessionTodoStrip sessionId="a" isStreaming />);
    await act(async () => { await vi.advanceTimersByTimeAsync(12_000); });
    expect(getSessionTodos).not.toHaveBeenCalled();
    const toggle = (value: boolean) => {
      hidden.mockReturnValue(value);
      document.dispatchEvent(new Event('visibilitychange'));
    };
    await act(async () => {
      toggle(false);
      await vi.advanceTimersByTimeAsync(12_000);
      toggle(true);
      await vi.advanceTimersByTimeAsync(12_000);
      toggle(false);
    });
    expect(getSessionTodos).toHaveBeenCalledOnce();
    await act(async () => { slow.resolve(response('old')); });
    expect(getSessionTodos).toHaveBeenCalledTimes(2);
    expect(screen.getByText('fresh')).toBeTruthy();
    expect(screen.queryByText('old')).toBeNull();
  });

  it('stays hidden until the AI creates todos', async () => {
    vi.mocked(getSessionTodos).mockResolvedValue({ code: 200, data: [] } as never);
    const { container } = render(<SessionTodoStrip sessionId="s1" isStreaming={false} />);
    await waitFor(() => expect(getSessionTodos).toHaveBeenCalledWith('s1'));
    expect(container.querySelector('.workspace-todo-strip')).toBeNull();
  });

  it('shows the current item, expands the checklist and strikes through completed todos', async () => {
    const { container } = render(<SessionTodoStrip sessionId="s1" isStreaming={false} />);
    const summary = await screen.findByRole('button', { expanded: false });
    expect(summary.textContent).toContain('1/3');
    expect(summary.textContent).toContain('处理告警');
    fireEvent.click(summary);
    expect(screen.getByRole('button', { expanded: true })).toBeTruthy();
    const done = Array.from(container.querySelectorAll('.workspace-todo-row.is-done'))
      .map(row => row.textContent);
    expect(done.join(' ')).toContain('检查磁盘');
    expect(container.querySelectorAll('.workspace-todo-row')).toHaveLength(3);
    expect(container.querySelector('.workspace-todo-row.is-done del')?.textContent).toContain('检查磁盘');
  });
});
