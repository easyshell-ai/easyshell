import type {
  HostBatchAction, HostBatchPreviewTarget, HostBatchReceiptTarget, HostBatchTarget,
} from '../../../api/hostBatchOperations';
import type { HostCredentialVO } from '../../../types';
import { isRegisteredHost } from '../hostInventory';

export const batchActionLabels: Record<HostBatchAction, string> = {
  REMOVE_RECORD: 'remove',
  UNINSTALL: 'uninstall',
  ARCHIVE: 'archive',
  REINSTALL: 'reinstall',
  RESTART_AGENT: 'restart',
  UPDATE_CONFIG: 'configure',
  MIGRATE_CONNECTION: 'migrate',
};

export const batchPreviewGroups = [
  { applicability: 'EXECUTABLE', title: 'eligible' },
  { applicability: 'MANUAL', title: 'manual' },
  { applicability: 'BLOCKED', title: 'excluded' },
] as const;

const reasonLabels: Readonly<Record<string, string>> = {
  TARGET_NOT_FOUND: 'notFound',
  TARGET_ARCHIVED: 'archived',
  REGISTERED_AGENT_REQUIRED: 'registeredCannotArchive',
  TARGET_TYPE_MISMATCH: 'wrongType',
  UNINSTALL_IN_PROGRESS: 'uninstallInProgress',
  AGENT_NOT_REGISTERED: 'notRegistered',
  LIFECYCLE_SESSION_ACTIVE: 'lifecycleActive',
  ACTIVE_TASKS: 'activeTasks',
  PROVISION_ALREADY_ACTIVE: 'provisionActive',
  PROVEN_MANAGED_INSTALL_REQUIRED: 'managedRequired',
  RESTART_OUTCOME_UNKNOWN: 'restartUnknown',
  RESTART_IN_PROGRESS: 'restartActive',
  AGENT_OFFLINE: 'offline',
  AGENT_UPGRADE_REQUIRED: 'upgrade',
  SERVER_URL_NOT_CONFIGURED: 'noRecommendation',
  BOUND_HTTP_DISABLED: 'secureRequired',
  CONNECTION_ALREADY_AT_TARGET: 'alreadyAtAddress',
  MANAGED_SSH_UNAVAILABLE: 'managedUnavailable',
  BATCH_PREVIEW_STALE: 'stale',
  AGENT_MIGRATION_TARGET_UNVERIFIED: 'targetUnverified',
  CONFIG_SUPERSEDED: 'configSuperseded',
  AGENT_GENERATION_CHANGED: 'generationChanged',
  PROVISION_FAILED: 'provisionFailed',
  RESTART_FAILED: 'restartFailed',
  PROVISION_CANCELLED: 'provisionCancelled',
  MIGRATION_FAILED: 'migrationFailed',
  UNINSTALL_FINALIZATION_PENDING: 'uninstallFinalizationPending',
  MANAGED_SSH_TRUST_UNAVAILABLE: 'managedUnavailable',
  MANAGED_SSH_CREDENTIAL_UNAVAILABLE: 'managedUnavailable',
  BATCH_APPROVAL_SESSION_CHANGED: 'approvalSessionChanged',
};

export function batchReasonKey(reason?: string | null) {
  return reason && Object.hasOwn(reasonLabels, reason) ? `inventoryBatchExperience.reasons.${reasonLabels[reason]}` : undefined;
}

export function inventoryTarget(row: HostCredentialVO): HostBatchTarget | undefined {
  if (isRegisteredHost(row) && row.agentId) return { agentId: row.agentId };
  if (row.id != null) return { credentialId: row.id };
  return undefined;
}

export const inventoryLabel = (row: HostCredentialVO) => row.hostName || row.hostname || row.ip || '—';

export function matchesInventoryTarget(row: HostBatchPreviewTarget, target: HostBatchTarget | undefined) {
  if (!target) return false;
  return target.agentId != null ? row.agentId === target.agentId : row.credentialId === target.credentialId;
}

export function selectionSignature(rows: readonly HostCredentialVO[]) {
  return rows.map(row => JSON.stringify([
    inventoryTarget(row), row.agentId, row.id, row.ip, inventoryLabel(row), row.generation, row.targetRevision,
  ])).sort().join('\n');
}

export function samePreviewTargets(previewTargets: HostBatchPreviewTarget[], requested: HostBatchTarget[]) {
  if (previewTargets.length !== requested.length) return false;
  return requested.every(target => previewTargets.filter(row => matchesInventoryTarget(row, target)).length === 1)
    && previewTargets.every(row => requested.filter(target => matchesInventoryTarget(row, target)).length === 1);
}

export function previewTargetKey(row: HostBatchPreviewTarget) {
  return row.agentId ? `agent:${row.agentId}` : `credential:${row.credentialId}`;
}

export function previewTargetChanged(previous: HostBatchPreviewTarget, current: HostBatchPreviewTarget) {
  return previous.label !== current.label || previous.ip !== current.ip
    || previous.applicability !== current.applicability || previous.reason !== current.reason
    || previous.currentUrl !== current.currentUrl || previous.canary !== current.canary
    || previous.currentValues?.heartbeatInterval !== current.currentValues?.heartbeatInterval
    || previous.currentValues?.logLevel !== current.currentValues?.logLevel;
}

export function receiptTargetsSignature(targets: HostBatchReceiptTarget[]) {
  return targets.map(row => JSON.stringify([row.agentId, row.credentialId, row.label, row.ip])).sort().join('\n');
}

export function receiptRetryTargets(targets: HostBatchReceiptTarget[]) {
  return targets.filter(row => row.retryable === true && (row.status === 'FAILED'
    || row.status === 'STALE' || (row.status === 'SKIPPED' && row.reason === 'BATCH_PREVIEW_STALE')));
}

export function publicId(value?: string | null): string | undefined {
  return value && /^[\w.-]{1,128}$/.test(value) ? value : undefined;
}
