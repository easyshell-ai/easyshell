import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, configure, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import AiInspection from './inspection';
import OpsWorkspace from './OpsWorkspace';
import OpsPlanDetail from './OpsPlanDetail';
import OpsRules from './OpsRules';
import { ApprovalCard } from './chat/components';
import OpsExperiencePanel from '../knowledge/OpsExperiencePanel';
import MonitorPage from '../monitor';
import { CleanupSettings, ProbeRetentionSettings } from '../monitor/RetentionSettings';
import {
  askAboutOpsApproval, getOpsConfigurationSession, getOpsIncident, getOpsPlan, getOpsRepairDetail, getOpsScriptVersion, listOpsCollectors, listOpsExperiences, listOpsIncidents, listOpsInquiries, listOpsPlanMonitors, listOpsPlans, listOpsRules,
  listOpsPlanHosts, revokeOpsAuthorization, rollbackOpsRule, runOpsPlan, saveOpsApprovals, saveOpsPlan, saveOpsRule, setOpsRuleLocked, type OpsPlan, type OpsRule,
} from '../../api/aiOps';
import { getAiConfig, getAiReadiness, getChatRun } from '../../api/ai';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getTaskDetail } from '../../api/task';
import {
  createMonitorProbe, getMonitorCleanupSettings, getMonitorProbes, getMonitorRuns, getMonitorSeries, getMonitorSummary,
  saveMonitorCleanupSettings, saveMonitorProbeRetention,
} from '../../api/monitor';
import { opsProbeWakeup } from './opsProbeWakeup';
import LegacyOpsPlan from '../../router/LegacyOpsPlan';

vi.mock('../../api/aiOps', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/aiOps')>(),
  listOpsPlanHosts: vi.fn(), saveOpsApprovals: vi.fn(),
  askAboutOpsApproval: vi.fn(), getOpsConfigurationSession: vi.fn(), getOpsIncident: vi.fn(), getOpsPlan: vi.fn(), getOpsRepairDetail: vi.fn(), getOpsScriptVersion: vi.fn(), listOpsExperiences: vi.fn(),
  listOpsCollectors: vi.fn(), listOpsIncidents: vi.fn(), listOpsInquiries: vi.fn(), listOpsPlanMonitors: vi.fn(), listOpsPlans: vi.fn(), listOpsRules: vi.fn(),
  revokeOpsAuthorization: vi.fn(), rollbackOpsRule: vi.fn(), runOpsPlan: vi.fn(), saveOpsPlan: vi.fn(), saveOpsRule: vi.fn(), setOpsRuleLocked: vi.fn(),
}));
vi.mock('../../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/ai')>(),
  getAiConfig: vi.fn(), getAiReadiness: vi.fn(), getChatRun: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/task', () => ({ getTaskDetail: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterDetail: vi.fn(), getClusterList: vi.fn() }));
vi.mock('../../api/monitor', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/monitor')>(),
  createMonitorProbe: vi.fn(), getMonitorCleanupSettings: vi.fn(), getMonitorProbes: vi.fn(), saveMonitorCleanupSettings: vi.fn(),
  saveMonitorProbeRetention: vi.fn(), getMonitorRuns: vi.fn(), getMonitorSeries: vi.fn(), getMonitorSummary: vi.fn(),
}));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
vi.mock('../../contexts/themeContext', () => ({ useTheme: () => ({ isDark: false }) }));
vi.mock('./reports', () => ({ default: () => <div>Legacy reports</div> }));
vi.mock('./scheduled', () => ({ default: () => <div>Legacy schedules</div> }));
vi.mock('react-i18next', async importOriginal => ({
  ...await importOriginal<typeof import('react-i18next')>(),
  useTranslation: () => ({ t: (key: string, options?: { name?: string; id?: number; version?: number; field?: string; count?: number; seconds?: number }) => {
    const value = options?.name ?? options?.version ?? options?.id ?? options?.field ?? options?.count ?? options?.seconds;
    return value == null ? key : `${key} ${value}`;
  } }),
}));

