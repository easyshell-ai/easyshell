const statusKeys: Record<string, string> = {
  PENDING: 'workspace.shellStatus.pending',
  RUNNING: 'workspace.shellStatus.running',
  DISPATCHED: 'workspace.dispatched',
  SUCCESS: 'workspace.shellStatus.success',
  COMPLETED: 'workspace.shellStatus.success',
  PARTIAL: 'workspace.shellStatus.partial',
  FAILED: 'workspace.shellStatus.failed',
  CANCELLED: 'workspace.shellStatus.cancelled',
  REJECTED: 'workspace.shellStatus.rejected',
  EXPIRED: 'workspace.shellStatus.expired',
  PENDING_CONFIRMATION: 'workspace.shellStatus.awaitingApproval',
  WAITING_CONFIRMATION: 'workspace.shellStatus.awaitingApproval',
  NOT_EXECUTED: 'workspace.shellStatus.awaitingApproval',
  UNKNOWN: 'workspace.shellStatus.unknown',
  RECORDED: 'workspace.shellStatus.recorded',
};

export function formatShellStatus(status: string, t: (key: string) => string): string {
  return t(Object.hasOwn(statusKeys, status) ? statusKeys[status] : statusKeys.UNKNOWN);
}
