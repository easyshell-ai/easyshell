import type { TFunction } from 'i18next';
import type { AiChatMessage, ChatTaskOrigin } from '../types';
import { isOwnChatMessage } from './chatDisplay';

const taskLabels: Record<ChatTaskOrigin, string> = {
  OPS_CONFIGURE: 'workspace.taskOrigin.opsConfigure',
  OPS_MANUAL: 'workspace.taskOrigin.opsManual',
  OPS_INCIDENT: 'workspace.taskOrigin.opsIncident',
  OPS_FOLLOW_UP: 'aiOps.planView.followUp',
  SCAN_MANUAL: 'workspace.taskOrigin.scanManual',
  SCAN_RETRY: 'workspace.taskOrigin.scanRetry',
  SCAN_TIMER: 'workspace.taskOrigin.scanTimer',
  SCAN_IMMEDIATE: 'workspace.taskOrigin.scanImmediate',
  FINDING_GENERATION: 'workspace.taskOrigin.findingGeneration',
  DELEGATION: 'workspace.taskOrigin.delegation',
  UNKNOWN: 'workspace.taskOrigin.unknown',
};

function taskObjective({ role, taskOrigin, content }: AiChatMessage): string {
  return role === 'background' && (taskOrigin === 'OPS_CONFIGURE' || taskOrigin === 'OPS_MANUAL') ? content : '';
}

export function backgroundMessage(message: AiChatMessage, t: TFunction) {
  const { taskOrigin, content } = message;
  if (taskOrigin == null) return { label: t('workspace.subagentResult'), content, isTask: false };
  return {
    label: t(Object.hasOwn(taskLabels, taskOrigin) ? taskLabels[taskOrigin] : taskLabels.UNKNOWN),
    content: taskObjective(message),
    isTask: true,
  };
}

export function showPendingObjective(messages: readonly AiChatMessage[], sessionId: string) {
  return !messages.some(item => isOwnChatMessage(item, sessionId) && taskObjective(item).trim());
}
