/** Delivered lifecycle contract. Historical intermediate labels do not imply a live attempt. */
export const ACTIVE_PROVISION_STATES = new Set(['QUEUED', 'PREFLIGHT', 'CONNECTING', 'CHECKING_TARGET', 'UPLOADING', 'INSTALLING', 'STARTING']);
export const DEPLOYABLE_PROVISION_STATES = new Set(['SAVED', 'FAILED']);
export const CURRENT_PROVISION_STATES = new Set([...ACTIVE_PROVISION_STATES, 'SAVED', 'FAILED', 'INSTALLED_UNVERIFIED', 'BLOCKED_EXISTING_INSTALLATION', 'INTERRUPTED_UNKNOWN', 'FRESH_INSTALL_ELIGIBLE', 'EXISTING_INSTALLATION', 'RECONCILIATION_INCONCLUSIVE', 'UNINSTALLING', 'UNINSTALL_FAILED', 'UNINSTALLED']);
export function isActiveProvision(record: { provisionStatus: string; latestAttemptId?: string | null }): boolean {
  return Boolean(record.latestAttemptId) && ACTIVE_PROVISION_STATES.has(record.provisionStatus);
}
export function canDeployProvision(record: { archived?: boolean; targetRevision?: number | null; eligibleRevision?: number | null; inspectedAt?: string | null; provisionStatus: string; latestAttemptId?: string | null }): boolean {
  return !record.archived && !isActiveProvision(record) && Number.isSafeInteger(record.targetRevision)
    && record.targetRevision! > 0 && record.eligibleRevision === record.targetRevision && Boolean(record.inspectedAt);
}
