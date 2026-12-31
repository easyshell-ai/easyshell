import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, configure, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import AiInspection from './inspection';
import OpsWorkspace from './OpsWorkspace';
import OpsPlanDetail from './OpsPlanDetail';
import OpsIncidentSummary from './OpsIncidentSummary';
import OpsRules from './OpsRules';
import { ApprovalCard, ToolCallView } from './chat/components';
import { approvalRequestFromHistory } from './chat/timeline';
import OpsExperiencePanel from '../knowledge/OpsExperiencePanel';
import MonitorPage from '../monitor';
import { CleanupSettings, ProbeRetentionSettings } from '../monitor/RetentionSettings';
import {
  getOpsConfigurationSession, getOpsIncident, getOpsPlan, getOpsRepairDetail, getOpsScriptVersion, listOpsCollectors, listOpsExperiences, listOpsIncidents, listOpsPlanMonitors, listOpsPlans, listOpsRules,
  getOpsPlanSubmission, listOpsPlanHosts, revokeOpsAuthorization, rollbackOpsRule, runOpsPlan, saveOpsApprovals, saveOpsPlan, saveOpsRule, setOpsRuleLocked, switchOpsPlans, type OpsPlan, type OpsPlanInput, type OpsRule,
} from '../../api/aiOps';
import { getAiConfig, getAiReadiness, getChatRun } from '../../api/ai';
import request, { getSessionEpoch } from '../../api/request';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostDetail, getHostList } from '../../api/host';
import { getTaskDetail } from '../../api/task';
import {
  createMonitorProbe, getMonitorCleanupSettings, getMonitorPage, getMonitorProbe, getMonitorProbes, getMonitorRuns, getMonitorSeries,
  getPlanTriggers, saveMonitorCleanupSettings, saveMonitorProbeRetention, setPlanWake, setSubscriptionEnabled, type MonitorRow, type RuleView,
} from '../../api/monitor';
import { changePlanCondition, detachSubscription, getPlanImpact, resolvePlanSource, retirePlan, previewPlanRemoval, retirePlans } from '../../api/planRules';
import { planRulePath } from '../monitor/monitorLocation';
import { matchesPlanSave } from './opsPlanSave';
import { opsProbeWakeup } from './opsProbeWakeup';
import LegacyOpsPlan from '../../router/LegacyOpsPlan';

vi.mock('../../api/aiOps', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/aiOps')>(),
  getOpsPlanSubmission: vi.fn(), listOpsPlanHosts: vi.fn(), saveOpsApprovals: vi.fn(), switchOpsPlans: vi.fn(),
  getOpsConfigurationSession: vi.fn(), getOpsIncident: vi.fn(), getOpsPlan: vi.fn(), getOpsRepairDetail: vi.fn(), getOpsScriptVersion: vi.fn(), listOpsExperiences: vi.fn(),
  listOpsCollectors: vi.fn(), listOpsIncidents: vi.fn(), listOpsPlanMonitors: vi.fn(), listOpsPlans: vi.fn(), listOpsRules: vi.fn(),
  revokeOpsAuthorization: vi.fn(), rollbackOpsRule: vi.fn(), runOpsPlan: vi.fn(), saveOpsPlan: vi.fn(), saveOpsRule: vi.fn(), setOpsRuleLocked: vi.fn(),
}));
vi.mock('../../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/ai')>(),
  getAiConfig: vi.fn(), getAiReadiness: vi.fn(), getChatRun: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostDetail: vi.fn(), getHostList: vi.fn() }));
vi.mock('../../api/task', () => ({ getTaskDetail: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterDetail: vi.fn(), getClusterList: vi.fn() }));
vi.mock('../../api/monitor', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/monitor')>(),
  createMonitorProbe: vi.fn(), getMonitorCleanupSettings: vi.fn(), getMonitorProbes: vi.fn(), saveMonitorCleanupSettings: vi.fn(),
  saveMonitorProbeRetention: vi.fn(), getMonitorRuns: vi.fn(), getMonitorSeries: vi.fn(), getMonitorPage: vi.fn(), getMonitorProbe: vi.fn(),
  getPlanTriggers: vi.fn(), setPlanWake: vi.fn(), setSubscriptionEnabled: vi.fn(),
}));
vi.mock('../../api/planRules', () => ({
  changePlanCondition: vi.fn(), detachSubscription: vi.fn(), getPlanImpact: vi.fn(),
  resolvePlanSource: vi.fn(), retirePlan: vi.fn(), previewPlanRemoval: vi.fn(), retirePlans: vi.fn(),
}));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
vi.mock('../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', groups: [{ provider: 'gateway', models: [{ provider: 'gateway', model: 'ops-v2', label: 'Ops model' }] }],
}) }));
vi.mock('../../contexts/themeContext', () => ({ useTheme: () => ({ isDark: false }) }));
vi.mock('../../contexts/verifiedSession', () => ({ useVerifiedSession: () => ({ epoch: getSessionEpoch(), userId: 7 }) }));
vi.mock('../../api/auth', () => ({ getMe: async () => ({ code: 200, data: { id: 7 } }) }));
vi.mock('./reports', () => ({ default: () => <div>Legacy reports</div> }));
vi.mock('./scheduled', () => ({ default: () => <div>Legacy schedules</div> }));
vi.mock('react-i18next', async importOriginal => ({
  ...await importOriginal<typeof import('react-i18next')>(),
  useTranslation: () => ({ t: (key: string, options?: { name?: string; id?: number | string; version?: number; field?: string;
    count?: number; seconds?: number; covered?: number; expected?: number; generation?: number }) => {
    if (key === 'monitorRules.reporting') return `${key} ${options?.covered}/${options?.expected}`;
    if (key === 'approval.targetGeneration') return `${key} ${options?.generation}`;
    const value = options?.name ?? options?.version ?? options?.id ?? options?.field ?? options?.count ?? options?.seconds;
    return value == null ? key : `${key} ${value}`;
  } }),
}));

const ok = <T,>(data: T) => ({ code: 200, message: '', data });
const initialPlan: OpsPlan = {
  id: 4, version: 3, approvalRevision: 5, name: 'Web availability', objective: 'Check availability', targetType: 'cluster', targetIds: ['3'],
  probeIds: [], enabled: true, wakeEnabled: true, wakeVersion: 7, notifyCompleted: false, notifyChannels: ['inapp'], status: 'READY',
};
function monitorRow(id: number, name: string, target: string, condition: Partial<RuleView> = {}, planId = 4): MonitorRow {
  const host = condition.source === 'HOST';
  return {
    probe: {
      id, name, target, kind: host ? 'SHELL' : 'HTTP', enabled: true, managed: host, version: 13, collectionRevision: 5,
      intervalSeconds: 60, timeoutSeconds: 10, lastStatus: 'HEALTHY', lastRunAt: '2026-12-14T14:32:18',
      resultContractJson: null, targetAgentId: host ? target : null, targetGeneration: host ? 3 : null, alertState: null,
    },
    trusted: true, sampleAt: '2026-12-14T14:32:00', points: [], ruleCount: 1, planCount: 1, firing: false,
    shellAllowed: !host, canRun: !host, canAddRule: !host, canEdit: !host, canRetire: !host,
    rules: [{
      id: null, version: 2, name, legacyRuleId: null, legacyProbeId: id, source: 'NETWORK',
      metric: host ? 'value' : 'status_code', comparator: 'GTE', threshold: 500,
      consecutive: 1, recoveryConsecutive: 1, enabled: true, firing: false, recovering: false, eligible: true, canEdit: false,
      subscriptions: [{ id: null, version: 1, planId, destination: `PLAN:${planId}`, enabled: true, eligible: true, canEdit: false }],
      ...condition,
    }],
  };
}

function project(...items: MonitorRow[]) {
  vi.mocked(getPlanTriggers).mockImplementation(async id => ok({ plan: { ...initialPlan, id }, items }));
}

function monitorPage(...items: MonitorRow[]) {
  vi.mocked(getMonitorPage).mockResolvedValue(ok({
    page: 1, size: 100, total: items.length, items, plans: [initialPlan],
    summary: { total: items.length, enabled: items.length, healthy: items.length, failing: 0, alerting: 0 },
  }));
}

function sharedSource() {
  const source = monitorRow(21, 'Site response', 'https://example.test', {
    id: 42, version: 5, legacyProbeId: undefined, name: 'HTTP 500', canEdit: true, source: 'TRIGGER',
    lastFiredAt: '2026-12-14T14:32:18', consecutive: 2, recoveryConsecutive: 3,
    subscriptions: [
      { id: 80, version: 3, planId: 18, destination: 'PLAN:18', enabled: true, eligible: true, canEdit: true },
      { id: 81, version: 8, planId: 19, destination: 'PLAN:19', enabled: false, eligible: false,
        reason: 'SUBSCRIPTION_DISABLED', canEdit: true, incidentId: 16 },
    ],
  });
  source.rules.push({ ...source.rules[0], id: 43, name: 'Only another plan', subscriptions: [source.rules[0].subscriptions[0]] });
  source.ruleCount = 2;
  source.planCount = 2;
  return source;
}

function openShared(source = sharedSource(), overrides: Partial<OpsPlan> = {}) {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, id: 19, targetType: null, targetIds: [], ...overrides }));
  project(source);
  const params = new URLSearchParams('tab=rules&triggerId=42&q=HTTP&plansPage=3&redirect=//elsewhere.test');
  const path = planRulePath(params, 19, 21, source.rules[0], source.rules[0].subscriptions[1]);
  return render(<MemoryRouter initialEntries={[path]}><PlanRoutes /></MemoryRouter>);
}
const rule: OpsRule = {
  id: 3, name: 'Disk usage', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 75, enabled: true,
  version: 2, locked: false, intervalSeconds: 60, timeoutSeconds: 10, instances: [],
  changes: [{
    version: 1, action: 'CREATE', sourceSessionId: 'setup/a', reason: 'Initial measurement',
    definition: { name: 'Disk usage', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 70, enabled: true, intervalSeconds: 60, timeoutSeconds: 10 },
  }],
};

let compact = false;
beforeAll(() => {
  configure({ asyncUtilTimeout: 4_000 });
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({ matches: compact && query === '(max-width: 991px)',
      addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

beforeEach(() => {
  project();
  vi.mocked(listOpsPlans).mockResolvedValue(ok([initialPlan]));
  vi.mocked(listOpsPlanHosts).mockResolvedValue(ok([]));
  vi.mocked(listOpsRules).mockResolvedValue(ok([]));
  vi.mocked(listOpsPlanMonitors).mockResolvedValue(ok([]));
  vi.mocked(listOpsCollectors).mockResolvedValue(ok([
    { id: 'DISK_ROOT_PERCENT', unit: '%' }, { id: 'LOAD_AVERAGE_1M', unit: 'load' },
    { id: 'SWAP_USED_PERCENT', unit: '%' }, { id: 'DISK_ROOT_AVAILABLE_GIB', unit: 'GiB' },
    { id: 'DOCKER_BUILD_CACHE_RECLAIMABLE_GIB', unit: 'GiB' },
  ]));
  vi.mocked(getAiConfig).mockResolvedValue(ok({ channels: { slack: { enabled: true }, telegram: { enabled: false } } }) as never);
  vi.mocked(getAiReadiness).mockResolvedValue(ok({ aiEnabled: true, chatReady: true }) as never);
  vi.mocked(getHostList).mockResolvedValue(ok([{ id: 'host-outside', hostname: 'Not in scope' }]) as never);
  vi.mocked(getClusterList).mockResolvedValue(ok([{ id: 3, name: 'Production', ruleSummary: {} }]) as never);
  vi.mocked(getClusterDetail).mockResolvedValue(ok({ id: 3, agents: [{ id: 'host-1', hostname: 'Production web host' }] }) as never);
  monitorPage(monitorRow(8, 'Public page', 'https://example.test'), monitorRow(9, 'Shell probe', 'host', { source: 'HOST' }));
});

afterEach(() => {
  compact = false;
  cleanup();
  sessionStorage.clear();
  vi.resetAllMocks();
});

async function choose(label: string, option: string | RegExp) {
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: label }));
  fireEvent.click(await screen.findByText(option, { selector: '.ant-select-item-option-content' }));
}

function PlanRoutes() {
  return <Routes>
    <Route path="/" element={<OpsWorkspace />} />
    <Route path="/ai/ops" element={<OpsWorkspace />} />
    <Route path="/ai/ops/plans/:planId" element={<OpsPlanDetail />} />
    <Route path="/ai/inspection" element={<AiInspection />} />
    <Route path="/ai/inspection/plans/:planId" element={<LegacyOpsPlan />} />
    <Route path="/ai/chat" element={<SetupChatRoute />} />
    <Route path="/monitor" element={<MonitorPage />} />
  </Routes>;
}

function SetupChatRoute() {
  const { search } = useLocation();
  return <h1>{new URLSearchParams(search).get('session')}</h1>;
}

it('keeps the result of an unsuccessful repair in chat even after plan deletion', () => {
  render(<MemoryRouter><OpsIncidentSummary inChat planDeleted incident={{
    id: 26, planId: 34, sessionId: 'chat', status: 'FIRING', investigationStatus: 'COMPLETED', repairStatus: 'NOT_VERIFIED',
    startedAt: '2026-12-31T02:17:00Z', observedAt: '2026-12-31T02:47:00Z', value: 93, unit: '%',
    comparator: 'GTE', threshold: 90,
  }} /></MemoryRouter>);
  expect(screen.getByText('aiOps.status.NOT_VERIFIED')).toBeTruthy();
  expect(screen.getByText(/aiOps.status.COMPLETED/)).toBeTruthy();
  expect(screen.getByText('aiOps.status.FIRING')).toBeTruthy();
  expect(screen.getAllByRole('link').map(a => a.getAttribute('href'))).toEqual(['/ai/ops?tab=operations&incident=26']);
});

it.each([['review-26', 'RUNNING'], ['review-26', 'NO_REPORT'], [null, 'COMPLETED']] as const)(
  'shows follow-up progress separately from the unresolved fault: %s / %s', (sessionId, followUpStatus) => {
  render(<MemoryRouter><OpsIncidentSummary incident={{
    id: 26, planId: 34, sessionId, sessionDeleted: !sessionId, status: 'FIRING', investigationStatus: 'COMPLETED',
    followUpStatus, repairStatus: 'NOT_VERIFIED',
    startedAt: '2026-12-31T02:17:00Z', observedAt: '2026-12-31T03:12:00Z', value: 94, unit: '%',
    comparator: 'GTE', threshold: 90,
  }} /></MemoryRouter>);
  expect(screen.getByRole('heading').textContent).toContain('#26');
  expect(screen.getByText('aiOps.planView.followUp').nextElementSibling?.textContent)
    .toBe(`aiOps.status.${followUpStatus}`);
  expect(screen.getByText('aiOps.status.FIRING')).toBeTruthy();
  expect(screen.getByText('aiOps.status.NOT_VERIFIED')).toBeTruthy();
  expect(screen.queryByText('aiOps.planView.sessionDeleted') !== null).toBe(!sessionId);
  expect(screen.queryByRole('link', { name: 'aiOps.sourceSession' })?.getAttribute('href'))
    .toBe(sessionId ? '/ai/chat?session=review-26' : undefined);
});

it.each(['investigation/26', null])('separates the alarm, investigation and verification and links only a surviving chat: %s', async sessionId => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, latestIncident: {
    id: 26, planId: 4, sessionId, status: 'FIRING', investigationStatus: 'COMPLETED', repairStatus: 'VERIFYING',
    startedAt: '2026-12-31T02:17:00Z', observedAt: '2026-12-31T02:23:00Z', value: 92, unit: '%',
    comparator: 'GTE', threshold: 90, verificationDeadline: '2026-12-31T02:51:01Z',
  } }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  const link = await screen.findByRole('link', { name: 'aiOps.planView.latestIncident #26' });
  expect(link.getAttribute('href')).toContain('incident=26');
  const record = within(link.closest('section')!);
  expect(record.getByText('aiOps.status.FIRING')).toBeTruthy();
  expect(record.getByText(/aiOps.status.COMPLETED/)).toBeTruthy();
  expect(record.getByText('aiOps.status.VERIFYING')).toBeTruthy();
  expect(record.getByText('92%')).toBeTruthy();
  const open = record.queryByRole('link', { name: 'aiOps.sourceSession' });
  if (sessionId) {
    fireEvent.click(open!);
    expect(await screen.findByRole('heading', { name: sessionId })).toBeTruthy();
  } else expect(open).toBeNull();
});

