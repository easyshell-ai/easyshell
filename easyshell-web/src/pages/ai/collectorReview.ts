import { isCollectorApproval } from '../../api/aiOps';
import type { TaskDetail } from '../../types';

/** Review facts must all belong to the same personal, pending confirmation. */
export function collectorReview(task: { source?: string; approvalStatus?: string; riskLevel?: string },
  confirmation: TaskDetail['confirmation'], actor: number) {
  if (!isCollectorApproval(task) || task.approvalStatus !== 'pending' || task.riskLevel === 'BANNED'
    || !confirmation || !isCollectorApproval(confirmation) || confirmation.confirmable !== true
    || confirmation.status !== 'pending' || confirmation.dispatchedTaskId != null
    || typeof confirmation.id !== 'string' || !confirmation.id.trim() || confirmation.submittedBy !== actor) return null;
  const { collector, scriptPreview, targets, timeoutSeconds } = confirmation;
  if (!collector || typeof collector.ruleName !== 'string' || !collector.ruleName.trim() || collector.ruleName.length > 128
    || !Number.isSafeInteger(collector.intervalSeconds) || collector.intervalSeconds < 5 || collector.intervalSeconds > 86400
    || timeoutSeconds == null || !Number.isSafeInteger(timeoutSeconds) || timeoutSeconds < 5 || timeoutSeconds > 120
    || typeof scriptPreview !== 'string' || !scriptPreview.trim() || !Array.isArray(targets) || !targets.length
    || targets.some(target => typeof target?.agentId !== 'string' || !target.agentId.trim()
      || !Number.isSafeInteger(target.generation) || target.generation <= 0)
    || new Set(targets.map(target => target.agentId)).size !== targets.length) return null;
  return { ...collector, scriptPreview, targets, timeoutSeconds };
}