const ok = <T,>(data: T) => ({ code: 200, message: '', data });
const initialPlan: OpsPlan = {
  id: 4, name: 'Web availability', objective: 'Check availability', targetType: 'cluster', targetIds: ['3'],
  probeIds: [], enabled: true, notifyCompleted: false, notifyChannels: ['inapp'], status: 'READY',
};
const rule: OpsRule = {
  id: 3, name: 'Disk usage', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 75, enabled: true,
  version: 2, locked: false, intervalSeconds: 60, timeoutSeconds: 10, instances: [],
  changes: [{
    version: 1, action: 'CREATE', sourceSessionId: 'setup/a', reason: 'Initial measurement',
    definition: { name: 'Disk usage', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 70, enabled: true, intervalSeconds: 60, timeoutSeconds: 10 },
  }],
};

beforeAll(() => {
  configure({ asyncUtilTimeout: 4_000 });
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

beforeEach(() => {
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
  vi.mocked(getMonitorProbes).mockResolvedValue(ok([
    { id: 8, kind: 'HTTP', name: 'Public page', target: 'https://example.test' },
    { id: 9, kind: 'SHELL', name: 'Shell probe', target: 'host' },
  ]) as never);
});

afterEach(() => {
  cleanup();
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

it('filters cluster members across pages without counting retired rules or hosts outside the plan', async () => {
  const members = Array.from({ length: 7 }, (_, i) => ({
    id: `h${i}`, hostname: `database-${i}`, ip: `192.0.2.${i}`, status: 1, connected: i !== 0,
  }));
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, version: 8, firingIncidents: 3, autoApproveLevels: [] }));
  vi.mocked(listOpsPlanHosts).mockResolvedValue(ok(members.map(host => host.id)));
  vi.mocked(getHostList).mockResolvedValue(ok([...members, { id: 'external', hostname: 'outside' }]) as never);
  vi.mocked(listOpsRules).mockResolvedValue(ok([{ ...rule, activeInstanceCount: 1, instances: [
    { agentId: 'h6', status: 'ACTIVE', probeId: 7 }, { agentId: 'h1', status: 'RETIRED', probeId: 8 },
  ] }, { ...rule, id: 8, deleted: true }]));
  vi.mocked(saveOpsApprovals).mockResolvedValue(ok({ version: 8, levels: ['LOW', 'MEDIUM'] }));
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
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  await waitFor(() => expect(saveOpsApprovals).toHaveBeenCalledExactlyOnceWith(4, { version: 8, levels: ['LOW', 'MEDIUM'] }));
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
  vi.mocked(getMonitorProbes).mockResolvedValue(ok([{
    id: 8, kind: 'HTTP', name: 'Public page', target: 'https://example.test', configJson: '{"expectedStatus":200}',
    enabled: true, intervalSeconds: 30,
  }]) as never);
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
  expect(screen.getAllByRole('link', { name: 'API origin' }).every(link => link.getAttribute('href') === '/host/host-1')).toBe(true);
  expect(screen.getByText('aiOps.referenceUnavailable')).toBeTruthy();
  expect(screen.queryByText(/host-1|999/)).toBeNull();

  expect(screen.getByText(/aiOps\.httpStatus ≠ 200/)).toBeTruthy();
  fireEvent.click(await screen.findByRole('button', { name: /Disk usage/ }));
  expect(screen.queryByText('aiOps.initializationSession')).toBeNull();
  expect(screen.getAllByRole('link', { name: 'API origin' }).every(link => link.getAttribute('href') === '/host/host-1')).toBe(true);
  fireEvent.click(screen.getByRole('link', { name: 'aiOps.planView.aiSummary' }));
  fireEvent.click(await screen.findByText('aiOps.initializationSession'));
  expect(await screen.findByRole('heading', { name: 'setup/4' })).toBeTruthy();
  expect(runOpsPlan).not.toHaveBeenCalled();
});

it('drills from the plan into one rule, shows creation and activation in order, and opens the actual monitor script', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan, targetType: 'agent', targetIds: ['host-1'] }));
  vi.mocked(getHostList).mockResolvedValue(ok([{ id: 'host-1', hostname: 'Docker host' }]) as never);
  vi.mocked(listOpsRules).mockResolvedValue(ok([{
    ...rule, activeInstanceCount: 1, agentId: 'host-1', instances: [{ probeId: 9, agentId: 'host-1', status: 'ACTIVE' }],
    changes: [{ ...rule.changes[0], version: 2, action: 'ENABLE' },
      { ...rule.changes[0], definition: { ...rule.changes[0].definition!, enabled: false } }],
  }]));
  vi.mocked(getMonitorProbes).mockResolvedValue(ok([{
    id: 9, name: 'Actual disk monitor', kind: 'SHELL', target: 'host-1', targetAgentId: 'host-1',
    version: 2, enabled: true, intervalSeconds: 60, timeoutSeconds: 10, scriptContent: 'printf "42\\n"',
    resultContractJson: '{"metrics":[{"key":"value","unit":"%"}]}',
  }]) as never);
  vi.mocked(getMonitorSummary).mockRejectedValue(new Error('No summary'));
  vi.mocked(getMonitorSeries).mockResolvedValue(ok([]));
  vi.mocked(getMonitorRuns).mockResolvedValue(ok([]));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?plansPage=2']}><PlanRoutes /></MemoryRouter>);
  expect((await screen.findByRole('link', { name: 'Docker host' })).getAttribute('href')).toBe('/host/host-1');
  const watch = await screen.findByRole('button', { name: /Disk usage/ });
  fireEvent.click(watch);
  const history = (await screen.findByText(/aiOps\.history/)).closest('details')!;
  fireEvent.click(within(history).getByText(/aiOps\.history/));
  expect(within(history).getByText('aiOps.planView.ruleHistoryHelp')).toBeTruthy();
  expect(within(history).getAllByText(/^aiOps\.ruleAction\.(CREATE|ENABLE)$/).map(label => label.textContent))
    .toEqual(['aiOps.ruleAction.CREATE', 'aiOps.ruleAction.ENABLE']);
  fireEvent.click(screen.getByRole('link', { name: 'Actual disk monitor' }));
  const drawer = (await screen.findByText('monitor.configuration', { selector: 'h3' })).closest<HTMLElement>('.es-detail-content')!;
  expect(within(drawer).getByText('printf "42\\n"')).toBeTruthy();
  expect(within(drawer).getByRole('link', { name: 'Docker host' }).getAttribute('href')).toBe('/host/host-1');
  const back = within(drawer).getByRole('link', { name: 'aiOps.openPlan' });
  expect(back.getAttribute('href')).toBe('/ai/ops/plans/4?section=rules&plansPage=2&rule=3');
  fireEvent.click(back);
  expect(await screen.findByRole('link', { name: 'Actual disk monitor' })).toBeTruthy();
});