it('filters cluster members across pages without counting retired rules or hosts outside the plan', async () => {
  const members = Array.from({ length: 7 }, (_, i) => ({
    id: `h${i}`, hostname: `database-${i}`, ip: `192.0.2.${i}`, status: 1, connected: i !== 0,
  }));
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, version: 8, firingIncidents: 3, autoApproveLevels: [] }));
  vi.mocked(listOpsPlanHosts).mockResolvedValue(ok(members.map(host => host.id)));
  project(monitorRow(7, 'Database disk', 'h6', { source: 'HOST', legacyRuleId: rule.id }));
  vi.mocked(getHostList).mockResolvedValue(ok([...members, { id: 'external', hostname: 'outside' }]) as never);
  vi.mocked(listOpsRules).mockResolvedValue(ok([{ ...rule, activeInstanceCount: 1, instances: [
    { agentId: 'h6', status: 'ACTIVE', probeId: 7 }, { agentId: 'h1', status: 'RETIRED', probeId: 8 },
  ] }, { ...rule, id: 8, deleted: true }]));
  vi.mocked(saveOpsApprovals).mockResolvedValue(ok({ version: 8, approvalRevision: 6, levels: ['LOW', 'MEDIUM'] }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  const query = await screen.findByLabelText('security.invest.findings.hostFilterPlaceholder');
  await screen.findByText('database-1');
  expect(screen.getByText('cluster.stats.onlineHosts').parentElement?.textContent).toContain('6');
  expect(screen.getByText('aiOps.activeRules').parentElement?.textContent).toContain('1 / 1');
  expect(screen.getByRole('link', { name: /aiOps\.openIncidents/ }).getAttribute('href'))
    .toBe('/ai/ops?tab=operations&planId=4&eventStatus=FIRING');
  expect(screen.getByText('database-1').closest('tr')?.lastElementChild?.textContent).toBe('0');
  for (const term of ['192.0.2.6', 'DATABASE-6', 'h6']) {
    fireEvent.change(query, { target: { value: term } });
    const match = screen.getByRole('link', { name: 'database-6' });
    expect(match.getAttribute('href')).toBe('/host/h6');
    expect(match.closest('tr')?.lastElementChild?.textContent).toBe('1');
  }
  fireEvent.change(query, { target: { value: 'outside' } });
  expect(screen.getByText('host.noMatchingRecords')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.autoApprove.title' }));
  fireEvent.click(await screen.findByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  await waitFor(() => expect(saveOpsApprovals).toHaveBeenCalledExactlyOnceWith(4, {
    version: 8, approvalRevision: 5, levels: ['LOW', 'MEDIUM'], incidentScriptLevels: ['LOW', 'MEDIUM'],
  }));
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('shows scope, objective and triggers once and loads the configuration only when opened', async () => {
  const configuration = { sessionId: 'setup/4', runId: 'setup-run', status: 'COMPLETED' };
  const plan = { ...initialPlan, probeIds: [8, 999], configuration, networkProbes: [{ probeId: 8, agentId: 'host-1' }] };
  const toolNarration = 'I will inspect the setup.';
  vi.mocked(getOpsPlan).mockResolvedValue(ok(plan));
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({
    planId: plan.id, planName: plan.name, planDeleted: false, configuration,
  }));
  vi.mocked(getChatRun).mockResolvedValue(ok({ ...configuration,
    content: `${toolNarration}Checks were configured from the availability objective.`,
    presentationEvents: [{ type: 'TOOL_CALL', replyTextOffset: toolNarration.length }],
  }) as never);
  vi.mocked(getHostList).mockResolvedValue(ok([{ id: 'host-1', hostname: 'API origin' }]) as never);
  vi.mocked(getClusterList).mockResolvedValue(ok([{ id: 3, name: 'Production', agentCount: 2 }]) as never);
  project(monitorRow(8, 'Public page', 'https://example.test', { comparator: 'NE', threshold: 200 }));
  vi.mocked(listOpsRules).mockResolvedValue(ok([{ ...rule, agentId: 'host-1' }]));

  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  const planLink = await screen.findByRole('link', { name: 'Web availability' });
  expect(planLink.getAttribute('href')).toBe('/ai/ops/plans/4');
  fireEvent.click(planLink);
  expect(await screen.findByText(initialPlan.objective)).toBeTruthy();
  expect(screen.queryByText('aiOps.planView.overview')).toBeNull();
  expect(screen.getByRole('heading', { name: /aiOps\.planView\.wakeRules/ })).toBeTruthy();
  expect(getChatRun).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('link', { name: 'aiOps.planView.aiSummary' }));
  expect(await screen.findByText('Checks were configured from the availability objective.')).toBeTruthy();
  expect(getChatRun).toHaveBeenCalledWith('setup-run');
  expect(screen.getByText('aiOps.initializationSession')).toBeTruthy();
  expect(screen.queryByText(toolNarration)).toBeNull();
  expect(screen.getByRole('link', { name: 'Production' }).getAttribute('href')).toBe('/cluster/3');
  expect(screen.getByRole('link', { name: 'Public page' }).getAttribute('href')).toBe('/monitor?probeId=8&returnPlan=4&section=rules');
  expect(screen.getByText('aiOps.referenceUnavailable')).toBeTruthy();
  expect(screen.queryByText(/host-1|999/)).toBeNull();

  expect(screen.getByText(/aiOps\.httpStatus ≠ 200/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Public page' }));
  expect((await screen.findByRole('link', { name: 'API origin' })).getAttribute('href')).toBe('/host/host-1');
  fireEvent.click(await screen.findByRole('button', { name: /Disk usage/ }));
  expect(screen.queryByText('aiOps.initializationSession')).toBeNull();
  expect(screen.getAllByRole('link', { name: 'API origin' }).every(link => link.getAttribute('href') === '/host/host-1')).toBe(true);
  fireEvent.click(screen.getByRole('link', { name: 'aiOps.planView.aiSummary' }));
  fireEvent.click(await screen.findByText('aiOps.initializationSession'));
  expect(await screen.findByRole('heading', { name: 'setup/4' })).toBeTruthy();
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('drills from plan 19 into rule 6 and probe 21, preserves history and returns to the exact rule and page', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, id: 19, targetType: 'agent', targetIds: ['host-1'] }));
  vi.mocked(getHostList).mockResolvedValue(ok([{ id: 'host-1', hostname: 'Docker host' }]) as never);
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, id: 6, activeInstanceCount: 1, agentId: 'host-1', instances: [{ probeId: 21, agentId: 'host-1', status: 'ACTIVE' }],
    changes: [{ ...rule.changes[0], version: 2, action: 'ENABLE' },
      { ...rule.changes[0], definition: { ...rule.changes[0].definition!, enabled: false } }],
  }]));
  const diskProbe = {
    id: 21, name: 'Actual disk monitor', kind: 'SHELL', target: 'host-1', targetAgentId: 'host-1',
    version: 2, enabled: true, intervalSeconds: 60, timeoutSeconds: 10, scriptContent: 'printf "42\\n"',
    resultContractJson: '{"metrics":[{"key":"value","unit":"%"}]}',
  };
  project(monitorRow(21, diskProbe.name, diskProbe.target, { source: 'HOST', legacyRuleId: 6 }, 19));
  vi.mocked(getMonitorProbe).mockResolvedValue(ok(diskProbe) as never);
  vi.mocked(getHostDetail).mockResolvedValue(ok({ id: 'host-1', hostname: 'Docker host' }) as never);
  vi.mocked(getMonitorPage).mockRejectedValue(new Error('No summary'));
  vi.mocked(getMonitorSeries).mockResolvedValue(ok([]));
  vi.mocked(getMonitorRuns).mockResolvedValue(ok([]));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/19?plansPage=2']}><PlanRoutes /></MemoryRouter>);
  expect((await screen.findByRole('link', { name: 'Docker host' })).getAttribute('href')).toBe('/host/host-1');
  const watch = await screen.findByRole('button', { name: /Disk usage/ });
  fireEvent.click(watch);
  const history = (await screen.findByText(/aiOps\.history/)).closest('details')!;
  fireEvent.click(within(history).getByText(/aiOps\.history/));
  expect(within(history).getByText('aiOps.planView.ruleHistoryHelp')).toBeTruthy();
  expect(within(history).getAllByText(/^aiOps\.ruleAction\.(CREATE|ENABLE)$/).map(label => label.textContent))
    .toEqual(['aiOps.ruleAction.CREATE', 'aiOps.ruleAction.ENABLE']);
  const monitor = await screen.findByRole('link', { name: 'Actual disk monitor' });
  expect(monitor.getAttribute('href')).toBe('/monitor?probeId=21&returnPlan=19&section=rules&plansPage=2&rule=6');
  expect(getMonitorProbes).not.toHaveBeenCalled();
  expect(getMonitorProbe).not.toHaveBeenCalled();
  expect(screen.queryByText('printf "42\\n"')).toBeNull();
  fireEvent.click(monitor);
  const drawer = (await screen.findByText('monitor.configuration', { selector: 'h3' })).closest<HTMLElement>('.es-detail-content')!;
  expect(within(drawer).getByText('printf "42\\n"')).toBeTruthy();
  expect(getMonitorProbe).toHaveBeenCalledExactlyOnceWith(21);
  expect((await within(drawer).findByRole('link', { name: 'Docker host' })).getAttribute('href')).toBe('/host/host-1');
  const back = within(drawer).getByRole('link', { name: 'aiOps.openPlan' });
  expect(back.getAttribute('href')).toBe('/ai/ops/plans/19?section=rules&plansPage=2&rule=6');
  fireEvent.click(back);
  expect(await screen.findByRole('link', { name: 'Actual disk monitor' })).toBeTruthy();
});

