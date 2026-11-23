import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import type { InternalAxiosRequestConfig } from 'axios';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import SecurityPage from './SecurityPage';
import ScanLaunchDialog from './ScanLaunchDialog';
import request, { clearSession, setToken } from '../../api/request';
import {
  createSecurityScan,
  createSecurityScanReport,
  createSecurityScriptVersion,
  disposeSecurityFinding,
  executeSecurityScriptVersion,
  fetchSecurityScriptContent,
  finishSecurityScan,
  getSecurityFinding,
  getSecurityFindings,
  getSecurityOverview,
  getSecurityScan,
  getSecurityScanReports,
  getSecurityScans,
  getSecurityScriptAttempt,
  getSecurityScriptAttempts,
  getSecurityScriptVersions,
  previewSecurityScriptVersion,
  type SecurityFindingDetail,
  type SecurityFindingPage,
  type SecurityFindingSummary,
  type SecurityObservation,
  type SecurityOverview,
  type SecurityReport,
  type SecurityScan,
  type SecurityScanPage,
  type SecurityScanSummary,
  type SecurityScriptAttempt,
  type SecurityScriptAttemptPage,
  type SecurityScriptExecution,
  type SecurityScriptPreview,
  type SecurityScriptVersion,
  type SecurityStateEvent,
} from '../../api/security';
import { createChatSession, getChatSessions, getScheduledOccurrences, getScheduledTasks } from '../../api/ai';
import { getHostList } from '../../api/host';
import type { Agent, AiChatSession, AiScheduledTask, ApiResponse } from '../../types';

vi.mock('../../api/security', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/security')>();
  return {
    ...actual,
    getSecurityOverview: vi.fn(),
    getSecurityFindings: vi.fn(),
    getSecurityFinding: vi.fn(),
    disposeSecurityFinding: vi.fn(),
    createSecurityScan: vi.fn(),
    getSecurityScan: vi.fn(),
    getSecurityScans: vi.fn(),
    finishSecurityScan: vi.fn(),
    getSecurityScanReports: vi.fn(),
    createSecurityScanReport: vi.fn(),
    getSecurityReport: vi.fn(),
    createSecurityScriptVersion: vi.fn(),
    fetchSecurityScriptContent: vi.fn(),
    getSecurityScriptVersions: vi.fn(),
    previewSecurityScriptVersion: vi.fn(),
    executeSecurityScriptVersion: vi.fn(),
    getSecurityScriptAttempts: vi.fn(),
    getSecurityScriptAttempt: vi.fn(),
  };
});
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/ai', () => ({
  createChatSession: vi.fn(),
  getChatSessions: vi.fn(),
  getScheduledTasks: vi.fn(),
  getScheduledOccurrences: vi.fn(),
}));
vi.mock('react-i18next', () => {
  const t = (key: string, options?: Record<string, unknown>) =>
    options === undefined ? key : `${key} ${JSON.stringify(options)}`;
  return { useTranslation: () => ({ t }) };
});

function response<T>(data: T): ApiResponse<T> {
  return { code: 200, message: '', data };
}

const overview: SecurityOverview = {
  totalFindings: 2,
  unresolvedFindings: 1,
  activeScans: 3,
  bySeverity: { HIGH: 1, MEDIUM: 0, LOW: 1 },
  byDisposition: { OPEN: 1, RESOLVED: 1 },
};

const highFinding: SecurityFindingSummary = {
  id: 1,
  fingerprint: 'fp-high',
  agentId: 'h1',
  generation: 4,
  assetKey: 'ssh',
  location: '22/tcp',
  severity: 'HIGH',
  type: 'VULNERABILITY',
  confidence: 'CONFIRMED',
  disposition: 'OPEN',
  title: 'Exposed SSH root login',
  firstSeenAt: '2026-11-21T08:00:00',
  lastSeenAt: '2026-11-22T08:00:00',
  resolvedAt: null,
  acceptedUntil: null,
  version: 1,
};

const lowFinding: SecurityFindingSummary = {
  id: 2,
  fingerprint: 'fp-low',
  agentId: 'h2',
  generation: 5,
  assetKey: 'http',
  location: '8080/tcp',
  severity: 'LOW',
  type: 'INFORMATION',
  confidence: 'NEEDS_REVIEW',
  disposition: 'OPEN',
  title: 'Listening service reminder',
  firstSeenAt: '2026-11-20T08:00:00',
  lastSeenAt: '2026-11-22T01:00:00',
  resolvedAt: null,
  acceptedUntil: null,
  version: 3,
};

const firstPage: SecurityFindingPage = {
  items: [highFinding, lowFinding],
  page: 0,
  size: 20,
  total: 2,
  totalPages: 1,
};

function observation(id: number, evidenceSummary: string, receivedAt: string): SecurityObservation {
  return {
    id,
    scanId: 7,
    source: 'AI',
    taskId: `task-${id}`,
    jobId: null,
    sessionId: 'sess-1',
    toolCallId: null,
    evidenceSummary,
    observedAt: receivedAt,
    receivedAt,
    late: false,
    findingRevision: 0,
    resultCode: null,
    createdAt: receivedAt,
  };
}

function stateEvent(
  id: number,
  fromDisposition: SecurityStateEvent['fromDisposition'],
  toDisposition: SecurityStateEvent['toDisposition'],
  reason: string,
  createdAt: string,
): SecurityStateEvent {
  return {
    id,
    fromDisposition,
    toDisposition,
    actorUserId: 1,
    source: 'USER',
    reason,
    expectedVersion: 0,
    createdAt,
  };
}

const detail: SecurityFindingDetail = {
  ...lowFinding,
  description: 'This service listens on a public port.',
  attackScenario: 'An attacker could reach the service without authentication.',
  verification: null,
  remediation: null,
  references: null,
  createdBy: 1,
  createdAt: '2026-11-20T08:00:00',
  updatedAt: '2026-11-22T01:00:00',
  observations: [observation(11, 'Older evidence', '2026-11-20T10:00:00')],
  stateEvents: [stateEvent(21, null, 'OPEN', 'Finding registered', '2026-11-20T08:00:00')],
};

const hostOne: Agent = {
  id: 'h1',
  hostname: 'web-1',
  ip: '10.0.0.1',
  os: 'linux',
  arch: 'x64',
  kernel: '6.1',
  cpuModel: 'cpu',
  cpuCores: 2,
  memTotal: 1024,
  agentVersion: '1.0',
  status: 1,
  lastHeartbeat: '2026-11-22T01:00:00',
  cpuUsage: 10,
  memUsage: 20,
  diskUsage: 30,
  registeredAt: '2026-11-01T00:00:00',
  createdAt: '2026-11-01T00:00:00',
  updatedAt: '2026-11-22T01:00:00',
};

const hostTwo: Agent = { ...hostOne, id: 'h2', hostname: 'web-2', ip: '10.0.0.2' };

const session: AiChatSession = {
  id: 'sess-1',
  title: 'Investigate host',
  provider: 'openai',
  messageCount: 2,
  createdAt: '2026-11-22T00:00:00',
  updatedAt: '2026-11-22T00:00:00',
};

const scan: SecurityScan = {
  id: 42,
  scanType: 'MANUAL',
  actorUserId: 1,
  aiSessionId: 'sess-1',
  status: 'PENDING',
  coverage: 'NOT_STARTED',
  requestSnapshot: {},
  definitionSnapshot: {},
  targets: [
    { agentId: 'h1', generation: 4, state: 'PENDING', lastTaskId: null, lastSeenAt: null },
    { agentId: 'h2', generation: 5, state: 'PENDING', lastTaskId: null, lastSeenAt: null },
  ],
  findingCount: 0,
  observationCount: 0,
  scheduledTaskId: null,
  occurrenceId: null,
  reportState: null,
  notificationState: null,
  createdAt: '2026-11-22T01:00:00',
  startedAt: null,
  finishedAt: null,
  version: 0,
};

