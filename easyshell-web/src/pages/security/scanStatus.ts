import type {
  SecurityLaunchState,
  SecurityScan,
  SecurityScanStatus,
} from '../../api/security';

export type ScanStatusKey =
  | 'NOT_STARTED'
  | 'SUBMITTED'
  | 'UNKNOWN'
  | 'PENDING'
  | 'RUNNING'
  | 'WAITING'
  | 'COMPLETED'
  | 'COMPLETED_ZERO'
  | 'PARTIAL'
  | 'FAILED'
  | 'CANCELLED';

export type ScanStatusTone = 'neutral' | 'active' | 'warm' | 'cool' | 'hot';

export interface ScanStatusPresentation {
  key: ScanStatusKey;
  labelKey: string;
  descKey: string;
  tagColor: string;
  tone: ScanStatusTone;
  isTerminal: boolean;
}

export function isTerminalScanStatus(status: SecurityScanStatus): boolean {
  return (
    status === 'COMPLETED' ||
    status === 'PARTIAL' ||
    status === 'FAILED' ||
    status === 'CANCELLED'
  );
}

export function resolveScanStatusPresentation(
  input: {
    status: SecurityScanStatus;
    launchState?: SecurityLaunchState | null;
    findingCount?: number | null;
  },
  options?: { expandZeroFindingsCompleted?: boolean },
): ScanStatusPresentation {
  const { status, launchState, findingCount } = input;
  const expandZero = options?.expandZeroFindingsCompleted ?? false;

  if (status === 'PENDING') {
    if (launchState === 'NOT_STARTED') {
      return {
        key: 'NOT_STARTED',
        labelKey: 'security.invest.status.NOT_STARTED',
        descKey: 'security.invest.status.desc.NOT_STARTED',
        tagColor: 'default',
        tone: 'neutral',
        isTerminal: false,
      };
    }
    if (launchState === 'SUBMITTED') {
      return {
        key: 'SUBMITTED',
        labelKey: 'security.invest.status.SUBMITTED',
        descKey: 'security.invest.status.desc.SUBMITTED',
        tagColor: 'processing',
        tone: 'active',
        isTerminal: false,
      };
    }
    if (launchState === 'UNKNOWN') {
      return {
        key: 'UNKNOWN',
        labelKey: 'security.invest.status.UNKNOWN',
        descKey: 'security.invest.status.desc.UNKNOWN',
        tagColor: 'volcano',
        tone: 'warm',
        isTerminal: false,
      };
    }
    return {
      key: 'PENDING',
      labelKey: 'security.invest.status.PENDING',
      descKey: 'security.invest.status.desc.PENDING',
      tagColor: 'default',
      tone: 'neutral',
      isTerminal: false,
    };
  }

  if (status === 'RUNNING') {
    return {
      key: 'RUNNING',
      labelKey: 'security.invest.status.RUNNING',
      descKey: 'security.invest.status.desc.RUNNING',
      tagColor: 'processing',
      tone: 'active',
      isTerminal: false,
    };
  }

  if (status === 'WAITING') {
    return {
      key: 'WAITING',
      labelKey: 'security.invest.status.WAITING',
      descKey: 'security.invest.status.desc.WAITING',
      tagColor: 'gold',
      tone: 'warm',
      isTerminal: false,
    };
  }

  if (status === 'COMPLETED') {
    const zeroFindings = (findingCount ?? 0) === 0;
    const key: ScanStatusKey = expandZero && zeroFindings ? 'COMPLETED_ZERO' : 'COMPLETED';
    return {
      key,
      labelKey: `security.invest.status.${key}`,
      descKey: zeroFindings
        ? 'security.invest.status.desc.COMPLETED_ZERO'
        : 'security.invest.status.desc.COMPLETED',
      tagColor: 'green',
      tone: 'cool',
      isTerminal: true,
    };
  }

  if (status === 'PARTIAL') {
    return {
      key: 'PARTIAL',
      labelKey: 'security.invest.status.PARTIAL',
      descKey: 'security.invest.status.desc.PARTIAL',
      tagColor: 'orange',
      tone: 'warm',
      isTerminal: true,
    };
  }

  if (status === 'FAILED') {
    return {
      key: 'FAILED',
      labelKey: 'security.invest.status.FAILED',
      descKey: 'security.invest.status.desc.FAILED',
      tagColor: 'red',
      tone: 'hot',
      isTerminal: true,
    };
  }

  return {
    key: 'CANCELLED',
    labelKey: 'security.invest.status.CANCELLED',
    descKey: 'security.invest.status.desc.CANCELLED',
    tagColor: 'default',
    tone: 'neutral',
    isTerminal: true,
  };
}

export function extractScanSnapshotText(
  scan: Pick<SecurityScan, 'objective' | 'scope' | 'requestSnapshot'>,
  field: 'objective' | 'scope',
): string | null {
  const direct = scan[field];
  if (typeof direct === 'string' && direct.trim()) {
    return direct.trim();
  }
  const snapshot = scan.requestSnapshot;
  if (typeof snapshot === 'object' && snapshot !== null && field in snapshot) {
    const candidate = (snapshot as Record<string, unknown>)[field];
    if (typeof candidate === 'string' && candidate.trim()) {
      return candidate.trim();
    }
  }
  return null;
}