it('shows the firing condition and its measured value separately from paused plan wake-up', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, wakeEnabled: false }));
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, instances: [{ probeId: 21, agentId: 'host-1', status: 'ACTIVE' }],
  }]));
  const disk = monitorRow(21, rule.name, 'host-1', {
    source: 'HOST', legacyRuleId: rule.id, firing: true, comparator: 'GT', threshold: rule.threshold,
    subscriptions: [{ id: null, version: 2, planId: 4, destination: 'PLAN:4', enabled: true, eligible: false,
      canEdit: false, reason: 'WAKE_PAUSED', incidentId: 16 },
    { id: null, version: 2, destination: 'NOTIFY:inapp', enabled: true, eligible: true, canEdit: false }],
  });
  disk.points = [{ metricKey: 'value', value: 89, unit: '%', recordedAt: disk.sampleAt! }];
  vi.mocked(getPlanTriggers).mockResolvedValue(ok({ plan: { ...initialPlan, wakeEnabled: false }, items: [disk] }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4?section=rules&rule=3']}><PlanRoutes /></MemoryRouter>);
  const trigger = (await screen.findByRole('button', { name: rule.name })).closest('tr')!;
  expect(await within(trigger).findByText('monitor.summary.alerting')).toBeTruthy();
  expect(within(trigger).queryByText('aiOps.status.INACTIVE')).toBeNull();
  const sample = within((await screen.findByText('89%')).closest('dl')!);
  expect(sample.getByText('monitorRules.wakePaused')).toBeTruthy();
  expect(sample.getByText('scheduled.channel.inapp').closest('dd')?.textContent).toContain('aiOps.status.ACTIVE');
  expect(sample.getByRole('link', { name: 'aiOps.incidentTitle 16' })).toBeTruthy();
  expect(sample.queryByText('monitor.status.HEALTHY')).toBeNull();
  fireEvent.click(within(trigger.closest<HTMLElement>('.ops-trigger-table')!).getByText('listTools.filters'));
  await choose('monitor.alertFiring', 'monitor.summary.alerting');
  await choose('aiOps.statusLabel', 'aiOps.status.INACTIVE');
  expect(screen.getByRole('button', { name: rule.name })).toBeTruthy();
  await choose('aiOps.statusLabel', 'aiOps.status.ACTIVE');
  expect(screen.queryByRole('button', { name: rule.name })).toBeNull();
});

it('keeps a confirmed host alarm visible when a second instance has a different version', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, instances: [{ probeId: 21, agentId: 'a', status: 'ACTIVE' }, { probeId: 22, agentId: 'b', status: 'ACTIVE' }],
  }]));
  project(monitorRow(21, 'Current disk', 'a', { source: 'HOST', legacyRuleId: rule.id, firing: true }),
    monitorRow(22, 'Old disk', 'b', { source: 'HOST', legacyRuleId: rule.id, version: 1, firing: true }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4?section=rules&rule=3']}><PlanRoutes /></MemoryRouter>);
  const title = await screen.findByRole('button', { name: rule.name });
  const current = (await screen.findByRole('link', { name: 'Current disk' })).closest('li')!;
  expect(within(title.closest('tr')!).getByText('monitor.summary.alerting')).toBeTruthy();
  expect(within(current).getByText('monitor.summary.alerting')).toBeTruthy();
  expect(within(current).getByText('aiOps.status.ACTIVE')).toBeTruthy();
  const other = within(current.nextElementSibling as HTMLElement);
  expect(other.getByText('aiOps.monitoringUnconfirmed')).toBeTruthy();
  expect(other.queryByText('monitor.summary.alerting')).toBeNull();
});

it('does not claim eligibility across mismatched wake snapshots or substitute response time for HTTP status', async () => {
  const source = sharedSource();
  source.points = [{ metricKey: 'response_ms', value: 60, recordedAt: source.sampleAt! }];
  source.ruleReadings = [{ metricKey: 'status_code', value: 503, recordedAt: '2026-12-14T14:31:00' }];
  source.rules[0].subscriptions[1] = { ...source.rules[0].subscriptions[1], eligible: true, enabled: true, reason: undefined };
  openShared(source, { wakeEnabled: false, wakeVersion: 8 });
  const sample = within((await screen.findByText('503')).closest('dl')!);
  expect(sample.getByText('monitorRules.trusted: 12-14 14:32:00')).toBeTruthy();
  expect(sample.queryByText('monitor.lastRun: 12-14 14:32:00')).toBeNull();
  expect(sample.getByText('aiOps.monitoringUnconfirmed')).toBeTruthy();
  expect(sample.queryByText('aiOps.status.ACTIVE')).toBeNull();
  expect(sample.queryByText('60 ms')).toBeNull();
});

it('opens the precise shared subscription on narrow screens and restores only whitelisted monitor filters', async () => {
  compact = true;
  vi.mocked(setSubscriptionEnabled).mockResolvedValue(ok(undefined));
  openShared();
  const title = await screen.findByRole('button', { name: 'HTTP 500' });
  expect(title.getAttribute('aria-expanded')).toBe('true');
  const row = within(title.closest('tr')!);
  expect(row.getByText('aiOps.httpStatus ≥ 500 × 2')).toBeTruthy();
  expect(screen.getByText('monitorRules.subscriptionPaused').closest('dd')?.previousElementSibling?.textContent).toBe('opsControls.wake');
  expect(row.getByText('aiOps.investigateOnly')).toBeTruthy();
  expect(screen.getByText('aiOps.planView.subscriptionScope')).toBeTruthy();
  expect(screen.queryByText('aiOps.executionHost')).toBeNull();
  expect(row.getByText(/2026-12-14 14:32:18/)).toBeTruthy();
  expect(screen.queryByText('Only another plan')).toBeNull();
  expect(screen.getByText('aiOps.activeRules').parentElement?.textContent).toContain('0 / 1');
  expect(screen.getByRole('link', { name: 'Site response' }).getAttribute('href'))
    .toBe('/monitor?triggerId=42&subscriptionId=81&returnPlan=19&section=rules&plansPage=3');
  const back = new URL(screen.getByRole<HTMLAnchorElement>('link', { name: 'monitor.title' }).href);
  expect(Object.fromEntries(back.searchParams)).toMatchObject({
    q: 'HTTP', tab: 'rules', triggerId: '42', focusProbe: '21', focusSubscription: '81', plansPage: '3',
  });
  expect(back.searchParams.has('redirect')).toBe(false);
  expect(getPlanTriggers).toHaveBeenCalledExactlyOnceWith(19);
  expect(getMonitorPage).not.toHaveBeenCalled();
  expect(getMonitorProbes).not.toHaveBeenCalled();
  expect(listOpsRules).not.toHaveBeenCalled();
  expect(listOpsPlanMonitors).not.toHaveBeenCalled();
  fireEvent.click(row.getByRole('switch', { name: /HTTP 500/ }));
  await waitFor(() => expect(setSubscriptionEnabled).toHaveBeenCalledExactlyOnceWith(81, 8, true));
});

it('scopes a shared condition edit to the selected plan and follows the replacement trigger', async () => {
  const source = sharedSource();
  openShared(source);
  fireEvent.click(await screen.findByRole('button', { name: 'planRules.edit' }));
  const dialog = within(await screen.findByRole('dialog'));
  expect(dialog.getByText('planRules.copy')).toBeTruthy();
  fireEvent.change(dialog.getByRole('spinbutton', { name: 'monitor.alertThreshold' }), { target: { value: '503' } });
  const copy = { ...source.rules[0], name: 'HTTP 503', id: 55, threshold: 503,
    subscriptions: [{ ...source.rules[0].subscriptions[1], id: 88 }] };
  project({ ...source, rules: [copy], ruleCount: 1 });
  vi.mocked(changePlanCondition).mockResolvedValue(ok(55));
  fireEvent.click(dialog.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(changePlanCondition).toHaveBeenCalledExactlyOnceWith(81, 8, {
    requestKey: expect.any(String), version: 5, probeVersion: 13, planIds: [19], notifyChannels: [],
    name: 'HTTP 500', metric: 'status_code', comparator: 'GTE', threshold: 503,
    consecutive: 2, recoveryConsecutive: 3, recoveryThreshold: undefined, enabled: true,
  }));
  await waitFor(() => expect(screen.getByRole('link', { name: 'Site response' }).getAttribute('href'))
    .toBe('/monitor?triggerId=55&subscriptionId=88&returnPlan=19&section=rules&plansPage=3'));
});

it('detaches only the selected subscription and never treats a sibling as a replacement for a stale link', async () => {
  vi.mocked(detachSubscription).mockResolvedValue(ok(undefined));
  const source = sharedSource();
  const view = openShared(source);
  fireEvent.click(await screen.findByRole('button', { name: 'planRules.detach' }));
  const confirm = (await screen.findByText('planRules.keep')).closest<HTMLElement>('.ant-popconfirm-inner-content')!;
  fireEvent.click(within(confirm).getByRole('button', { name: 'planRules.detach' }));
  await waitFor(() => expect(detachSubscription).toHaveBeenCalledExactlyOnceWith(81, 8));
  view.unmount();
  project({ ...source, rules: [{ ...source.rules[0], subscriptions: [{ ...source.rules[0].subscriptions[1], id: 99 }] }] });
  render(<MemoryRouter initialEntries={['/ai/ops/plans/19?section=rules&triggerId=42&subscriptionId=81']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('aiOps.referenceUnavailable')).toBeTruthy();
  expect(screen.getByRole('button', { name: 'HTTP 500' }).getAttribute('aria-expanded')).toBe('false');
});

async function planMenu(label: string) {
  fireEvent.click(await screen.findByRole('button', { name: /workspace.moreActions · Web availability/ }));
  fireEvent.click(await screen.findByRole('menuitem', { name: label }));
}

it('toggles wake independently and locks both controls until the plan refreshes', async () => {
  const muted = { ...initialPlan, wakeEnabled: false, wakeVersion: 8 };
  vi.mocked(listOpsPlans).mockResolvedValueOnce(ok([initialPlan])).mockResolvedValueOnce(ok([muted]))
    .mockResolvedValue(ok([{ ...muted, enabled: false }]));
  vi.mocked(setPlanWake).mockResolvedValue(ok(undefined));
  vi.mocked(switchOpsPlans).mockResolvedValue(ok([{ ...muted, enabled: false }]));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  const wake = await screen.findByRole<HTMLButtonElement>('switch', { name: /monitorRules.allowWake/ });
  fireEvent.click(wake);
  fireEvent.click(wake);
  await waitFor(() => expect(wake.getAttribute('aria-checked')).toBe('false'));
  expect(screen.queryByText('listTools.muted')).toBeNull();
  expect(setPlanWake).toHaveBeenCalledExactlyOnceWith(4, 7, false, false);
  fireEvent.click(screen.getByRole('switch', { name: /opsControls.plan/ }));
  await screen.findByText('aiOps.paused');
  expect(switchOpsPlans).toHaveBeenCalledExactlyOnceWith([muted], false);
  expect(wake.disabled).toBe(true);
  expect(screen.queryByRole('dialog')).toBeNull();
});

it('requires a matching batch preview and sends one retirement for the entire selection', async () => {
  const plans = [initialPlan, { ...initialPlan, id: 5, name: 'Second plan', enabled: false }];
  vi.mocked(listOpsPlans).mockResolvedValue(ok(plans));
  vi.mocked(previewPlanRemoval).mockResolvedValue(ok({ token: 'both', subscriptions: 2, sharedProbes: 1 }));
  vi.mocked(retirePlans).mockResolvedValue(ok(undefined));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  for (const plan of plans) fireEvent.click(await screen.findByRole('checkbox', { name: plan.name }));
  fireEvent.click(screen.getByRole('button', { name: /opsControls.remove/ }));
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('opsControls.impact');
  expect(dialog.getAllByRole('listitem')).toHaveLength(2);
  expect(retirePlans).not.toHaveBeenCalled();
  const submit = dialog.getByRole('button', { name: 'common.delete' });
  fireEvent.click(submit);
  fireEvent.click(submit);
  await waitFor(() => expect(retirePlans).toHaveBeenCalledExactlyOnceWith(plans, 'both'));
  expect(retirePlan).not.toHaveBeenCalled();
});

it.each([true, false])('switches only eligible selected plans, enabled=%s', async enabled => {
  const plans = [initialPlan, { ...initialPlan, id: 5, name: 'Other plan', enabled: false }];
  vi.mocked(listOpsPlans).mockResolvedValue(ok(plans));
  vi.mocked(switchOpsPlans).mockResolvedValue(ok(plans.map(plan => ({ ...plan, enabled }))));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  for (const plan of plans) fireEvent.click(await screen.findByRole('checkbox', { name: plan.name }));
  const pausedWake = screen.getByRole<HTMLButtonElement>('switch', { name: /monitorRules.allowWake · Other plan/ });
  expect(pausedWake.disabled).toBe(true);
  expect(pausedWake.getAttribute('aria-checked')).toBe('false');
  fireEvent.click(screen.getByRole('button', { name: enabled ? /listTools.enableBatch/ : /listTools.pauseBatch/ }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('button', { name: enabled ? 'listTools.enable' : 'listTools.pause' }));
  await waitFor(() => expect(switchOpsPlans).toHaveBeenCalledExactlyOnceWith([plans[enabled ? 1 : 0]], enabled));
  expect(setPlanWake).not.toHaveBeenCalled();
});

it('pauses alert wake-up from plan details with its own version and explicit optional rule scope', async () => {
  vi.mocked(setPlanWake).mockResolvedValue(ok(undefined));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('switch', { name: /monitorRules.allowWake/ }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('checkbox', { name: 'planRules.pauseExclusive' }));
  fireEvent.click(dialog.getByRole('button', { name: 'planRules.pauseWake' }));
  await waitFor(() => expect(setPlanWake).toHaveBeenCalledExactlyOnceWith(4, 7, false, true));
  expect(saveOpsPlan).not.toHaveBeenCalled();
});

it('requires the server impact token and defaults plan retirement to detaching only', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  vi.mocked(getPlanImpact).mockResolvedValue(ok({ token: 'exact-impact', subscriptions: 3, exclusiveRules: 2,
    exclusiveProbes: 1, sharedProbes: 4 }));
  vi.mocked(retirePlan).mockResolvedValue(ok(undefined));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  expect(getPlanImpact).not.toHaveBeenCalled();
  fireEvent.click(await screen.findByRole('button', { name: 'workspace.moreActions' }));
  fireEvent.click(await screen.findByText('common.delete'));
  const dialog = within(await screen.findByRole('dialog'));
  expect(await dialog.findByText('planRules.impact')).toBeTruthy();
  expect(getPlanImpact).toHaveBeenCalledExactlyOnceWith(4);
  expect(dialog.getByRole<HTMLInputElement>('checkbox', { name: /planRules.retireRules/ }).checked).toBe(false);
  expect(dialog.getByRole<HTMLInputElement>('checkbox', { name: /planRules.retireProbes/ }).disabled).toBe(true);
  fireEvent.click(dialog.getByRole('button', { name: 'common.delete' }));
  await waitFor(() => expect(retirePlan).toHaveBeenCalledExactlyOnceWith(4, 'exact-impact', false, false));
});

it('previews cluster heartbeat reuse and invalidates the preview after a threshold change', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  vi.mocked(resolvePlanSource).mockResolvedValue(ok({
    items: [{ probeId: 21, action: 'REUSE', triggerId: 42, sourceIntervalSeconds: 15 }],
    reused: 1, created: 0, additionalTasksPerDay: 0,
  }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'planRules.add' }));
  await choose('aiOps.targetType', 'monitorRules.CLUSTER');
  const dialog = within(screen.getByRole('dialog'));
  fireEvent.change(dialog.getByLabelText('monitor.name'), { target: { value: 'CPU overload' } });
  fireEvent.change(dialog.getByLabelText('monitorRules.window'), { target: { value: '60' } });
  const threshold = dialog.getByRole('spinbutton', { name: 'monitor.alertThreshold' });
  fireEvent.change(threshold, { target: { value: '85' } });
  fireEvent.click(dialog.getByRole('button', { name: 'planRules.preview' }));
  await dialog.findByText('planRules.summary');
  expect(dialog.getByText(/aiOps\.planView\.frequency/)).toBeTruthy();
  fireEvent.change(threshold, { target: { value: '90' } });
  fireEvent.click(dialog.getByRole('button', { name: 'planRules.preview' }));
  fireEvent.click(await dialog.findByRole('button', { name: 'common.confirm' }));
  await waitFor(() => expect(resolvePlanSource).toHaveBeenCalledTimes(3));
  const [, , input] = vi.mocked(resolvePlanSource).mock.calls[1];
  expect(input).toEqual(expect.objectContaining({
    kind: 'CLUSTER', targetType: 'cluster', targetId: '3', aggregation: 'ANY', threshold: 90, metric: 'cpu_percent',
    intervalSeconds: 60, windowSeconds: 60,
  }));
  expect(input.requestKey).not.toBe(vi.mocked(resolvePlanSource).mock.calls[0][2].requestKey);
  expect(resolvePlanSource).toHaveBeenLastCalledWith(4, 'apply', input);
  expect(getMonitorProbes).not.toHaveBeenCalled();
});

