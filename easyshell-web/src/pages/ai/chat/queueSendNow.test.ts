import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { AiChatQueueItem } from '../../../api/ai';
import {
  deliverQueueSendNow, needsCancelQuestionConfirm, requestQueueSendNow,
} from './queueSendNow';

const api = vi.hoisted(() => ({
  sendChatQueueNow: vi.fn(), steerChat: vi.fn(), completeChatQueue: vi.fn(), dispatchChatQueue: vi.fn(),
  takeChatQueue: vi.fn(), releaseChatQueue: vi.fn(),
}));
vi.mock('../../../api/ai', () => api);

const item: AiChatQueueItem = {
  id: 12, sessionId: 'chat', message: 'hello', state: 'PENDING', delivery: 'queue', attempts: 0,
};

function deps() {
  return {
    notifyResumed: vi.fn(), messageSteer: vi.fn(), messageAfterRun: vi.fn(), messageRejected: vi.fn(),
    messageFailed: vi.fn(), refreshQueue: vi.fn(), onOutcome: vi.fn(),
  };
}

describe('deliverQueueSendNow', () => {
  beforeEach(() => {
    Object.values(api).forEach(mock => mock.mockReset());
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: null });
  });

  it('issues one server request and never steers, completes, dispatches, takes or releases', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: {
      id: 12, delivery: 'queue', action: 'DISPATCHED', runId: 'run-2', sessionId: 'chat',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12);
    expect(api.steerChat).not.toHaveBeenCalled();
    expect(api.completeChatQueue).not.toHaveBeenCalled();
    expect(api.dispatchChatQueue).not.toHaveBeenCalled();
    expect(api.takeChatQueue).not.toHaveBeenCalled();
    expect(api.releaseChatQueue).not.toHaveBeenCalled();
    expect(handlers.notifyResumed).toHaveBeenCalledExactlyOnceWith({ sessionId: 'chat', runId: 'run-2' });
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
  });

  it('keeps a steer row in the panel and never attaches', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: {
      id: 12, delivery: 'steer', action: 'STEER', sessionId: 'chat',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12);
    expect(handlers.messageSteer).toHaveBeenCalledOnce();
    expect(handlers.messageAfterRun).not.toHaveBeenCalled();
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
  });

  it('keeps the row queued when the server answers QUEUED', async () => {
    api.sendChatQueueNow.mockResolvedValue({ code: 202, data: {
      id: 12, delivery: 'queue', action: 'QUEUED', sessionId: 'chat', reason: 'waiting for input',
    } });
    const handlers = deps();

    await deliverQueueSendNow(item, handlers);

    expect(handlers.messageAfterRun).toHaveBeenCalledOnce();
    expect(handlers.messageSteer).not.toHaveBeenCalled();
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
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
    expect(handlers.onOutcome).toHaveBeenCalledExactlyOnceWith('FAILED');
    expect(handlers.refreshQueue).toHaveBeenCalledOnce();
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
  });

  it('reports the server outcome so the optimistic row can be kept or retired', async () => {
    const cases = [
      [{ id: 12, delivery: 'steer', action: 'STEER', sessionId: 'chat' }, 'STEER'],
      [{ id: 12, delivery: 'queue', action: 'DISPATCHED', sessionId: 'chat' }, 'DISPATCHED'],
      [{ id: 12, delivery: 'queue', action: 'QUEUED_AFTER_RUN', sessionId: 'chat' }, 'QUEUED_AFTER_RUN'],
      [{ id: 12, delivery: 'queue', action: 'REJECTED', sessionId: 'chat' }, 'REJECTED'],
    ] as const;
    for (const [data, expected] of cases) {
      api.sendChatQueueNow.mockResolvedValue({ code: 200, data });
      const handlers = deps();
      await deliverQueueSendNow(item, handlers);
      expect(handlers.onOutcome).toHaveBeenCalledExactlyOnceWith(expected);
    }
  });
});

