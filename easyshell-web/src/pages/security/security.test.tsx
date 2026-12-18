import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import type { InternalAxiosRequestConfig } from 'axios';
import type { ReactNode } from 'react';
import { ConfigProvider } from 'antd';
import { act, cleanup, fireEvent, render, renderHook, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import ScanDetailPage from './ScanDetailPage';
import SecurityPage from './SecurityPage';
import ScanLaunchDialog, { ScanCardForm } from './ScanLaunchDialog';
import { useScanLaunch } from './useScanLaunch';
import type { BusinessDraft } from '../../api/businessDrafts';
import launchCopy from '../../i18n/scanLaunch.json';
import request, { clearSession, getSessionEpoch, setToken } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import {
  createSecurityScan,
  startSecurityScan,
  stopSecurityScan,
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
  getSecurityScanBySubmission,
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
import {
  approveExecution,
  createChatSession,
  getChatSessions,
  getScheduledOccurrences,
  getScheduledTasks,
  getSessionApprovals,
  rejectExecution,
  type SessionApproval,
} from '../../api/ai';
import { confirmAutoApproval, getAutoApprovePolicy, saveAutoApprovePolicy } from '../../api/autoApprove';
import { getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getAgentDefaults } from '../../api/agent';
import type { Agent, AiChatSession, AiScheduleOccurrence, AiScheduledTask, ApiResponse } from '../../types';

vi.mock('../../api/security', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/security')>();
  return {
    ...actual,
    getSecurityOverview: vi.fn(),
    getSecurityFindings: vi.fn(),
    getSecurityFinding: vi.fn(),
    disposeSecurityFinding: vi.fn(),
    createSecurityScan: vi.fn(),
    startSecurityScan: vi.fn(),
    stopSecurityScan: vi.fn(),
    getSecurityScan: vi.fn(),
    getSecurityScanBySubmission: vi.fn(),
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
vi.mock('../../api/agent', () => ({ getAgentDefaults: vi.fn() }));
vi.mock('../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', groups: [{ provider: 'gateway', models: [{ provider: 'gateway', model: 'audit-v2', label: 'Audit model' }] }],
}) }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn() }));
vi.mock('../../api/autoApprove', () => ({
  getAutoApprovePolicy: vi.fn(),
  saveAutoApprovePolicy: vi.fn(),
  getMcpAutoApproval: vi.fn(),
  saveMcpAutoApproval: vi.fn(),
  confirmAutoApproval: vi.fn(),
}));
vi.mock('../../api/ai', () => ({
  approveExecution: vi.fn(),
  rejectExecution: vi.fn(),
  createChatSession: vi.fn(),
  getChatSessions: vi.fn(),
  getScheduledTasks: vi.fn(),
  getScheduledOccurrences: vi.fn(),
  getSessionApprovals: vi.fn(),
}));
vi.mock('react-i18next', () => {
  const t = (key: string, options?: Record<string, unknown>) =>
    options === undefined ? key : `${key} ${JSON.stringify(options)}`;
  return { useTranslation: () => ({ t, i18n: { language: 'zh-CN', resolvedLanguage: 'zh-CN' } }) };
});

const autoApproveStorageKey = (id: number) => `easyshell-chat-auto-approve:user:${id}`;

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
  generation: 4,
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
  authMode: 'bound',
};

const hostTwo: Agent = { ...hostOne, id: 'h2', generation: 5, hostname: 'web-2', ip: '10.0.0.2' };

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
  state: 'SKIPPED_OVERLAP' as const,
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
  state: 'WAITING' as const,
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

function renderVerified(children: ReactNode) {
  return render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
    <ConfigProvider theme={{ token: { motion: false } }}>{children}</ConfigProvider>
  </VerifiedSessionContext.Provider>);
}

function mountPage(props: {
  onAddToChat?: (findingId: number, title: string) => void;
  onOpenChat?: (value: SecurityScan) => void;
  hosts?: Agent[];
  sessions?: AiChatSession[];
} = {}) {
  return renderVerified(
    <MemoryRouter>
      <Routes>
        <Route path="/security/scans/:scanId" element={<ScanDetailPage />} />
        <Route path="/terminal/:agentId" element={<Location />} />
        <Route path="*" element={<SecurityPage {...props} />} />
      </Routes>
      <Location />
    </MemoryRouter>,
  );
}

function mountInvestigation(id = 42) {
  return renderVerified(
    <MemoryRouter initialEntries={[`/security/scans/${id}`]}>
      <Routes>
        <Route path="/security/scans/:scanId" element={<ScanDetailPage />} />
        <Route path="*" element={<Location />} />
      </Routes>
    </MemoryRouter>,
  );
}