it('offers preview for a reusable collector conflict without re-submitting a private rule', async () => {
  vi.mocked(saveOpsRule).mockResolvedValue({ code: 409, message: 'MONITOR_SOURCE_REUSABLE', data: rule });
  vi.mocked(resolvePlanSource).mockResolvedValue(ok({
    items: [{ probeId: 21, action: 'REUSE', triggerId: 42 }], reused: 1, created: 0, additionalTasksPerDay: 0,
  }));
  render(<MemoryRouter><OpsRules planId={4} /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.newRule' }));
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'common.save' });
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await screen.findByText('planRules.reusable');
  fireEvent.click(screen.getByRole('button', { name: 'planRules.preview' }));
  await screen.findByText('planRules.summary');
  expect(resolvePlanSource).toHaveBeenCalledExactlyOnceWith(4, 'preview', expect.objectContaining({
    targetType: 'agent', targetId: '*', kind: 'SHELL', collector: 'DISK_ROOT_PERCENT', metric: 'value',
    threshold: 70, intervalSeconds: 60, timeoutSeconds: 10, comparator: 'GT',
  }));
  expect(saveOpsRule).toHaveBeenCalledTimes(1);
});

it.each([
  ['PROBE_PAUSED', 'monitorRules.probePaused'],
  ['LEGACY_DESTINATION', 'monitorRules.legacyDestination'],
])('previews an exact IPv6 TCP monitor without reading its raw config and explains %s', async (reason, label) => {
  const source = monitorRow(21, 'Database', '2001:db8::1');
  source.probe.kind = 'TCP';
  monitorPage(source);
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  vi.mocked(resolvePlanSource).mockResolvedValue(ok({
    items: [{ action: 'BLOCKED', reason }], reused: 0, created: 0, additionalTasksPerDay: 0,
  }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'planRules.add' }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByLabelText('planRules.probeId'), { target: { value: '21' } });
  fireEvent.click(dialog.getByRole('button', { name: 'planRules.lookup' }));
  fireEvent.change(await dialog.findByLabelText('monitor.port'), { target: { value: '5432' } });
  fireEvent.change(dialog.getByLabelText('monitor.name'), { target: { value: 'Connection failures' } });
  fireEvent.change(dialog.getByLabelText('monitor.alertThreshold'), { target: { value: '100' } });
  // Ant's exiting spinner can still prefix the accessible name in jsdom.
  const preview = dialog.getByRole<HTMLButtonElement>('button', { name: /planRules\.preview$/ });
  expect(preview.disabled).toBe(false);
  fireEvent.click(preview);
  expect(await dialog.findByText(new RegExp(label))).toBeTruthy();
  expect(dialog.getByRole<HTMLButtonElement>('button', { name: /common\.confirm$/ }).disabled).toBe(true);
  expect(getMonitorPage).toHaveBeenCalledExactlyOnceWith({ probeId: 21, page: 1, size: 1 });
  expect(resolvePlanSource).toHaveBeenCalledExactlyOnceWith(4, 'preview', expect.objectContaining({
    probeId: 21, probeVersion: 13, targetType: 'network', targetId: '[2001:db8::1]:5432', kind: 'TCP',
  }));
  expect(getMonitorProbe).not.toHaveBeenCalled();
  expect(getMonitorProbes).not.toHaveBeenCalled();
});

it('submits a website and an objective without selecting an existing monitor', async () => {
  const endpoint = 'https://example.test/health';
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({
    ...initialPlan, actorId: 7, targetType: null, targetIds: [], networkTargets: [endpoint],
    configuration: { sessionId: 'ops_config_website', status: 'PENDING' },
  }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  const address = await screen.findByRole('combobox', { name: 'aiOps.planView.networkTargets' });
  fireEvent.change(address, { target: { value: endpoint } });
  fireEvent.keyDown(address, { key: 'Enter', code: 'Enter', keyCode: 13 });
  await screen.findByText(endpoint, { selector: '.ant-select-selection-item-content, .ant-select-selection-item' });
  fireEvent.change(screen.getByRole('textbox', { name: 'aiOps.objective' }), { target: { value: 'Investigate HTTP errors' } });
  await choose('workspaceModels.formLabel', 'Ops model');
  fireEvent.click(screen.getByText('workspace.reasoningEffort.high'));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndInitialize' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    name: 'Investigate HTTP errors', targetType: null, targetIds: [], networkTargets: [endpoint], probeIds: [], objective: 'Investigate HTTP errors',
    provider: 'gateway', model: 'ops-v2', reasoningEffort: 'high', autoConfigure: true,
  }), undefined, expect.objectContaining({ key: expect.any(String) })));
  expect(await screen.findByRole('heading', { name: 'ops_config_website' })).toBeTruthy();
});

it('shows the monitored endpoint in the rules without requiring an explicit monitor selection', async () => {
  const endpoint = 'https://example.test/health';
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, targetType: null, targetIds: [], networkTargets: [endpoint],
  }));
  project(monitorRow(45, 'Website health', endpoint));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  expect((await screen.findByRole('link', { name: 'Website health' })).getAttribute('href')).toBe('/monitor?probeId=45&returnPlan=4&section=rules');
  expect(screen.getByText(/≥ 500/)).toBeTruthy();
});

it('shows configured and unconfigured network addresses in one monitoring group without duplicates', async () => {
  const address = 'https://example.test/health';
  const notConfigured = 'api.example.test:8443';
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, probeIds: [8], networkTargets: [address, notConfigured],
  }));
  project(monitorRow(8, 'Linked website check', 'https://example.test'), monitorRow(45, 'Website health', address));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=scope']}><PlanRoutes /></MemoryRouter>);
  const group = (await screen.findByRole('heading', { name: /aiOps\.planView\.wakeRules/ })).closest('section')!;
  expect((await within(group).findByRole('link', { name: 'Website health' })).getAttribute('href')).toBe('/monitor?probeId=45&returnPlan=4&section=scope');
  expect(within(group).getByRole('link', { name: 'Linked website check' }).getAttribute('href')).toBe('/monitor?probeId=8&returnPlan=4&section=scope');
  expect(within(group).getAllByRole('row').filter(row => row.querySelector('td'))).toHaveLength(3);
  expect(within(group).getAllByText(address, { exact: true })).toHaveLength(1);
  const pending = within(group).getByText(notConfigured).closest('tr')!;
  expect(within(pending).getByText('aiOps.planView.monitorNotConfigured')).toBeTruthy();
  expect(within(pending).queryByRole('link')).toBeNull();
  expect(screen.queryByRole('heading', { name: 'aiOps.planView.networkTargets' })).toBeNull();
});

it('matches subscribed and linked TCP endpoints by exact port without fetching probe configuration', async () => {
  const source = monitorRow(21, 'Database connection', 'db.example:5432', {
    id: 42, source: 'TRIGGER', metric: 'success_percent', comparator: 'LT', threshold: 100,
    subscriptions: [{ id: 81, version: 1, planId: 4, destination: 'PLAN:4', enabled: true, eligible: true, canEdit: true }],
  });
  const linked = monitorRow(22, 'Replica', '[2001:db8::1]:5432');
  source.probe.kind = linked.probe.kind = 'TCP';
  project(source, linked);
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, targetType: null, targetIds: [], networkTargets: ['db.example:5432', 'db.example:5433', '[2001:db8::1]:5432'],
  }));
  render(<MemoryRouter initialEntries={['/ai/ops/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  const database = await screen.findByRole('button', { name: 'Database connection' });
  expect(within(database.closest('tr')!).getByText('db.example:5432')).toBeTruthy();
  expect(screen.getAllByText('db.example:5432')).toHaveLength(1);
  expect(screen.getAllByText('[2001:db8::1]:5432')).toHaveLength(1);
  const missing = await screen.findByText('aiOps.planView.monitorNotConfigured');
  expect(within(missing.closest('tr')!).getByText('db.example:5433')).toBeTruthy();
  expect(listOpsPlanMonitors).not.toHaveBeenCalled();
  expect(getMonitorProbe).not.toHaveBeenCalled();
});

it('does not present a chat reply from a different run as the plan setup summary', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan,
    configuration: { sessionId: 'setup/4', runId: 'setup-run', status: 'COMPLETED' } }));
  vi.mocked(getChatRun).mockResolvedValue(ok({ sessionId: 'setup/4', runId: 'later-chat', status: 'COMPLETED',
    content: 'Unrelated reply' }) as never);
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=summary']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('aiOps.planView.noSummary')).toBeTruthy();
  expect(screen.queryByText('Unrelated reply')).toBeNull();
});

it('labels an edited plan’s cancelled setup only in its configuration history', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, enabled: false, lastError: 'AI_OPS_PLAN_CHANGED',
    configuration: { sessionId: 'setup/4', status: 'CANCELLED', error: 'AI_OPS_PLAN_CHANGED' },
  }));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('aiOps.planView.pausedTriggers')).toBeTruthy();
  expect(screen.queryByText('common.error')).toBeNull();
  expect(screen.queryByText('AI_OPS_PLAN_CHANGED')).toBeNull();
  fireEvent.click(screen.getByRole('link', { name: 'aiOps.planView.aiSummary' }));
  expect(screen.getByText('aiOps.planView.setupCancelled')).toBeTruthy();
});

it('describes the configured and default probe conditions without treating malformed settings as a rule', () => {
  expect(opsProbeWakeup({ kind: 'HTTP', configJson: null, alertJson: null })).toEqual({ metric: 'status_code', comparator: 'GTE', threshold: 400 });
  expect(opsProbeWakeup({ kind: 'HTTP', configJson: null, alertJson: '{"metric":"status_code","comparator":"eq","threshold":503}' }))
    .toEqual({ metric: 'status_code', comparator: 'EQ', threshold: 503 });
  expect(opsProbeWakeup({ kind: 'TCP', configJson: null, alertJson: null })).toEqual({ metric: 'success_percent', comparator: 'LT', threshold: 100 });
  expect(opsProbeWakeup({ kind: 'PING', configJson: null, alertJson: null })).toEqual({ metric: 'packet_loss_percent', comparator: 'GT', threshold: 0 });
  expect(opsProbeWakeup({ kind: 'PING', configJson: null, alertJson: '{"threshold":"50"}' })).toBeUndefined();
});

