import type { HostProvisionAttemptVO } from '../../types';
import { normalizeLanguage } from '../../i18n/localeResources';

const operationKeys: ReadonlyMap<string, string> = new Map([
  ['INSTALL', 'host.history.install'],
  ['REINSTALL', 'host.history.reinstall'],
  ['TAKEOVER', 'host.history.takeover'],
  ['UNINSTALL', 'host.history.uninstall'],
  ['INSPECT', 'host.history.inspect'],
]);

const setupStages = ['PREFLIGHT', 'CONNECTING', 'CHECKING_TARGET'];
const installStages = [...setupStages, 'UPLOADING', 'INSTALLING', 'STARTING', 'VERIFYING'];
const operationStages: ReadonlyMap<string, readonly string[]> = new Map([
  ['INSTALL', installStages],
  ['TAKEOVER', installStages],
  ['REINSTALL', installStages],
  ['UNINSTALL', [...setupStages, 'UNINSTALLING', 'VERIFYING']],
  ['INSPECT', setupStages],
]);

const stageKeys: ReadonlyMap<string, string> = new Map([
  ['QUEUED', 'host.provisionStates.QUEUED'],
  ['PREFLIGHT', 'host.history.preflight'],
  ['CONNECTING', 'status.provision.connecting'],
  ['CHECKING_TARGET', 'host.provisionStates.CHECKING_TARGET'],
  ['UPLOADING', 'status.provision.uploading'],
  ['INSTALLING', 'status.provision.installing'],
  ['STARTING', 'status.provision.starting'],
  ['VERIFYING', 'status.provision.verifying'],
  ['UNINSTALLING', 'status.provision.uninstalling'],
]);

type Tone = 'default' | 'processing' | 'success' | 'warning' | 'error';
type Label = { key: string; tone: Tone };

const results: ReadonlyMap<string, Label> = new Map([
  ['INSTALLED_VERIFIED', { key: 'host.provisionStates.INSTALLED_VERIFIED', tone: 'success' }],
  ['SUCCESS', { key: 'status.provision.success', tone: 'success' }],
  ['INSTALLED_UNVERIFIED', { key: 'host.provisionStates.INSTALLED_UNVERIFIED', tone: 'warning' }],
  ['FRESH_INSTALL_ELIGIBLE', { key: 'host.provisionStates.FRESH_INSTALL_ELIGIBLE', tone: 'success' }],
  ['EXISTING_INSTALLATION', { key: 'host.provisionStates.EXISTING_INSTALLATION', tone: 'warning' }],
  ['UNINSTALLED', { key: 'status.provision.uninstalled', tone: 'success' }],
  ['FAILED', { key: 'status.provision.failed', tone: 'error' }],
  ['UNINSTALL_FAILED', { key: 'status.provision.uninstallFailed', tone: 'error' }],
  ['CANCELLED', { key: 'status.task.cancelled', tone: 'default' }],
  ['BLOCKED_EXISTING_INSTALLATION', { key: 'host.provisionStates.BLOCKED_EXISTING_INSTALLATION', tone: 'warning' }],
  ['RECONCILIATION_INCONCLUSIVE', { key: 'host.provisionStates.RECONCILIATION_INCONCLUSIVE', tone: 'warning' }],
  ['INTERRUPTED_UNKNOWN', { key: 'host.provisionStates.INTERRUPTED_UNKNOWN', tone: 'warning' }],
]);

const completed = new Set([
  'INSTALLED_VERIFIED', 'INSTALLED_UNVERIFIED', 'FRESH_INSTALL_ELIGIBLE', 'EXISTING_INSTALLATION', 'SUCCESS', 'UNINSTALLED',
]);

// HostUninstallService retries a failed platform cleanup up to this limit.
const MAX_FINALIZE_ATTEMPTS = 5;

export const takeoverBlockers: ReadonlyMap<string, string> = new Map([
  ['TAKEOVER_LAYOUT_UNVERIFIED', 'host.provisionMessages.takeoverUnsupported'],
  ['TAKEOVER_INIT_SCRIPT', 'host.provisionMessages.takeoverInitScript'],
  ['TAKEOVER_SYSTEMD_DROP_IN', 'host.provisionMessages.takeoverDropIn'],
]);