const scanSummaryManual: SecurityScanSummary = {
  id: 42,
  scanType: 'MANUAL',
  actorUserId: 1,
  status: 'RUNNING',
  coverage: 'NOT_STARTED',
  createdAt: '2026-11-22T01:00:00',
  startedAt: '2026-11-22T01:01:00',
  finishedAt: null,
  targetCount: 2,
  findingCount: 1,
};

const scanSummaryScheduled: SecurityScanSummary = {
  id: 41,
  scanType: 'SCHEDULED',
  actorUserId: 1,
  status: 'PARTIAL',
  coverage: 'NOT_STARTED',
  createdAt: '2026-11-21T03:00:00',
  startedAt: '2026-11-21T03:00:05',
  finishedAt: '2026-11-21T03:04:00',
  targetCount: 1,
  findingCount: 3,
};

const scanPage: SecurityScanPage = {
  items: [scanSummaryManual, scanSummaryScheduled],
  page: 0,
  size: 20,
  total: 2,
  totalPages: 1,
};

const scanDetail: SecurityScan = {
  ...scan,
  status: 'PARTIAL',
  findingCount: 1,
  observationCount: 4,
  scheduledTaskId: 5,
  occurrenceId: 'occ-security-1',
  reportState: 'READY',
  notificationState: 'SENT',
  startedAt: '2026-11-22T01:01:00',
  finishedAt: '2026-11-22T01:05:00',
  targets: [
    { agentId: 'h1', generation: 4, state: 'COMPLETED', lastTaskId: 'task-1', lastSeenAt: '2026-11-22T01:03:00' },
    { agentId: 'h2', generation: 5, state: 'FAILED', lastTaskId: 'task-2', lastSeenAt: '2026-11-22T01:04:00' },
  ],
};

const reportPdfHash = 'b'.repeat(64);
const reportSnapshotHash = 'c'.repeat(64);
const olderReportPdfHash = 'd'.repeat(64);
const olderReportSnapshotHash = 'e'.repeat(64);

function report(overrides: Partial<SecurityReport> = {}): SecurityReport {
  return {
    id: 1,
    scanId: 42,
    reportVersion: 1,
    status: 'READY',
    snapshotSha256: reportSnapshotHash,
    pdfSha256: reportPdfHash,
    sizeBytes: 2048,
    createdAt: '2026-11-22T05:00:00',
    generatedAt: '2026-11-22T05:01:00',
    lastError: null,
    ...overrides,
  };
}

const originalRequestAdapter = request.defaults.adapter;
const originalCreateObjectURL = URL.createObjectURL;
const originalRevokeObjectURL = URL.revokeObjectURL;

const securityPolicyJson = JSON.stringify({
  objective: 'Check SSH exposure',
  scope: 'Linux hosts',
  executionMode: 'BUILD',
  notifyPolicy: {
    minimumSeverity: 'MEDIUM',
    channels: ['feishu'],
    events: ['FINDING_NEW', 'REOPENED', 'NEEDS_REVIEW', 'SCAN_FAILED', 'SCAN_PARTIAL'],
  },
});

const securitySchedule = {
  executionUserId: 1,
  id: 5,
  name: 'Nightly security scan',
  description: 'Security scan summary',
  taskType: 'SECURITY_SCAN',
  cronExpression: '0 0 3 * * ?',
  timeZone: 'UTC',
  targetType: 'agent',
  targetIds: 'h1,h2',
  scriptTemplate: null,
  aiPrompt: null,
  enabled: true,
  lastRunAt: '2026-11-22T03:00:00',
  nextRunAt: null,
  createdBy: 1,
  createdAt: '2026-11-20T00:00:00',
  updatedAt: '2026-11-22T00:00:00',
  notifyStrategy: null,
  notifyChannels: null,
  notifyAiPrompt: null,
  securityPolicyJson,
} as AiScheduledTask & { securityPolicyJson: string };

const legacySchedule: AiScheduledTask = {
  executionUserId: 1,
  id: 6,
  name: 'Legacy script plan',
  description: 'SCRIPT plan',
  taskType: 'inspect',
  cronExpression: '0 0 2 * * ?',
  timeZone: 'Asia/Shanghai',
  targetType: 'agent',
  targetIds: 'h1',
  scriptTemplate: 'echo hello',
  aiPrompt: null,
  enabled: true,
  lastRunAt: null,
  nextRunAt: null,
  createdBy: 1,
  createdAt: '2026-11-20T00:00:00',
  updatedAt: '2026-11-20T00:00:00',
  notifyStrategy: 'none',
  notifyChannels: null,
  notifyAiPrompt: null,
};

const securityScheduleWaiting = {
  ...securitySchedule,
  id: 7,
  name: 'Waiting security scan',
  description: 'Waiting plan',
};

const securityOccurrence = {
  id: 'occ-security-1',
  scheduledTaskId: 5,
  slotKey: 'security:5:1700000000:v1',
  state: 'SKIPPED_OVERLAP',
  reportId: null,
  taskId: null,
  error: null,
  createdAt: '2026-11-22T03:00:00',
  createdAtEpochMs: 1763770800000,
  scheduledFor: '2026-11-22T03:00:00',
  definitionVersion: 1,
  scanId: 42,
  runId: null,
  skipReason: 'Another scan of this plan is PENDING/RUNNING/WAITING (scan 41)',
};

const securityWaitingOccurrence = {
  ...securityOccurrence,
  id: 'occ-security-2',
  scheduledTaskId: 7,
  state: 'WAITING',
  scanId: null,
  runId: 'run-waiting',
  skipReason: null,
};

const verifyHash = 'a'.repeat(64);
const remediateHash = 'b'.repeat(64);

const verifyVersion: SecurityScriptVersion = {
  id: 31,
  findingId: 2,
  kind: 'VERIFY',
  version: 1,
  sha256: verifyHash,
  purpose: 'Check the listening process',
  preconditions: 'Read-only shell access',
  impact: 'No changes',
  coverage: 'FINDING',
  resultContract: { '0': 'present', '1': 'absent', '2': 'unknown' },
  active: true,
  createdBy: 1,
  createdAt: '2026-11-22T02:00:00',
};

const remediateVersion: SecurityScriptVersion = {
  ...verifyVersion,
  id: 32,
  kind: 'REMEDIATE',
  version: 1,
  sha256: remediateHash,
  purpose: 'Stop the service',
  coverage: 'SYMPTOM',
};

const verifyPreview: SecurityScriptPreview = {
  versionId: verifyVersion.id,
  findingId: verifyVersion.findingId,
  kind: verifyVersion.kind,
  version: verifyVersion.version,
  sha256: verifyVersion.sha256,
  coverage: verifyVersion.coverage,
  purpose: verifyVersion.purpose,
  preconditions: verifyVersion.preconditions,
  impact: verifyVersion.impact,
  content: 'ss -lntp | grep 8080',
  resultContract: verifyVersion.resultContract,
  active: true,
};

function scriptAttempt(overrides: Partial<SecurityScriptAttempt> = {}): SecurityScriptAttempt {
  return {
    id: 51,
    findingId: 2,
    findingRevision: 3,
    scriptVersionId: verifyVersion.id,
    scriptSha256: verifyHash,
    agentId: 'h2',
    generation: 5,
    taskId: 'task-9',
    jobId: 'job-9',
    confirmationId: null,
    executionState: 'COMPLETED',
    resultCode: 1,
    resultSummary: 'Verification did not find the issue',
    receivedAt: '2026-11-22T03:00:00',
    appliedAt: '2026-11-22T03:00:00',
    applyState: 'APPLIED',
    createdAt: '2026-11-22T02:00:00',
    ...overrides,
  };
}