it('shows schedule and report tabs in the inspections module', async () => {
  render(<MemoryRouter initialEntries={['/ai/inspection']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('Legacy schedules')).toBeTruthy();
  expect(screen.queryByRole('tab', { name: 'aiOps.plans' })).toBeNull();
  fireEvent.click(screen.getByRole('tab', { name: 'scheduled.title' }));
  expect(await screen.findByText('Legacy schedules')).toBeTruthy();
  fireEvent.click(screen.getByRole('tab', { name: 'reports.title' }));
  expect(await screen.findByText('Legacy reports')).toBeTruthy();
});

it('keeps only plans and operations records in the AI operations workspace', async () => {
  vi.mocked(listOpsPlans).mockResolvedValue(ok([{ ...initialPlan, firingIncidents: 3 }]));
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: { FIRING: 3 }, page: 1 }));
  render(<MemoryRouter initialEntries={['/ai/ops']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByRole('link', { name: initialPlan.name })).toBeTruthy();
  expect(screen.getAllByRole('tab').map(tab => tab.textContent)).toEqual(['aiOps.plans', 'aiOps.incidents']);
  expect(screen.getByRole('tab', { name: 'aiOps.plans' }).getAttribute('aria-selected')).toBe('true');
  fireEvent.click(screen.getByRole('link', { name: 'aiOps.firingCount 3' }));
  await waitFor(() => expect(listOpsIncidents).toHaveBeenCalledWith(expect.objectContaining({ planId: 4, eventStatus: 'FIRING' })));
  expect(screen.getByRole('tab', { name: 'aiOps.incidents' }).getAttribute('aria-selected')).toBe('true');
});

it('checks a lost plan creation only by its page key without submitting it twice', async () => {
  const objective = 'Keep this website reachable';
  const saved = { ...initialPlan, id: 26, actorId: 7, name: objective, objective, targetType: null, targetIds: [], probeIds: [8],
    autoConfigure: false };
  vi.mocked(saveOpsPlan).mockRejectedValueOnce(new Error('Response lost'));
  vi.mocked(getOpsPlanSubmission).mockRejectedValueOnce(new Error('Offline'));
  const view = render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  await choose('aiOps.planView.networkChecks', /Public page/);
  const goal = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'aiOps.objective' });
  fireEvent.change(goal, { target: { value: objective } });
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'aiOps.saveAndOpenRules' });
  fireEvent.click(submit);
  await screen.findByText('aiOps.saveOutcomeUnknown');
  expect(submit.disabled).toBe(true);
  const submission = vi.mocked(saveOpsPlan).mock.calls[0][2];
  const key = submission && 'key' in submission ? submission.key : null;
  expect(key).toEqual(expect.any(String));
  expect(getOpsPlanSubmission).toHaveBeenCalledExactlyOnceWith(key);
  expect(goal.value).toBe(objective);
  view.unmount();
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  await screen.findByText('aiOps.saveOutcomeUnknown');
  expect(getOpsPlanSubmission).toHaveBeenCalledOnce();
  vi.mocked(getOpsPlanSubmission).mockResolvedValueOnce(ok(saved));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.checkSave' }));
  expect(getOpsPlanSubmission).toHaveBeenNthCalledWith(2, key);
  const dialog = screen.getByRole('dialog');
  expect((await within(dialog).findByRole('link', { name: objective })).getAttribute('href'))
    .toBe('/ai/ops/plans/26?section=rules');
  expect(saveOpsPlan).toHaveBeenCalledTimes(1);
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('rejects unchanged plans for single-field edits and accepts the effective saved settings', () => {
  const previous: OpsPlan = {
    ...initialPlan, probeIds: [8], networkProbes: [{ probeId: 8, agentId: 'host-1' }], networkTargets: ['db.example:5432'],
    autoConfigure: false, autoApproveLevels: ['LOW'], reasoningEffort: 'high',
  };
  const edits: Partial<OpsPlanInput>[] = [
    { enabled: false }, { autoConfigure: true }, { networkTargets: [] }, { networkTargets: ['db.example:5433'] },
    { networkProbes: [] }, { networkProbes: [{ probeId: 8, agentId: 'host-2' }] },
    { notifyCompleted: true }, { notifyChannels: [] }, { autoApproveLevels: [] }, { autoApproveLevels: ['MEDIUM'] },
  ];
  for (const edit of edits) {
    const input = { ...initialPlan, probeIds: [8], ...edit };
    expect(matchesPlanSave(previous, input, previous), JSON.stringify(edit)).toBe(false);
    expect(matchesPlanSave({ ...previous, ...edit }, input, previous), JSON.stringify(edit)).toBe(true);
  }
});

it('recognizes canonical endpoints and retained bindings only for probes still selected after a lost save', () => {
  const previous: OpsPlan = { ...initialPlan, probeIds: [8, 9], reasoningEffort: 'high',
    networkProbes: [{ probeId: 8, agentId: 'host-1' }, { probeId: 9, agentId: 'host-2' }] };
  const input: OpsPlanInput = { ...initialPlan, probeIds: [8], reasoningEffort: '',
    networkTargets: ['HTTPS://Example.test:443/Case?q=A', 'DB.example:05432', 'db.example:5432', '[2001:DB8::1]'] };
  const saved: OpsPlan = { ...initialPlan, probeIds: [8], reasoningEffort: null,
    networkProbes: [{ probeId: 8, agentId: 'host-1' }],
    networkTargets: ['https://example.test:443/Case?q=A', 'db.example:5432', '2001:db8::1'] };
  expect(matchesPlanSave(saved, input, previous)).toBe(true);
  expect(matchesPlanSave({ ...saved, networkProbes: [] }, input, previous)).toBe(false);
  expect(matchesPlanSave({ ...saved, reasoningEffort: 'high' }, input, previous)).toBe(false);
  expect(matchesPlanSave({ ...saved, networkTargets: saved.networkTargets?.map(value => value.toLowerCase()) }, input, previous)).toBe(false);
});

it('keeps a lost pause editable until a retry is confirmed by reading the updated plan', async () => {
  const original = { ...initialPlan, actorId: 7, autoConfigure: false };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([original]));
  vi.mocked(saveOpsPlan).mockRejectedValue(new Error('Response lost'));
  vi.mocked(getOpsPlan).mockResolvedValueOnce(ok(original)).mockResolvedValueOnce(ok({ ...original, enabled: false }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('common.edit');
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('switch', { name: 'monitor.enabled' }));
  const submit = await dialog.findByRole<HTMLButtonElement>('button', { name: 'aiOps.savePaused' });
  fireEvent.click(submit);
  fireEvent.click(await dialog.findByRole('button', { name: 'aiOps.checkSave' }));
  await dialog.findByText('aiOps.saveNotFound');
  expect(dialog.queryByRole('link', { name: original.name })).toBeNull();
  expect(submit.disabled).toBe(true);
  expect(saveOpsPlan).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ enabled: false }), original.id, { version: 3, approvalRevision: 5 });
  fireEvent.click(dialog.getByRole('button', { name: 'common.edit' }));
  expect(submit.disabled).toBe(false);
  fireEvent.click(submit);
  fireEvent.click(await dialog.findByRole('button', { name: 'aiOps.checkSave' }));
  expect((await dialog.findByRole('link', { name: original.name })).getAttribute('href')).toBe('/ai/ops/plans/4?section=rules');
  expect(saveOpsPlan).toHaveBeenCalledTimes(2);
  expect(getOpsPlan).toHaveBeenCalledTimes(2);
  expect(submit.disabled).toBe(true);
  fireEvent.click(dialog.getByRole('button', { name: 'common.cancel' }));
  expect(screen.queryByRole('dialog')).toBeNull();
});

it('saves a name edit while setup waits without requiring a working model or opening a new conversation', async () => {
  const waiting = { ...initialPlan, status: 'WAITING',
    configuration: { sessionId: 'ops_config_existing', status: 'WAITING' } };
  vi.mocked(getOpsPlan).mockResolvedValue(ok(waiting));
  vi.mocked(getAiReadiness).mockResolvedValue(ok({ aiEnabled: true, chatReady: false }) as never);
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...waiting, name: 'Name only' }));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.editPlan/ }));
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'Name only' } });
  const save = screen.getByRole<HTMLButtonElement>('button', { name: 'common.save' });
  expect(save.disabled).toBe(false);
  fireEvent.click(save);
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({ name: 'Name only' }), 4, { version: 3, approvalRevision: 5 }));
  expect(runOpsPlan).not.toHaveBeenCalled();
  expect(await screen.findByRole('button', { name: 'aiOps.continueSetup' })).toBeTruthy();
});

it('switches a website plan with failed AI setup to manual from the rules without starting another conversation', async () => {
  const plan = { ...initialPlan, targetType: null, targetIds: [], networkTargets: ['https://example.test'], autoConfigure: true,
    configuration: { sessionId: 'ops_config_failed', status: 'FAILED', error: 'AI_OPS_MODEL_UNAVAILABLE' } };
  vi.mocked(getOpsPlan).mockResolvedValue(ok(plan));
  vi.mocked(getAiReadiness).mockResolvedValue(ok({ aiEnabled: true, chatReady: false }) as never);
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...plan, autoConfigure: false, probeIds: [8] }));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.manualSetup' }));
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkTargets' })).toBeNull();
  await choose('aiOps.planView.networkChecks', /Public page/);
  expect(screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'aiOps.objective' }).value).toBe(plan.objective);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    autoConfigure: false, networkTargets: ['https://example.test'], probeIds: [8],
  }), 4, { version: 3, approvalRevision: 5 }));
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('explains unavailable external channels and refreshes them without losing the plan draft', async () => {
  vi.mocked(getAiConfig).mockResolvedValue(ok({ channels: { slack: { enabled: false } } }) as never);
  render(<MemoryRouter><OpsWorkspace /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  const advanced = screen.getByText('settingsDialog.advanced');
  expect(advanced.closest('details')?.open).toBe(false);
  fireEvent.click(advanced);
  await waitFor(() => expect(getAiConfig).toHaveBeenCalled());
  expect(await screen.findByRole('button', { name: 'aiOps.fieldHelp monitor.notifyChannels' })).toBeTruthy();
  expect(screen.queryByText('aiOps.noExternalChannels')).toBeNull();
  const name = screen.getByLabelText<HTMLInputElement>('aiOps.name');
  fireEvent.change(name, { target: { value: 'Availability draft' } });

  vi.mocked(getAiConfig).mockResolvedValue(ok({ channels: { slack: { enabled: true }, telegram: { enabled: false } } }) as never);
  await choose('monitor.notifyChannels', 'scheduled.channel.slack');

  expect(screen.queryByText('aiOps.noExternalChannels')).toBeNull();
  expect(screen.queryByText('scheduled.channel.telegram')).toBeNull();
  expect(name.value).toBe('Availability draft');
});

it('preserves a legacy cluster plan’s explicit probe binding and notification policy when edited', async () => {
  const legacyPlan = { ...initialPlan, probeIds: [8] };
  const savedPlan = { ...legacyPlan, networkProbes: [{ probeId: 8, agentId: 'host-1' }] };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([legacyPlan]));
  vi.mocked(saveOpsPlan).mockResolvedValue(ok(savedPlan));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(savedPlan));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('common.edit');
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'API availability' } });
  fireEvent.change(screen.getByRole('textbox', { name: 'aiOps.objective' }), { target: { value: 'Keep the API available' } });
  fireEvent.click(screen.getByText('aiOps.linkNetworkMonitors'));
  const binding = await screen.findByRole('combobox', { name: 'aiOps.bindingHost Public page · https://example.test' });
  fireEvent.mouseDown(binding);
  const inScope = await screen.findByText('Production web host', { selector: '.ant-select-item-option-content' });
  expect(screen.queryByText('Not in scope', { selector: '.ant-select-item-option-content' })).toBeNull();
  fireEvent.click(inScope);
  await choose('monitor.notifyChannels', 'scheduled.channel.slack');
  fireEvent.click(screen.getByRole('switch', { name: 'aiOps.notifyCompleted' }));
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith({
    name: 'API availability', objective: 'Keep the API available', targetType: 'cluster', targetIds: ['3'],
    probeIds: [8], networkProbes: [{ probeId: 8, agentId: 'host-1' }], enabled: true, notifyCompleted: true, notifyChannels: ['inapp', 'slack'],
  }, 4, { version: 3, approvalRevision: 5 }));
});

it('links a monitor for manual network-only plans and locates a missing selection', async () => {
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...initialPlan, actorId: 7, autoConfigure: false, targetType: null, targetIds: [], probeIds: [8] }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  fireEvent.change(screen.getByRole('textbox', { name: 'aiOps.objective' }), { target: { value: 'Check the public page' } });
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  await waitFor(() => expect(screen.queryByRole('combobox', { name: 'aiOps.hosts' })).toBeNull());
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkTargets' })).toBeNull();
  expect(await screen.findByRole('button', { name: 'monitor.create' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  expect(await screen.findByText('aiOps.networkMonitorRequired')).toBeTruthy();
  expect(saveOpsPlan).not.toHaveBeenCalled();
  await choose('aiOps.planView.networkChecks', /Public page/);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    targetType: null, targetIds: [], probeIds: [8], autoConfigure: false,
  }), undefined, expect.objectContaining({ key: expect.any(String) })));
  expect(vi.mocked(saveOpsPlan).mock.calls[0][0].networkProbes).toBeUndefined();
});

