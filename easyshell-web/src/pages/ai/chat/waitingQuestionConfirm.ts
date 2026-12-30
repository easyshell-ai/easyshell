import { Modal } from 'antd';
import type { ChatQuestion } from '../../../api/questions';
import type { AiChatRequest } from '../../../types';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';
import type { useChatSnapshot } from '../../../hooks/useChatSnapshot';
import { decidedApproval } from './approvalProjection';
import type { ChatRunState } from './types';

export function selectTurnWait({ sessionId, run, workspace, workspaceRunning, snapshot, protectedWait, allowReplacement, operations }: {
  sessionId: string | null;
  run?: ChatRunState;
  workspace?: WorkspaceSessionStatus;
  workspaceRunning: boolean;
  snapshot: Pick<ReturnType<typeof useChatSnapshot>, 'questions' | 'history' | 'approvalHistory' | 'answering'>;
  protectedWait: boolean;
  allowReplacement: boolean;
  operations: boolean;
}) {
  const suspended = run?.sessionId === sessionId && run.status === 'WAITING_INPUT' ? run.runId : undefined;
  const workspaceWait = workspace?.runStatus === 'WAITING_INPUT';
  const waiting = workspaceWait || workspace?.turnStatus === 'WAITING_QUESTION'
    || (!!suspended && !workspaceRunning && !snapshot.history.some(item => item.runId === suspended && item.state !== 'PENDING'));
  // A historical approval may outlive its turn. Only a current wait can block ASK replacement.
  const locked = protectedWait || !!snapshot.answering || workspace?.turnStatus === 'WAITING_APPROVAL'
    || workspace?.turnStatus === 'RESUMING';
  const question = questionForNewTurn(sessionId, snapshot.questions, waiting, locked,
    suspended ?? (workspaceWait ? workspace.runId : undefined));
  const resolvedApprovalRunId = operations && suspended && snapshot.approvalHistory.some(item =>
    item.runId === suspended && decidedApproval(item)) ? suspended : undefined;
  return {
    question,
    waitBlocked: question === false || (!!question && !allowReplacement),
    waitingForInput: waiting || question !== undefined,
    resolvedApprovalRunId,
  };
}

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
