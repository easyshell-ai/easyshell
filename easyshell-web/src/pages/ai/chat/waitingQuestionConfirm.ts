import { Modal } from 'antd';

/** Explicit consent before a queued send cancels the question the AI is waiting for. */
export function confirmCancelWaitingQuestion(t: (key: string) => string): Promise<boolean> {
  return new Promise(resolve => {
    let settled = false;
    const finish = (confirmed: boolean) => {
      if (settled) return;
      settled = true;
      resolve(confirmed);
    };
    Modal.confirm({
      title: t('workspace.queue.cancelQuestionTitle'),
      content: t('workspace.queue.cancelQuestionContent'),
      okText: t('workspace.queue.cancelQuestionConfirm'),
      cancelText: t('common.cancel'),
      onOk: () => finish(true),
      onCancel: () => finish(false),
    });
  });
}