it('creates and selects a network monitor inside the manual plan without losing the goal', async () => {
  vi.mocked(createMonitorProbe).mockResolvedValue(ok({
    id: 19, name: 'New health check', kind: 'HTTP', target: 'https://example.test/health', enabled: true,
  }) as never);
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...initialPlan, actorId: 7 }));
  render(<MemoryRouter><OpsWorkspace /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(await screen.findByRole('radio', { name: 'aiOps.manualSetup' }));
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  const createMonitor = await screen.findByRole('button', { name: 'monitor.create' });
  const objective = screen.getByRole('textbox', { name: 'aiOps.objective' }) as HTMLTextAreaElement;
  fireEvent.change(objective, { target: { value: 'Keep the website reachable' } });
  fireEvent.click(createMonitor);
  const monitorName = await screen.findByLabelText('monitor.name', { selector: '#monitorProbe_name' });
  const editor = monitorName.closest<HTMLElement>('[role=dialog]')!;
  fireEvent.change(monitorName, { target: { value: 'New health check' } });
  fireEvent.change(within(editor).getByRole('combobox', { name: 'monitor.target' }),
    { target: { value: 'https://example.test/health' } });
  fireEvent.click(within(editor).getByRole('button', { name: 'OK' }));
  expect(await screen.findByText('New health check · https://example.test/health', {
    selector: '.ant-select-selection-item-content',
  })).toBeTruthy();
  expect(objective.value).toBe('Keep the website reachable');
  expect(createMonitorProbe).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ kind: 'HTTP' }));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    objective: 'Keep the website reachable', probeIds: [19], autoConfigure: false,
  }), undefined, expect.objectContaining({ key: expect.any(String) })));
});

it('opens manual setup from the plans link once and keeps ordinary creation on AI setup', async () => {
  render(<MemoryRouter initialEntries={['/ai/ops?create=manual']}><PlanRoutes /></MemoryRouter>);
  const setup = await screen.findByRole<HTMLInputElement>('radio', { name: 'aiOps.manualSetup' });
  expect(setup.checked).toBe(true);
  expect(saveOpsPlan).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.newPlan/ }));
  expect((await screen.findByRole<HTMLInputElement>('radio', { name: 'aiOps.aiSetup' })).checked).toBe(true);
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('creates a manual plan, opens its rules, and only starts AI setup when explicitly requested', async () => {
  const saved = { ...initialPlan, actorId: 7, name: 'Manual watch', autoConfigure: false };
  vi.mocked(saveOpsPlan).mockResolvedValue(ok(saved));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(saved));
  vi.mocked(runOpsPlan).mockResolvedValue(ok({ sessionId: 'ops_config_requested', status: 'PENDING' }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  fireEvent.change(screen.getByRole('textbox', { name: 'aiOps.objective' }), { target: { value: 'Manual watch' } });
  await choose('aiOps.targetType', 'aiOps.clusters');
  await choose('aiOps.clusters', 'aiOps.ruleCluster Production');
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkTargets' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkChecks' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    autoConfigure: false, enabled: true, probeIds: [], targetType: 'cluster', targetIds: ['3'],
  }), undefined, expect.objectContaining({ key: expect.any(String) })));
  expect(await screen.findByRole('button', { name: 'aiOps.newRule' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'aiOps.linkNetworkMonitors' })).toBeNull();
  const setup = screen.getByRole<HTMLButtonElement>('button', { name: /aiOps\.aiSetup/ });
  await waitFor(() => expect(setup.disabled).toBe(false));
  expect(runOpsPlan).not.toHaveBeenCalled();
  fireEvent.click(setup);
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(saved.id, saved.version);
  expect(await screen.findByRole('heading', { name: 'ops_config_requested' })).toBeTruthy();
});

it('blocks AI setup before saving when no model is ready and still allows manual host plans', async () => {
  vi.mocked(getAiReadiness).mockResolvedValue(ok({ aiEnabled: true, chatReady: false }) as never);
  render(<MemoryRouter><OpsWorkspace /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  expect(await screen.findByText('workspace.aiNotConfiguredTitle')).toBeTruthy();
  expect(screen.getByRole('button', { name: 'workspace.aiOpenSettings' })).toBeTruthy();
  expect((screen.getByRole('button', { name: 'aiOps.saveAndInitialize' }) as HTMLButtonElement).disabled).toBe(true);
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkTargets' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkChecks' })).toBeNull();
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  expect((await screen.findByRole('button', { name: 'aiOps.saveAndOpenRules' }) as HTMLButtonElement).disabled).toBe(false);
  expect(saveOpsPlan).not.toHaveBeenCalled();
});

it('restores the original scope and binding without reverting the edited name', async () => {
  const mapped = { ...initialPlan, probeIds: [8], networkTargets: ['https://example.test'],
    networkProbes: [{ probeId: 8, agentId: 'host-1' }] };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([mapped]));
  vi.mocked(saveOpsPlan).mockResolvedValue(ok(mapped));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(mapped));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('common.edit');
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  const name = screen.getByLabelText('aiOps.name') as HTMLInputElement;
  fireEvent.change(name, { target: { value: 'New name for the same plan' } });
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  expect(name.value).toBe('New name for the same plan');
  await choose('aiOps.targetType', 'aiOps.clusters');
  await screen.findByRole('combobox', { name: 'aiOps.clusters' });
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    name: 'New name for the same plan', targetType: 'cluster', targetIds: ['3'],
    networkTargets: ['https://example.test'], probeIds: [8],
  }), 4, { version: 3, approvalRevision: 5 }));
  expect(vi.mocked(saveOpsPlan).mock.calls[0][0].networkProbes).toBeUndefined();
});

it('only reads the original session for an uncertain start even when a later read reports cancellation', async () => {
  const configuration = { sessionId: 'uncertain-start', status: 'UNKNOWN' };
  const plan = { ...initialPlan, status: 'UNKNOWN', autoConfigure: false, configuration };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([plan]));
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({
    planId: plan.id, planName: plan.name, planDeleted: false, configuration: { ...configuration, status: 'CANCELLED' },
  }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('aiOps.initializationSession');
  expect(await screen.findByRole('heading', { name: configuration.sessionId })).toBeTruthy();
  expect(getOpsConfigurationSession).toHaveBeenCalledExactlyOnceWith(configuration.sessionId);
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('opens the existing configuration but never claims a different tab’s start after a lost receipt', async () => {
  const original = { ...initialPlan, status: 'WAITING',
    configuration: { sessionId: 'ops_config_original', status: 'WAITING' } };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([original]));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(original));
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({
    planId: original.id, planName: original.name, planDeleted: false, configuration: original.configuration,
    approvals: { version: 3, approvalRevision: 5, levels: [] },
  }));
  const first = render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('aiOps.continueSetup');
  expect(await screen.findByRole('heading', { name: 'ops_config_original' })).toBeTruthy();
  expect(getOpsConfigurationSession).toHaveBeenCalledExactlyOnceWith('ops_config_original');
  expect(runOpsPlan).not.toHaveBeenCalled();
  first.unmount();

  vi.mocked(listOpsPlans).mockResolvedValue(ok([initialPlan]));
  vi.mocked(runOpsPlan).mockRejectedValueOnce(new Error('Response lost'));
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan,
    configuration: { sessionId: 'ops_config_accepted', status: 'RUNNING' } }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  await planMenu('aiOps.aiSetup');
  expect(await screen.findByText('aiOps.setupRequestUnknown')).toBeTruthy();
  expect(screen.queryByRole('heading', { name: 'ops_config_accepted' })).toBeNull();
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(4, 3);
});

it('returns from a plan to the same page of the list', async () => {
  const plans = Array.from({ length: 13 }, (_, index) => ({
    ...initialPlan, id: index + 1, name: `Watch ${index + 1}`,
  }));
  vi.mocked(listOpsPlans).mockResolvedValue(ok(plans));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(plans[12]));
  render(<MemoryRouter initialEntries={['/ai/inspection?plansPage=2']}><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('link', { name: 'Watch 13' }));
  await screen.findByRole('heading', { name: /Watch 13/ });
  const back = await screen.findByRole('link', { name: 'aiOps.plans' });
  expect(back.getAttribute('href')).toBe('/ai/ops?plansPage=2');
  fireEvent.click(back);
  expect(await screen.findByRole('link', { name: 'Watch 13' })).toBeTruthy();
  expect(screen.queryByRole('link', { name: /^Watch 1$/ })).toBeNull();
});

it('does not treat a saved plan with no current instances as a working trigger', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok(initialPlan));
  vi.mocked(listOpsRules).mockResolvedValue(ok([{ ...rule, enabled: true, activeInstanceCount: 0 }]));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  const trigger = (await screen.findByRole('button', { name: /Disk usage/ })).closest('tr')!;
  expect(within(trigger).getByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(within(trigger).queryByText(/aiOps.activeInstances/)).toBeNull();
});

it('uses current plan trigger eligibility instead of the configured network probe switch', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, probeIds: [8], networkProbes: [{ probeId: 8, agentId: 'old-cluster-member' }],
  }));
  project(monitorRow(8, 'Public page', 'https://example.test', {
    subscriptions: [{ id: null, version: 1, destination: 'PLAN:4', planId: 4, enabled: true, eligible: false,
      canEdit: false, reason: 'OUT_OF_SCOPE' }],
  }));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByRole('link', { name: 'Public page' })).toBeTruthy();
  expect(await screen.findByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(screen.getByText('aiOps.feedback.scopeChanged')).toBeTruthy();
  expect(screen.queryByText('aiOps.status.ACTIVE')).toBeNull();
});

it.each(['TRIAL_REQUIRED', 'PENDING', 'RUNNING'] as const)('only offers a first trial when nothing is queued: %s', async status => {
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, enabled: false, activeInstanceCount: 0, collectorTrial: { status },
    instances: [{ agentId: 'host-a', probeId: 17, status: 'PAUSED' }],
  }]));
  render(<MemoryRouter><OpsRules planId={initialPlan.id} planEnabled /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /Disk usage/ }));
  const trial = await screen.findByRole('button', { name: 'aiOps.trialRun' });
  expect((trial as HTMLButtonElement).disabled).toBe(status !== 'TRIAL_REQUIRED');
});

it('replaces stale rule activity with an unknown status until the next successful read', async () => {
  let finishRetry!: (response: ReturnType<typeof ok<OpsRule[]>>) => void;
  const retry = new Promise<ReturnType<typeof ok<OpsRule[]>>>(resolve => { finishRetry = resolve; });
  vi.mocked(listOpsRules)
    .mockResolvedValueOnce(ok([{ ...rule, activeInstanceCount: 1, collectorTrial: { status: 'PASSED' } }]))
    .mockRejectedValueOnce(new Error('monitoring temporarily unavailable'))
    .mockReturnValueOnce(retry);
  render(<MemoryRouter><OpsRules planId={initialPlan.id} planEnabled /></MemoryRouter>);
  expect(await screen.findByText('aiOps.activeInstances 1')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'common.refresh' }));
  expect(await screen.findByText('aiOps.monitoringUnconfirmed')).toBeTruthy();
  expect(screen.getByText('Disk usage')).toBeTruthy();
  expect(screen.getByText('aiOps.collectorTrial.UNKNOWN')).toBeTruthy();
  expect(screen.queryByText('aiOps.activeInstances 1')).toBeNull();
  expect(screen.queryByText('aiOps.collectorTrial.PASSED')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  await waitFor(() => expect(listOpsRules).toHaveBeenCalledTimes(3));
  expect(screen.queryByText('aiOps.activeInstances 1')).toBeNull();
  expect(screen.getByText('aiOps.monitoringUnconfirmed')).toBeTruthy();
  finishRetry(ok([{ ...rule, activeInstanceCount: 2 }]));
  expect(await screen.findByText('aiOps.activeInstances 2')).toBeTruthy();
  expect(screen.queryByText('aiOps.monitoringUnconfirmed')).toBeNull();
});

it('does not describe an enabled collector switch as effective when the trial is unknown and no host is active', async () => {
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, collector: 'CUSTOM_SHELL', activeInstanceCount: 0, collectorTrial: { status: 'UNKNOWN' },
    instances: [{ agentId: 'departed-host', probeId: 17, status: 'ACTIVE' }],
  }]));
  render(<MemoryRouter><OpsRules planId={initialPlan.id} planEnabled /></MemoryRouter>);
  expect(await screen.findByText('aiOps.collectorTrial.UNKNOWN')).toBeTruthy();
  expect(screen.getByRole('switch', { name: rule.name }).getAttribute('aria-checked')).toBe('true');
  expect(screen.getByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(screen.queryByText('monitor.enabled')).toBeNull();
  expect(screen.queryByText('aiOps.monitoringActive')).toBeNull();
  expect(screen.queryByText('aiOps.activeInstances 0')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: /Disk usage/ }));
  const departed = await screen.findByRole('link', { name: 'departed-host' });
  expect(within(departed.closest('li')!).getByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(screen.queryByText(/aiOps\.status\.ACTIVE/)).toBeNull();
});

it('removes an existing explicit mapping when a plan is switched to network-only', async () => {
  const mapped = { ...initialPlan, probeIds: [8], networkProbes: [{ probeId: 8, agentId: 'host-1' }] };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([mapped]));
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...mapped, targetType: null, targetIds: [], networkProbes: [] }));
  render(<MemoryRouter><OpsWorkspace /></MemoryRouter>);
  await planMenu('common.edit');
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'Network-only watch' } });
  fireEvent.click(screen.getByText('aiOps.linkNetworkMonitors'));
  await screen.findByRole('combobox', { name: /aiOps\.bindingHost/ });
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  await waitFor(() => expect(screen.queryByRole('combobox', { name: /aiOps\.bindingHost/ })).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    name: 'Network-only watch', targetType: null, targetIds: [], probeIds: [8], networkProbes: [],
  }), 4, { version: 3, approvalRevision: 5 }));
});

