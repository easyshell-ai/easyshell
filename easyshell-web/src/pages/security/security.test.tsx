import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import SecurityPage from './SecurityPage';
import ScanLaunchDialog from './ScanLaunchDialog';
import {
  createSecurityScan,
  disposeSecurityFinding,
  finishSecurityScan,
  getSecurityFinding,
  getSecurityFindings,
  getSecurityOverview,
  type SecurityFindingDetail,
  type SecurityFindingPage,
  type SecurityFindingSummary,
  type SecurityObservation,
  type SecurityOverview,
  type SecurityScan,
  type SecurityStateEvent,
} from '../../api/security';
import { getHostList } from '../../api/host';
import { getChatSessions } from '../../api/ai';
import type { Agent, AiChatSession, ApiResponse } from '../../types';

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
    finishSecurityScan: vi.fn(),
  };
});
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/ai', () => ({ getChatSessions: vi.fn() }));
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
  await screen.findByText('security.detail.noVerification');
}

async function chooseTargets() {
  const targetSelect = screen.getByRole('combobox', { name: 'security.scan.targets' });
  fireEvent.mouseDown(targetSelect);
  fireEvent.click(await screen.findByText('web-1 (h1)', { selector: '.ant-select-item-option-content' }));
  fireEvent.click(await screen.findByText('web-2 (h2)', { selector: '.ant-select-item-option-content' }));
  fireEvent.change(screen.getByLabelText('security.scan.objective'), {
    target: { value: 'Check SSH exposure' },
  });
  fireEvent.mouseDown(screen.getByRole('combobox', { name: 'security.scan.session' }));
  fireEvent.click(
    await screen.findByText('Investigate host · sess-1', {
      selector: '.ant-select-item-option-content',
    }),
  );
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
  vi.mocked(createSecurityScan).mockResolvedValue(response(scan));
  vi.mocked(finishSecurityScan).mockResolvedValue(response({ ...scan, status: 'COMPLETED' }));
  vi.mocked(getHostList).mockResolvedValue(response([hostOne, hostTwo]));
  vi.mocked(getChatSessions).mockResolvedValue(response([session]));
});

afterEach(() => {
  cleanup();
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

  it('shows truthful H-2/H-3 placeholders on the other tabs', async () => {
    mountPage();
    await screen.findByText('Exposed SSH root login');

    fireEvent.click(screen.getByText('security.tabs.scans'));
    expect(await screen.findByText('security.upcoming.scansTitle')).toBeTruthy();
    expect(screen.getByText('security.upcoming.scansDesc')).toBeTruthy();

    fireEvent.click(screen.getByText('security.tabs.schedules'));
    expect(await screen.findByText('security.upcoming.schedulesTitle')).toBeTruthy();
    expect(screen.getByText('security.upcoming.schedulesDesc')).toBeTruthy();
    expect(screen.queryByText('security.scan.submit')).toBeNull();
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
    expect(screen.getByText('security.detail.dispose.acceptedUntil')).toBeTruthy();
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

    fireEvent.click(submitButton());
    fireEvent.click(submitButton());
    expect(createSecurityScan).toHaveBeenCalledTimes(1);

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
    const firstKey = vi.mocked(createSecurityScan).mock.calls[0][1];
    const secondKey = vi.mocked(createSecurityScan).mock.calls[1][1];
    expect(firstKey).toMatch(/^[A-Za-z0-9._:-]{16,128}$/);
    expect(secondKey).toBe(firstKey);
  });

  it('shows the explicit create-session path instead of inventing a session id', async () => {
    const onClose = vi.fn();
    mountDialog({ sessions: [], onClose });

    expect(await screen.findByText('security.scan.noSessions')).toBeTruthy();
    expect(screen.queryByRole('combobox', { name: 'security.scan.session' })).toBeNull();
    expect((submitButton() as HTMLButtonElement).disabled).toBe(true);

    fireEvent.click(screen.getByRole('button', { name: 'security.scan.createSession' }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('location').textContent).toBe('/ai/chat');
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
