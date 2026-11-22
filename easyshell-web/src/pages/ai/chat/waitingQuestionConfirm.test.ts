import { beforeEach, describe, expect, it, vi } from 'vitest';
import { confirmCancelWaitingQuestion } from './waitingQuestionConfirm';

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
      cancelText: 'common.cancel',
    }));

    antd.confirm.mock.calls[0][0].onOk();
    await expect(pending).resolves.toBe(true);
  });

  it('resolves false when the user cancels', async () => {
    const pending = confirmCancelWaitingQuestion(t);

    antd.confirm.mock.calls[0][0].onCancel();
    await expect(pending).resolves.toBe(false);
  });
});