it('filters incident totals across pages and keeps the selected plan, host and repair outcome', async () => {
  const scope = { planId: 4, hostId: 'host-1', repairStatus: 'FAILED' };
  const counts = { FIRING: 2, RECOVERED: 123, RETIRED: 1 };
  vi.mocked(listOpsIncidents).mockImplementation(async ({ page, eventStatus }) => ok({
    counts, page, items: [{ id: 27, planId: 4, startedAt: '2026-12-12T03:00:00',
      status: eventStatus ?? 'RECOVERED', target: eventStatus ? 'Current fault' : 'Past fault' }],
  }));
  render(<MemoryRouter initialEntries={['/ai/ops?tab=operations&planId=4&hostId=host-1&repairStatus=FAILED&eventsPage=9']}>
    <PlanRoutes />
  </MemoryRouter>);
  await screen.findByText('Past fault');
  expect(listOpsIncidents).toHaveBeenLastCalledWith(expect.objectContaining({ ...scope, page: 9 }));
  expect(screen.getByText('aiOps.allIncidents').parentElement?.textContent).toContain('126');
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.openIncidents/ }));
  await screen.findByText('Current fault');
  expect(listOpsIncidents).toHaveBeenLastCalledWith(expect.objectContaining({ ...scope, page: 1, eventStatus: 'FIRING' }));
  expect(screen.getByRole('button', { name: /aiOps\.status\.RECOVERED/ }).textContent).toContain('123');
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.openIncidents/ }));
  await screen.findByText('Past fault');
  expect(listOpsIncidents).toHaveBeenLastCalledWith(expect.objectContaining({ ...scope, page: 1, eventStatus: undefined }));
});

it('shows a subscription incident host as the observer only, without offering repair', async () => {
  const incident = {
    id: 28, planId: 4, subscriptionId: 82, hostId: 'agent-1', generation: 3,
    status: 'FIRING', startedAt: '2026-12-12T03:00:00', target: 'https://example.test',
    trigger: { probeId: 8, probeVersion: 3, runId: 41, observedAt: '2026-12-12T03:00:00',
      metric: 'status_code', value: 500, unit: 'code', comparator: 'NE', threshold: 200 },
  };
  vi.mocked(getHostList).mockResolvedValue(ok([{ id: 'agent-1', generation: 3, hostname: 'Observer' }]) as never);
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [incident], counts: { FIRING: 1 }, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok(incident));
  render(<MemoryRouter initialEntries={['/ai/ops?tab=operations']}><PlanRoutes /></MemoryRouter>);
  const row = await screen.findByRole('button', { name: /aiOps\.incidentTitle 28/ });
  expect(row.closest('tr')?.textContent).toContain('aiOps.investigateOnly');
  fireEvent.click(row);
  const drawer = within(await screen.findByRole('dialog'));
  expect((await drawer.findByRole('link', { name: 'aiOps.openTriggerProbe' })).getAttribute('href')).toBe('/monitor?probeId=8');
  expect(drawer.getByText('aiOps.investigateOnly')).toBeTruthy();
  expect(drawer.getByText('aiOps.observationLocation').nextElementSibling?.textContent).toBe('Observer');
  expect(screen.queryByText('aiOps.executionHost')).toBeNull();
  expect(getOpsRepairDetail).not.toHaveBeenCalled();
  expect(getMonitorPage).toHaveBeenCalledExactlyOnceWith({ probeId: 8, page: 1, size: 1 });
  expect(getMonitorProbes).not.toHaveBeenCalled();
});

it('shows passive incident coverage separately from bounded, masked member samples on compact screens', async () => {
  compact = true;
  const members = Array.from({ length: 6 }, (_, i) => ({
    agentId: `worker-${i}`, generation: 7, sampleId: `sample-${i}`, sampledAt: '2026-12-12T02:59:45', value: 96 - i,
    extra: 'private-heartbeat',
  }));
  members[1].agentId = `worker-1 token=private-token ${'x'.repeat(150)}private-tail`;
  const trigger = {
    probeId: 8, probeVersion: 3, runId: 41, observedAt: '2026-12-12T03:00:00',
    metric: 'cpu_percent', value: 96, unit: '%', comparator: 'GT', threshold: 90,
    passive: { aggregation: 'ANY' as const, clusterId: 3, scope: 'private-scope', expected: 10, covered: 8, members },
  };
  const incident = {
    id: 29, planId: 4, subscriptionId: 83, target: '3', status: 'FIRING', startedAt: trigger.observedAt,
    evidence: { payload: 'private-raw-data' },
    trigger, latest: { ...trigger, runId: 42, passive: { ...trigger.passive, covered: 9, members: members.slice(0, 1) } },
  };
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [incident], counts: { FIRING: 1 }, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok(incident));
  render(<MemoryRouter initialEntries={['/ai/ops?tab=operations']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('aiOps.investigateOnly')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.incidentTitle 29: aiOps\.clusterRef 3/ }));
  const drawer = within(await screen.findByRole('dialog'));
  const triggerCard = within((await drawer.findByText('aiOps.trigger')).closest('.ops-evidence') as HTMLElement);
  expect(triggerCard.getByText('monitorRules.ANY')).toBeTruthy();
  expect(triggerCard.getByText('monitorRules.reporting 8/10')).toBeTruthy();
  expect(drawer.getByText('monitorRules.reporting 9/10')).toBeTruthy();
  expect(drawer.queryByText('aiOps.observationLocation')).toBeNull();
  expect(drawer.queryByText('aiOps.executionHost')).toBeNull();
  fireEvent.click(triggerCard.getByText('planRules.hostSamples 6'));
  const sample = within(triggerCard.getByText('worker-0').closest('li')!);
  expect(sample.getByText('96%')).toBeTruthy();
  expect(sample.getByText('approval.targetGeneration 7')).toBeTruthy();
  expect(sample.getByText('planRules.sampleId sample-0')).toBeTruthy();
  expect(sample.getByText('2026-12-12 02:59:45')).toBeTruthy();
  expect(triggerCard.getByText(/worker-1 token=\*\*\*/)).toBeTruthy();
  expect(drawer.queryByText(/private-/)).toBeNull();
  expect(triggerCard.queryByText('worker-5')).toBeNull();
  fireEvent.click(triggerCard.getByRole('button', { name: 'Next Page' }));
  expect(triggerCard.getByText('worker-5')).toBeTruthy();
  expect(triggerCard.queryByText('worker-0')).toBeNull();
});

it('keeps short-lived incident evidence without linking to an unstarted investigation', async () => {
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: {}, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok({
    id: 28, planId: 4, subscriptionId: 3, sessionId: 'reserved', start: null,
    previousSessionId: 'deleted', availableSessionIds: [], status: 'RECOVERED', startedAt: '2026-12-12T03:00:00Z',
  }));
  render(<MemoryRouter initialEntries={['/ai/ops?tab=operations&incident=28']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByText('aiOps.notStarted')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'Ask AI about this incident' })).toBeNull();
  expect(screen.queryByRole('link', { name: 'aiOps.sourceSession' })).toBeNull();
  expect(screen.queryByRole('link', { name: 'aiOps.previousSession' })).toBeNull();
});

it('requests the exact available investigation session even while it is running', async () => {
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: {}, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok({
    id: 28, planId: 4, subscriptionId: 3, sessionId: 'current', status: 'FIRING', startedAt: '2026-12-12T03:00:00Z',
    previousSessionId: 'older', availableSessionIds: ['older', 'current'],
    start: { sessionId: 'current', runId: 'running', status: 'RUNNING' },
  }));
  render(<MemoryRouter initialEntries={['/ai/ops?tab=operations&incident=28']}><PlanRoutes /></MemoryRouter>);
  const link = await screen.findByRole('link', { name: 'aiOps.sourceSession' });
  expect(link.getAttribute('href')).toBe('/ai/chat?session=current');
  expect(screen.queryByRole('button', { name: 'Ask AI about this incident' })).toBeNull();
});

it('allows only shared evidence when the original investigation is private', async () => {
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: {}, page: 1 }));
  vi.mocked(getOpsIncident).mockRejectedValue(new Error('Owner only'));
  const read = vi.spyOn(request, 'get').mockResolvedValue(ok({
    ref: 'ops:28', title: 'Shared facts', status: 'RECOVERED', investigationStatus: 'INTERRUPTED', repairAttempts: [],
  }));
  const send = vi.spyOn(request, 'post');
  try {
    render(<MemoryRouter initialEntries={['/ai/ops?tab=operations&incident=28']}><PlanRoutes /></MemoryRouter>);
    expect(await screen.findByText('Shared facts')).toBeTruthy();
    expect(read).toHaveBeenCalledWith('/v1/ai/activity/records/ops%3A28', expect.anything());
    expect(screen.queryByRole('link', { name: 'aiOps.sourceSession' })).toBeNull();
    expect(send).not.toHaveBeenCalled();
    expect(getOpsRepairDetail).not.toHaveBeenCalled();
  } finally {
    read.mockRestore();
    send.mockRestore();
  }
});

it('opens the notification deep link independently of the filtered list and revokes the exact authorization', async () => {
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: {}, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok({
    id: 27, planId: 4, sessionId: 'live/id', previousSessionId: 'previous+id', status: 'RECOVERED',
    start: { sessionId: 'live/id', runId: 'run', status: 'COMPLETED' }, availableSessionIds: ['live/id', 'previous+id'],
    hostId: 'host-1', observationAgentId: 'observer-2', target: 'https://example.test',
    startedAt: '2026-12-12T03:00:00', trigger: {
      probeId: 8, probeVersion: 3, runId: 41, observedAt: '2026-12-12T03:00:00', metric: 'disk', value: 84, unit: '%', comparator: 'GT', threshold: 75,
    },
    relatedEvidence: [{ ruleId: 7, status: 'RECOVERED', latest: {
      probeId: 9, probeVersion: 2, runId: 42, observedAt: '2026-12-12T03:05:00', metric: 'cache', value: 18, unit: 'GiB', comparator: 'GT', threshold: 250,
    } }],
  }));
  vi.mocked(getOpsRepairDetail).mockResolvedValueOnce(ok({
    authorizations: [{ id: 5, status: 'ACTIVE', hostId: 'host-1', scriptVersion: 6 }],
    verification: { attemptId: 10, status: 'VERIFIED', after: { value: 66 } },
  })).mockResolvedValue(ok({ authorizations: [{ id: 5, status: 'REVOKED' }] }));
  vi.mocked(revokeOpsAuthorization).mockResolvedValue(ok(undefined));
  render(<MemoryRouter initialEntries={['/ai/inspection?tab=operations&incident=27&planId=4&hostId=host-1']}><PlanRoutes /></MemoryRouter>);
  expect((await screen.findByRole('link', { name: 'aiOps.sourceSession' })).getAttribute('href')).toBe('/ai/chat?session=live%2Fid');
  expect(screen.getByRole('link', { name: 'aiOps.previousSession' }).getAttribute('href')).toBe('/ai/chat?session=previous%2Bid');
  expect(screen.getByText('aiOps.executionHost').nextElementSibling?.textContent).toBe('host-1');
  expect(screen.getByText('aiOps.observationLocation').nextElementSibling?.textContent).toBe('observer-2');
  expect(screen.getByText('disk 84%')).toBeTruthy();
  expect(screen.getByText('aiOps.relatedRule #7')).toBeTruthy();
  expect(screen.getByText('cache 18 GiB')).toBeTruthy();
  const raw = await screen.findByText(/"value": 66/);
  expect(raw.closest('details')?.open).toBe(false);
  expect(listOpsIncidents).toHaveBeenCalledWith(expect.objectContaining({ planId: 4, hostId: 'host-1' }));
  expect(getOpsIncident).toHaveBeenCalledWith(27);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.revoke' }));
  const confirmation = await screen.findByText('aiOps.revokeConfirm');
  fireEvent.click(within(confirmation.closest('.ant-popconfirm-inner-content') as HTMLElement).getByRole('button', { name: 'aiOps.revoke' }));
  await waitFor(() => expect(revokeOpsAuthorization).toHaveBeenCalledWith(5));
  expect(await screen.findByText('aiOps.status.REVOKED')).toBeTruthy();
});

it('locks a rule and restores the selected historical version', async () => {
  const locked = { ...rule, locked: true };
  vi.mocked(listOpsRules).mockResolvedValueOnce(ok([rule])).mockResolvedValue(ok([locked]));
  vi.mocked(setOpsRuleLocked).mockResolvedValue(ok(locked));
  vi.mocked(rollbackOpsRule).mockResolvedValue(ok(locked));
  render(<MemoryRouter><OpsRules planId={4} /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /Disk usage/ }));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.lockRule' }));
  await waitFor(() => expect(setOpsRuleLocked).toHaveBeenCalledWith(4, 3, true));
  expect(await screen.findByText('aiOps.locked')).toBeTruthy();
  fireEvent.click(screen.getByText(/aiOps\.history/));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.rollbackRule' }));
  fireEvent.change(await screen.findByRole('textbox', { name: 'aiOps.changeReason' }), { target: { value: 'Restore the last known threshold' } });
  fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'aiOps.rollbackRule' }));
  await waitFor(() => expect(rollbackOpsRule).toHaveBeenCalledWith(4, 3, 1, 'Restore the last known threshold'));
});

it('lets an operator bind a cache rule with the correct unit to an existing rule', async () => {
  const cache = { ...rule, id: 5, name: 'Build cache', collector: 'DOCKER_BUILD_CACHE_RECLAIMABLE_GIB',
    threshold: 250, unit: 'GiB', changes: [] };
  vi.mocked(listOpsRules).mockResolvedValue(ok([rule, cache]));
  vi.mocked(saveOpsRule).mockResolvedValue(ok({ ...cache, relatedRuleId: 3 }));
  render(<MemoryRouter><OpsRules planId={4} /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /Build cache/ }));
  expect(await screen.findByText(/250 GiB/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'common.edit' }));
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  await choose('aiOps.relatedRule', 'Disk usage');
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsRule).toHaveBeenCalledWith(4, expect.objectContaining({
    collector: 'DOCKER_BUILD_CACHE_RECLAIMABLE_GIB', threshold: 250, relatedRuleId: 3,
  }), 5));
});

