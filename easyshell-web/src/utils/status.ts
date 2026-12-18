import React from 'react';
import {
  SyncOutlined,
  LoadingOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
} from '@ant-design/icons';

export interface StatusEntry {
  color: string;
  text: string;
  icon?: React.ReactNode;
}

export interface StatusEntryWithLabel {
  color: string;
  label: string;
}

/**
 * Task and Job use distinct backend enums. UNKNOWN is unresolved, never retryable completion.
 */
export const taskStatusMap: Record<number, StatusEntry> = {
  0: { color: 'default', text: 'status.task.pending' },
  1: { color: 'processing', text: 'status.task.running' },
  2: { color: 'success', text: 'status.task.success' },
  3: { color: 'warning', text: 'status.task.partialFailed' },
  4: { color: 'error', text: 'status.task.failed' },
  5: { color: 'orange', text: 'status.task.rejectedOrExpired' },
  6: { color: 'warning', text: 'status.task.confirmation' },
  7: { color: 'warning', text: 'status.task.unknown' },
};

export function taskStatusEntry(task: { status: number; approvalStatus?: string | null }): StatusEntry {
  if (task.status === 0 && task.approvalStatus === 'approved') {
    return { color: 'success', text: 'status.approval.approved' };
  }
  if (task.status === 5 && task.approvalStatus === 'rejected') {
    return { color: 'error', text: 'status.task.rejected' };
  }
  if (task.status === 5 && task.approvalStatus === 'expired') {
    return { color: 'orange', text: 'status.task.expired' };
  }
  return taskStatusMap[task.status] || { color: 'warning', text: 'common.unknown' };
}

export const jobStatusMap: Record<number, StatusEntry> = {
  0: { color: 'default', text: 'status.task.pending' },
  1: { color: 'processing', text: 'status.task.running' },
  2: { color: 'success', text: 'status.task.success' },
  3: { color: 'error', text: 'status.task.failed' },
  4: { color: 'orange', text: 'status.task.timeout' },
  5: { color: 'default', text: 'status.task.cancelled' },
  6: { color: 'warning', text: 'status.task.unknown' },
};

/**
 * Host/agent status: 0 = offline, 1 = online, 2 = unstable.
 */
export const hostStatusMap: Record<number, StatusEntry> = {
  0: { color: 'red', text: 'status.host.offline' },
  1: { color: 'green', text: 'status.host.online' },
  2: { color: 'orange', text: 'status.host.unstable' },
};

/**
 * Provision status for host deployment
 */
export const provisionStatusMap: Record<string, StatusEntry> = {
  SAVED: { color: 'default', text: 'host.provisionStates.SAVED' },
  QUEUED: { color: 'processing', text: 'host.provisionStates.QUEUED' },
  PREFLIGHT: { color: 'processing', text: 'host.provisionStates.PREFLIGHT' },
  CHECKING_TARGET: { color: 'processing', text: 'host.provisionStates.CHECKING_TARGET' },
  FRESH_INSTALL_ELIGIBLE: { color: 'default', text: 'host.provisionStates.FRESH_INSTALL_ELIGIBLE' },
  EXISTING_INSTALLATION: { color: 'warning', text: 'host.provisionStates.EXISTING_INSTALLATION' },
  RECONCILIATION_INCONCLUSIVE: { color: 'warning', text: 'host.provisionStates.RECONCILIATION_INCONCLUSIVE' },
  INSTALLED_UNVERIFIED: { color: 'warning', text: 'host.provisionStates.INSTALLED_UNVERIFIED' },
  INSTALLED_VERIFIED: { color: 'success', text: 'host.provisionStates.INSTALLED_VERIFIED' },
  BLOCKED_EXISTING_INSTALLATION: { color: 'warning', text: 'host.provisionStates.BLOCKED_EXISTING_INSTALLATION' },
  INTERRUPTED_UNKNOWN: { color: 'warning', text: 'host.provisionStates.INTERRUPTED_UNKNOWN' },
  PENDING: { color: 'default', text: 'status.provision.pending', icon: React.createElement(SyncOutlined, { spin: true }) },
  CONNECTING: { color: 'processing', text: 'status.provision.connecting', icon: React.createElement(LoadingOutlined) },
  UPLOADING: { color: 'processing', text: 'status.provision.uploading', icon: React.createElement(LoadingOutlined) },
  INSTALLING: { color: 'processing', text: 'status.provision.installing', icon: React.createElement(LoadingOutlined) },
  STARTING: { color: 'processing', text: 'status.provision.starting', icon: React.createElement(LoadingOutlined) },
  VERIFYING: { color: 'processing', text: 'status.provision.verifying', icon: React.createElement(LoadingOutlined) },
  SUCCESS: { color: 'success', text: 'status.provision.success', icon: React.createElement(CheckCircleOutlined) },
  FAILED: { color: 'error', text: 'status.provision.failed', icon: React.createElement(CloseCircleOutlined) },
  UNINSTALLING: { color: 'processing', text: 'status.provision.uninstalling', icon: React.createElement(LoadingOutlined) },
  UNINSTALL_FAILED: { color: 'error', text: 'status.provision.uninstallFailed', icon: React.createElement(CloseCircleOutlined) },
  UNINSTALLED: { color: 'default', text: 'status.provision.uninstalled', icon: React.createElement(CheckCircleOutlined) },
};