describe('requestQueueSendNow waiting-question confirmation', () => {
  const cancelQuestion = { id: 'ask-8', version: 4 };
  beforeEach(() => {
    Object.values(api).forEach(mock => mock.mockReset());
    api.sendChatQueueNow.mockResolvedValue({ code: 200, data: null });
  });

  it('uses the same waiting-input signal as the server gate', () => {
    expect(needsCancelQuestionConfirm('WAITING_INPUT', 0)).toBe(true);
    expect(needsCancelQuestionConfirm('RUNNING', 0)).toBe(false);
    expect(needsCancelQuestionConfirm(undefined, 1)).toBe(true);
    expect(needsCancelQuestionConfirm('COMPLETED', 0)).toBe(false);
  });

  it('does not send before confirmation and sends nothing when the user cancels', async () => {
    let resolveConfirm!: (confirmed: boolean) => void;
    const confirm = vi.fn(() => new Promise<boolean>(resolve => { resolveConfirm = resolve; }));
    const gate = { inFlight: { current: false }, confirming: { current: false } };

    const sending = requestQueueSendNow(item, deps(), {
      requiresQuestionCancelConfirm: true, cancelQuestion, confirmQuestionCancel: confirm, gate,
    });

    expect(api.sendChatQueueNow).not.toHaveBeenCalled();
    expect(gate.confirming.current).toBe(true);

    resolveConfirm(false);
    await expect(sending).resolves.toBe(false);

    expect(api.sendChatQueueNow).not.toHaveBeenCalled();
    expect(gate.confirming.current).toBe(false);
    expect(gate.inFlight.current).toBe(false);
  });

  it('sends exactly once after confirmation and releases both gates', async () => {
    const confirm = vi.fn().mockResolvedValue(true);
    const gate = { inFlight: { current: false }, confirming: { current: false } };

    await expect(requestQueueSendNow(item, deps(), {
      requiresQuestionCancelConfirm: true, cancelQuestion, confirmQuestionCancel: confirm, gate,
    })).resolves.toBe(true);

    expect(confirm).toHaveBeenCalledOnce();
    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12, cancelQuestion);
    expect(gate.confirming.current).toBe(false);
    expect(gate.inFlight.current).toBe(false);
  });

  it('ignores a second click while the confirmation is open', async () => {
    let resolveConfirm!: (confirmed: boolean) => void;
    const confirm = vi.fn(() => new Promise<boolean>(resolve => { resolveConfirm = resolve; }));
    const gate = { inFlight: { current: false }, confirming: { current: false } };

    const first = requestQueueSendNow(item, deps(), {
      requiresQuestionCancelConfirm: true, cancelQuestion, confirmQuestionCancel: confirm, gate,
    });
    const second = requestQueueSendNow(item, deps(), {
      requiresQuestionCancelConfirm: true, cancelQuestion, confirmQuestionCancel: confirm, gate,
    });
    expect(await second).toBe(false);

    resolveConfirm(true);
    await expect(first).resolves.toBe(true);
    expect(confirm).toHaveBeenCalledOnce();
    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12, cancelQuestion);
    expect(gate.inFlight.current).toBe(false);
  });

  it('does not infer consent for an unknown or changed question', async () => {
    const confirmQuestionCancel = vi.fn().mockResolvedValue(true);
    const options = { requiresQuestionCancelConfirm: true, confirmQuestionCancel };
    await expect(requestQueueSendNow(item, deps(), options)).resolves.toBe(false);
    await expect(requestQueueSendNow(item, deps(), { ...options, cancelQuestion, canDeliver: () => false })).resolves.toBe(false);
    expect(api.sendChatQueueNow).not.toHaveBeenCalled();
  });

  it('drops the receipt when its view has retired', async () => {
    let current = true;
    const handlers = deps();
    api.sendChatQueueNow.mockImplementation(async () => {
      current = false;
      return { code: 200, data: { id: item.id, action: 'DISPATCHED', runId: 'later' } };
    });
    await requestQueueSendNow(item, handlers, { isCurrent: () => current });
    expect(handlers.notifyResumed).not.toHaveBeenCalled();
    expect(handlers.refreshQueue).not.toHaveBeenCalled();
  });

  it('sends directly without confirmation outside WAITING_INPUT', async () => {
    const confirm = vi.fn();
    const gate = { inFlight: { current: false }, confirming: { current: false } };

    await expect(requestQueueSendNow(item, deps(), {
      requiresQuestionCancelConfirm: needsCancelQuestionConfirm('COMPLETED', 0),
      confirmQuestionCancel: confirm,
      gate,
    })).resolves.toBe(true);

    expect(confirm).not.toHaveBeenCalled();
    expect(api.sendChatQueueNow).toHaveBeenCalledExactlyOnceWith(12);
  });
});