it('reopens an invalid advanced timeout and keeps an edited custom collector stopped', async () => {
  vi.mocked(listOpsCollectors).mockResolvedValue(ok([{ id: 'CUSTOM_SHELL', unit: '' }]));
  vi.mocked(saveOpsRule).mockResolvedValue(ok(rule));
  render(<MemoryRouter><OpsRules planId={4} /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.newRule' }));
  await choose('aiOps.collector', 'aiOps.collectors.CUSTOM_SHELL');
  const script = await screen.findByRole('textbox', { name: 'task.scriptContent' });
  const enabled = screen.getByRole('switch', { name: 'monitor.enabled' });
  expect(enabled.getAttribute('aria-checked')).toBe('false');
  fireEvent.click(enabled);
  fireEvent.change(script, { target: { value: 'printf 42' } });
  expect(enabled.getAttribute('aria-checked')).toBe('false');
  const advanced = screen.getByText('settingsDialog.advanced');
  fireEvent.click(advanced);
  const timeout = screen.getByLabelText('monitor.timeout');
  fireEvent.change(timeout, { target: { value: '' } });
  fireEvent.click(advanced);
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(document.activeElement).toBe(timeout));
  expect(advanced.closest('details')?.open).toBe(true);
  expect(saveOpsRule).not.toHaveBeenCalled();
  fireEvent.change(timeout, { target: { value: '8' } });
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsRule).toHaveBeenCalledExactlyOnceWith(4, expect.objectContaining({
    collector: 'CUSTOM_SHELL', enabled: false, timeoutSeconds: 8, scriptContent: 'printf 42',
  }), undefined));
});

it('creates a built-in monitoring rule without asking for a name or advanced settings', async () => {
  vi.mocked(saveOpsRule).mockResolvedValue(ok(rule));
  render(<MemoryRouter><OpsRules planId={4} /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.newRule' }));
  const advanced = screen.getByText('settingsDialog.advanced').closest('details');
  expect(advanced?.open).toBe(false);
  const save = screen.getByRole<HTMLButtonElement>('button', { name: 'common.save' });
  await waitFor(() => expect(save.disabled).toBe(false));
  fireEvent.click(save);
  await waitFor(() => expect(saveOpsRule).toHaveBeenCalledWith(4, expect.objectContaining({
    name: 'aiOps.collectors.DISK_ROOT_PERCENT > 70', collector: 'DISK_ROOT_PERCENT', threshold: 70, timeoutSeconds: 10,
  }), undefined));
});

it('limits incident actions to approval decisions and requires review for eligible persistent authorization', async () => {
  vi.mocked(getTaskDetail).mockResolvedValue(ok({
    task: { id: 'task-5' }, confirmation: { id: 'signed', status: 'pending', confirmable: true,
      targets: [{ agentId: 'host-5' }], scriptPreview: 'printf verified' },
  }) as never);
  const onApprove = vi.fn();
  const onAlwaysApprove = vi.fn();
  const onReject = vi.fn();
  const props = { onApprove, onAlwaysApprove, onReject, loading: false };
  const approval = { taskId: 'task-5', description: 'Review proposed change', canConfirm: true, status: 'pending' as const,
    sessionId: 'opaque-incident', opsSession: 'INCIDENT' as const, source: 'ai_ops', confirmationId: 'signed' };
  const view = render(<ApprovalCard {...props} approval={{ ...approval, eligible: false }} />);
  expect(screen.queryByRole('button', { name: 'aiOps.alwaysAllow' })).toBeNull();
  const actions = () => within(view.container.querySelector<HTMLElement>('.ops-chat-actions')!).getAllByRole('button')
    .map(button => button.textContent);
  expect(actions()).toEqual(['aiOps.allowOnce', 'components.approval.cancelExecute']);
  view.rerender(<ApprovalCard {...props} approval={{ ...approval, eligible: true }} />);
  expect(actions()).toEqual(['aiOps.allowOnce', 'aiOps.alwaysAllow', 'components.approval.cancelExecute']);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.alwaysAllow' }));
  expect(onApprove).not.toHaveBeenCalled();
  expect(onAlwaysApprove).not.toHaveBeenCalled();
  expect(onReject).not.toHaveBeenCalled();
  const review = screen.getByRole('dialog', { name: 'aiOps.alwaysAllow' });
  expect(await within(review).findByText('printf verified')).toBeTruthy();
  expect(within(review).getByText('host-5')).toBeTruthy();
  const confirm = within(review).getByRole<HTMLButtonElement>('button', { name: 'common.confirm' });
  await waitFor(() => expect(confirm.disabled).toBe(false));
  fireEvent.click(confirm);
  await waitFor(() => expect(onAlwaysApprove).toHaveBeenCalledWith('task-5'));
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.allowOnce/ }));
  expect(onApprove).toHaveBeenCalledWith('task-5');
});

const collectorTask = { id: 'collector-5', name: '[AI Ops recurring collection / Every 77s] Fake',
  source: 'ai_ops_collector', approvalStatus: 'pending' };
const collectorConfirmation = { id: 'signed-approval', status: 'pending', confirmable: true, expiresAt: '2099-01-01T00:00:00',
  source: collectorTask.source, submittedBy: 7, timeoutSeconds: 10, collector: { ruleName: 'Disk reading', intervalSeconds: 15 },
  scriptPreview: 'printf 5', targets: [{ agentId: 'host-5', generation: 3 }] };
const collectorRequest = { taskId: collectorTask.id, description: '[AI 运维周期采集 / Every 900s] Other',
  source: collectorTask.source, confirmationId: collectorConfirmation.id,
  sessionId: 'ops_config_a', status: 'pending' as const, canConfirm: true };

it('loads the signed collector scope independently of misleading titles and the optional script preview', async () => {
  const onApprove = vi.fn();
  vi.mocked(getTaskDetail).mockResolvedValue(ok({ task: collectorTask, confirmation: collectorConfirmation }) as never);
  render(<ApprovalCard onApprove={onApprove} onReject={vi.fn()} onAlwaysApprove={vi.fn()} loading={false}
    approval={collectorRequest} />);
  expect(screen.queryByText(collectorRequest.description)).toBeNull();
  expect(screen.queryByRole('button', { name: /aiOps\.allowOnce/ })).toBeNull();
  expect(screen.queryByRole('button', { name: /aiOps\.alwaysAllow/ })).toBeNull();
  const confirm = screen.getByRole<HTMLButtonElement>('button', { name: /aiOps\.planView\.approveCollector/ });
  expect(confirm.disabled).toBe(true);
  expect(await screen.findByText('Disk reading')).toBeTruthy();
  expect(screen.queryByText('printf 5')).toBeNull();
  expect(screen.getByText('aiOps.planView.frequency 15')).toBeTruthy();
  expect(screen.getByText(/host-5/)).toBeTruthy();
  await waitFor(() => expect(confirm.disabled).toBe(false));
  const reveal = screen.getByRole('button', { name: 'approval.col.scriptContent' });
  fireEvent.click(reveal);
  expect(screen.getByText('printf 5')).toBeTruthy();
  fireEvent.click(reveal);
  expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith('collector-5');
  fireEvent.click(confirm);
  expect(onApprove).toHaveBeenCalledWith('collector-5');
});

it.each([
  { reason: 'missing facts', proof: { collector: undefined } },
  { reason: 'text interval', proof: { collector: { ruleName: 'Disk reading', intervalSeconds: '15' } } },
  { reason: 'empty name', proof: { collector: { ruleName: ' ', intervalSeconds: 15 } } },
  { reason: 'wrong actor', proof: { submittedBy: 9 } },
  { reason: 'wrong confirmation', proof: { id: 'replacement' } },
  { reason: 'wrong source', proof: { source: 'ai_auto' } },
  { reason: 'wrong generation', proof: { targets: [{ agentId: 'host-5', generation: 0 }] } },
  { reason: 'duplicate host', proof: { targets: [...collectorConfirmation.targets, ...collectorConfirmation.targets] } },
  { reason: 'wrong task', task: { id: 'collector-6' } },
  { reason: 'wrong task source', task: { source: 'ai_auto' } },
  { reason: 'withdrawn permission', request: { canConfirm: false } },
])('keeps collector approval unavailable for $reason', async test => {
  const approve = vi.fn();
  const reject = vi.fn();
  vi.mocked(getTaskDetail).mockResolvedValue(ok({ task: { ...collectorTask, ...('task' in test && test.task) },
    confirmation: { ...collectorConfirmation, ...('proof' in test && test.proof) } }) as never);
  render(<ApprovalCard approval={{ ...collectorRequest, ...('request' in test && test.request) }}
    onApprove={approve} onReject={reject} loading={false} />);
  await screen.findByText(/task\.confirmation\.unavailable|task\.detailLoadFailed/);
  expect(screen.queryByText(/aiOps\.planView\.frequency/)).toBeNull();
  const button = screen.getByRole<HTMLButtonElement>('button', { name: /aiOps\.planView\.approveCollector/ });
  expect(button.disabled).toBe(true);
  fireEvent.click(button);
  expect(approve).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.reject' }));
  expect(reject).toHaveBeenCalledWith(collectorTask.id);
});

it('uses only history source to distinguish identical approval titles and never derives an interval', () => {
  const item = { taskId: collectorTask.id, name: collectorTask.name, state: 'SUCCESS', approvalStatus: 'approved' };
  const row = (source?: string, dispatchedTaskId?: string) => <ToolCallView toolName="collect" toolArgs="{}"
    approval={approvalRequestFromHistory({ ...item, source, dispatchedTaskId })!} />;
  const view = render(row());
  expect(screen.getByText(item.name)).toBeTruthy();
  expect(view.container.querySelector('[data-approval-task-state]')).toBeNull();
  fireEvent.click(screen.getByText(item.name));
  expect(screen.queryByText(/aiOps\.planView\.frequency/)).toBeNull();
  expect(view.container.querySelector('.workspace-approval-script-details')).toBeTruthy();
  fireEvent.click(screen.getAllByText(item.name)[0]);
  view.rerender(row('ai_auto'));
  expect(view.container.querySelector('[data-approval-task-state]')).toBeNull();
  view.rerender(row('ai_auto', 'executed'));
  expect(view.container.querySelector('[data-approval-task-state]')).toBeTruthy();
  view.rerender(row('ai_ops_collector'));
  expect(view.container.querySelector('[data-approval-task-state]')).toBeNull();
  fireEvent.click(screen.getByText(item.name));
  expect(screen.queryByText(/aiOps\.planView\.frequency/)).toBeNull();
  expect(getTaskDetail).not.toHaveBeenCalled();
});

it('saves cleanup time and keeps cleanup off for a pre-existing probe until enabled', async () => {
  vi.mocked(getMonitorCleanupSettings).mockResolvedValue(ok({ cleanupTime: '03:00:00' }));
  vi.mocked(saveMonitorCleanupSettings).mockResolvedValue(ok({ cleanupTime: '04:30' }));
  const view = render(<CleanupSettings close={vi.fn()} />);
  const time = await screen.findByLabelText('aiOps.cleanupTime') as HTMLInputElement;
  expect(time.value).toBe('03:00');
  fireEvent.change(time, { target: { value: '04:30' } });
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveMonitorCleanupSettings).toHaveBeenCalledWith('04:30'));
  vi.mocked(saveMonitorProbeRetention).mockResolvedValue(ok({ id: 8 }) as never);
  view.rerender(<ProbeRetentionSettings probe={{ id: 8, name: 'Old probe' } as never} close={vi.fn()} saved={vi.fn()} />);
  const enabled = screen.getByRole('switch', { name: 'aiOps.retentionEnabled' });
  expect(enabled.getAttribute('aria-checked')).toBe('false');
  fireEvent.click(enabled);
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveMonitorProbeRetention).toHaveBeenCalledWith(8, { retentionEnabled: true, retentionDays: 7 }));
});

it('distinguishes host, cluster, and general experience and deep-links to the original incident', async () => {
  vi.mocked(listOpsExperiences).mockResolvedValue(ok([
    { id: 1, scope: 'HOST', title: 'Local finding', verifiedHostIds: ['web-1'], incidentId: 27, scriptVersion: 6 },
    { id: 2, scope: 'CLUSTER', title: 'Cluster finding', clusterId: 3, verifiedHostIds: ['web-2'] },
    { id: 3, scope: 'GENERAL', title: 'Method for any host' },
  ]));
  vi.mocked(getOpsScriptVersion).mockResolvedValue(ok({ id: 6, interpreter: '/bin/sh', scriptPreview: 'printf verified' }));
  render(<MemoryRouter><OpsExperiencePanel /></MemoryRouter>);
  expect(await screen.findByText('Local finding')).toBeTruthy();
  expect((await screen.findByRole('link', { name: 'aiOps.incidentTitle 27' })).getAttribute('href')).toBe('/ai/ops?tab=operations&incident=27');
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.scriptVersion #6' }));
  expect(await within(screen.getByRole('dialog')).findByText('printf verified')).toBeTruthy();
  fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Close' }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.scope.CLUSTER' }));
  expect(await screen.findByText('web-2')).toBeTruthy();
  expect(screen.queryByText('Local finding')).toBeNull();
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.scope.GENERAL' }));
  expect(await screen.findByText('Method for any host')).toBeTruthy();
  expect(screen.queryByText('web-2')).toBeNull();
});