it('submits a website and an objective without selecting an existing monitor', async () => {
  const endpoint = 'https://example.test/health';
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({
    ...initialPlan, targetType: null, targetIds: [], networkTargets: [endpoint],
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
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndInitialize' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    name: 'Investigate HTTP errors', targetType: null, targetIds: [], networkTargets: [endpoint], probeIds: [], objective: 'Investigate HTTP errors',
  }), undefined));
  expect(await screen.findByRole('heading', { name: 'ops_config_website' })).toBeTruthy();
});

it('shows the monitored endpoint in the rules without requiring an explicit monitor selection', async () => {
  const endpoint = 'https://example.test/health';
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, targetType: null, targetIds: [], networkTargets: [endpoint],
  }));
  vi.mocked(listOpsPlanMonitors).mockResolvedValue(ok([{
    probeId: 45, name: 'Website health', kind: 'HTTP', target: endpoint, enabled: true, owned: true,
    intervalSeconds: 60, alertJson: '{"metric":"status_code","comparator":"GTE","threshold":500}',
  }]));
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
  vi.mocked(listOpsPlanMonitors).mockResolvedValue(ok([
    { probeId: 8, name: 'Linked website check', kind: 'HTTP', target: 'https://example.test',
      enabled: true, owned: false, intervalSeconds: 60 },
    { probeId: 45, name: 'Website health', kind: 'HTTP', target: address,
      enabled: true, owned: true, intervalSeconds: 60 },
  ]));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=scope']}><PlanRoutes /></MemoryRouter>);
  const group = (await screen.findByRole('heading', { name: 'aiOps.planView.networkChecks' })).closest('section')!;
  expect((await within(group).findByRole('link', { name: 'Website health' })).getAttribute('href')).toBe('/monitor?probeId=45&returnPlan=4&section=scope');
  expect(within(group).getByRole('link', { name: 'Linked website check' }).getAttribute('href')).toBe('/monitor?probeId=8&returnPlan=4&section=scope');
  expect(within(group).getAllByRole('listitem')).toHaveLength(3);
  expect(within(group).getAllByText(address, { exact: true })).toHaveLength(1);
  const pending = within(group).getByText(notConfigured).closest('li')!;
  expect(within(pending).getByText('aiOps.planView.monitorNotConfigured')).toBeTruthy();
  expect(within(pending).queryByRole('link')).toBeNull();
  expect(screen.queryByRole('heading', { name: 'aiOps.planView.networkTargets' })).toBeNull();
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

