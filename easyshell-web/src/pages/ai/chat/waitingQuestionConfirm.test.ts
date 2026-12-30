import { beforeEach, describe, expect, it, vi } from 'vitest';
import { confirmCancelWaitingQuestion, questionForNewTurn } from './waitingQuestionConfirm';
import type { ChatQuestion } from '../../../api/questions';

const antd = vi.hoisted(() => ({ confirm: vi.fn() }));
vi.mock('antd', () => ({ Modal: { confirm: antd.confirm } }));

const t = (key: string) => key;

beforeEach(() => antd.confirm.mockReset());

describe('confirmCancelWaitingQuestion', () => {
  it('asks for explicit consent and resolves true only on confirm', async () => {
    const pending = confirmCancelWaitingQuestion(t);

    expect(antd.confirm).toHaveBeenCalledWith(expect.objectContaining({
      title: 'workspace.queue.cancelQuestionTitle',
      content: 'workspace.queue.cancelQuestionContent',
      okText: 'workspace.queue.cancelQuestionConfirm',
      cancelText: 'workspace.queue.keepQuestion',
    }));

    antd.confirm.mock.calls[0][0].onOk();
    await expect(pending).resolves.toBe(true);
  });

  it('admits only one versioned pending ordinary question owned by this session', () => {
    const ask = { sessionId: 'a', id: 'question', version: 0, state: 'PENDING', requestType: 'ASK', canReplaceWithMessage: true } as ChatQuestion;
    expect(questionForNewTurn('a', [ask], true, false)).toEqual({ id: 'question', version: 0 });
    expect(questionForNewTurn('a', [{ ...ask, canReplaceWithMessage: false }], true, false)).toBe(false);
    expect(questionForNewTurn('a', [{ ...ask, canReplaceWithMessage: undefined }], true, false)).toBe(false);
    expect(questionForNewTurn('a', [{ ...ask, runId: 'earlier' }], true, false, 'current')).toBe(false);
    expect(questionForNewTurn('a', [{ ...ask, runId: 'current' }], true, false, 'current')).toEqual({ id: 'question', version: 0 });
    expect(questionForNewTurn('a', [], false, false)).toBeUndefined();
    expect(questionForNewTurn('a', [], true, false)).toBe(false);
    expect(questionForNewTurn('a', [ask], true, true)).toBe(false);
    expect(questionForNewTurn('a', [ask, ask], true, false)).toBe(false);
    for (const change of [{ sessionId: 'b' }, { requestType: 'MCP_APPROVAL' }, { requestType: undefined },
      { state: 'ANSWERED' as const }, { version: NaN }]) {
      expect(questionForNewTurn('a', [{ ...ask, ...change }], true, false)).toBe(false);
    }
  });

  it('resolves false when the user cancels', async () => {
    const pending = confirmCancelWaitingQuestion(t);

    antd.confirm.mock.calls[0][0].onCancel();
    await expect(pending).resolves.toBe(false);
  });
});