const summaries: ReadonlyMap<string, string> = new Map([
  ['AGENT_ARTIFACT_MISSING', 'host.history.artifactMissing'],
  ['UNINSTALLED_CLEAN', 'host.provisionMessages.uninstalledClean'],
  ['UNINSTALLED_WITH_RETAINED_RESIDUALS', 'host.provisionMessages.uninstalledRetainedResiduals'],
  ['UNINSTALLED_WITH_CONFIG_BACKUP', 'host.provisionMessages.uninstalledWithConfigBackup'],
  ['RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP', 'host.provisionMessages.residualPathRequiresManualCleanup'],
  ['TAKEOVER_INCOMPLETE', 'host.provisionMessages.takeoverIncomplete'],
  // Older servers reported all layouts, including recoverable drop-ins, with this code.
  ['TAKEOVER_UNSUPPORTED_INSTALLATION', 'host.provisionStates.BLOCKED_EXISTING_INSTALLATION'],
  ...takeoverBlockers,
  ['SSH_HOST_KEY_CHANGED', 'host.provisionCodes.hostKeyChanged'],
  ['SSH_HOST_KEY_UNTRUSTED', 'host.provisionCodes.hostKeyUntrusted'],
  ['SSH_HOST_KEY_PIN_INVALID', 'host.provisionCodes.hostKeyPinInvalid'],
  ['SSH_HOST_KEY_PERSIST_FAILED', 'host.provisionCodes.hostKeyPersistFailed'],
  ['AGENT_SERVICE_UNVERIFIED', 'host.provisionCodes.agentServiceUnverified'],
  ['MANAGED_AGENT_CONFIG_CHANGED', 'host.provisionCodes.managedConfigChanged'],
  ['MANAGED_INSTALL_PROOF_FAILED', 'host.provisionCodes.managedProofFailed'],
  ['SSH_PROTOCOL_OR_AUTH_FAILED', 'host.history.connectionFailed'],
  ['SSH_TIMEOUT', 'host.history.connectionTimedOut'],
  ['PREVIOUS_PROCESS_INTERRUPTED', 'host.history.serverInterrupted'],
  ['DEADLINE_OUTCOME_UNKNOWN', 'host.history.deadlineReached'],
  ['PREFLIGHT_DEADLINE', 'host.history.deadlineReached'],
  ['LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND', 'host.provisionStates.INSTALLED_UNVERIFIED'],
  ['REINSTALL_LOCALLY_VERIFIED', 'host.provisionStates.INSTALLED_UNVERIFIED'],
  ['REGISTRATION_VERIFIED', 'host.provisionStates.INSTALLED_VERIFIED'],
  ['UNINSTALL_FINALIZING', 'host.history.finalizing'],
]);

export function provisionSummaryKey(summary?: string | null): string | undefined {
  return summary ? summaries.get(summary) : undefined;
}

export function attemptOperationKey(operation: string): string {
  return operationKeys.get(operation) ?? 'host.history.unknownOperation';
}

function isRunning(attempt: HostProvisionAttemptVO): boolean {
  return !attempt.finishedAt && (stageKeys.has(attempt.status) || attempt.status === 'PENDING');
}

export function attemptResult(attempt: HostProvisionAttemptVO): Label {
  if (isRunning(attempt)) {
    return attempt.status === 'QUEUED' || attempt.status === 'PENDING'
      ? { key: 'host.provisionStates.QUEUED', tone: 'default' }
      : { key: 'status.task.running', tone: 'processing' };
  }
  return results.get(attempt.status) ?? { key: 'host.history.unknownResult', tone: 'warning' };
}

export function isRoutineInspection(attempt: HostProvisionAttemptVO): boolean {
  return attempt.operation === 'INSPECT'
    && (attempt.status === 'FRESH_INSTALL_ELIGIBLE' || attempt.status === 'EXISTING_INSTALLATION');
}

