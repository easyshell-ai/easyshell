import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import SessionTodoStrip from './SessionTodoStrip';
import { getSessionTodos } from '../../../api/sessionTodos';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }),
}));
vi.mock('../../../api/sessionTodos', () => ({ getSessionTodos: vi.fn() }));

const todos = [
  { id: '1', text: '检查磁盘', state: 'COMPLETED' as const, position: 0 },
  { id: '2', text: '处理告警', state: 'IN_PROGRESS' as const, position: 1 },
  { id: '3', text: '总结结果', state: 'PENDING' as const, position: 2 },
];

describe('session todo strip', () => {
  beforeEach(() => { vi.mocked(getSessionTodos).mockResolvedValue({ code: 200, data: todos } as never); });
  afterEach(cleanup);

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