function mountDialog(props: {
  onClose?: () => void;
  onOpenChat?: (value: SecurityScan) => void;
  sessions?: AiChatSession[];
} = {}) {
  return renderVerified(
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
  fireEvent.click(screen.getByText('security.tabs.findings'));
  fireEvent.click(await screen.findByText(title));
  await screen.findByTestId('finding-ai-assessment');
}

async function chooseTargets() {
  const targetSelect = screen.getByRole('combobox', { name: 'security.invest.launch.targetsLabel' });
  fireEvent.mouseDown(targetSelect);
  fireEvent.click(await screen.findByText('web-1', { selector: '.security-host-name' }));
  fireEvent.click(await screen.findByText('web-2', { selector: '.security-host-name' }));
  fireEvent.change(screen.getByLabelText('security.invest.launch.objectiveLabel'), {
    target: { value: 'Check SSH exposure' },
  });
}

function submitButton() {
  return screen.getByRole<HTMLButtonElement>('button', { name: 'security.invest.launch.submit' });
}

function clusterDetail(id: number, agents: Agent[]) {
  return response({ id, name: `Cluster ${id}`, description: '', createdBy: 1, agents, customFields: [] });
}

function delayNextCluster() {
  let release!: (value: Awaited<ReturnType<typeof getClusterDetail>>) => void;
  vi.mocked(getClusterDetail).mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
  return release;
}

async function toggleCluster(name: RegExp) {
  const input = await waitFor(() => {
    const field = screen.getByRole<HTMLInputElement>('combobox', { name: 'security.invest.launch.clustersLabel' });
    expect(field.disabled).toBe(false);
    return field;
  });
  if (input.getAttribute('aria-expanded') !== 'true') fireEvent.mouseDown(input);
  fireEvent.click(await screen.findByText(name, { selector: '.ant-select-item-option-content' }));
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
  vi.mocked(getAgentDefaults).mockResolvedValue(response({
    slots: [
      { key: 'expert', displayName: 'Expert', systemPrompt: '', modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true },
      { key: 'operations', displayName: 'My Operations', systemPrompt: '', modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true },
    ],
    defaultAgentKey: 'expert', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
  }));
  vi.mocked(getAutoApprovePolicy).mockResolvedValue(response({ mode: 'OFF', levels: [], version: 0 }));
  vi.mocked(saveAutoApprovePolicy).mockResolvedValue(response({ mode: 'OFF', levels: [], version: 1 }));
  vi.mocked(getSessionApprovals).mockResolvedValue(response([]));
  vi.mocked(approveExecution).mockResolvedValue(response({ suspended: true, resumedRunId: 'run-resumed' }));
  vi.mocked(rejectExecution).mockResolvedValue(response({ suspended: false }));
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
  vi.mocked(getSecurityScans).mockImplementation(async (params) => response(
    params?.active ? { ...scanPage, items: [scanSummaryManual] } : scanPage,
  ));
  vi.mocked(startSecurityScan).mockImplementation(async (id) => response({ ...scan, id, status: 'RUNNING', launchState: 'STARTED' }));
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
    response(id === 7 ? [securityWaitingOccurrence] : [securityOccurrence]),
  );
  vi.mocked(getHostList).mockResolvedValue(response([hostOne, hostTwo]));
  vi.mocked(getClusterList).mockResolvedValue(response([
    { id: 1, name: 'Cluster A', description: '', agentCount: 2, createdBy: 1, createdAt: '2026-11-01T00:00:00' },
    { id: 2, name: 'Cluster B', description: '', agentCount: 1, createdBy: 1, createdAt: '2026-11-01T00:00:00' },
  ]));
  vi.mocked(getClusterDetail).mockResolvedValue(response({
    id: 1, name: 'Cluster A', description: '', createdBy: 1, agents: [hostOne, hostTwo], customFields: [],
  }));
  vi.mocked(getChatSessions).mockResolvedValue(response([session]));
  vi.mocked(createChatSession).mockResolvedValue(
    response({ ...session, messageCount: 0, title: 'Host security investigation · Check SSH exposure' }),
  );
});

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  request.defaults.adapter = originalRequestAdapter;
  URL.createObjectURL = originalCreateObjectURL;
  URL.revokeObjectURL = originalRevokeObjectURL;
  window.localStorage.removeItem(autoApproveStorageKey(1));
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
    fireEvent.click(screen.getByText('security.tabs.findings'));
    await screen.findByText('Exposed SSH root login');

    expect(screen.getByText('Listening service reminder')).toBeTruthy();
    expect(within(screen.getByTestId('security-finding-row-2')).getByText(/security\.severity\.LOW/)).toBeTruthy();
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

    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.filter.host' }));
    fireEvent.click(await screen.findByText(/web-1/, { selector: '.ant-select-item-option-content' }));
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

    fireEvent.click(screen.getByText('security.tabs.scans'));
    const history = await screen.findByTestId('security-scan-history');
    expect(await within(history).findByText('#42')).toBeTruthy();
    expect(within(history).getByText('#41')).toBeTruthy();
    expect(within(screen.getByTestId('security-scan-history')).getByText('security.invest.status.RUNNING')).toBeTruthy();
    expect(within(screen.getByTestId('security-scan-history')).getByText('security.invest.status.PARTIAL')).toBeTruthy();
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
    fireEvent.click(screen.getByText('security.tabs.scans'));
    const history = await screen.findByTestId('security-scan-history');
    fireEvent.click(await within(history).findByText('#42'));

    expect(await screen.findByTestId('security-scan-detail-42')).toBeTruthy();
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledWith(42));
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenCalledWith(
        expect.objectContaining({ scanId: 42, page: 0 }),
      ),
    );

    expect(screen.getByText('security.scanTargetState.COMPLETED')).toBeTruthy();
    expect(screen.getByText('security.scanTargetState.FAILED')).toBeTruthy();
    expect(screen.getByText('security.invest.detail.honestCoverage')).toBeTruthy();
    expect(screen.getByText('security.invest.detail.findingsCardTitle')).toBeTruthy();
    fireEvent.click(await screen.findByText('Exposed SSH root login'));

    await waitFor(() => expect(getSecurityFinding).toHaveBeenCalledWith(1));
    expect(screen.getByTestId('location').textContent).toBe('/security/scans/42');
  });

  it('keeps shared history and detail links readable while only linking to the actor’s own chat', async () => {
    vi.mocked(getSecurityScans).mockResolvedValue(response({ ...scanPage, items: [
      { ...scanSummaryManual, aiSessionId: 'mine' },
      { ...scanSummaryScheduled, actorUserId: 2, aiSessionId: 'other' },
    ] }));
    mountPage();
    fireEvent.click(screen.getByText('security.tabs.scans'));
    const mine = await screen.findByTestId('security-scan-row-42');
    const shared = screen.getByTestId('security-scan-row-41');
    expect(within(mine).getByText('security.invest.history.openChat')).toBeTruthy();
    expect(within(shared).queryByText('security.invest.history.openChat')).toBeNull();
    fireEvent.click(within(shared).getByText('security.invest.active.viewDetail'));
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledWith(41));
  });

  it('renders the structured wait and latest host task in the scan list, including pending status zero', async () => {
    vi.mocked(getSecurityScans).mockResolvedValue(response({ ...scanPage, items: [
      { ...scanSummaryManual, status: 'WAITING', waiting: { kind: 'PLAN_CONFIRMATION' },
        latestStep: { kind: 'HOST_TASK', summary: 'Check configuration', status: 0 } },
      { ...scanSummaryScheduled, waiting: { kind: 'OTHER' }, latestStep: null },
    ] }));
    mountPage();
    fireEvent.click(screen.getByText('security.tabs.scans'));
    const active = await screen.findByTestId('security-scan-row-42');
    expect(active.textContent).toContain('security.invest.progress.PLAN_CONFIRMATION');
    expect(active.textContent).toContain('Check configuration');
    expect(active.textContent).toContain('status.task.pending');
    expect(screen.getByTestId('security-scan-row-41').textContent).not.toContain('security.invest.progress.OTHER');
  });

  it('filters and sorts the scan risk register without leaving the page', async () => {
    mountInvestigation();
    await screen.findByTestId('security-scan-detail-42');
    await waitFor(() =>
      expect(screen.getByTestId('security-finding-filters')).toBeTruthy(),
    );

    fireEvent.change(
      screen.getByLabelText('security.findingUx.filters.searchPlaceholder'),
      { target: { value: 'ssh' } },
    );
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenLastCalledWith(
        expect.objectContaining({ scanId: 42, keyword: 'ssh', page: 0 }),
      ),
    );

    fireEvent.mouseDown(
      screen.getByRole('combobox', { name: 'security.findingUx.filters.severity' }),
    );
    fireEvent.click(
      await screen.findByText('security.severity.HIGH', {
        selector: '.ant-select-item-option-content',
      }),
    );
    await waitFor(() =>
      expect(getSecurityFindings).toHaveBeenLastCalledWith(
        expect.objectContaining({ scanId: 42, severity: 'HIGH', page: 0 }),
      ),
    );

    const sort = screen.getByRole('combobox', { name: 'security.findingUx.filters.sort' });
    fireEvent.mouseDown(sort);
    fireEvent.click(
      await screen.findByText('security.findingUx.filters.sortLastSeenAsc', {
        selector: '.ant-select-item-option-content',
      }),
    );
    const rows = document.querySelectorAll('.security-risk-row');
    expect(rows[0]?.getAttribute('data-severity')).toBe('LOW');
    expect(rows[1]?.getAttribute('data-severity')).toBe('HIGH');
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
    fireEvent.click(screen.getByText('security.tabs.scans'));

    expect(await screen.findByText('security.scans.empty')).toBeTruthy();
    expect(screen.queryByText('#42')).toBeNull();
  });

  it('lists only SECURITY_SCAN schedules with the latest occurrence and reuses the task page', async () => {
    mountPage();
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
    expect(screen.queryByText(/Another scan of this plan/)).toBeNull();
    expect(screen.getByText('security.schedUx.reasons.OVERLAP')).toBeTruthy();
    expect(getSecurityScan).not.toHaveBeenCalledWith(41);

    const row = screen.getByText('Nightly security scan').closest('[data-testid^="security-schedule-row-"]');
    expect(row).not.toBeNull();
    fireEvent.click(
      within(row as HTMLElement).getByRole('button', { name: /security\.schedules\.edit/ }),
    );
    expect(screen.getByTestId('location').textContent).toBe(
      '/ai/inspection?tab=schedules&taskType=SECURITY_SCAN&edit=5',
    );

    fireEvent.click(screen.getByRole('button', { name: /security\.schedules\.create/ }));
    expect(screen.getByTestId('location').textContent).toBe(
      '/ai/inspection?tab=schedules&taskType=SECURITY_SCAN&create=1',
    );
  });

  it('opens only the exact occupying scan, even if the skip diagnostic identifies a different scan', async () => {
    mountPage();
    fireEvent.click(screen.getByText('security.tabs.schedules'));
    const row = await screen.findByTestId('security-schedule-row-5');
    const link = within(row).getByRole('button', { name: /occupyingScanLink.*42/ });
    expect(row.innerHTML).not.toContain('scan 41');
    expect(within(row).queryByRole('button', { name: /security\.schedules\.openScan/ })).toBeNull();
    fireEvent.click(link);
    expect(screen.getByTestId('location').textContent).toBe('/security/scans/42');
  });

  it('never fetches or opens a speculative scan for legacy text or a different schedule', async () => {
    vi.mocked(getScheduledOccurrences).mockImplementation(async (id: number) => response<AiScheduleOccurrence[]>([{
      ...securityOccurrence, state: id === 5 ? 'SKIPPED' : 'SKIPPED_OVERLAP', scanId: id === 5 ? null : 42,
    }]));
    mountPage();
    fireEvent.click(screen.getByText('security.tabs.schedules'));
    const row = await screen.findByTestId('security-schedule-row-5');
    expect(within(row).getByText('scheduledRuns.reasonUnavailable')).toBeTruthy();
    expect(screen.getByText('security.schedules.noOccurrence')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /openScan|occupyingScanLink/ })).toBeNull();
    expect(getSecurityScan).not.toHaveBeenCalled();
    expect(row.innerHTML).not.toContain('scan 41');
  });

  it('shows the no-schedule state when only legacy SCRIPT plans exist', async () => {
    vi.mocked(getScheduledTasks).mockResolvedValue(response([legacySchedule]));

    mountPage();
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
    expect(await screen.findByText('security.findingUx.scripts.verify.emptyDesc')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'security.findingUx.scripts.verify.primaryRunBtn' })).toBeNull();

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

    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.dispose.resolveManual' }));
    const reason = await screen.findByLabelText('security.findingUx.dispose.reasonLabel');
    expect(screen.queryByText('security.findingUx.dispose.acceptedUntilLabel')).toBeNull();
    fireEvent.change(reason, { target: { value: 'Confirmed manually by the operator' } });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.dispose.submit' }));

    await waitFor(() =>
      expect(screen.getAllByText('security.findingUx.versionConflict').length).toBeGreaterThan(0),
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

    const conflictDialog = reason.closest<HTMLElement>('[role="dialog"]')!;
    fireEvent.click(within(conflictDialog).getByRole('button', { name: 'security.findingUx.refresh' }));
    await waitFor(() => expect(getSecurityFinding).toHaveBeenCalledTimes(2));
    // The refreshed drawer can render before the previous modal finishes closing.
    await waitFor(() => expect(screen.queryByRole('textbox', { name: 'security.findingUx.dispose.reasonLabel' })).toBeNull());

    fireEvent.click(
      await screen.findByRole(
        'button',
        { name: 'security.findingUx.dispose.accept' },
        { timeout: 5000 },
      ),
    );
    await screen.findByLabelText('security.findingUx.dispose.reasonLabel');
    expect(await screen.findByText('security.findingUx.dispose.acceptedUntilLabel', undefined, { timeout: 5000 })).toBeTruthy();
    expect(
      screen.getByPlaceholderText('security.findingUx.dispose.acceptedUntilPlaceholder'),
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

    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.dispose.falsePositive' }));
    fireEvent.change(await screen.findByLabelText('security.findingUx.dispose.reasonLabel'), {
      target: { value: 'Known test fixture' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.dispose.submit' }));

    expect(await screen.findByText('DISPOSITION_UNCHANGED')).toBeTruthy();
  });

  it('fires onAddToChat exactly once and never posts a chat request itself', async () => {
    const onAddToChat = vi.fn();
    mountPage({ onAddToChat });
    await openDetail();

    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.rating.reEvaluateBtn' }));
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.rating.reEvaluateBtn' }));

    expect(onAddToChat).toHaveBeenCalledTimes(1);
    expect(onAddToChat).toHaveBeenCalledWith(2, expect.stringContaining('Listening service reminder'));
    expect(screen.getByText('security.findingUx.rating.reEvaluatePrepared')).toBeTruthy();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(getChatSessions).not.toHaveBeenCalled();
  });
});

describe('security scan reports', () => {
  async function openScanReports() {
    mountInvestigation();
    await screen.findByTestId('security-scan-reports-42');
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
    const detail = screen.getByTestId('security-scan-detail-42');
    expect(within(detail).getByText('security.invest.status.PARTIAL')).toBeTruthy();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();
  });

  it('keeps older reports downloadable when adding a supplementary version', async () => {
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
    expect(screen.getAllByText('2 KB').length).toBe(2);
    expect(screen.getAllByRole('button', { name: /security\.reports\.download/ }).length).toBe(2);
    expect(screen.getByTestId('security-report-generate').textContent).toContain(
      'security.invest.reports.generateNewVersion',
    );

    fireEvent.click(screen.getByTestId('security-report-generate'));

    await waitFor(() => expect(createSecurityScanReport).toHaveBeenCalledWith(42));
    expect(
      await screen.findByText('security.reports.versionLabel {"version":3}'),
    ).toBeTruthy();
    expect(screen.getByText('security.reports.status.PENDING')).toBeTruthy();
    expect(screen.getAllByRole('button', { name: /security\.reports\.download/ }).length).toBe(2);
    const detail = screen.getByTestId('security-scan-detail-42');
    expect(within(detail).getByText('security.invest.status.PARTIAL')).toBeTruthy();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();
  });

  it('does not download a PDF that arrives after the account epoch changes', async () => {
    vi.mocked(getSecurityScanReports).mockResolvedValue(response([report({ id: 9 })]));
    let finish!: () => void;
    request.defaults.adapter = config => new Promise(resolve => {
      finish = () => resolve({
        data: new Blob(['%PDF-1.4 test'], { type: 'application/pdf' }),
        status: 200, statusText: 'OK', headers: {}, config,
      });
    });
    const createObjectURL = vi.fn(() => 'blob:previous-account');
    URL.createObjectURL = createObjectURL;
    await openScanReports();
    fireEvent.click(await screen.findByRole('button', { name: /security\.reports\.download/ }));
    await waitFor(() => expect(finish).toBeTypeOf('function'));
    await act(async () => { clearSession(); });
    await act(async () => { finish(); });
    expect(createObjectURL).not.toHaveBeenCalled();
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

    expect(await screen.findByText(/RENDERER_FAILED: CJK font missing/)).toBeTruthy();
    expect(screen.getByText('security.reports.status.FAILED')).toBeTruthy();
    expect(screen.getByText('security.reports.status.UNKNOWN')).toBeTruthy();
    expect(screen.queryByText('security.reports.status.READY')).toBeNull();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    expect(screen.getByTestId('security-report-generate')).toBeTruthy();
    const detail = screen.getByTestId('security-scan-detail-42');
    expect(within(detail).getByText('security.invest.status.PARTIAL')).toBeTruthy();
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
    const detail = screen.getByTestId('security-scan-detail-42');
    expect(within(detail).getByText('security.invest.status.PARTIAL')).toBeTruthy();
    expect(screen.queryByRole('button', { name: /security\.reports\.download/ })).toBeNull();
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(createSecurityScan).not.toHaveBeenCalled();

    fireEvent.click(screen.getByTestId('security-report-generate'));
    await waitFor(() => expect(createSecurityScanReport).toHaveBeenCalledTimes(2));
    expect(await screen.findByText('security.reports.status.PENDING')).toBeTruthy();
    expect(within(detail).getByText('security.invest.status.PARTIAL')).toBeTruthy();
  });

  it('loads report versions from a direct investigation link', async () => {
    vi.mocked(getSecurityScanReports).mockResolvedValue(response([report({ id: 9, reportVersion: 3 })]));
    mountInvestigation();
    expect(await screen.findByTestId('security-report-version-3')).toBeTruthy();
    expect(getSecurityScanReports).toHaveBeenCalledWith(42);
  });
});

