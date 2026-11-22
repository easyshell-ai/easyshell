import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { AiChatQueueItem } from '../../../api/ai';
import { deliverQueueSendNow } from './queueSendNow';

const api = vi.hoisted(() => ({
  sendChatQueueNow: vi.fn(), steerChat: vi.fn(), completeChatQueue: vi.fn(), dispatchChatQueue: vi.fn(),
}));
vi.mock('../../../api/ai', () => api);

const item: AiChatQueueItem = {
  id: 12, sessionId: 'chat', message: 'hello', state: 'PENDING', attempts: 0,
};

function deps() {
  return {
    notifyResumed: vi.fn(), messageAfterRun: vi.fn(), messageRejected: vi.fn(),
    messageFailed: vi.fn(), refreshQueue: vi.fn(),
  };
}

describe('deliverQueueSendNow', () => {
  beforeEach(() => {
    Object.values(api).forEach(mock => mock.mockReset());
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: null });
  });

  it('issues one server request and never steers, completes or dispatch-promotes', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: {
      id: 12, delivery: 'queue', action: 'DISPATCHED', runId: 'run-2', sessionId: 'chat',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12);
    expect(api.steerChat).not.toHaveBeenCalled();
    expect(api.completeChatQueue).not.toHaveBeenCalled();
    expect(api.dispatchChatQueue).not.toHaveBeenCalled();
    expect(handlers.notifyResumed).toHaveBeenCalledExactlyOnceWith({ sessionId: 'chat', runId: 'run-2' });
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
  });

  it('keeps the row and reports that it sends after the current answer on 202', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 202, data: {
      id: 12, delivery: 'queue', action: 'QUEUED_AFTER_RUN', sessionId: 'chat', reason: '当前回答结束后发送',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(handlers.messageAfterRun).toHaveBeenCalledOnce();
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
  });

  it('shows the server reason for a rejected row without removing it', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 409, message: '只有待发送的消息可以立即发送', data: {
      id: 12, delivery: 'queue', action: 'REJECTED', reason: '只有待发送的消息可以立即发送',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(handlers.messageRejected).toHaveBeenCalledWith('只有待发送的消息可以立即发送');
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
  });

  it('refreshes after a transport failure and never attaches', async () => {
    api.sendChatQueueNow.mockRejectedValue(new Error('offline'));
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(handlers.messageFailed).toHaveBeenCalledOnce();
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
  });
});