it('checks a lost plan save in place without submitting it twice', async () => {
  const objective = 'Keep this website reachable';
  const saved = { ...initialPlan, id: 26, name: objective, objective, targetType: null, targetIds: [], probeIds: [8],
    autoConfigure: false };
  vi.mocked(saveOpsPlan).mockRejectedValueOnce(new Error('Response lost'));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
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
  vi.mocked(listOpsPlans).mockResolvedValueOnce(ok([saved]));
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.checkSave' }));
  const dialog = screen.getByRole('dialog');
  expect((await within(dialog).findByRole('link', { name: objective })).getAttribute('href'))
    .toBe('/ai/ops/plans/26?section=rules');
  expect(goal.value).toBe(objective);
  expect(saveOpsPlan).toHaveBeenCalledTimes(1);
  expect(runOpsPlan).not.toHaveBeenCalled();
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
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({ name: 'Name only' }), 4));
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
  }), 4));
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
  fireEvent.click(await screen.findByRole('button', { name: 'common.edit' }));
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'API availability' } });
  fireEvent.change(screen.getByLabelText('aiOps.objective'), { target: { value: 'Keep the API available' } });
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
  }, 4));
});

it('links a monitor for manual network-only plans and locates a missing selection', async () => {
  vi.mocked(saveOpsPlan).mockResolvedValue(ok({ ...initialPlan, autoConfigure: false, targetType: null, targetIds: [], probeIds: [8] }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  fireEvent.change(screen.getByLabelText('aiOps.objective'), { target: { value: 'Check the public page' } });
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
  }), undefined));
  expect(vi.mocked(saveOpsPlan).mock.calls[0][0].networkProbes).toBeUndefined();
});

it('creates and selects a network monitor inside the manual plan without losing the goal', async () => {
  vi.mocked(createMonitorProbe).mockResolvedValue(ok({
    id: 19, name: 'New health check', kind: 'HTTP', target: 'https://example.test/health', enabled: true,
  }) as never);
  vi.mocked(saveOpsPlan).mockResolvedValue(ok(initialPlan));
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
  }), undefined));
});

it('creates a manual plan, opens its rules, and only starts AI setup when explicitly requested', async () => {
  const saved = { ...initialPlan, name: 'Manual watch', autoConfigure: false };
  vi.mocked(saveOpsPlan).mockResolvedValue(ok(saved));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(saved));
  vi.mocked(runOpsPlan).mockResolvedValue(ok({ sessionId: 'ops_config_requested', status: 'PENDING' }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.newPlan/ }));
  fireEvent.click(screen.getByRole('radio', { name: 'aiOps.manualSetup' }));
  fireEvent.change(screen.getByLabelText('aiOps.objective'), { target: { value: 'Manual watch' } });
  await choose('aiOps.targetType', 'aiOps.clusters');
  await choose('aiOps.clusters', 'aiOps.ruleCluster Production');
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkTargets' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'aiOps.planView.networkChecks' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.saveAndOpenRules' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    autoConfigure: false, enabled: true, probeIds: [], targetType: 'cluster', targetIds: ['3'],
  }), undefined));
  expect(await screen.findByRole('button', { name: 'aiOps.newRule' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'aiOps.linkNetworkMonitors' })).toBeNull();
  expect(runOpsPlan).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: /aiOps\.aiSetup/ }));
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
  fireEvent.click(await screen.findByRole('button', { name: 'common.edit' }));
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
  }), 4));
  expect(vi.mocked(saveOpsPlan).mock.calls[0][0].networkProbes).toBeUndefined();
});