describe('security scripts', () => {
  async function openScripts(versions: SecurityScriptVersion[] = [verifyVersion]) {
    vi.mocked(getSecurityScriptVersions).mockResolvedValue(response(versions));
    mountPage();
    await openDetail();
    await screen.findByTestId('security-scripts');
  }

  async function previewCurrentVersion() {
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.verify.primaryRunBtn' }));
    await screen.findByTestId('security-script-preview');
    expect(screen.getByTestId('security-script-preview').textContent).toContain(
      'ss -lntp | grep 8080',
    );
    expect(screen.getByText('security.findingUx.scripts.preview.boxTitleVerify')).toBeTruthy();
    expect(screen.getByText('security.findingUx.scripts.preview.riskGateNote')).toBeTruthy();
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

    fireEvent.click(screen.getByText(/security\.findingUx\.scripts\.manual\.collapseTitle/));
    fireEvent.change(await screen.findByLabelText('security.findingUx.scripts.manual.urlLabel'), {
      target: { value: 'https://example.test/fix.sh' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.manual.fetchBtn' }));

    const fetchInfo = (await screen.findByText(/security\.findingUx\.scripts\.manual\.fetchedTitle/)).closest('[role=alert]')!;
    expect(fetchInfo.textContent).toContain('security.findingUx.scripts.manual.fetchedTitle');
    expect(fetchInfo.textContent).toContain('https://example.test/fix.sh');
    expect(fetchInfo.textContent).toContain('security.findingUx.scripts.manual.fetchedTruncated');
    expect(fetchSecurityScriptContent).toHaveBeenCalledWith(2, 'https://example.test/fix.sh');
    expect(
      (screen.getByLabelText('security.findingUx.scripts.manual.contentLabel') as HTMLTextAreaElement).value,
    ).toBe('echo fixed');
    expect(createSecurityScriptVersion).not.toHaveBeenCalled();
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('security.findingUx.scripts.manual.purposeLabel'), {
      target: { value: 'Apply the reviewed fix' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.manual.saveBtn' }));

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
      errorCode: 'WEB_FETCH_BLOCKED',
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

    fireEvent.click(screen.getByText(/security\.findingUx\.scripts\.manual\.collapseTitle/));
    fireEvent.change(await screen.findByLabelText('security.findingUx.scripts.manual.urlLabel'), {
      target: { value: 'http://127.0.0.1/secret' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.manual.fetchBtn' }));
    expect(await screen.findByText('security.findingUx.scripts.manual.fetchFailed')).toBeTruthy();
    expect(screen.queryByText('安全限制：禁止访问内网地址 127.0.0.1')).toBeNull();

    fireEvent.change(screen.getByLabelText('security.findingUx.scripts.manual.contentLabel'), {
      target: { value: 'echo too long' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.manual.saveBtn' }));
    expect(await screen.findByText('content is too long')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: 'security.findingUx.scripts.verify.primaryRunBtn' }));
    expect(await screen.findByText('SCRIPT_VERSION_NOT_FOUND')).toBeTruthy();
    expect(screen.queryByTestId('security-script-preview')).toBeNull();
  });

  it('shows the full shell in the expanded technical details', async () => {
    await openScripts();
    fireEvent.click(screen.getByText('security.findingUx.scripts.tech.title'));
    const code = await screen.findByTestId('security-script-technical-verify');
    expect(code.textContent).toContain('ss -lntp | grep 8080');
    expect(previewSecurityScriptVersion).toHaveBeenCalledWith(2, verifyVersion.id);
  });

  it('keeps manual authoring collapsed until explicitly opened', async () => {
    await openScripts();
    expect(screen.queryByLabelText('security.findingUx.scripts.manual.contentLabel')).toBeNull();
    fireEvent.click(screen.getByText(/security\.findingUx\.scripts\.manual\.collapseTitle/));
    expect(await screen.findByLabelText('security.findingUx.scripts.manual.coverageLabel')).toBeTruthy();
    expect(screen.getByLabelText('security.findingUx.scripts.manual.contractLabel')).toBeTruthy();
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

    expect(screen.queryByRole('button', { name: 'security.findingUx.scripts.verify.confirmRunBtn' })).toBeNull();
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();

    await previewCurrentVersion();
    expect(previewSecurityScriptVersion).toHaveBeenCalledWith(2, 31);

    const executeButton = screen.getByRole('button', {
      name: 'security.findingUx.scripts.verify.confirmRunBtn',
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
    expect(result.getAttribute('data-state')).toBe('DISPATCHED');
    expect(executeSecurityScriptVersion).toHaveBeenCalledTimes(1);
    expect(screen.queryByTestId('security-script-preview')).toBeNull();
  });

  it('opens a remediation script in the terminal as a non-executing draft', async () => {
    vi.mocked(getSecurityScriptVersions).mockResolvedValue(response([remediateVersion]));
    vi.mocked(previewSecurityScriptVersion).mockResolvedValue(
      response({
        ...verifyPreview,
        versionId: remediateVersion.id,
        kind: 'REMEDIATE',
        sha256: remediateHash,
        coverage: remediateVersion.coverage,
        purpose: remediateVersion.purpose,
        content: '#!/bin/bash\necho reviewed',
      }),
    );

    mountPage();
    await openDetail();
    await screen.findByTestId('security-scripts');
    fireEvent.click(
      await screen.findByRole('button', { name: /manualTerminalBtn/i }),
    );

    await waitFor(() =>
      expect(previewSecurityScriptVersion).toHaveBeenCalledWith(2, remediateVersion.id),
    );
    const location = await screen.findByTestId('location');
    await waitFor(() =>
      expect(location.textContent).toContain('/terminal/h2?manualDraft='),
    );
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();
    expect(executeSecurityScriptVersion).not.toHaveBeenCalled();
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
      screen.getByRole('button', { name: 'security.findingUx.scripts.verify.confirmRunBtn' }),
    );

    const result = await screen.findByTestId('security-script-execution');
    expect(result.getAttribute('data-state')).toBe('UNKNOWN');
    expect(result.textContent).toContain('security.findingUx.scripts.outcome.unknownExecNotice');
    expect((screen.getByRole('button', { name: 'security.findingUx.scripts.verify.primaryRunBtn' }) as HTMLButtonElement).disabled).toBe(true);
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
      screen.getByRole('button', { name: 'security.findingUx.scripts.verify.confirmRunBtn' }),
    );

    const result = await screen.findByTestId('security-script-execution');
    expect(result.textContent).toContain('security.findingUx.scripts.outcome.confirmationTitle');
    expect(result.textContent).toContain('conf-1');
    expect(result.textContent).toContain('security.findingUx.scripts.outcome.openApprovalsBtn');
    const approve = await screen.findByRole('button', { name: /approveNow/i });
    fireEvent.click(approve);
    await waitFor(() => expect(approveExecution).toHaveBeenCalledWith('task-pending'));
    expect(await screen.findByText('security.findingUx.scripts.outcome.approvedNow')).toBeTruthy();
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
      await screen.findByTestId('security-scripts');
      await previewCurrentVersion();
      fireEvent.click(
        screen.getByRole('button', { name: 'security.findingUx.scripts.verify.confirmRunBtn' }),
      );

      expect(await screen.findByText(code === 409
        ? 'security.findingUx.scripts.preview.hashChangedConflict' : message)).toBeTruthy();
      if (code === 409) expect(screen.queryByTestId('security-script-preview')).toBeNull();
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

    expect(within(screen.getByTestId('security-script-attempt-51')).getByText('security.findingUx.scripts.outcome.remediateCompleted')).toBeTruthy();
    expect(within(screen.getByTestId('security-script-attempt-52')).getByText('security.findingUx.scripts.outcome.resultMissing')).toBeTruthy();
    expect(within(screen.getByTestId('security-script-attempt-52')).getByText('security.findingUx.scripts.attempts.noFindingChange')).toBeTruthy();
    expect(screen.queryByText('security.detail.scripts.fixed')).toBeNull();

    fireEvent.click(screen.getAllByRole('button', { name: 'security.findingUx.scripts.attempts.detailBtn' })[0]);
    await waitFor(() => expect(getSecurityScriptAttempt).toHaveBeenCalledWith(2, 51));
    expect(await screen.findByText(/security\.findingUx\.scripts\.attempts\.taskRef.*task-9.*job-9/)).toBeTruthy();
  });

  it('approves a pending verification attempt directly from the execution history', async () => {
    vi.mocked(getSecurityScriptAttempts).mockResolvedValue(
      response(attemptPage([
        scriptAttempt({
          id: 77,
          executionState: 'PREPARED',
          resultCode: null,
          applyState: 'PENDING',
          taskId: 'task-pending',
          jobId: null,
          resultSummary: null,
        }),
      ])),
    );

    await openScripts();
    fireEvent.click(await screen.findByRole('button', { name: /approval\.approve/ }));
    await waitFor(() => expect(approveExecution).toHaveBeenCalledWith('task-pending'));
  });

  it('keeps the H-1 manual hint and hides execution when no version is fixed', async () => {
    mountPage();
    await openDetail();

    expect(await screen.findByText('security.findingUx.scripts.verify.emptyDesc')).toBeTruthy();
    expect(screen.getByTestId('security-scripts')).toBeTruthy();
    expect(
      screen.queryByRole('button', { name: 'security.findingUx.scripts.verify.confirmRunBtn' }),
    ).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'security.findingUx.scripts.remediate.confirmRunBtn' }),
    ).toBeNull();
  });
});

describe('security scan launch card', () => {
  const draft: BusinessDraft = {
    id: 'draft-42-20261216', version: 4, type: 'SECURITY_SCAN',
    fields: {
      targetType: 'agent', targetIds: ['h1'], objective: 'Review the server', scope: 'This week',
      agentKey: 'operations', model: 'audit-v2', reasoningEffort: 'high',
    },
  };
  function mountCard(value = draft) {
    const callbacks = {
      onEdit: vi.fn(), onCancel: vi.fn(), onAccepted: vi.fn(), onConflict: vi.fn(),
      beforeSubmit: vi.fn(async () => ({ id: value.id, version: value.version + 1 })),
    };
    const view = renderVerified(<MemoryRouter initialEntries={['/ai/chat']}>
      <ScanCardForm draft={value} {...callbacks} />
      <Location />
    </MemoryRouter>);
    return { ...callbacks, ...view };
  }

  it('uses the real form inline and submits final options once, after flushing the draft', async () => {
    let resolveStart!: (value: ApiResponse<SecurityScan>) => void;
    vi.mocked(startSecurityScan).mockReturnValueOnce(new Promise(resolve => { resolveStart = resolve; }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.getByDisplayValue('Review the server')).toBeTruthy();
    expect(screen.getByDisplayValue('This week')).toBeTruthy();
    expect(screen.getByText('My Operations')).toBeTruthy();
    expect(screen.getByText('Audit model')).toBeTruthy();
    expect(card.onEdit).not.toHaveBeenCalled();
    expect(screen.getByText(launchCopy['zh-CN'].approval)).toBeTruthy();
    fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
    expect(card.onEdit).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('workspace.reasoningEffort.medium'));
    fireEvent.change(screen.getByDisplayValue('Review the server'), { target: { value: 'Updated objective' } });
    fireEvent.click(screen.getByTestId('security-select-all-online'));
    expect(card.onEdit).toHaveBeenLastCalledWith({
      ...draft.fields, objective: 'Updated objective', provider: 'gateway', reasoningEffort: 'medium', targetIds: ['h1', 'h2'],
      expectedGenerations: { h1: 4, h2: 5 },
    });
    expect(createChatSession).not.toHaveBeenCalled();
    expect(saveAutoApprovePolicy).not.toHaveBeenCalled();
    fireEvent.click(submitButton());
    fireEvent.click(submitButton());
    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42));
    expect(card.beforeSubmit).toHaveBeenCalledOnce();
    expect(card.beforeSubmit.mock.invocationCallOrder[0]).toBeLessThan(vi.mocked(createSecurityScan).mock.invocationCallOrder[0]);
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith({
      createSession: true, sessionTitle: expect.stringContaining('Updated objective'),
      objective: 'Updated objective', scope: 'This week', targetAgentIds: ['h1', 'h2'],
      agentKey: 'operations', provider: 'gateway', model: 'audit-v2', reasoningEffort: 'medium',
      autoApprove: { mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'] },
    }, draft.id, 5);
    expect(card.onAccepted).not.toHaveBeenCalled();
    await act(async () => resolveStart(response({ ...scan, launchState: 'UNKNOWN' })));
    expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(42);
    expect(screen.getByTestId('location').textContent).toBe('/ai/chat');
    expect(screen.queryByTestId('security-launch-submit')).toBeNull();
  });

  it('requires stale hosts and an unavailable model to be explicitly reselected, then cancels without writes', async () => {
    const card = mountCard({ ...draft, staleTargets: true, fields: { ...draft.fields, model: 'gone' } });
    expect(await screen.findByText(launchCopy['zh-CN'].targets)).toBeTruthy();
    expect(screen.getByText(launchCopy['zh-CN'].selection)).toBeTruthy();
    expect(submitButton().disabled).toBe(true);
    expect(card.onEdit).not.toHaveBeenCalled();
    await toggleCluster(/Cluster A/);
    await screen.findByText('security.invest.launch.selectedCount {"count":2}');
    expect(submitButton().disabled).toBe(true);
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'workspaceModels.formLabel' }));
    fireEvent.click(await screen.findByText('Audit model'));
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    expect(card.onEdit).toHaveBeenLastCalledWith({
      ...draft.fields, provider: 'gateway', targetIds: ['h1', 'h2'],
      expectedGenerations: { h1: 4, h2: 5 },
    });
    fireEvent.click(screen.getByRole('button', { name: 'security.scan.cancel' }));
    expect(card.onCancel).toHaveBeenCalledOnce();
    expect(card.beforeSubmit).not.toHaveBeenCalled();
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(saveAutoApprovePolicy).not.toHaveBeenCalled();
  });

  it('preserves entered values and focuses the summary only on failed submission', async () => {
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    const objective = screen.getByDisplayValue('Review the server');
    fireEvent.change(objective, { target: { value: '   ' } });
    expect(screen.queryByTestId('security-launch-error')).toBeNull();
    fireEvent.click(submitButton());
    const summary = await screen.findByTestId('security-launch-error');
    expect(document.activeElement).toBe(summary);
    fireEvent.click(within(summary).getByRole('button'));
    expect(document.activeElement).toBe(objective);
    fireEvent.change(objective, { target: { value: 'Edited objective' } });
    expect(card.beforeSubmit).not.toHaveBeenCalled();
    card.beforeSubmit.mockRejectedValueOnce(new Error('Conflict'));
    fireEvent.click(submitButton());
    expect(await screen.findByText(launchCopy['zh-CN'].draft)).toBeTruthy();
    expect(document.activeElement).toBe(screen.getByTestId('security-launch-error'));
    expect(screen.getByDisplayValue('Edited objective')).toBeTruthy();
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
  });

  it('allows correcting the selection if the model disappears during admission', async () => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce({
      code: 400, errorCode: 'SCAN_MODEL_UNAVAILABLE', message: 'SCAN_MODEL_UNAVAILABLE', data: null,
    } as never);
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    const summary = await screen.findByTestId('security-launch-error');
    expect(summary.textContent).toContain(launchCopy['zh-CN'].selection);
    expect(document.activeElement).toBe(summary);
    expect(screen.getByDisplayValue('Review the server')).toBeTruthy();
    expect(submitButton().disabled).toBe(false);
    expect(card.onAccepted).not.toHaveBeenCalled();
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('reports a scan draft conflict after a rejected creation without locking the reopened card', async () => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce({
      code: 409, errorCode: 'CHAT_DRAFT_CHANGED', message: 'Draft changed', data: null,
    } as never);
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.change(screen.getByDisplayValue('Review the server'), { target: { value: 'Edited objective' } });
    fireEvent.click(submitButton());
    await screen.findByText(launchCopy['zh-CN'].draft);
    expect(card.onConflict).toHaveBeenCalledOnce();
    expect(card.onAccepted).not.toHaveBeenCalled();
    expect(screen.getByDisplayValue('Edited objective')).toBeTruthy();
    expect(screen.queryByText(launchCopy['zh-CN'].unknown)).toBeNull();
    card.unmount();
    mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    expect(screen.queryByRole('button', { name: /recheckStatus/ })).toBeNull();
    expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ objective: 'Edited objective' }), draft.id, 5);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('releases a detached scan card when rejection arrives before reopening', async () => {
    let rejectAdmission!: (value: ApiResponse<SecurityScan>) => void;
    vi.mocked(createSecurityScan).mockReturnValueOnce(new Promise(resolve => { rejectAdmission = resolve; }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledOnce());
    card.unmount();
    await act(async () => rejectAdmission({
      code: 409, errorCode: 'CHAT_DRAFT_CHANGED', message: 'Draft changed', data: null,
    } as never));
    mountCard({ ...draft, version: 6 });
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    expect(card.onConflict).not.toHaveBeenCalled();
    expect(card.onAccepted).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('checks only the exact submission after response loss, even after reopening', async () => {
    vi.mocked(createSecurityScan).mockRejectedValueOnce(new Error('timeout'));
    vi.mocked(getSecurityScanBySubmission)
      .mockResolvedValueOnce({ code: 404, message: 'Not found', data: null } as never)
      .mockResolvedValueOnce(response({ ...scan, canStart: true, launchState: 'NOT_STARTED' }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    expect(await screen.findByText(launchCopy['zh-CN'].unknown)).toBeTruthy();
    expect(getSecurityScanBySubmission).toHaveBeenCalledExactlyOnceWith(draft.id);
    expect(card.onAccepted).not.toHaveBeenCalled();
    card.unmount();
    const reopened = mountCard();
    expect(screen.queryByTestId('security-launch-submit')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /recheckStatus/ }));
    await waitFor(() => expect(reopened.onAccepted).toHaveBeenCalledExactlyOnceWith(42));
    expect(getSecurityScanBySubmission).toHaveBeenLastCalledWith(draft.id);
    expect(getSecurityScanBySubmission).toHaveBeenCalledTimes(2);
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(createChatSession).not.toHaveBeenCalled();
    expect(startSecurityScan).not.toHaveBeenCalled();
    expect(getSecurityScans).not.toHaveBeenCalled();
  });

  it('hands a lost start response to the original receipt and never submits twice', async () => {
    vi.mocked(startSecurityScan).mockRejectedValueOnce(new Error('timeout'));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(42));
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(getSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
    expect(screen.queryByTestId('security-launch-submit')).toBeNull();
    expect(screen.getByTestId('location').textContent).toBe('/ai/chat');
  });

  it('withholds card acceptance on a substituted session and rechecks only the admitted identity', async () => {
    const started: SecurityScan = { ...scan, launchState: 'STARTED', status: 'RUNNING' };
    vi.mocked(startSecurityScan).mockResolvedValueOnce(response({ ...started, aiSessionId: 'other' }));
    vi.mocked(getSecurityScan)
      .mockResolvedValueOnce(response({ ...started, actorUserId: 2 }))
      .mockResolvedValueOnce(response({ ...started, scanType: 'SCHEDULED' }))
      .mockResolvedValueOnce(response({ ...started, id: 43 }))
      .mockResolvedValueOnce(response({ ...started, aiSessionId: 'other' }))
      .mockResolvedValueOnce(response(started));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await screen.findByText(launchCopy['zh-CN'].unknown);
    expect(getSecurityScan).not.toHaveBeenCalled();
    for (let read = 1; read <= 5; read++) {
      expect(card.onAccepted).not.toHaveBeenCalled();
      expect(screen.queryByTestId('security-launch-submit')).toBeNull();
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: /recheckStatus/ })); });
      expect(getSecurityScan).toHaveBeenNthCalledWith(read, 42);
    }
    expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(42);
    expect(card.beforeSubmit).toHaveBeenCalledOnce();
    expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(expect.anything(), draft.id, 5);
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(getSecurityScan).toHaveBeenCalledTimes(5);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
  });

  it('ignores a matching card receipt if the epoch changes during recovery', async () => {
    let release!: (value: ApiResponse<SecurityScan>) => void;
    vi.mocked(startSecurityScan).mockRejectedValueOnce(new Error('timeout'));
    vi.mocked(getSecurityScan).mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledExactlyOnceWith(42));
    await act(async () => {
      clearSession();
      release(response({ ...scan, launchState: 'STARTED', status: 'RUNNING' }));
    });
    expect(card.onAccepted).not.toHaveBeenCalled();
    expect(card.onConflict).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(expect.anything(), draft.id, 5);
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(getSecurityScan).toHaveBeenCalledTimes(1);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
  });

  it('recovers the exact winning receipt after a competing confirmation without starting it again', async () => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce({ code: 409, message: 'IDEMPOTENCY_CONFLICT' } as never);
    vi.mocked(getSecurityScanBySubmission).mockResolvedValueOnce(response({ ...scan, launchState: 'NOT_STARTED' }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(42));
    expect(getSecurityScanBySubmission).toHaveBeenCalledExactlyOnceWith(draft.id);
    expect(createChatSession).not.toHaveBeenCalled();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('never starts a submission already in progress or inherits a legacy browser approval', async () => {
    window.localStorage.setItem(autoApproveStorageKey(1), JSON.stringify({
      enabled: true, mode: 'backend', levels: ['HIGH'],
    }));
    vi.mocked(createSecurityScan).mockResolvedValueOnce(response({
      ...scan, launchState: 'SUBMITTED', canStart: false, aiRunId: 'in-progress',
    }));
    const card = mountCard();
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    expect(screen.getByRole('switch').getAttribute('aria-checked')).toBe('false');
    fireEvent.click(submitButton());
    await waitFor(() => expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(42));
    expect(vi.mocked(createSecurityScan).mock.calls[0][0]).not.toHaveProperty('autoApprove');
    expect(startSecurityScan).not.toHaveBeenCalled();
    expect(getAutoApprovePolicy).not.toHaveBeenCalled();
    expect(saveAutoApprovePolicy).not.toHaveBeenCalled();
  });

  it('drops a late draft check when its editor was closed', async () => {
    let release!: (saved: { id: string; version: number }) => void;
    const card = mountCard();
    card.beforeSubmit.mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(card.beforeSubmit).toHaveBeenCalledOnce());
    card.unmount();
    await act(async () => release({ id: draft.id, version: draft.version }));
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(card.onAccepted).not.toHaveBeenCalled();
  });

  it('sends the page key alone or the complete card header pair and escapes the exact lookup key', async () => {
    const api = await vi.importActual<typeof import('../../api/security')>('../../api/security');
    const requests: InternalAxiosRequestConfig[] = [];
    request.defaults.adapter = async config => {
      requests.push(config);
      return { data: response(scan), status: 200, statusText: 'OK', headers: {}, config };
    };
    const body = { aiSessionId: 'sess-1', objective: 'Review', targetAgentIds: ['h1'] };
    await api.createSecurityScan(body, 'page-key');
    await api.createSecurityScan(body, draft.id, 0);
    await api.getSecurityScanBySubmission('a/b:c');
    expect(requests[0].headers.get('Idempotency-Key')).toBe('page-key');
    expect(requests[0].headers.has('X-Chat-Draft')).toBe(false);
    expect(requests[0].headers.has('X-Chat-Draft-Version')).toBe(false);
    expect(requests[1].url).toBe('/v1/security/scans');
    expect(requests[1].headers.get('Idempotency-Key')).toBe(draft.id);
    expect(requests[1].headers.get('X-Chat-Draft')).toBe(draft.id);
    expect(requests[1].headers.get('X-Chat-Draft-Version')).toBe('0');
    expect(requests[2].method).toBe('get');
    expect(requests[2].url).toBe('/v1/security/scans/submission/a%2Fb%3Ac');
  });
});

