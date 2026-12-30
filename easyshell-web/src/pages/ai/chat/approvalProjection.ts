import type { SessionApproval } from '../../../api/ai';
import { isCollectorApproval, isOpsApproval } from '../../../api/aiOps';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { shellApprovalStatus } from './shellInvocations';
import { approvalRequestFromHistory } from './timeline';
import type { ApprovalRequest } from './types';

const EMPTY: ApprovalRequest[] = [];

export function decidedApproval(item: ApprovalHistoryItem) {
  const status = shellApprovalStatus(item.approvalStatus);
  return !!status && status !== 'pending';
}

// Keep the stream's tool anchor and description. Only the snapshot supplies decision authority.
function hydrateApproval(snapshot: SessionApproval, live?: ApprovalRequest): ApprovalRequest {
  const { id, name, approvalStatus, ...facts } = snapshot;
  const bridge = snapshot.riskLevel == null && snapshot.canConfirm === false && !snapshot.confirmationStatus;
  const snapshotStatus = shellApprovalStatus(approvalStatus);
  const status = live && live.status !== 'pending' ? live.status
    : shellApprovalStatus(snapshot.confirmationStatus) === 'expired' ? 'expired' : snapshotStatus ?? 'pending';
  return {
    ...facts,
    taskId: id,
    description: live && (!live.awaitingDetails || !name) ? live.description : name,
    status,
    canConfirm: status === 'pending' && snapshot.canConfirm === true,
    awaitingDetails: bridge && (!live || !!live.awaitingDetails),
    riskLevel: snapshot.riskLevel ?? live?.riskLevel,
    createdAt: snapshot.createdAt ?? live?.createdAt,
    runId: live?.runId,
    toolCallId: live?.toolCallId,
    assistantMessageId: live?.assistantMessageId,
    taskState: live?.taskState,
  };
}

export function projectApprovals(live: ApprovalRequest[], snapshot: SessionApproval[], history: ApprovalHistoryItem[]) {
  const settled = new Set(history.filter(decidedApproval).map(item => item.taskId));
  const byTask = new Map<string, ApprovalRequest>();
  for (const item of live) {
    if (item.status !== 'pending' || !settled.has(item.taskId)) byTask.set(item.taskId, item);
  }
  for (const item of snapshot) {
    if (!settled.has(item.id)) byTask.set(item.id, hydrateApproval(item, byTask.get(item.id)));
  }
  return byTask.size ? Array.from(byTask.values()) : EMPTY;
}

interface DecisionWindow {
  sessionId: string | null;
  planLoading: boolean;
  scriptLevels?: readonly string[];
  pagePolicy: boolean;
}

/** A plan may cover an incident script, never a repair or a recurring collector. */
export function waitingForDecision(approvals: ApprovalRequest[], history: ApprovalHistoryItem[], policy: DecisionWindow) {
  const waiting = new Set<string>();
  const plan = policy.planLoading || !!policy.scriptLevels?.length;
  const covered = (risk?: string | null) => policy.planLoading || !risk || policy.scriptLevels?.includes(risk);
  for (const item of approvals) {
    if (item.status !== 'pending') continue;
    if (plan && item.sessionId === policy.sessionId) {
      const bridge = !item.source && !item.riskLevel;
      if (bridge || (item.source === 'ai_auto' && item.opsSession === 'INCIDENT' && covered(item.riskLevel))) {
        waiting.add(item.taskId);
      }
    } else if (policy.pagePolicy && !isOpsApproval(item) && !isCollectorApproval(item) && !item.riskLevel
      && (item.awaitingDetails || item.canConfirm === false)) waiting.add(item.taskId);
  }
  if (plan) {
    const known = new Set(approvals.map(item => item.taskId));
    for (const item of history) {
      // Shell receipts can precede both the pending snapshot and the full approval history.
      if (known.has(item.taskId) || approvalRequestFromHistory(item)?.status !== 'pending') continue;
      const shellOnly = !item.source && !item.riskLevel && !!item.toolCallId;
      if (shellOnly || (item.source === 'ai_auto' && covered(item.riskLevel))) waiting.add(item.taskId);
    }
  }
  return waiting;
}