it('opens a pending configuration with no new run request and leaves lost run receipts unresolved', async () => {
  const original = { ...initialPlan, status: 'WAITING',
    configuration: { sessionId: 'ops_config_original', status: 'WAITING' } };
  vi.mocked(listOpsPlans).mockResolvedValue(ok([original]));
  vi.mocked(getOpsPlan).mockResolvedValue(ok(original));
  vi.mocked(getOpsConfigurationSession).mockResolvedValue(ok({
    planId: original.id, planName: original.name, planDeleted: false, configuration: original.configuration,
  }));
  const first = render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByText('aiOps.continueSetup'));
  expect(await screen.findByRole('heading', { name: 'ops_config_original' })).toBeTruthy();
  expect(getOpsConfigurationSession).toHaveBeenCalledExactlyOnceWith('ops_config_original');
  expect(runOpsPlan).not.toHaveBeenCalled();
  first.unmount();

  vi.mocked(listOpsPlans).mockResolvedValue(ok([initialPlan]));
  vi.mocked(runOpsPlan).mockRejectedValueOnce(new Error('Response lost'));
  vi.mocked(getOpsPlan).mockResolvedValue(ok({ ...initialPlan,
    configuration: { sessionId: 'ops_config_accepted', status: 'RUNNING' } }));
  render(<MemoryRouter><PlanRoutes /></MemoryRouter>);
  fireEvent.click(await screen.findByRole('button', { name: /aiOps\.aiSetup/ }));
  expect(await screen.findByText('aiOps.setupRequestUnknown')).toBeTruthy();
  expect(screen.queryByRole('heading', { name: 'ops_config_accepted' })).toBeNull();
  expect(runOpsPlan).toHaveBeenCalledExactlyOnceWith(4, initialPlan.version);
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
  const trigger = await screen.findByRole('button', { name: /Disk usage/ });
  expect(within(trigger).getByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(within(trigger).queryByText(/aiOps.activeInstances/)).toBeNull();
});