function attemptPage(items: SecurityScriptAttempt[]): SecurityScriptAttemptPage {
  return { items, page: 0, size: 20, total: items.length, totalPages: 1 };
}

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname}{location.search}</output>;
}

function mountPage(props: {
  onAddToChat?: (findingId: number, title: string) => void;
  onOpenChat?: (value: SecurityScan) => void;
  hosts?: Agent[];
  sessions?: AiChatSession[];
} = {}) {
  return render(
    <MemoryRouter>
      <SecurityPage {...props} />
      <Location />
    </MemoryRouter>,
  );
}

function mountDialog(props: {
  onClose?: () => void;
  onOpenChat?: (value: SecurityScan) => void;
  sessions?: AiChatSession[];
} = {}) {
  return render(
    <MemoryRouter>
      <ScanLaunchDialog
        open
        onClose={props.onClose ?? (() => undefined)}
        hosts={[hostOne, hostTwo]}
        sessions={props.sessions ?? [session]}
        onOpenChat={props.onOpenChat}
      />
      <Location />
    </MemoryRouter>,
  );
}

async function openDetail(title = lowFinding.title) {
  fireEvent.click(await screen.findByText(title));
  await screen.findByText('security.detail.description');
}

async function chooseTargets() {
  const targetSelect = screen.getByRole('combobox', { name: 'security.scan.targets' });
  fireEvent.mouseDown(targetSelect);
  fireEvent.click(await screen.findByText('web-1 (h1)', { selector: '.ant-select-item-option-content' }));
  fireEvent.click(await screen.findByText('web-2 (h2)', { selector: '.ant-select-item-option-content' }));
  fireEvent.change(screen.getByLabelText('security.scan.objective'), {
    target: { value: 'Check SSH exposure' },
  });
}

function submitButton() {
  return screen.getByRole('button', { name: 'security.scan.submit' });
}

async function launchScan(props: Parameters<typeof mountDialog>[0] = {}) {
  mountDialog(props);
  await chooseTargets();
  fireEvent.click(submitButton());
  await screen.findByText('security.scan.success');
}

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({
      matches: false,
      addListener() {},
      removeListener() {},
      addEventListener() {},
      removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
});

beforeEach(() => {
  vi.mocked(getSecurityOverview).mockResolvedValue(response(overview));
  vi.mocked(getSecurityFindings).mockResolvedValue(response(firstPage));
  vi.mocked(getSecurityFinding).mockResolvedValue(response(detail));
  vi.mocked(disposeSecurityFinding).mockResolvedValue(response(detail));
  vi.mocked(getSecurityScriptVersions).mockResolvedValue(response([]));
  vi.mocked(getSecurityScriptAttempts).mockResolvedValue(response(attemptPage([])));
  vi.mocked(getSecurityScriptAttempt).mockResolvedValue(response(scriptAttempt()));
  vi.mocked(createSecurityScriptVersion).mockResolvedValue(response(verifyVersion));
  vi.mocked(fetchSecurityScriptContent).mockResolvedValue(
    response({
      content: 'echo fixed',
      sourceUrl: 'https://example.test/fix.sh',
      truncated: false,
    }),
  );
  vi.mocked(previewSecurityScriptVersion).mockResolvedValue(response(verifyPreview));
  vi.mocked(executeSecurityScriptVersion).mockResolvedValue(
    response<SecurityScriptExecution>({
      attempt: scriptAttempt({ executionState: 'DISPATCHED', resultCode: null, applyState: 'PENDING' }),
      confirmation: null,
    }),
  );
  vi.mocked(createSecurityScan).mockResolvedValue(response(scan));
  vi.mocked(finishSecurityScan).mockResolvedValue(response({ ...scan, status: 'COMPLETED' }));
  vi.mocked(getSecurityScans).mockResolvedValue(response(scanPage));
  vi.mocked(getSecurityScan).mockResolvedValue(response(scanDetail));
  vi.mocked(getSecurityScanReports).mockResolvedValue(response<SecurityReport[]>([]));
  vi.mocked(createSecurityScanReport).mockResolvedValue(
    response(
      report({
        id: 2,
        reportVersion: 2,
        status: 'PENDING',
        pdfSha256: null,
        sizeBytes: null,
        generatedAt: null,
        lastError: null,
      }),
    ),
  );
  vi.mocked(getScheduledTasks).mockResolvedValue(
    response([securitySchedule, securityScheduleWaiting, legacySchedule]),
  );
  vi.mocked(getScheduledOccurrences).mockImplementation(async (id: number) =>
    response(
      id === 7 ? [securityWaitingOccurrence] : [securityOccurrence],
    ) as never,
  );
  vi.mocked(getHostList).mockResolvedValue(response([hostOne, hostTwo]));
  vi.mocked(getChatSessions).mockResolvedValue(response([session]));
  vi.mocked(createChatSession).mockResolvedValue(
    response({ ...session, messageCount: 0, title: 'Host security investigation · Check SSH exposure' }),
  );
});

afterEach(() => {
  cleanup();
  request.defaults.adapter = originalRequestAdapter;
  URL.createObjectURL = originalCreateObjectURL;
  URL.revokeObjectURL = originalRevokeObjectURL;
  clearSession();
  vi.restoreAllMocks();
  vi.resetAllMocks();
});

