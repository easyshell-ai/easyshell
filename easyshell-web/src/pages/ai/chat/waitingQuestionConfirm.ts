import { Modal } from 'antd';
import type { ChatQuestion } from '../../../api/questions';
import type { AiChatRequest } from '../../../types';

/** Undefined means no wait. False means protected, ambiguous, or not yet hydrated. */
export function questionForNewTurn(sessionId: string | null, questions: ChatQuestion[], waiting: boolean,
  protectedWait: boolean, waitingRunId?: string | null): AiChatRequest['cancelQuestion'] | false {
  if (protectedWait) return false;
  const pending = questions.filter(question => !question.sessionId || question.sessionId === sessionId);
  if (!waiting && !pending.length) return undefined;
  const question = pending[0];
  if (pending.length !== 1 || !sessionId || question.sessionId !== sessionId || question.state !== 'PENDING'
    || (waitingRunId && question.runId !== waitingRunId)
    || question.requestType !== 'ASK' || question.canReplaceWithMessage !== true
    || !question.id?.trim() || !Number.isSafeInteger(question.version) || question.version < 0) return false;
  return { id: question.id, version: question.version };
}

/** Resolve positively only from an explicit click on the destructive action. */
export function confirmCancelWaitingQuestion(t: (key: string) => string, signal?: AbortSignal,
  modal: Pick<typeof Modal, 'confirm'> = Modal): Promise<boolean> {
  return new Promise(resolve => {
    if (signal?.aborted) { resolve(false); return; }
    let settled = false;
    const abort = () => { finish(false); dialog.destroy(); };
    const finish = (confirmed: boolean) => {
      if (settled) return;
      settled = true;
      signal?.removeEventListener('abort', abort);
      resolve(confirmed);
    };
    const dialog = modal.confirm({
      title: t('workspace.queue.cancelQuestionTitle'),
      content: t('workspace.queue.cancelQuestionContent'),
      okText: t('workspace.queue.cancelQuestionConfirm'),
      cancelText: t('workspace.queue.keepQuestion'),
      focusable: { autoFocusButton: 'cancel' },
      okButtonProps: { danger: true },
      onOk: () => finish(true),
      onCancel: () => finish(false),
      afterClose: () => finish(false),
    });
    signal?.addEventListener('abort', abort, { once: true });
  });
}