it('uses current plan trigger eligibility instead of the configured network probe switch', async () => {
  vi.mocked(getOpsPlan).mockResolvedValue(ok({
    ...initialPlan, probeIds: [8], networkProbes: [{ probeId: 8, agentId: 'old-cluster-member' }],
  }));
  const configured = {
    probeId: 8, kind: 'HTTP', name: 'Public page', target: 'https://example.test', enabled: true, owned: false,
    intervalSeconds: 60,
  };
  vi.mocked(listOpsPlanMonitors).mockResolvedValue(ok([{ ...configured, triggerEligible: false }]));
  render(<MemoryRouter initialEntries={['/ai/inspection/plans/4?section=rules']}><PlanRoutes /></MemoryRouter>);
  expect(await screen.findByRole('link', { name: 'Public page' })).toBeTruthy();
  expect(await screen.findByText('aiOps.status.INACTIVE')).toBeTruthy();
  expect(screen.queryByText('aiOps.status.ACTIVE')).toBeNull();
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
  expect(screen.getByText('aiOps.ruleSwitchOn')).toBeTruthy();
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
  fireEvent.click(await screen.findByRole('button', { name: 'common.edit' }));
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'Network-only watch' } });
  fireEvent.click(screen.getByText('aiOps.linkNetworkMonitors'));
  await screen.findByRole('combobox', { name: /aiOps\.bindingHost/ });
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  await waitFor(() => expect(screen.queryByRole('combobox', { name: /aiOps\.bindingHost/ })).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
  await waitFor(() => expect(saveOpsPlan).toHaveBeenCalledWith(expect.objectContaining({
    name: 'Network-only watch', targetType: null, targetIds: [], probeIds: [8], networkProbes: [],
  }), 4));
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

it('opens the notification deep link independently of the filtered list and revokes the exact authorization', async () => {
  vi.mocked(listOpsIncidents).mockResolvedValue(ok({ items: [], counts: {}, page: 1 }));
  vi.mocked(getOpsIncident).mockResolvedValue(ok({
    id: 27, planId: 4, sessionId: 'live/id', previousSessionId: 'previous+id', status: 'RECOVERED',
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

it('offers persistent authorization only when eligible and asks without deciding the approval', async () => {
  vi.mocked(listOpsInquiries).mockResolvedValue(ok([]));
  vi.mocked(askAboutOpsApproval).mockResolvedValue(ok({ id: 9, question: 'What will change?', answer: 'Only the specified cache.', createdAt: '' }));
  vi.mocked(getTaskDetail).mockResolvedValue(ok({
    confirmation: { targets: [{ agentId: 'host-5' }], scriptPreview: 'printf verified' },
  }) as never);
  const onApprove = vi.fn();
  const onAlwaysApprove = vi.fn();
  const onReject = vi.fn();
  const props = { onApprove, onAlwaysApprove, onReject, loading: false };
  const approval = { taskId: 'task-5', description: 'Review proposed change', canConfirm: true, status: 'pending' as const, sessionId: 'ops_incident_a' };
  const view = render(<ApprovalCard {...props} approval={{ ...approval, eligible: false }} />);
  expect(screen.queryByRole('button', { name: 'aiOps.alwaysAllow' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.askAboutPlan' }));
  fireEvent.change(await screen.findByRole('textbox', { name: 'aiOps.inquiryQuestion' }), { target: { value: 'What will change?' } });
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.inquirySubmit' }));
  expect(await screen.findByText('Only the specified cache.')).toBeTruthy();
  expect(askAboutOpsApproval).toHaveBeenCalledWith('ops_incident_a', 'task-5', 'What will change?', expect.any(AbortSignal));
  expect(onApprove).not.toHaveBeenCalled();
  expect(onAlwaysApprove).not.toHaveBeenCalled();
  expect(onReject).not.toHaveBeenCalled();
  fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Close' }));
  view.rerender(<ApprovalCard {...props} approval={{ ...approval, eligible: true }} />);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.alwaysAllow' }));
  expect(onAlwaysApprove).not.toHaveBeenCalled();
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

it.each(['AI Ops recurring collection', 'AI 运维周期采集'])('loads signed %s scope independently of the optional script preview', async (prefix) => {
  const onApprove = vi.fn();
  vi.mocked(getTaskDetail).mockResolvedValue(ok({
    task: { id: 'collector-5', name: `[${prefix} / Every 15s] Disk reading`, source: 'ai_ops_collector' },
    confirmation: { id: 'signed-approval', status: 'pending', confirmable: true, expiresAt: '2099-01-01T00:00:00',
      scriptPreview: 'printf 5', targets: [{ agentId: 'host-5', generation: 3 }] },
  }) as never);
  render(<ApprovalCard onApprove={onApprove} onReject={vi.fn()} onAlwaysApprove={vi.fn()} loading={false}
    approval={{ taskId: 'collector-5', description: 'Collect every 15 seconds', source: 'ai_ops_collector',
      sessionId: 'ops_config_a', status: 'pending', canConfirm: true }} />);
  expect(screen.getByText('Collect every 15 seconds')).toBeTruthy();
  expect(screen.queryByRole('button', { name: /aiOps\.allowOnce/ })).toBeNull();
  expect(screen.queryByRole('button', { name: /aiOps\.alwaysAllow/ })).toBeNull();
  const confirm = screen.getByRole<HTMLButtonElement>('button', { name: /aiOps\.planView\.approveCollector/ });
  expect(confirm.disabled).toBe(true);
  expect(await screen.findByText('Disk reading')).toBeTruthy();
  expect(screen.queryByText('printf 5')).toBeNull();
  expect(screen.getByText('aiOps.planView.frequency 15')).toBeTruthy();
  expect(screen.getByText(/host-5/)).toBeTruthy();
  await waitFor(() => expect(confirm.disabled).toBe(false));
  if (prefix.startsWith('AI Ops')) {
    const reveal = screen.getByRole('button', { name: 'approval.col.scriptContent' });
    fireEvent.click(reveal);
    expect(screen.getByText('printf 5')).toBeTruthy();
    fireEvent.click(reveal);
  }
  expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith('collector-5');
  fireEvent.click(confirm);
  expect(onApprove).toHaveBeenCalledWith('collector-5');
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
