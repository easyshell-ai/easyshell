import type { SecurityReportStatus } from '../../api/security';

/** Shared tag colors so the list projection and the detail history agree. */
export const securityReportStatusColor: Record<SecurityReportStatus, string> = {
  PENDING: 'default',
  RENDERING: 'processing',
  READY: 'green',
  FAILED: 'red',
  UNKNOWN: 'gold',
};