/**
 * Risk level mappings
 */
export const riskLevelMap: Record<string, StatusEntry> = {
  LOW: { color: 'green', text: 'status.risk.low' },
  MEDIUM: { color: 'orange', text: 'status.risk.medium' },
  HIGH: { color: 'red', text: 'status.risk.high' },
  BANNED: { color: 'magenta', text: 'status.risk.banned' },
};

/**
 * Approval status mappings
 */
export const approvalStatusMap: Record<string, StatusEntry> = {
  pending: { color: 'processing', text: 'status.approval.pending' },
  approved: { color: 'success', text: 'status.approval.approved' },
  rejected: { color: 'error', text: 'status.approval.rejected' },
  expired: { color: 'default', text: 'status.approval.expired' },
};

/**
 * AI task type mappings
 */
export const taskTypeMap: Record<string, StatusEntryWithLabel> = {
  SECURITY_SCAN: { color: 'default', label: 'scheduled.taskType.securityScan' },
  inspect: { color: 'blue', label: 'status.taskType.inspect' },
  detect: { color: 'cyan', label: 'status.taskType.detect' },
  security: { color: 'orange', label: 'status.taskType.security' },
  disk: { color: 'purple', label: 'status.taskType.disk' },
  docker_health: { color: 'geekblue', label: 'status.taskType.dockerHealth' },
  custom: { color: 'default', label: 'scheduled.taskType.custom' },
};

/**
 * Software type mappings for host detail
 */
export const softwareTypeMap: Record<string, StatusEntry> = {
  database: { color: 'blue', text: 'status.software.database' },
  service: { color: 'green', text: 'status.software.service' },
  runtime: { color: 'purple', text: 'status.software.runtime' },
  container_engine: { color: 'cyan', text: 'status.software.containerEngine' },
  container: { color: 'orange', text: 'status.software.container' },
  other: { color: 'default', text: 'status.software.other' },
};

/**
 * Report status mappings
 */
export const reportStatusMap: Record<string, StatusEntryWithLabel> = {
  rejected: { color: 'default', label: 'reports.executionRejected' },
  expired: { color: 'warning', label: 'reports.executionExpired' },
  invalid: { color: 'error', label: 'reports.executionInvalid' },
  blocked: { color: 'error', label: 'reports.executionBlocked' },
  unknown: { color: 'warning', label: 'reports.executionUnknown' },
  pending_confirmation: { color: 'warning', label: 'reports.pendingConfirmation' },
  running: { color: 'processing', label: 'status.report.running' },
  success: { color: 'green', label: 'status.report.success' },
  failed: { color: 'red', label: 'status.report.failed' },
  partial: { color: 'orange', label: 'status.report.partial' },
};

/**
 * Get resource usage color based on threshold
 * > 80% → red, > 60% → yellow, else → green
 */
export const getResourceColor = (value: number): string => {
  if (value > 80) return 'var(--es-color-error, #ff6161)';
  if (value > 60) return 'var(--es-color-warning, #ffc533)';
  return 'var(--es-color-success, #59d499)';
};

export const provisionStepIndex: Record<string, number> = {
  PENDING: -1,
  CONNECTING: 0,
  UPLOADING: 1,
  INSTALLING: 2,
  STARTING: 3,
  VERIFYING: 4,
  SUCCESS: 5,
  FAILED: -1,
};

export function getProvisionStep(status: string): { current: number; status: 'process' | 'finish' | 'error' | 'wait' } {
  if (status === 'SUCCESS') return { current: 5, status: 'finish' };
  if (status === 'FAILED') return { current: 0, status: 'error' };
  const idx = provisionStepIndex[status] ?? -1;
  if (idx < 0) return { current: 0, status: 'wait' };
  return { current: idx, status: 'process' };
}

export const provisionStepItems = [
  { title: 'status.provisionStep.connect' },
  { title: 'status.provisionStep.upload' },
  { title: 'status.provisionStep.install' },
  { title: 'status.provisionStep.start' },
  { title: 'status.provisionStep.complete' },
];

export const uninstallStepItems = [
  { title: 'status.uninstallStep.connect' },
  { title: 'status.uninstallStep.stopService' },
  { title: 'status.uninstallStep.cleanup' },
  { title: 'status.uninstallStep.complete' },
];

export const uninstallStepIndex: Record<string, number> = {
  UNINSTALLING: 1,
  UNINSTALLED: 3,
  UNINSTALL_FAILED: -1,
};

export function getUninstallStep(status: string): { current: number; status: 'process' | 'finish' | 'error' | 'wait' } {
  if (status === 'UNINSTALLED') return { current: 3, status: 'finish' };
  if (status === 'UNINSTALL_FAILED') return { current: 1, status: 'error' };
  const idx = uninstallStepIndex[status] ?? -1;
  if (idx < 0) return { current: 0, status: 'wait' };
  return { current: idx, status: 'process' };
}