describe('security risk dashboard', () => {
  it('renders stats, filters, pagination and keeps LOW + INFORMATION visible', async () => {
    vi.mocked(getSecurityFindings).mockImplementation(async (params = {}) =>
      response(
        params.page === 1
          ? {
              items: [{ ...lowFinding, id: 3, title: 'Second page risk' }],
              page: 1,
              size: 20,
              total: 45,
              totalPages: 3,
            }
          : { ...firstPage, total: 45, totalPages: 3 },
      ),
    );

    mountPage();

    await screen.findByText('Exposed SSH root login');
    expect(within(screen.getByTestId('security-stat-total')).getByText('2')).toBeTruthy();
    expect(within(screen.getByTestId('security-stat-unresolved')).getByText('1')).toBeTruthy();
    expect(within(screen.getByTestId('security-stat-high')).getByText('1')).toBeTruthy();
    expect(within(screen.getByTestId('security-stat-low')).getByText('1')).toBeTruthy();
    expect(within(screen.getByTestId('security-stat-activeScans')).getByText('3')).toBeTruthy();

    expect(screen.getByText('Listening service reminder')).toBeTruthy();
    expect(screen.getByText('security.severity.LOW')).toBeTruthy();
    expect(screen.getByText('security.type.INFORMATION')).toBeTruthy();

    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.filter.severity' }));
    fireEvent.click(
      await screen.findByText('security.severity.HIGH', {
        selector: '.ant-select-item-option-content',
      }),
    );
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenLastCalledWith(
        expect.objectContaining({ severity: 'HIGH', page: 0 }),
      ),
    );

    fireEvent.change(screen.getByLabelText('security.filter.host'), {
      target: { value: 'h1' },
    });
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenLastCalledWith(
        expect.objectContaining({ host: 'h1', severity: 'HIGH', page: 0 }),
      ),
    );

    fireEvent.click(within(screen.getByTitle('2')).getByRole('button'));
    await screen.findByText('Second page risk');
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenLastCalledWith(
        expect.objectContaining({ page: 1, size: 20 }),
      ),
    );
  });

  it('lists scans newest-first and filters by the real status enum', async () => {
    mountPage();
    await screen.findByText('Exposed SSH root login');

    fireEvent.click(screen.getByText('security.tabs.scans'));

    expect(await screen.findByText('#42')).toBeTruthy();
    expect(screen.getByText('#41')).toBeTruthy();
    expect(screen.getByText('security.scanStatus.RUNNING')).toBeTruthy();
    expect(screen.getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(screen.getByText('security.scanType.MANUAL')).toBeTruthy();
    expect(screen.getByText('security.scanType.SCHEDULED')).toBeTruthy();
    expect(getSecurityScans).toHaveBeenLastCalledWith({ status: undefined, page: 0, size: 20 });

    fireEvent.mouseDown(
      screen.getByRole('combobox', { name: 'security.scans.filterStatus' }),
    );
    fireEvent.click(
      await screen.findByText('security.scanStatus.PARTIAL', {
        selector: '.ant-select-item-option-content',
      }),
    );
    await waitFor(() =>
      expect(getSecurityScans).toHaveBeenLastCalledWith({
        status: 'PARTIAL',
        page: 0,
        size: 20,
      }),
    );
  });

  it('opens a scan detail with targets, coverage and linked risks that jump to the risk list', async () => {
    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.scans'));
    fireEvent.click(await screen.findByText('#42'));

    expect(await screen.findByTestId('security-scan-detail')).toBeTruthy();
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledWith(42));
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenCalledWith(
        expect.objectContaining({ scanId: 42, page: 0 }),
      ),
    );

    expect(screen.getByText('security.scanTargetState.COMPLETED')).toBeTruthy();
    expect(screen.getByText('security.scanTargetState.FAILED')).toBeTruthy();
    expect(screen.getByText(/security\.scans\.coverageState\.NOT_STARTED/)).toBeTruthy();
    expect(screen.getByText('security.scans.relatedFindings')).toBeTruthy();
    expect(screen.getByText('security.scans.openFindingsForScan')).toBeTruthy();

    const related = await screen.findByTestId('security-scan-related-findings');
    fireEvent.click(within(related).getByText('Exposed SSH root login'));

    await waitFor(() => expect(getSecurityFinding).toHaveBeenCalledWith(1));
    expect(screen.getByText(/security\.list\.scanFilter/)).toBeTruthy();
  });

  it('shows an honest empty state when the scan API returns no records', async () => {
    vi.mocked(getSecurityScans).mockResolvedValue(
      response<SecurityScanPage>({
        items: [],
        page: 0,
        size: 20,
        total: 0,
        totalPages: 0,
      }),
    );

    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.scans'));

    expect(await screen.findByText('security.scans.empty')).toBeTruthy();
    expect(screen.queryByText('#42')).toBeNull();
  });

  it('lists only SECURITY_SCAN schedules with the latest occurrence and reuses the task page', async () => {
    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.schedules'));

    expect(await screen.findByText('Nightly security scan')).toBeTruthy();
    expect(screen.getByText('Waiting security scan')).toBeTruthy();
    expect(screen.queryByText('Legacy script plan')).toBeNull();
    await waitFor(() => expect(getScheduledOccurrences).toHaveBeenCalledWith(5, 1));
    await waitFor(() => expect(getScheduledOccurrences).toHaveBeenCalledWith(7, 1));
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledWith(42));

    expect(screen.getByText(/security\.occurrenceState\.SKIPPED_OVERLAP/)).toBeTruthy();
    expect(screen.getByText(/security\.occurrenceState\.WAITING/)).toBeTruthy();
    expect(screen.getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(screen.getByText(/Another scan of this plan/)).toBeTruthy();

    const row = screen.getByText('Nightly security scan').closest('[data-testid^="security-schedule-row-"]');
    expect(row).not.toBeNull();
    fireEvent.click(
      within(row as HTMLElement).getByRole('button', { name: /security\.schedules\.edit/ }),
    );
    expect(screen.getByTestId('location').textContent).toBe(
      '/ai/scheduled?taskType=SECURITY_SCAN&edit=5',
    );

    fireEvent.click(screen.getByRole('button', { name: /security\.schedules\.create/ }));
    expect(screen.getByTestId('location').textContent).toBe(
      '/ai/scheduled?taskType=SECURITY_SCAN&create=1',
    );
  });

  it('shows the no-schedule state when only legacy SCRIPT plans exist', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue(response([legacySchedule]));

    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.schedules'));

    const empty = await screen.findByTestId('security-schedules-empty');
    expect(within(empty).getByText('security.schedules.empty')).toBeTruthy();
    expect(getScheduledOccurrences).not.toHaveBeenCalled();
    expect(
      within(empty).getByRole('button', { name: /security\.schedules\.create/ }),
    ).toBeTruthy();
  });

  it('orders observations newest-first and state events oldest-first, without fake script actions', async () => {
    vi.mocked(getSecurityFindings).mockResolvedValue(
      response({ ...firstPage, items: [lowFinding], total: 1, totalPages: 1 }),
    );
    vi.mocked(getSecurityFinding).mockResolvedValue(
      response({
        ...detail,
        observations: [
          observation(11, 'Older evidence', '2026-11-20T10:00:00'),
          observation(12, 'Newer evidence', '2026-11-22T10:00:00'),
        ],
        stateEvents: [
          stateEvent(22, 'OPEN', 'RESOLVED', 'Second state event', '2026-11-22T10:00:00'),
          stateEvent(21, null, 'OPEN', 'First state event', '2026-11-20T10:00:00'),
        ],
      }),
    );

    mountPage();
    await openDetail();

    expect(screen.getByText('This service listens on a public port.')).toBeTruthy();
    expect(
      screen.getByText('An attacker could reach the service without authentication.'),
    ).toBeTruthy();
    expect(screen.getByText('security.detail.noVerification')).toBeTruthy();
    expect(screen.getByText('security.detail.noVerificationHint')).toBeTruthy();
    expect(screen.queryByText('security.detail.runVerification')).toBeNull();

    const observations = screen.getByTestId('security-observations').textContent ?? '';
    expect(observations.indexOf('Newer evidence')).toBeLessThan(
      observations.indexOf('Older evidence'),
    );

    const events = screen.getByTestId('security-state-events').textContent ?? '';
    expect(events.indexOf('First state event')).toBeLessThan(events.indexOf('Second state event'));
  });

  it('requires reason and expectedVersion, and surfaces a 409 conflict with refresh', async () => {
    vi.mocked(disposeSecurityFinding).mockResolvedValue({
      code: 409,
      message: 'FINDING_VERSION_CONFLICT',
      data: null,
    } as never);

    mountPage();
    await openDetail();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.dispose.resolve' }));
    const reason = await screen.findByLabelText('security.detail.dispose.reason');
    expect(screen.queryByText('security.detail.dispose.acceptedUntil')).toBeNull();
    fireEvent.change(reason, { target: { value: 'Confirmed manually by the operator' } });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.dispose.submit' }));

    await waitFor(() =>
      expect(screen.getAllByText('security.detail.versionConflict').length).toBeGreaterThan(0),
    );
    expect(disposeSecurityFinding).toHaveBeenCalledWith(
      2,
      expect.objectContaining({
        disposition: 'RESOLVED',
        reason: 'Confirmed manually by the operator',
        expectedVersion: 3,
      }),
    );
    expect(vi.mocked(disposeSecurityFinding).mock.calls[0][1].acceptedUntil).toBeUndefined();

    fireEvent.click(screen.getAllByRole('button', { name: 'security.detail.refresh' })[0]);
    await waitFor(() => expect(getSecurityFinding).toHaveBeenCalledTimes(2));

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.dispose.accept' }));
    await screen.findByLabelText('security.detail.dispose.reason');
    expect(await screen.findByText('security.detail.dispose.acceptedUntil')).toBeTruthy();
    expect(
      screen.getByPlaceholderText('security.detail.dispose.acceptedUntilPlaceholder'),
    ).toBeTruthy();
  });

  it('shows backend 400/404 disposition messages instead of a generic failure', async () => {
    vi.mocked(disposeSecurityFinding).mockResolvedValue({
      code: 400,
      message: 'DISPOSITION_UNCHANGED',
      data: null,
    } as never);

    mountPage();
    await openDetail();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.dispose.falsePositive' }));
    fireEvent.change(await screen.findByLabelText('security.detail.dispose.reason'), {
      target: { value: 'Known test fixture' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.dispose.submit' }));

    expect(await screen.findByText('DISPOSITION_UNCHANGED')).toBeTruthy();
  });

  it('fires onAddToChat exactly once and never posts a chat request itself', async () => {
    const onAddToChat = vi.fn();
    mountPage({ onAddToChat });
    await openDetail();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.addToChat' }));
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.addToChat' }));

    expect(onAddToChat).toHaveBeenCalledTimes(1);
    expect(onAddToChat).toHaveBeenCalledWith(2, 'Listening service reminder');
    expect(screen.getByText('security.detail.addedToChat')).toBeTruthy();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(getChatSessions).not.toHaveBeenCalled();
  });
});

describe('security scan reports', () => {
  async function openScanReports() {
    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.scans'));
    fireEvent.click(await screen.findByText('#42'));
    await screen.findByTestId('security-scan-reports');
    await waitFor(() => expect(getSecurityScanReports).toHaveBeenCalledWith(42));
  }

  it('shows the empty state and sends exactly one generation request on double click', async () => {
    let resolveCreate: (value: ApiResponse<SecurityReport>) => void = () => undefined;
    vi.mocked(createSecurityScanReport).mockImplementation(
      () =>
        new Promise<ApiResponse<SecurityReport>>((resolve) => {
          resolveCreate = resolve;
        }),
    );

    await openScanReports();
    expect(await screen.findByTestId('security-reports-empty')).toBeTruthy();
    expect(screen.getByText('security.reports.empty')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();

    const generate = screen.getByTestId('security-report-generate');
    fireEvent.click(generate);
    fireEvent.click(generate);
    expect(createSecurityScanReport).toHaveBeenCalledTimes(1);
    expect(createSecurityScanReport).toHaveBeenCalledWith(42);

    await act(async () => {
      resolveCreate(
        response(
          report({
            id: 2,
            reportVersion: 2,
            status: 'PENDING',
            pdfSha256: null,
            snapshotSha256: null,
            sizeBytes: null,
            generatedAt: null,
          }),
        ),
      );
    });

    expect(await screen.findByText('security.reports.status.PENDING')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    const detail = screen.getByTestId('security-scan-detail');
    expect(within(detail).getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();
  });

  it('keeps old report hashes distinct and adds a supplementary version', async () => {
    vi.mocked(getSecurityScanReports).mockResolvedValue(
      response([
        report({
          id: 1,
          reportVersion: 1,
          pdfSha256: olderReportPdfHash,
          snapshotSha256: olderReportSnapshotHash,
          generatedAt: '2026-11-22T04:00:00',
        }),
        report({ id: 2, reportVersion: 2 }),
      ]),
    );
    vi.mocked(createSecurityScanReport).mockResolvedValue(
      response(
        report({
          id: 3,
          reportVersion: 3,
          status: 'PENDING',
          pdfSha256: null,
          snapshotSha256: null,
          sizeBytes: null,
          generatedAt: null,
        }),
      ),
    );

    await openScanReports();

    expect(
      await screen.findByText('security.reports.versionLabel {"version":2}'),
    ).toBeTruthy();
    expect(screen.getByText('security.reports.versionLabel {"version":1}')).toBeTruthy();
    expect(screen.getByText('security.reports.latest')).toBeTruthy();
    expect(screen.getByText('security.reports.historical')).toBeTruthy();
    expect(screen.getByText(reportPdfHash)).toBeTruthy();
    expect(screen.getByText(olderReportPdfHash)).toBeTruthy();
    expect(screen.getByText(reportSnapshotHash)).toBeTruthy();
    expect(screen.getByText(olderReportSnapshotHash)).toBeTruthy();
    expect(screen.getAllByText('2 KB').length).toBe(2);
    expect(screen.getAllByRole('button', { name: /security\.reports\.download/ }).length).toBe(2);
    expect(screen.getByTestId('security-report-generate').textContent).toContain(
      'security.reports.generateSupplement',
    );

    fireEvent.click(screen.getByTestId('security-report-generate'));

    await waitFor(() => expect(createSecurityScanReport).toHaveBeenCalledWith(42));
    expect(
      await screen.findByText('security.reports.versionLabel {"version":3}'),
    ).toBeTruthy();
    expect(screen.getByText('security.reports.status.PENDING')).toBeTruthy();
    expect(screen.getAllByRole('button', { name: /security\.reports\.download/ }).length).toBe(2);
    const detail = screen.getByTestId('security-scan-detail');
    expect(within(detail).getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();
  });

  it('downloads a READY PDF with Authorization and releases the object URL', async () => {
    vi.mocked(getSecurityScanReports).mockResolvedValue(
      response([report({ id: 9, reportVersion: 3 })]),
    );
    setToken('report-access-token');

    const pdfBlob = new Blob(['%PDF-1.4 test'], { type: 'application/pdf' });
    let captured: InternalAxiosRequestConfig | undefined;
    request.defaults.adapter = (config: InternalAxiosRequestConfig) => {
      captured = config;
      return Promise.resolve({
        data: pdfBlob,
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      });
    };
    const createObjectURL = vi.fn((blob: Blob | MediaSource) => {
      void blob;
      return 'blob:security-report-9';
    });
    const revokeObjectURL = vi.fn();
    URL.createObjectURL = createObjectURL;
    URL.revokeObjectURL = revokeObjectURL;
    let downloadedName = '';
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      downloadedName = this.download;
    });

    await openScanReports();
    fireEvent.click(await screen.findByRole('button', { name: /security\.reports\.download/ }));

    await waitFor(() => expect(revokeObjectURL).toHaveBeenCalledWith('blob:security-report-9'));
    expect(createObjectURL).toHaveBeenCalledWith(pdfBlob);
    expect(downloadedName).toBe('security-report-42-v3.pdf');
    expect(captured?.url).toBe('/v1/security/reports/9/download');
    expect(captured?.responseType).toBe('blob');
    expect(captured?.headers.Authorization).toBe('Bearer report-access-token');
    expect(captured?.url).not.toContain('token');
  });

  it('shows FAILED reasons and UNKNOWN honestly, without download or scan mutation', async () => {
    vi.mocked(getSecurityScanReports).mockResolvedValue(
      response([
        report({
          id: 2,
          reportVersion: 2,
          status: 'FAILED',
          pdfSha256: null,
          snapshotSha256: null,
          sizeBytes: null,
          generatedAt: null,
          lastError: 'RENDERER_FAILED: CJK font missing',
        }),
        report({
          id: 3,
          reportVersion: 3,
          status: 'UNKNOWN',
          pdfSha256: null,
          snapshotSha256: null,
          sizeBytes: null,
          generatedAt: null,
        }),
      ]),
    );

    await openScanReports();

    expect(await screen.findByText('RENDERER_FAILED: CJK font missing')).toBeTruthy();
    expect(screen.getByText('security.reports.status.FAILED')).toBeTruthy();
    expect(screen.getByText('security.reports.status.UNKNOWN')).toBeTruthy();
    expect(screen.queryByText('security.reports.status.READY')).toBeNull();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    expect(screen.getByRole('button', { name: 'security.reports.retry' })).toBeTruthy();
    const detail = screen.getByTestId('security-scan-detail');
    expect(within(detail).getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(finishSecurityScan).not.toHaveBeenCalled();
  });

  it('surfaces backend generation errors, offers retry and never changes the scan status', async () => {
    vi.mocked(createSecurityScanReport).mockResolvedValueOnce({
      code: 403,
      message: 'REPORT_ACCESS_DENIED',
      data: null,
    } as never);

    await openScanReports();
    fireEvent.click(screen.getByTestId('security-report-generate'));

    expect(await screen.findByText('REPORT_ACCESS_DENIED')).toBeTruthy();
    expect(screen.getByTestId('security-report-generate').textContent).toContain(
      'security.reports.retry',
    );
    const detail = screen.getByTestId('security-scan-detail');
    expect(within(detail).getByText('security.scanStatus.PARTIAL')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();

    fireEvent.click(screen.getByTestId('security-report-generate'));
    await waitFor(() => expect(createSecurityScanReport).toHaveBeenCalledTimes(2));
    expect(await screen.findByText('security.reports.status.PENDING')).toBeTruthy();
    expect(within(detail).getByText('security.scanStatus.PARTIAL')).toBeTruthy();
  });

  it('optionally shows real latest-report status and version in the scan list', async () => {
    vi.mocked(getSecurityScanReports).mockImplementation(async (scanId: number) =>
      response(scanId === 42 ? [report({ id: 9, reportVersion: 3 })] : []),
    );

    mountPage();
    await screen.findByText('Exposed SSH root login');
    fireEvent.click(screen.getByText('security.tabs.scans'));
    fireEvent.click(
      await screen.findByRole('button', { name: /security\.scans\.showReportStatus/ }),
    );

    await waitFor(() => expect(getSecurityScanReports).toHaveBeenCalledWith(42));
    expect(getSecurityScanReports).toHaveBeenCalledWith(41);

    const withReport = (await screen.findByText('#42')).closest('[data-testid="security-scan-row-42"]');
    expect(withReport).not.toBeNull();
    expect(within(withReport as HTMLElement).getByText('v3')).toBeTruthy();
    expect(
      within(withReport as HTMLElement).getByText('security.reports.status.READY'),
    ).toBeTruthy();

    const withoutReport = screen.getByText('#41').closest('[data-testid="security-scan-row-41"]');
    expect(withoutReport).not.toBeNull();
    expect(within(withoutReport as HTMLElement).getByText('security.scans.never')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    expect(screen.getByRole('button', { name: /security\.scans\.hideReportStatus/ })).toBeTruthy();
  });
});

describe('security scripts', () => {
  async function openScripts(versions: SecurityScriptVersion[] = [verifyVersion]) {
    vi.mocked(getSecurityScriptVersions).mockResolvedValue(response(versions));
    mountPage();
    await openDetail();
    await screen.findByTestId('security-script-versions');
  }

  async function previewCurrentVersion() {
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.preview' }));
    await screen.findByTestId('security-script-preview');
    expect(screen.getByTestId('security-script-preview').textContent).toContain(
      'ss -lntp | grep 8080',
    );
    expect(screen.getAllByText(verifyHash).length).toBeGreaterThan(0);
    expect(screen.getByText('security.detail.scripts.previewConfirm')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.previewConfirmHint')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'common.close' }));
  }

  it('fetches material without creating or executing, then creates the reviewed version', async () => {
    vi.mocked(fetchSecurityScriptContent).mockResolvedValue(
      response({
        content: 'echo fixed',
        sourceUrl: 'https://example.test/fix.sh',
        truncated: true,
      }),
    );

    mountPage();
    await openDetail();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.newVersion' }));
    fireEvent.change(await screen.findByLabelText('security.detail.scripts.sourceUrl'), {
      target: { value: 'https://example.test/fix.sh' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.fetch' }));

    const fetchInfo = await screen.findByTestId('security-script-fetch-info');
    expect(fetchInfo.textContent).toContain('security.detail.scripts.fetchedFrom');
    expect(fetchInfo.textContent).toContain('https://example.test/fix.sh');
    expect(fetchInfo.textContent).toContain('security.detail.scripts.fetchedTruncated');
    expect(fetchSecurityScriptContent).toHaveBeenCalledWith(2, 'https://example.test/fix.sh');
    expect(
      (screen.getByLabelText('security.detail.scripts.content') as HTMLTextAreaElement).value,
    ).toBe('echo fixed');
    expect(createSecurityScriptVersion).not.toHaveBeenCalled();
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('security.detail.scripts.purpose'), {
      target: { value: 'Apply the reviewed fix' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.createSubmit' }));

    await waitFor(() => expect(createSecurityScriptVersion).toHaveBeenCalledTimes(1));
    expect(createSecurityScriptVersion).toHaveBeenCalledWith(2, {
      kind: 'VERIFY',
      coverage: 'FINDING',
      content: 'echo fixed',
      purpose: 'Apply the reviewed fix',
      preconditions: undefined,
      impact: undefined,
      resultContract: undefined,
    });
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();
  });

  it('shows backend fetch/create/preview errors and never fakes a version', async () => {
    vi.mocked(fetchSecurityScriptContent).mockResolvedValue({
      code: 400,
      message: '安全限制：禁止访问内网地址 127.0.0.1',
      data: null,
    } as never);
    vi.mocked(createSecurityScriptVersion).mockResolvedValue({
      code: 400,
      message: 'content is too long',
      data: null,
    } as never);
    vi.mocked(previewSecurityScriptVersion).mockResolvedValue({
      code: 404,
      message: 'SCRIPT_VERSION_NOT_FOUND',
      data: null,
    } as never);

    await openScripts();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.newVersion' }));
    fireEvent.change(await screen.findByLabelText('security.detail.scripts.sourceUrl'), {
      target: { value: 'http://127.0.0.1/secret' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.fetch' }));
    expect(await screen.findByText('安全限制：禁止访问内网地址 127.0.0.1')).toBeTruthy();

    fireEvent.change(screen.getByLabelText('security.detail.scripts.content'), {
      target: { value: 'echo too long' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.createSubmit' }));
    expect(await screen.findByText('content is too long')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.preview' }));
    expect(await screen.findByText('SCRIPT_VERSION_NOT_FOUND')).toBeTruthy();
    expect(screen.queryByTestId('security-script-preview')).toBeNull();
  });

  it('presents a three-step verification rail and keeps advanced defaults', async () => {
    await openScripts();

    expect(screen.getByText('security.detail.scripts.flowAdd')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.flowPreview')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.flowExecute')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.readOnlyNote')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: 'security.detail.scripts.newVersion' }));
    expect(await screen.findByTestId('security-script-create')).toBeTruthy();
    expect(screen.getByLabelText('security.detail.scripts.kindLabel')).toBeTruthy();
    expect(screen.getByLabelText('security.detail.scripts.purpose')).toBeTruthy();
    expect(screen.getByLabelText('security.detail.scripts.content')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: /security\.detail\.scripts\.advanced/ }));
    expect(await screen.findByLabelText('security.detail.scripts.coverageLabel')).toBeTruthy();
    expect(screen.getByLabelText('security.detail.scripts.resultContract')).toBeTruthy();
  });

  it('requires a preview of the exact version and sends one execute request on double click', async () => {
    let resolveExecute: (value: ApiResponse<SecurityScriptExecution>) => void = () => undefined;
    vi.mocked(executeSecurityScriptVersion).mockImplementation(
      () =>
        new Promise<ApiResponse<SecurityScriptExecution>>((resolve) => {
          resolveExecute = resolve;
        }),
    );

    await openScripts();

    expect(screen.queryByText('security.detail.noVerification')).toBeNull();
    expect(screen.getByText('security.detail.scripts.fixedVerificationAvailable')).toBeTruthy();
    const beforePreview = screen.getByRole('button', {
      name: 'security.detail.scripts.runVerification',
    }) as HTMLButtonElement;
    expect(beforePreview.disabled).toBe(true);

    await previewCurrentVersion();
    expect(previewSecurityScriptVersion).toHaveBeenCalledWith(2, 31);

    const executeButton = screen.getByRole('button', {
      name: 'security.detail.scripts.runVerification',
    }) as HTMLButtonElement;
    expect(executeButton.disabled).toBe(false);
    fireEvent.click(executeButton);
    fireEvent.click(executeButton);
    expect(executeSecurityScriptVersion).toHaveBeenCalledTimes(1);

    const [findingId, versionId, body, key] = vi.mocked(executeSecurityScriptVersion).mock.calls[0];
    expect(findingId).toBe(2);
    expect(versionId).toBe(31);
    expect(body).toEqual({ expectedSha256: verifyHash });
    expect(key).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);

    await act(async () => {
      resolveExecute(
        response<SecurityScriptExecution>({
          attempt: scriptAttempt({
            executionState: 'DISPATCHED',
            resultCode: null,
            applyState: 'PENDING',
            resultSummary: null,
          }),
          confirmation: null,
        }),
      );
    });

    const result = await screen.findByTestId('security-script-execution');
    expect(result.textContent).toContain('security.detail.scripts.executionState.DISPATCHED');
    expect(result.textContent).toContain('task-9');
    expect(result.textContent).toContain('security.detail.scripts.resultCode');
    expect(result.textContent).toContain('security.detail.scripts.applyStateLabel');
    expect(result.textContent).toContain('security.detail.scripts.findingImpact');
    expect(executeSecurityScriptVersion).toHaveBeenCalledTimes(1);
    expect(
      (screen.getByRole('button', {
        name: /security\.detail\.scripts\.runVerification/,
      }) as HTMLButtonElement).disabled,
    ).toBe(true);
  });

  it('keeps UNKNOWN or contract-less execution fail-closed', async () => {
    vi.mocked(executeSecurityScriptVersion).mockResolvedValue(
      response<SecurityScriptExecution>({
        attempt: scriptAttempt({
          executionState: 'UNKNOWN',
          resultCode: null,
          applyState: 'PENDING',
          resultSummary: null,
        }),
        confirmation: null,
      }),
    );

    await openScripts();
    await previewCurrentVersion();
    fireEvent.click(
      screen.getByRole('button', { name: 'security.detail.scripts.runVerification' }),
    );

    const result = await screen.findByTestId('security-script-execution');
    expect(result.textContent).toContain('security.detail.scripts.executionState.UNKNOWN');
    expect(result.textContent).toContain('security.detail.scripts.failClosed');
    expect(result.textContent).toContain('security.detail.scripts.failClosedHint');
    expect(result.textContent).toContain('security.detail.scripts.findingPending');
  });

  it('shows the existing personal confirmation for MEDIUM/HIGH without an approval bypass', async () => {
    vi.mocked(executeSecurityScriptVersion).mockResolvedValue(
      response<SecurityScriptExecution>({
        attempt: scriptAttempt({
          executionState: 'PREPARED',
          confirmationId: 'conf-1',
          taskId: 'task-pending',
          jobId: null,
          resultCode: null,
          applyState: 'PENDING',
          resultSummary: null,
        }),
        confirmation: {
          id: 'conf-1',
          status: 'pending',
          dispatchedTaskId: null,
          expiresAt: '2026-11-22T04:00:00',
          confirmable: true,
        },
      }),
    );

    await openScripts();
    await previewCurrentVersion();
    fireEvent.click(
      screen.getByRole('button', { name: 'security.detail.scripts.runVerification' }),
    );

    const result = await screen.findByTestId('security-script-execution');
    expect(result.textContent).toContain('security.detail.scripts.confirmationRequired');
    expect(result.textContent).toContain('security.detail.scripts.confirmationStatus');
    expect(result.textContent).toContain('conf-1');
    expect(result.textContent).toContain('security.detail.scripts.confirmationHint');
    expect(screen.queryByRole('button', { name: /approve|批准|确认执行/i })).toBeNull();
  });

  it('surfaces 403/404/409 backend messages and clears the hash gate on a content change', async () => {
    const cases = [
      [403, 'Access denied'],
      [404, 'SCRIPT_VERSION_NOT_FOUND'],
      [409, '内容已变化，请重新预览'],
    ] as const;

    for (const [code, message] of cases) {
      cleanup();
      vi.mocked(getSecurityScriptVersions).mockResolvedValue(response([verifyVersion]));
      vi.mocked(previewSecurityScriptVersion).mockResolvedValue(response(verifyPreview));
      vi.mocked(executeSecurityScriptVersion).mockResolvedValue({
        code,
        message,
        data: null,
      } as never);

      mountPage();
      await openDetail();
      await screen.findByTestId('security-script-versions');
      await previewCurrentVersion();
      fireEvent.click(
        screen.getByRole('button', { name: 'security.detail.scripts.runVerification' }),
      );

      expect(await screen.findByText(message)).toBeTruthy();
      if (code === 409) {
        expect(
          (screen.getByRole('button', {
            name: /security\.detail\.scripts\.runVerification/,
          }) as HTMLButtonElement).disabled,
        ).toBe(true);
      }
    }
  });

  it('lists attempts with script-recheck source, remediation caveat and no false fixed claim', async () => {
    const remediationAttempt = scriptAttempt({
      id: 51,
      scriptVersionId: remediateVersion.id,
      scriptSha256: remediateHash,
      resultSummary: 'REMEDIATE completed; verification required',
    });
    const inconclusiveAttempt = scriptAttempt({
      id: 52,
      scriptVersionId: verifyVersion.id,
      resultCode: null,
      resultSummary: 'INCONCLUSIVE: missing or invalid security result payload',
    });
    vi.mocked(getSecurityScriptAttempts).mockResolvedValue(
      response(attemptPage([remediationAttempt, inconclusiveAttempt])),
    );
    vi.mocked(getSecurityScriptAttempt).mockResolvedValue(response(remediationAttempt));

    await openScripts([verifyVersion, remediateVersion]);
    await screen.findByTestId('security-script-attempts');

    expect(screen.getAllByText('security.detail.scripts.source').length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText('security.detail.scripts.remediateCompleted')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.inconclusive')).toBeTruthy();
    expect(screen.queryByText('security.detail.scripts.fixed')).toBeNull();

    fireEvent.click(screen.getAllByRole('button', { name: 'security.detail.scripts.attemptDetail' })[0]);
    await waitFor(() => expect(getSecurityScriptAttempt).toHaveBeenCalledWith(2, 51));
    expect(await screen.findByText('security.detail.scripts.attemptDetailTitle')).toBeTruthy();
    expect(screen.getByText('security.detail.scripts.findingRevision')).toBeTruthy();
    expect(screen.getAllByText('task-9').length).toBeGreaterThan(0);
    expect(screen.getAllByText('job-9').length).toBeGreaterThan(0);
  });

  it('keeps the H-1 manual hint and hides execution when no version is fixed', async () => {
    mountPage();
    await openDetail();

    expect(screen.getByText('security.detail.noVerification')).toBeTruthy();
    expect(screen.getByText('security.detail.noVerificationHint')).toBeTruthy();
    expect(await screen.findByText('security.detail.scripts.noFixedVersion')).toBeTruthy();
    expect(screen.queryByTestId('security-script-versions')).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'security.detail.scripts.runVerification' }),
    ).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'security.detail.scripts.runRemediation' }),
    ).toBeNull();
  });
});

describe('security scan launch', () => {
  it('reuses one idempotency key, sends once on double click, and freezes targets', async () => {
    const onOpenChat = vi.fn();
    let resolveCreate: (value: ApiResponse<SecurityScan>) => void = () => undefined;
    vi.mocked(createSecurityScan).mockImplementation(
      () =>
        new Promise<ApiResponse<SecurityScan>>((resolve) => {
          resolveCreate = resolve;
        }),
    );

    mountDialog({ onOpenChat });
    await chooseTargets();

    expect(screen.queryByRole('combobox', { name: 'security.scan.session' })).toBeNull();
    expect(screen.getByText('security.scan.autoSessionNote')).toBeTruthy();

    fireEvent.click(submitButton());
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledTimes(1));
    expect(createChatSession).toHaveBeenCalledTimes(1);
    expect(vi.mocked(createChatSession).mock.calls[0][0]?.title).toContain('Check SSH exposure');
    expect(vi.mocked(createChatSession).mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(createSecurityScan).mock.invocationCallOrder[0],
    );

    const [request, key] = vi.mocked(createSecurityScan).mock.calls[0];
    expect(key).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);
    expect(request).toEqual({
      aiSessionId: 'sess-1',
      objective: 'Check SSH exposure',
      scope: undefined,
      targetAgentIds: ['h1', 'h2'],
    });

    await act(async () => {
      resolveCreate(response(scan));
    });

    expect(await screen.findByText('security.scan.success')).toBeTruthy();
    expect(screen.getByTestId('security-scan-id').textContent).toBe('42');
    const frozen = screen.getByTestId('security-scan-targets').textContent ?? '';
    expect(frozen).toContain('h1');
    expect(frozen).toContain('h2');
    expect(frozen).toContain('"generation":4');
    expect(frozen).toContain('"generation":5');

    fireEvent.click(screen.getByRole('button', { name: 'security.scan.openChat' }));
    fireEvent.click(screen.getByRole('button', { name: 'security.scan.openChat' }));
    expect(onOpenChat).toHaveBeenCalledTimes(1);
    expect(onOpenChat).toHaveBeenCalledWith(scan);
  });

  it('reuses the same key for a retry after a backend admission error', async () => {
    vi.mocked(createSecurityScan)
      .mockResolvedValueOnce({
        code: 400,
        message: 'TARGET_NOT_ACTIVE: h2',
        data: null,
      } as never)
      .mockResolvedValueOnce(response(scan));

    mountDialog();
    await chooseTargets();

    fireEvent.click(submitButton());
    expect(await screen.findByText(/security\.scan\.errors\.targetNotActive/)).toBeTruthy();

    fireEvent.click(submitButton());
    await screen.findByText('security.scan.success');
    expect(createSecurityScan).toHaveBeenCalledTimes(2);
    expect(createChatSession).toHaveBeenCalledTimes(1);
    const firstKey = vi.mocked(createSecurityScan).mock.calls[0][1];
    const secondKey = vi.mocked(createSecurityScan).mock.calls[1][1];
    expect(firstKey).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);
    expect(secondKey).toBe(firstKey);
  });

  it('creates a dedicated session without asking for an existing one', async () => {
    const onOpenChat = vi.fn();
    const launchedScan = { ...scan, id: 43, aiSessionId: 'sess-new' };
    vi.mocked(createChatSession).mockResolvedValueOnce(
      response({
        ...session,
        id: 'sess-new',
        title: 'Host security investigation · Check SSH exposure',
        messageCount: 0,
      }),
    );
    vi.mocked(createSecurityScan).mockResolvedValueOnce(response(launchedScan));

    mountDialog({ onOpenChat });
    expect(screen.queryByRole('combobox', { name: 'security.scan.session' })).toBeNull();
    await chooseTargets();

    fireEvent.click(submitButton());
    fireEvent.click(submitButton());

    expect(await screen.findByText('security.scan.success')).toBeTruthy();
    expect(createChatSession).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).toHaveBeenCalledTimes(1);
    expect(vi.mocked(createSecurityScan).mock.calls[0][0].aiSessionId).toBe('sess-new');
    expect(vi.mocked(createChatSession).mock.invocationCallOrder[0]).toBeLessThan(
      vi.mocked(createSecurityScan).mock.invocationCallOrder[0],
    );

    fireEvent.click(screen.getByRole('button', { name: 'security.scan.openChat' }));
    expect(onOpenChat).toHaveBeenCalledWith(launchedScan);
  });

  it('never creates a scan when the investigation session cannot be created', async () => {
    vi.mocked(createChatSession).mockResolvedValueOnce({
      code: 500,
      message: 'SESSION_WRITE_FAILED',
      data: null,
    } as never);

    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());

    expect(await screen.findByText('security.scan.errors.sessionCreateFailed')).toBeTruthy();
    expect(screen.getByText('SESSION_WRITE_FAILED')).toBeTruthy();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(screen.queryByText('security.scan.success')).toBeNull();

    fireEvent.click(submitButton());
    expect(await screen.findByText('security.scan.success')).toBeTruthy();
    expect(createChatSession).toHaveBeenCalledTimes(2);
    expect(createSecurityScan).toHaveBeenCalledTimes(1);
    expect(vi.mocked(createChatSession).mock.invocationCallOrder[1]).toBeLessThan(
      vi.mocked(createSecurityScan).mock.invocationCallOrder[0],
    );
  });

  it('finishes once with an explicit COMPLETED status and keeps chat available', async () => {
    const onOpenChat = vi.fn();
    let resolveFinish: (value: ApiResponse<SecurityScan>) => void = () => undefined;
    vi.mocked(finishSecurityScan).mockImplementation(
      () => new Promise<ApiResponse<SecurityScan>>((resolve) => {
        resolveFinish = resolve;
      }),
    );

    await launchScan({ onOpenChat });
    const finishButton = screen.getByRole('button', { name: 'security.scan.finish' });
    fireEvent.click(finishButton);
    fireEvent.click(finishButton);

    expect(finishSecurityScan).toHaveBeenCalledTimes(1);
    expect(finishSecurityScan).toHaveBeenCalledWith(42, 'COMPLETED');
    expect((screen.getByRole('button', { name: 'security.scan.finish' }) as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole('button', { name: 'security.scan.cancelScan' }) as HTMLButtonElement).disabled).toBe(true);

    await act(async () => {
      resolveFinish(response({ ...scan, status: 'COMPLETED', finishedAt: '2026-11-22T02:00:00' }));
    });

    expect(await screen.findByText('security.scan.finished')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'security.scan.finish' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'security.scan.cancelScan' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'security.scan.openChat' }));
    expect(onOpenChat).toHaveBeenCalledWith(expect.objectContaining({ id: 42, status: 'COMPLETED' }));
  });

  it('cancels only on explicit click and reports backend 404/403/409 without faking a state', async () => {
    const cases = [
      [404, 'SCAN_NOT_FOUND'],
      [403, 'SCAN_ACTOR_MISMATCH'],
      [409, 'SCAN_ALREADY_FINISHED'],
    ] as const;
    for (const [code, message] of cases) {
      vi.mocked(finishSecurityScan).mockResolvedValueOnce({ code, message, data: null } as never);
      await launchScan();
      fireEvent.click(screen.getByRole('button', { name: 'security.scan.cancelScan' }));

      expect(await screen.findByText(message)).toBeTruthy();
      expect(finishSecurityScan).toHaveBeenLastCalledWith(42, 'CANCELLED');
      expect(screen.queryByText('security.scan.finished')).toBeNull();
      expect(screen.getByText('security.scanStatus.PENDING')).toBeTruthy();
      cleanup();
    }
  });
});