export function attemptFinalization(attempt: HostProvisionAttemptVO): (Label & { pending: boolean }) | null {
  switch (attempt.finalizeState) {
    case 'PENDING': return { key: 'host.history.finalizePending', tone: 'processing', pending: true };
    case 'PROCESSING': return { key: 'host.history.finalizing', tone: 'processing', pending: true };
    case 'DONE': return { key: 'host.history.finalized', tone: 'success', pending: false };
    case 'FAILED': return {
      key: 'host.history.finalizeFailed', tone: 'warning',
      pending: attempt.operation === 'UNINSTALL' && attempt.status === 'UNINSTALLED'
        && attempt.finalizeAttempts != null && attempt.finalizeAttempts < MAX_FINALIZE_ATTEMPTS,
    };
    default:
      // Completed remote uninstalls can be read before the scheduled finalizer claims them.
      if (!attempt.finalizeState && attempt.operation === 'UNINSTALL' && attempt.status === 'UNINSTALLED') {
        return { key: 'host.history.finalizePending', tone: 'processing', pending: true };
      }
      return attempt.finalizeState
        ? { key: 'host.history.unknownResult', tone: 'warning', pending: false }
        : null;
  }
}

export function shouldPollAttempt(attempt: HostProvisionAttemptVO): boolean {
  return isRunning(attempt) || attemptFinalization(attempt)?.pending === true;
}

function displayStage(operation: string, code: string): string {
  if (operation === 'UNINSTALL' && code === 'INSTALLING') return 'UNINSTALLING';
  return code;
}

function stageKey(operation: string, code: string): string {
  if (operation === 'UNINSTALL' && code === 'VERIFYING') return 'host.history.verifyingRemoval';
  return stageKeys.get(code) ?? 'host.history.unknownResult';
}

export function attemptProgress(attempt: HostProvisionAttemptVO) {
  const stages = operationStages.get(attempt.operation) ?? [];
  const running = isRunning(attempt);
  const result = attemptResult(attempt);
  const events: { code: string; key: string; at: string }[] = [];
  let furthest = -2; // The queue is before the first operation stage.

  function stageIndex(code: string | undefined): number {
    if (code === 'QUEUED' || code === 'PENDING') return -1;
    const index = code ? stages.indexOf(code) : -1;
    return index < 0 ? -2 : index;
  }

  for (const event of attempt.stages) {
    const code = displayStage(attempt.operation, event.code);
    const index = stageIndex(code);
    // The log is in append order. Keep the first evidence of advancing to a stage.
    if (index <= furthest) continue;
    furthest = index;
    events.push({ code, key: stageKey(attempt.operation, code), at: event.at });
  }

  const currentCode = displayStage(attempt.operation, attempt.status);
  const reached = Math.max(furthest, stageIndex(currentCode));
  const stage = reached >= 0 ? stages[reached] : undefined;
  const complete = completed.has(attempt.status);
  return {
    events,
    currentKey: running && stage ? stageKey(attempt.operation, stage) : undefined,
    percent: complete ? 100 : Math.round((Math.max(0, reached + 1) / (stages.length + 1)) * 100),
    status: running && reached >= 0 ? 'active' as const
      : result.tone === 'error' ? 'exception' as const
      : complete && result.tone === 'success' ? 'success' as const
      : 'normal' as const,
    // Platform finalization is shown separately from the legacy summary marker.
    summaryKey: running || attempt.summary === 'UNINSTALL_FINALIZING' ? undefined : provisionSummaryKey(attempt.summary),
  };
}

export function mergeAttemptPages(previous: HostProvisionAttemptVO[], page: HostProvisionAttemptVO[]): HostProvisionAttemptVO[] {
  const byId = new Map(previous.map(attempt => [attempt.id, attempt]));
  for (const attempt of page) {
    if (!byId.has(attempt.id)) byId.set(attempt.id, attempt);
  }
  return [...byId.values()];
}

export function localHistoryDate(language: string | undefined) {
  const formatter = new Intl.DateTimeFormat(normalizeLanguage(language), { dateStyle: 'short', timeStyle: 'short' });
  return (value: string | null | undefined): string | null => {
    const timestamp = value ? Date.parse(value) : NaN;
    return Number.isFinite(timestamp) ? formatter.format(timestamp) : null;
  };
}