describe('security scan launch', () => {
  function launchHook() {
    const session = { epoch: getSessionEpoch(), userId: 1 };
    const onLaunched = vi.fn();
    const { result } = renderHook(() => useScanLaunch({ session, onLaunched }));
    const submit = () => result.current.submit({ objective: 'Review', targetAgentIds: ['h1'] });
    return { result, submit, onLaunched };
  }

  it.each([
    { errorCode: 'SCAN_SUBMISSION_NOT_BOUND', message: 'Target offline', unknown: true },
    { errorCode: 'SCAN_RESUME_OUTCOME_UNKNOWN', message: 'Target offline', unknown: true },
    { errorCode: 'SECURITY_SCAN_START_UNKNOWN', message: 'Target offline', unknown: true },
    { errorCode: 'TARGET_NOT_ACTIVE', message: 'UNKNOWN', unknown: false },
    { errorCode: 'TARGET_UNKNOWN_HOST', message: 'Unknown target', unknown: false },
    { errorCode: null, message: 'SCAN_SUBMISSION_NOT_BOUND', unknown: true },
    { errorCode: null, message: 'UNKNOWN', unknown: true },
    { errorCode: null, message: 'UNKNOWN in translated detail', unknown: false },
  ])('classifies start by exact code: $errorCode / $message', async ({ errorCode, message, unknown }) => {
    vi.mocked(startSecurityScan).mockResolvedValueOnce({ code: 409, errorCode, message, data: scan });
    vi.mocked(getSecurityScan).mockResolvedValueOnce(response(scan));
    const { result, submit, onLaunched } = launchHook();
    await act(submit);
    expect(result.current.outcome).toMatchObject({ kind: 'recovery', unknown });
    expect(onLaunched).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(getSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
  });

  it.each([
    { errorCode: 'NOT_IDEMPOTENCY_CONFLICT', message: 'IDEMPOTENCY_CONFLICT' },
    { errorCode: null, message: 'IDEMPOTENCY_CONFLICT is mentioned in a description' },
  ])('does not recover a lookalike admission conflict: $errorCode / $message', async ({ errorCode, message }) => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce({ code: 409, errorCode, message, data: scan });
    const { result, submit, onLaunched } = launchHook();
    await act(submit);
    expect(result.current.error?.title).toBe('security.scan.errors.failed');
    expect(result.current.outcome).toBeNull();
    expect(onLaunched).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(startSecurityScan).not.toHaveBeenCalled();
    expect(getSecurityScan).not.toHaveBeenCalled();
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
  });

  it('withdraws the previous scan after denied or mismatched refreshes, then recovers by ID only', async () => {
    const started: SecurityScan = { ...scan, status: 'RUNNING', launchState: 'STARTED' };
    vi.mocked(startSecurityScan).mockResolvedValueOnce(response({ ...started, launchState: 'UNKNOWN' }));
    vi.mocked(getSecurityScan)
      .mockResolvedValueOnce({ code: 403, errorCode: 'ACCESS_DENIED', message: 'OK', data: started })
      .mockResolvedValueOnce(response({ ...started, aiSessionId: 'other' }))
      .mockResolvedValueOnce(response(started));
    const { result, submit, onLaunched } = launchHook();
    await act(submit);
    expect(result.current.outcome).toMatchObject({ kind: 'recovery', unknown: true });
    expect(getSecurityScan).not.toHaveBeenCalled();
    for (let read = 1; read <= 2; read++) {
      await act(result.current.recheck);
      expect(result.current.outcome?.kind).toBe('unconfirmed');
      expect(result.current.outcome).not.toHaveProperty('scan');
      expect(onLaunched).not.toHaveBeenCalled();
      await act(submit);
      expect(getSecurityScan).toHaveBeenCalledTimes(read);
    }
    await act(result.current.recheck);
    expect(onLaunched).toHaveBeenCalledExactlyOnceWith(started);
    expect(vi.mocked(getSecurityScan).mock.calls).toEqual([[42], [42], [42]]);
    expect(getSecurityScanBySubmission).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
  });

  it('offers the workspace default and submits the selected eligible Agent', async () => {
    mountDialog();
    await chooseTargets();
    const picker = screen.getByRole('combobox', { name: 'security.invest.launch.agentLabel' });
    fireEvent.mouseDown(picker);
    fireEvent.click(await screen.findByText('My Operations'));
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'workspaceModels.formLabel' }));
    fireEvent.click(await screen.findByText('Audit model'));
    fireEvent.click(screen.getByText('workspace.reasoningEffort.medium'));
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledWith(
      expect.objectContaining({ agentKey: 'operations', targetAgentIds: ['h1', 'h2'],
        provider: 'gateway', model: 'audit-v2', reasoningEffort: 'medium' }), expect.any(String),
    ));
  });

  it('lets an online legacy Agent be selected for investigation', async () => {
    const legacyHost: Agent = { ...hostOne, id: 'h3', hostname: 'legacy-1', ip: '10.0.0.3', authMode: 'legacy' };
    renderVerified(
      <MemoryRouter>
        <ScanLaunchDialog open onClose={() => undefined} hosts={[hostOne, legacyHost]} />
      </MemoryRouter>,
    );
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.invest.launch.targetsLabel' }));
    const legacyName = await screen.findByText('legacy-1', { selector: '.security-host-name' });
    const option = legacyName.closest('.ant-select-item-option');
    expect(option).not.toBeNull();
    expect(option?.className).not.toContain('ant-select-item-option-disabled');
    fireEvent.click(legacyName);
    fireEvent.change(screen.getByLabelText('security.invest.launch.objectiveLabel'), {
      target: { value: 'Review host security settings' },
    });
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledWith(
      expect.objectContaining({ targetAgentIds: ['h3'] }), expect.any(String),
    ));
  });

  it('fills targets from a cluster shortcut regardless of Agent authentication mode', async () => {
    const legacyHost: Agent = { ...hostOne, id: 'h3', hostname: 'legacy-1', ip: '10.0.0.3', authMode: 'legacy' };
    vi.mocked(getClusterDetail).mockResolvedValue(response({
      id: 1, name: 'Cluster A', description: '', createdBy: 1,
      agents: [hostOne, legacyHost], customFields: [],
    }));
    renderVerified(
      <MemoryRouter>
        <ScanLaunchDialog open onClose={() => undefined} hosts={[hostOne, legacyHost]} />
      </MemoryRouter>,
    );
    await waitFor(() => expect(getClusterList).toHaveBeenCalled());
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.invest.launch.clustersLabel' }));
    fireEvent.click(await screen.findByText(/Cluster A/));
    await waitFor(() => expect(screen.getByText(
      'security.invest.launch.selectedCount {"count":2}',
    )).toBeTruthy());
    expect(screen.queryByText(/security\.invest\.launch\.clusterSkipped/)).toBeNull();
  });

  it('clears previous hosts immediately and lets a manual host selection supersede a pending cluster', async () => {
    const release = delayNextCluster();
    mountDialog();
    await chooseTargets();
    expect(submitButton().disabled).toBe(false);
    await toggleCluster(/Cluster A/);
    expect(screen.queryByText(/security\.invest\.launch\.selectedCount/)).toBeNull();
    expect(submitButton().disabled).toBe(true);
    fireEvent.click(submitButton());
    expect(createChatSession).not.toHaveBeenCalled();
    const hosts = screen.getByRole('combobox', { name: 'security.invest.launch.targetsLabel' });
    if (hosts.getAttribute('aria-expanded') !== 'true') fireEvent.mouseDown(hosts);
    fireEvent.click(await screen.findByText('web-2', { selector: '.security-host-name' }));
    await act(async () => release(clusterDetail(1, [hostOne])));
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ targetAgentIds: ['h2'] }), expect.any(String),
    ));
  });

  it('requires the full latest cluster set and ignores an older result arriving last', async () => {
    const stale = delayNextCluster();
    vi.mocked(getClusterDetail).mockResolvedValueOnce(clusterDetail(1, [hostOne]));
    const latest = delayNextCluster();
    mountDialog();
    await chooseTargets();
    await toggleCluster(/Cluster A/);
    await toggleCluster(/Cluster B/);
    expect(submitButton().disabled).toBe(true);
    fireEvent.click(submitButton());
    expect(createChatSession).not.toHaveBeenCalled();
    await act(async () => latest(clusterDetail(2, [hostOne, hostTwo, hostTwo])));
    expect(submitButton().disabled).toBe(false);
    await act(async () => stale(clusterDetail(1, [hostTwo])));
    fireEvent.click(submitButton());
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ targetAgentIds: ['h1', 'h2'] }), expect.any(String),
    ));
    expect(createChatSession).not.toHaveBeenCalled();
  });

  it('invalidates an in-progress form validation when the selected targets change', async () => {
    const release = delayNextCluster();
    mountDialog();
    await chooseTargets();
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.invest.launch.clustersLabel' }));
    const cluster = await screen.findByText(/Cluster A/, { selector: '.ant-select-item-option-content' });
    fireEvent.click(submitButton());
    fireEvent.click(cluster);
    await act(async () => release(clusterDetail(1, [hostTwo])));
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ targetAgentIds: ['h2'] }), expect.any(String),
    ));
  });

  it.each(['envelope', 'network', 'wrong cluster'])('blocks partial cluster launches on %s failure until hosts are reselected', async failure => {
    vi.mocked(getClusterDetail).mockImplementation(async id => {
      if (id === 1) return clusterDetail(1, [hostOne]);
      if (failure === 'network') throw new Error('offline');
      if (failure === 'wrong cluster') return clusterDetail(3, [hostTwo]);
      return { ...clusterDetail(2, [hostTwo]), code: 403 };
    });
    mountDialog();
    await chooseTargets();
    await toggleCluster(/Cluster A/);
    await screen.findByText('security.invest.launch.selectedCount {"count":1}');
    await toggleCluster(/Cluster B/);
    expect(await screen.findByText('security.invest.launch.clusterLoadFailed')).toBeTruthy();
    expect(screen.queryByText(/security\.invest\.launch\.selectedCount/)).toBeNull();
    expect(submitButton().disabled).toBe(true);
    fireEvent.click(submitButton());
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
    fireEvent.click(screen.getByTestId('security-select-all-online'));
    expect(screen.queryByText('security.invest.launch.clusterLoadFailed')).toBeNull();
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ targetAgentIds: ['h1', 'h2'] }), expect.any(String),
    ));
  });

  it('drops the resolved host list when the last cluster is removed', async () => {
    mountDialog();
    await toggleCluster(/Cluster A/);
    await screen.findByText('security.invest.launch.selectedCount {"count":2}');
    await toggleCluster(/Cluster A/);
    expect(submitButton().disabled).toBe(true);
    expect(screen.queryByText(/security\.invest\.launch\.selectedCount/)).toBeNull();
  });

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
    expect(screen.queryByText('security.invest.launch.autoSessionNote')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'security.invest.launch.safetyTitle' }));
    expect(await screen.findByText('security.invest.launch.autoSessionNote')).toBeTruthy();

    fireEvent.click(submitButton());
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledTimes(1));
    expect(createChatSession).not.toHaveBeenCalled();

    const [request, key] = vi.mocked(createSecurityScan).mock.calls[0];
    expect(key).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);
    expect(request).toEqual({
      createSession: true, sessionTitle: expect.stringContaining('Check SSH exposure'),
      objective: 'Check SSH exposure',
      scope: undefined,
      targetAgentIds: ['h1', 'h2'],
    });

    await act(async () => {
      resolveCreate(response(scan));
    });

    await waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/security/scans/42'));
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(finishSecurityScan).not.toHaveBeenCalled();
    expect(onOpenChat).not.toHaveBeenCalled();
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
    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledTimes(1));
    expect(createSecurityScan).toHaveBeenCalledTimes(2);
    expect(createChatSession).not.toHaveBeenCalled();
    const firstKey = vi.mocked(createSecurityScan).mock.calls[0][1];
    const secondKey = vi.mocked(createSecurityScan).mock.calls[1][1];
    expect(firstKey).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);
    expect(secondKey).toBe(firstKey);
  });

  it('creates a dedicated session without asking for an existing one', async () => {
    const onOpenChat = vi.fn();
    const launchedScan = { ...scan, id: 43, aiSessionId: 'sess-new' };
    vi.mocked(createSecurityScan).mockResolvedValueOnce(response(launchedScan));
    vi.mocked(startSecurityScan).mockResolvedValueOnce(response({ ...launchedScan, status: 'RUNNING' }));

    mountDialog({ onOpenChat });
    expect(screen.queryByRole('combobox', { name: 'security.scan.session' })).toBeNull();
    await chooseTargets();

    fireEvent.click(submitButton());
    fireEvent.click(submitButton());

    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledTimes(1));
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledTimes(1);
    expect(vi.mocked(createSecurityScan).mock.calls[0][0]).not.toHaveProperty('aiSessionId');

    expect(startSecurityScan).toHaveBeenCalledWith(43);
    await waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/security/scans/43'));
  });

  it('clears approval for a separate scan request in the same open dialog', async () => {
    const api = await vi.importActual<typeof import('../../api/security')>('../../api/security');
    vi.mocked(createSecurityScan).mockImplementation(api.createSecurityScan);
    vi.mocked(getSecurityScanBySubmission).mockRejectedValueOnce(new Error('Offline'));
    const posts: InternalAxiosRequestConfig[] = [];
    request.defaults.adapter = async config => {
      posts.push(config);
      if (posts.length === 1) throw new Error('Response lost');
      return { data: response(scan), status: 200, statusText: 'OK', headers: {}, config };
    };
    mountDialog();
    await chooseTargets();
    fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
    fireEvent.click(submitButton());
    await screen.findByText(launchCopy['zh-CN'].unknown);
    const firstKey = posts[0].headers.get('Idempotency-Key');
    expect(firstKey).toMatch(/^[\w.:-]{16,128}$/);
    expect(JSON.parse(posts[0].data).autoApprove).toEqual({ mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'] });
    expect(getSecurityScanBySubmission).toHaveBeenCalledExactlyOnceWith(firstKey);

    fireEvent.click(screen.getByRole('button', { name: '另起一次新请求' }));
    expect(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }).getAttribute('aria-checked')).toBe('false');
    expect(posts).toHaveLength(1);
    fireEvent.click(submitButton());
    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42));
    expect(posts).toHaveLength(2);
    expect(posts[1].headers.get('Idempotency-Key')).toMatch(/^[\w.:-]{16,128}$/);
    expect(posts[1].headers.get('Idempotency-Key')).not.toBe(firstKey);
    const second = JSON.parse(posts[1].data);
    expect(second).toMatchObject({ objective: 'Check SSH exposure', targetAgentIds: ['h1', 'h2'] });
    expect(second).not.toHaveProperty('autoApprove');
  });

  it('retains an unknown page submission across remounts until a deliberate new request', async () => {
    vi.mocked(createSecurityScan).mockRejectedValueOnce(new Error('offline'));
    vi.mocked(getSecurityScanBySubmission).mockRejectedValue(new Error('offline'));
    const first = mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());
    await screen.findByText(launchCopy['zh-CN'].unknown);
    const key = vi.mocked(createSecurityScan).mock.calls[0][1];
    first.unmount();
    mountDialog();
    expect(screen.queryByTestId('security-launch-submit')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /recheckStatus/ }));
    await waitFor(() => expect(getSecurityScanBySubmission).toHaveBeenNthCalledWith(2, key));
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(startSecurityScan).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByText('另起一次新请求'));
    await chooseTargets();
    fireEvent.click(submitButton());
    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledOnce());
    expect(vi.mocked(createSecurityScan).mock.calls[1][1]).not.toBe(key);
  });

  it.each([undefined, null, 'false', 1])('never starts a current receipt with canStart=%j', async canStart => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce(response({ ...scan, launchState: 'NOT_STARTED', canStart }) as never);
    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());
    await screen.findByTestId('security-launch-recovery');
    expect(createSecurityScan).toHaveBeenCalledOnce();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('only re-reads the admitted investigation after an unknown start outcome', async () => {
    const unknown: SecurityScan = { ...scan, launchState: 'UNKNOWN', canStart: false };
    vi.mocked(startSecurityScan).mockResolvedValueOnce(response(unknown));
    vi.mocked(getSecurityScan).mockResolvedValue(response(unknown));
    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());

    const recovery = await screen.findByTestId('security-launch-recovery');
    expect(within(recovery).getByText(/security\.invest\.launch\.recovery\.unknownTitle/)).toBeTruthy();
    expect(screen.queryByTestId('security-recovery-start')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /recheckStatus/ }));
    await waitFor(() => expect(getSecurityScan).toHaveBeenCalledWith(42));
    expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42);
    expect(createSecurityScan).toHaveBeenCalledTimes(1);
  });

  it('recovers a page submission by its generated key without starting the recovered scan', async () => {
    vi.mocked(createSecurityScan).mockResolvedValueOnce({ code: 503, message: 'Unavailable', data: null } as never);
    vi.mocked(getSecurityScanBySubmission).mockResolvedValueOnce(response({
      ...scan, launchState: 'NOT_STARTED', canStart: true,
    }));
    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());
    expect(await screen.findByTestId('security-launch-recovery')).toBeTruthy();
    const key = vi.mocked(createSecurityScan).mock.calls[0][1];
    expect(getSecurityScanBySubmission).toHaveBeenCalledExactlyOnceWith(key);
    expect(screen.queryByTestId('security-recovery-start')).toBeNull();
    expect(screen.queryByTestId('security-launch-submit')).toBeNull();
    expect(startSecurityScan).not.toHaveBeenCalled();
    expect(createSecurityScan).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByTestId('security-recovery-open-detail'));
    expect(screen.getByTestId('location').textContent).toBe('/security/scans/42');
  });

  it('does not start or offer retry for an admitted record from a different actor', async () => {
    vi.mocked(createSecurityScan).mockResolvedValue(response({ ...scan, actorUserId: 99, canStart: true }));
    vi.mocked(getSecurityScanBySubmission).mockResolvedValueOnce(response({ ...scan, actorUserId: 99 }));
    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());
    expect(await screen.findByText(launchCopy['zh-CN'].unknown)).toBeTruthy();
    expect(screen.queryByTestId('security-recovery-open-detail')).toBeNull();
    expect(screen.queryByTestId('security-recovery-start')).toBeNull();
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('does not start an admitted record if the session changed during admission', async () => {
    let release!: (value: ApiResponse<SecurityScan>) => void;
    vi.mocked(createSecurityScan).mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
    mountDialog();
    await chooseTargets();
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledOnce());
    await act(async () => {
      clearSession();
      release(response(scan));
    });
    expect(startSecurityScan).not.toHaveBeenCalled();
  });

  it('allows the verified actor to explicitly start a pending investigation', async () => {
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scan, canStart: true, launchState: 'NOT_STARTED' }));
    mountInvestigation();
    fireEvent.click(await screen.findByTestId('security-scan-start-btn'));
    fireEvent.click(await screen.findByText('security.invest.detail.startConfirmOk'));
    await waitFor(() => expect(startSecurityScan).toHaveBeenCalledExactlyOnceWith(42));
  });

  it('only archives on explicit confirmation by the actor', async () => {
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scan, canStop: false }));
    mountInvestigation();
    fireEvent.click(await screen.findByText('security.invest.detail.moreActions'));
    fireEvent.click(await screen.findByText('security.invest.detail.archiveCompleted'));
    expect(finishSecurityScan).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByText('common.confirm'));
    await waitFor(() => expect(finishSecurityScan).toHaveBeenCalledExactlyOnceWith(42, 'COMPLETED'));
  });

  it('requires confirmation to stop a scan and shows the remaining host tasks', async () => {
    const running: SecurityScan = { ...scanDetail, status: 'RUNNING', canStop: true };
    vi.mocked(getSecurityScan).mockResolvedValue(response(running));
    vi.mocked(stopSecurityScan).mockResolvedValue(response({ ...running, inFlightTasks: 2 }));
    mountInvestigation();
    fireEvent.click(await screen.findByTestId('security-scan-stop-btn'));
    expect(stopSecurityScan).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByText('security.invest.detail.stopConfirmOk'));
    await waitFor(() => expect(stopSecurityScan).toHaveBeenCalledExactlyOnceWith(42));
    expect(await screen.findByText(/security\.invest\.detail\.inFlightWarning/)).toBeTruthy();
    expect(finishSecurityScan).not.toHaveBeenCalled();
  });

  it.each([
    [404, 'SCAN_NOT_FOUND'],
    [403, 'SCAN_ACTOR_MISMATCH'],
    [409, 'SCAN_ALREADY_FINISHED'],
  ])('keeps the scan state when stop returns %s', async (code, message) => {
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scanDetail, status: 'RUNNING', canStop: true }));
    vi.mocked(stopSecurityScan).mockResolvedValue({ code, message, data: null } as never);
    mountInvestigation();
    fireEvent.click(await screen.findByTestId('security-scan-stop-btn'));
    fireEvent.click(await screen.findByText('security.invest.detail.stopConfirmOk'));
    expect(await screen.findByText(message)).toBeTruthy();
    expect(screen.getByTestId('security-scan-stop-btn')).toBeTruthy();
  });

  it('discards approval choices on cancel and sends opt-in only with the new investigation', async () => {
    const onClose = vi.fn();
    const first = mountDialog({ onClose });
    const toggle = screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' });
    expect(toggle.getAttribute('aria-checked')).toBe('false');
    expect(screen.queryByText('workspace.autoApprove.modeServer')).toBeNull();
    fireEvent.click(toggle);
    await waitFor(() => expect(toggle.getAttribute('aria-checked')).toBe('true'));
    expect(screen.getByText('workspace.autoApprove.modeServer')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'security.scan.cancel' }));
    expect(onClose).toHaveBeenCalledOnce();
    first.unmount();
    expect(createChatSession).not.toHaveBeenCalled();
    expect(createSecurityScan).not.toHaveBeenCalled();
    expect(window.localStorage.getItem(autoApproveStorageKey(1))).toBeNull();
    mountDialog();
    await chooseTargets();
    const fresh = screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' });
    expect(fresh.getAttribute('aria-checked')).toBe('false');
    fireEvent.click(fresh);
    fireEvent.click(submitButton());
    await waitFor(() => expect(createSecurityScan).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      autoApprove: { mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'] },
    }), expect.any(String)));
    expect(getAutoApprovePolicy).not.toHaveBeenCalled();
    expect(saveAutoApprovePolicy).not.toHaveBeenCalled();
  });

  it('opens the same auto-approve settings from the investigation detail header', async () => {
    mountInvestigation();
    fireEvent.click(await screen.findByTestId('security-scan-auto-approve'));
    expect(await screen.findByRole('switch', { name: 'workspace.autoApprove.toggle' })).toBeTruthy();
    expect(getAutoApprovePolicy).toHaveBeenCalledWith('sess-1');
  });

  it('shows pending command approvals inline and confirms them from the investigation page', async () => {
    const waiting: SecurityScan = {
      ...scanDetail,
      status: 'WAITING',
      waiting: { kind: 'RISK_CONFIRMATION' },
      canStop: true,
    };
    const approval: SessionApproval = {
      id: 'task-approval-1',
      name: 'Inspect SSH authentication configuration',
      riskLevel: 'HIGH',
      approvalStatus: 'pending',
      createdAt: '2026-11-22T01:02:00',
      sessionId: 'sess-1',
      expiresAt: '2026-11-22T01:12:00',
      canConfirm: true,
    };
    vi.mocked(getSecurityScan).mockResolvedValue(response(waiting));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([approval]));
    vi.mocked(approveExecution).mockResolvedValue(response({ suspended: true, resumedRunId: 'run-resumed' }));

    // Flush both the scan read and the approval read keyed by the hydrated session.
    await act(async () => { mountInvestigation(); });
    expect(getSessionApprovals).toHaveBeenCalledWith('sess-1', true);
    expect(screen.getByText(approval.name)).toBeTruthy();
    expect(approveExecution).not.toHaveBeenCalled();
    expect(screen.getByTestId('security-scan-auto-approve')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /components\.approval\.confirmExecute/ }));

    await waitFor(() => expect(approveExecution).toHaveBeenCalledWith('task-approval-1'));
    expect(confirmAutoApproval).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByText('Inspect SSH authentication configuration')).toBeNull());
    expect(approveExecution).toHaveBeenCalledTimes(1);
  });

  it.each([99, null])('keeps shared scan data readable without personal actions for actor %s', async actorUserId => {
    window.localStorage.setItem(autoApproveStorageKey(1), JSON.stringify({
      enabled: true, levels: ['HIGH'], mode: 'frontend',
    }));
    const waiting: SecurityScan = {
      ...scanDetail,
      status: 'WAITING',
      waiting: { kind: 'RISK_CONFIRMATION' },
      actorUserId,
      canStart: true,
      canStop: false,
    };
    vi.mocked(getSecurityScan).mockResolvedValue(response(waiting));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([{
      id: 'private', sessionId: 'sess-1', name: 'Private approval', approvalStatus: 'pending',
      riskLevel: 'HIGH', canConfirm: true,
    }]));

    mountInvestigation();
    expect(await screen.findByText('security.invest.progress.RISK_CONFIRMATION')).toBeTruthy();
    expect(await screen.findByText(highFinding.title)).toBeTruthy();
    expect(screen.getByRole('link', { name: 'scheduled.occurrence.title' }).getAttribute('href'))
      .toBe('/ai/inspection?tab=schedules&history=5&scanId=42');
    expect(screen.queryByTestId('security-scan-start-btn')).toBeNull();
    expect(screen.queryByTestId('security-scan-auto-approve')).toBeNull();
    expect(screen.queryByText('security.invest.detail.handleWaitingCta')).toBeNull();
    fireEvent.click(screen.getByText('security.invest.detail.moreActions'));
    expect(await screen.findByText('security.invest.copyLink')).toBeTruthy();
    expect(screen.queryByText('security.invest.detail.archiveCompleted')).toBeNull();
    expect(screen.queryByText('security.invest.detail.archiveCancelled')).toBeNull();
    expect(getSessionApprovals).not.toHaveBeenCalled();
    expect(getAutoApprovePolicy).not.toHaveBeenCalled();
    expect(approveExecution).not.toHaveBeenCalled();
  });

  it('does not let another actor stop a running scan even if it is stoppable', async () => {
    vi.mocked(getSecurityScan).mockResolvedValue(response({
      ...scanDetail, actorUserId: 2, status: 'RUNNING', canStop: true,
    }));
    mountInvestigation();
    expect(await screen.findByText('security.invest.detail.aiSummary')).toBeTruthy();
    expect(screen.queryByTestId('security-scan-stop-btn')).toBeNull();
    expect(getSessionApprovals).not.toHaveBeenCalled();
  });

  it('never auto-approves a stale pending command after the investigation is terminal', async () => {
    vi.mocked(getAutoApprovePolicy).mockResolvedValue(response({ mode: 'FRONTEND', levels: ['HIGH'], version: 4 }));
    window.localStorage.setItem(autoApproveStorageKey(1), JSON.stringify({
      enabled: true,
      levels: ['HIGH'],
      mode: 'frontend',
    }));
    const approval: SessionApproval = {
      id: 'task-stale-1',
      name: 'Stale command after cancellation',
      riskLevel: 'HIGH',
      approvalStatus: 'pending',
      sessionId: 'sess-1',
      canConfirm: true,
    };
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scanDetail, status: 'CANCELLED' }));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([approval]));

    mountInvestigation();
    await waitFor(() => expect(getSessionApprovals).toHaveBeenCalled());
    expect(approveExecution).not.toHaveBeenCalled();
    expect(confirmAutoApproval).not.toHaveBeenCalled();
    expect(screen.queryByText('Stale command after cancellation')).toBeNull();
  });

  it('keeps security verification approvals actionable after the investigation ends', async () => {
    const approval: SessionApproval = {
      id: 'task-security-1',
      name: '[Security VERIFY] finding 25 v1',
      riskLevel: 'HIGH',
      approvalStatus: 'pending',
      sessionId: 'sess-1',
      canConfirm: true,
      source: 'security_script',
    };
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scanDetail, status: 'COMPLETED' }));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([approval]));

    mountInvestigation();
    expect(await screen.findByText('[Security VERIFY] finding 25 v1')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /components\.approval\.confirmExecute/ }));
    await waitFor(() => expect(approveExecution).toHaveBeenCalledWith('task-security-1'));
  });

  it('offers manual approval for a follow-up command created after completion', async () => {
    vi.mocked(getSecurityScan).mockResolvedValue(response({ ...scanDetail, status: 'COMPLETED',
      finishedAt: '2026-12-03T08:00:00' }));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([{
      id: 'follow-up', name: 'Follow-up approval', riskLevel: 'MEDIUM', approvalStatus: 'pending',
      sessionId: 'sess-1', canConfirm: true, createdAt: '2026-12-03T08:01:00',
    }]));
    mountInvestigation();
    expect(await screen.findByText('Follow-up approval')).toBeTruthy();
    expect(approveExecution).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: /components\.approval\.confirmExecute/ }));
    await waitFor(() => expect(approveExecution).toHaveBeenCalledWith('follow-up'));
  });

  it('auto-approves matching investigation commands on the detail page like chat', async () => {
    vi.mocked(getAutoApprovePolicy).mockResolvedValue(response({ mode: 'FRONTEND', levels: ['HIGH'], version: 5 }));
    const waiting: SecurityScan = {
      ...scanDetail,
      status: 'WAITING',
      waiting: { kind: 'RISK_CONFIRMATION' },
    };
    const approval: SessionApproval = {
      id: 'task-auto-1',
      name: 'Inspect SSH authentication configuration',
      riskLevel: 'HIGH',
      approvalStatus: 'pending',
      sessionId: 'sess-1',
      canConfirm: true,
    };
    let pending = true;
    vi.mocked(getSecurityScan).mockResolvedValue(response(waiting));
    vi.mocked(getSessionApprovals).mockImplementation(async () => response(pending ? [approval] : []));
    vi.mocked(confirmAutoApproval).mockImplementation(async () => {
      pending = false;
      return response(undefined);
    });

    mountInvestigation();
    expect(await screen.findByTestId('security-scan-auto-approve')).toBeTruthy();
    await waitFor(() => expect(confirmAutoApproval).toHaveBeenCalledExactlyOnceWith('sess-1', 'task-auto-1', 5));
    expect(approveExecution).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByText('Inspect SSH authentication configuration')).toBeNull());
  });

  it('does not auto-approve from a stale local policy before the server policy loads', async () => {
    window.localStorage.setItem(autoApproveStorageKey(1), JSON.stringify({
      enabled: true,
      levels: ['HIGH'],
      mode: 'frontend',
    }));
    let resolvePolicy!: (value: Awaited<ReturnType<typeof getAutoApprovePolicy>>) => void;
    vi.mocked(getAutoApprovePolicy).mockImplementationOnce(() =>
      new Promise<Awaited<ReturnType<typeof getAutoApprovePolicy>>>(resolve => {
        resolvePolicy = resolve;
      }));
    const waiting: SecurityScan = {
      ...scanDetail,
      status: 'WAITING',
      waiting: { kind: 'RISK_CONFIRMATION' },
    };
    const approval: SessionApproval = {
      id: 'task-stale-policy-1',
      name: 'High risk command from a stale policy',
      riskLevel: 'HIGH',
      approvalStatus: 'pending',
      sessionId: 'sess-1',
      canConfirm: true,
    };
    vi.mocked(getSecurityScan).mockResolvedValue(response(waiting));
    vi.mocked(getSessionApprovals).mockResolvedValue(response([approval]));

    mountInvestigation();
    expect(await screen.findByText('High risk command from a stale policy')).toBeTruthy();
    expect(approveExecution).not.toHaveBeenCalled();
    expect(confirmAutoApproval).not.toHaveBeenCalled();

    await act(async () => {
      resolvePolicy(response({ mode: 'BACKEND', levels: ['HIGH'], version: 8 }));
      await Promise.resolve();
    });

    expect(approveExecution).not.toHaveBeenCalled();
    expect(confirmAutoApproval).not.toHaveBeenCalled();
    expect(screen.getByText('High risk command from a stale policy')).toBeTruthy();
  });
});
