import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import type { AiChatQueueItem } from '../../../api/ai';
import ChatQueueStrip from './ChatQueueStrip';

vi.mock('react-i18next', async () => {
  const bundle = (await import('../../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    return typeof value === 'string' ? value : key;
  };
  return { useTranslation: () => ({ t: translate }) };
});

afterEach(cleanup);

function item(id: number, delivery: 'queue' | 'steer', message = `message ${id}`): AiChatQueueItem {
  return { id, sessionId: 'chat', message, state: 'PENDING', delivery, attempts: 0 };
}

function renderStrip(options: { toolExecutionActive?: boolean; items?: AiChatQueueItem[] } = {}) {
  const handlers = { onEdit: vi.fn(), onSendNow: vi.fn(), onRetry: vi.fn(), onRemove: vi.fn() };
  render(<ChatQueueStrip items={options.items ?? [item(1, 'queue'), item(2, 'steer')]}
    toolExecutionActive={options.toolExecutionActive} {...handlers} />);
  return handlers;
}

describe('ChatQueueStrip', () => {
  it('groups steer and queue rows with their delivery hints', () => {
    const items = [item(1, 'queue'), item(2, 'steer')];

    renderStrip({ items });

    const steerGroup = screen.getByLabelText('插话');
    const queueGroup = screen.getByLabelText('排队');
    expect(within(steerGroup).getByText('将在下一步生效')).toBeTruthy();
    expect(within(queueGroup).getByText('回答结束后发送')).toBeTruthy();
    expect(within(steerGroup).getByText('message 2')).toBeTruthy();
    expect(within(queueGroup).getByText('message 1')).toBeTruthy();
  });

  it('offers send-now only on queue rows', () => {
    const handlers = renderStrip();
    const steerGroup = screen.getByLabelText('插话');
    const queueGroup = screen.getByLabelText('排队');

    expect(within(steerGroup).queryByRole('button', { name: '立即发送' })).toBeNull();
    expect(within(steerGroup).queryByRole('button', { name: '编辑' })).toBeNull();
    const sendNow = within(queueGroup).getByRole('button', { name: '立即发送' });
    fireEvent.click(sendNow);
    expect(handlers.onSendNow).toHaveBeenCalledExactlyOnceWith(item(1, 'queue'));

    fireEvent.click(within(queueGroup).getByRole('button', { name: '编辑' }));
    expect(handlers.onEdit).toHaveBeenCalledExactlyOnceWith(item(1, 'queue'));
  });

  it('tells the user a steer waits for the running tool', () => {
    renderStrip({ toolExecutionActive: true });
    expect(screen.getByText('将在当前工具结束后生效')).toBeTruthy();
    expect(screen.queryByText('将在下一步生效')).toBeNull();
  });

  it('keeps failed rows with retry and remove but no send-now', () => {
    const handlers = renderStrip({ items: [{ ...item(3, 'steer'), state: 'FAILED' }] });
    expect(screen.getByText('发送失败')).toBeTruthy();
    expect(screen.queryByRole('button', { name: '立即发送' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(handlers.onRetry).toHaveBeenCalledExactlyOnceWith(3);
    fireEvent.click(screen.getByRole('button', { name: '移除排队消息' }));
    expect(handlers.onRemove).toHaveBeenCalledExactlyOnceWith(3);
  });
});
