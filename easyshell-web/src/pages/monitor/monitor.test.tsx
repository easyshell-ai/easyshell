import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, configure, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import type { MonitorPageData, MonitorProbe, MonitorRow, RuleView } from '../../api/monitor';
import { loadLocale } from '../../i18n/localeResources';
import { monitorProbePath, monitorTriggerPath } from '../../router/paths';
import MonitorPage from './index';
import MonitorProbeEditor from './MonitorProbeEditor';
import TriggerEditor from './TriggerEditor';
import { planReturnPath, readMonitorQuery, readMonitorReturn } from './monitorLocation';

const http = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() }));
vi.mock('../../api/request', async original => ({ ...await original<typeof import('../../api/request')>(), default: http }));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
const i18n = createInstance();
const pageUrl = '/v1/monitor/probes/page';
const ok = (data: unknown) => ({ code: 200, data, message: '' });
const at = '2026-12-14T14:32:00';
const rule: RuleView = {
  id: 42, version: 5, source: 'TRIGGER', legacyRuleId: null, name: 'Queue delay', metric: 'age', unit: 's',
  comparator: 'GT', threshold: 80, consecutive: 2, recoveryThreshold: 75, recoveryConsecutive: 3,
  enabled: true, eligible: true, firing: true, recovering: false, canEdit: true, lastFiredAt: at,
  subscriptions: [
    { id: 81, version: 8, planId: 19, planName: 'Production', destination: 'PLAN:19', enabled: true, canEdit: true,
      eligible: false, reason: 'WAKE_PAUSED' },
    { id: 82, version: 7, destination: 'NOTIFY:inapp', enabled: true, eligible: true, canEdit: true },
  ],
};
const row: MonitorRow = {
  firing: true, status: 'FIRING', targetName: 'queue-node',
  probe: {
    id: 21, name: 'Worker queue', target: 'worker-1', kind: 'SHELL', enabled: true, intervalSeconds: 60, timeoutSeconds: 10,
    lastRunAt: at, lastStatus: 'HEALTHY', targetAgentId: 'worker-1', targetGeneration: 3, alertState: null,
    resultContractJson: '{"metrics":[{"key":"length"},{"key":"age","unit":"s"}]}', version: 12, collectionRevision: 4,
  },
  sampleAt: at, trusted: false, points: [{ metricKey: 'length', value: 0, recordedAt: at }],
  rules: [rule], ruleCount: 1, planCount: 1, canRetire: true, canEdit: true, canRun: true, canAddRule: true, shellAllowed: true,
};
const page: MonitorPageData = {
  items: [row], page: 1, size: 20, total: 1, summary: { total: 24, enabled: 20, healthy: 12, failing: 3, alerting: 1 },
  plans: [{ id: 19, name: 'Production', enabled: true, wakeEnabled: false, wakeVersion: 9 }],
};

let compact = false;
beforeAll(async () => {
  configure({ asyncUtilTimeout: 4000 });
  await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: await loadLocale('en-US') } } });
  Object.defineProperty(window, 'matchMedia', {
    configurable: true,
    value: (query: string) => ({ matches: compact && query === '(max-width: 991px)',
      addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  http.get.mockImplementation(async (url: string) => {
    if (url === pageUrl) return ok(page);
    if (url === '/v1/ai/config') return ok({ channels: {} });
    throw new Error(`Unexpected GET ${url}`);
  });
});
afterEach(() => {
  compact = false;
  cleanup();
  vi.restoreAllMocks();
  vi.resetAllMocks();
});

function visit(path = '/monitor') {
  return render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={[path]}><MonitorPage /></MemoryRouter></I18nextProvider>);
}

async function openAction(label: string) {
  fireEvent.click(await screen.findByLabelText('Actions · Worker queue'));
  return screen.findByRole('menuitem', { name: label });
}

it('loads twenty rows with one call, defers raw data, skips hidden and overlapping refreshes, and revokes stale access', async () => {
  const rows = Array.from({ length: 20 }, (_, i) => ({
    ...row, probe: { ...row.probe, id: i + 1, name: `Monitor ${i + 1}` },
  }));
  http.get.mockResolvedValueOnce(ok({ ...page, items: rows, total: rows.length }));
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  visit();
  await screen.findByText('Monitor 20');
  expect(http.get).toHaveBeenCalledExactlyOnceWith(pageUrl, expect.objectContaining({ params: { page: 1, size: 20 } }));
  expect(screen.queryByText('Queue delay')).toBeNull();
  fireEvent.click(screen.getByLabelText('Trigger rules · Monitor 20'));
  await screen.findByText('Queue delay');
  expect(http.get).toHaveBeenCalledTimes(1);
  hidden.mockReturnValue(true);
  fireEvent(document, new Event('visibilitychange'));
  expect(http.get).toHaveBeenCalledTimes(1);
  hidden.mockReturnValue(false);
  let reject!: (error: Error) => void;
  http.get.mockReturnValueOnce(new Promise((_, fail) => { reject = fail; }));
  fireEvent(document, new Event('visibilitychange'));
  fireEvent(document, new Event('visibilitychange'));
  expect(http.get).toHaveBeenCalledTimes(2);
  await act(async () => reject(new Error('offline')));
  expect(screen.getByText(/Refresh failed/)).toBeTruthy();
  expect(screen.getByText('Monitor 20')).toBeTruthy();
  expect(screen.getByRole('switch', { name: 'Queue delay' }).hasAttribute('disabled')).toBe(true);
  expect(screen.getByRole('switch', { name: 'Collection · Monitor 20' }).hasAttribute('disabled')).toBe(true);
  http.get.mockResolvedValueOnce({ code: 403 });
  fireEvent.click(screen.getByText(i18n.t('common.retry')));
  await screen.findByText(i18n.t('errors.ACCESS_DENIED'));
  expect(screen.queryByText('Monitor 20')).toBeNull();
  expect(http.get).toHaveBeenCalledTimes(3);
});

it('expands the former rules tab, keeps parent pagination and restores exact focus from a whitelisted plan return', async () => {
  http.get.mockResolvedValueOnce(ok({ ...page, page: 3, total: 43 }));
  visit('/monitor?tab=rules&page=3&kind=SHELL&status=firing&q=delay&plansPage=4&redirect=//outside.test');
  const condition = await screen.findByRole('article', { name: 'Queue delay' });
  expect(within(condition).getByText('age > 80 s × 2')).toBeTruthy();
  expect(within(condition).getByText(/Plan wake-up paused/)).toBeTruthy();
  expect(http.get).toHaveBeenCalledExactlyOnceWith(pageUrl, expect.objectContaining({
    params: { page: 3, size: 20, rules: 'with', kind: 'SHELL', status: 'firing', q: 'delay' },
  }));
  const link = within(condition).getByRole('link', { name: 'Production' }) as HTMLAnchorElement;
  const plan = new URL(link.href);
  expect(plan.pathname).toBe('/ai/ops/plans/19');
  expect(Object.fromEntries(plan.searchParams)).toMatchObject({
    section: 'rules', plansPage: '4', triggerId: '42', subscriptionId: '81', probeId: '21',
  });
  const back = new URL(readMonitorReturn(plan.searchParams)!, link.href);
  expect(back.pathname).toBe('/monitor');
  expect(Object.fromEntries(back.searchParams)).toMatchObject({
    tab: 'rules', page: '3', kind: 'SHELL', status: 'firing', q: 'delay', focusProbe: '21', focusTrigger: '42', focusSubscription: '81',
  });
  expect(back.searchParams.has('redirect')).toBe(false);
  const detail = screen.getByRole('link', { name: 'Worker queue' }) as HTMLAnchorElement;
  expect(readMonitorQuery(new URL(detail.href).searchParams)).toMatchObject({ page: 3, q: 'delay', rules: 'with' });
  http.get.mockResolvedValueOnce(ok({ ...page, page: 2, total: 43 }));
  fireEvent.click(screen.getByText('2', { selector: '.ant-pagination-item-2 *' }));
  await waitFor(() => expect(http.get).toHaveBeenCalledWith(pageUrl, expect.objectContaining({
    params: expect.objectContaining({ page: 2, rules: 'with', q: 'delay' }),
  })));
});

it('preserves the old plan, section, page and rule without accepting untrusted return paths', () => {
  const historic = new URL(monitorProbePath(21, 19, 4, 'rules', 6), location.href);
  expect(readMonitorQuery(historic.searchParams)).toEqual({ probeId: 21, page: 1, size: 20 });
  expect(planReturnPath(historic.searchParams)).toBe('/ai/ops/plans/19?section=rules&plansPage=4&rule=6');
  expect(planReturnPath(new URLSearchParams('returnPlan=19&section=//other.example&rule=bad'))).toBe('/ai/ops/plans/19');
  expect(readMonitorReturn(new URLSearchParams('returnMonitor=https://other.example'))).toBe('/monitor');
});

it('keeps value, status, condition and independent versioned switches available in the narrow layout', async () => {
  compact = true;
  http.post.mockResolvedValue(ok(null));
  visit(monitorTriggerPath(42, 81, 19, 4));
  const ruleLine = await screen.findByRole('article', { name: 'Queue delay' });
  expect(ruleLine.getAttribute('aria-current')).toBe('true');
  expect(screen.getByText('0', { selector: 'strong' })).toBeTruthy();
  expect(screen.getByText('queue-node')).toBeTruthy();
  const toggle = screen.getByLabelText('Trigger rules · Worker queue');
  const alert = i18n.t('monitor.summary.alerting');
  expect(toggle.getAttribute('aria-expanded')).toBe('true');
  const badge = screen.getByText(alert, { selector: '.monitor-status .ant-tag span' }).closest('.ant-tag');
  expect(badge).toBeTruthy();
  expect(within(ruleLine).queryByText(alert)).toBeNull();
  expect(within(ruleLine).queryByText('Healthy')).toBeNull();
  fireEvent.click(toggle);
  expect(badge?.textContent).toBe(alert);
  expect(screen.queryByText('Healthy', { selector: '.ant-tag' })).toBeNull();
  expect(screen.getByText('age > 80 s × 2', { selector: '.monitor-rule-preview span' })).toBeTruthy();
  fireEvent.click(toggle);
  expect(screen.getByRole('link', { name: i18n.t('aiOps.openPlan') }).getAttribute('href'))
    .toBe('/ai/ops/plans/19?section=rules&plansPage=4&triggerId=42&subscriptionId=81');
  const reopened = await screen.findByRole('article', { name: 'Queue delay' });
  fireEvent.click(within(reopened).getByRole('switch', { name: 'Queue delay · Production' }));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/subscriptions/81/enabled',
    { version: 8, enabled: false }));
  fireEvent.click(within(reopened).getByRole('switch', { name: 'Queue delay' }));
  await waitFor(() => expect(http.post).toHaveBeenLastCalledWith('/v1/monitor/triggers/42/enabled', { version: 5, enabled: false }));
});

it('shows the legacy alert and independent notification without exposing edit controls', async () => {
  const alert = { ...rule, source: 'ALERT', id: null, canEdit: false,
    subscriptions: [{ ...rule.subscriptions[1], id: null, canEdit: false }] };
  http.get.mockResolvedValueOnce(ok({ ...page, items: [{ ...row, rules: [alert], planCount: 0, canAddRule: false }] }));
  visit('/monitor?tab=rules');
  await screen.findByText('Notifications only');
  expect(screen.getByText('Existing alert')).toBeTruthy();
  expect(within(screen.getByRole('article')).queryByRole('switch')).toBeNull();
  expect(screen.queryByText('Add trigger rule')).toBeNull();
  expect(screen.queryByText('Edit rule')).toBeNull();
});

it('reads overflow rules on demand and keeps the child page on a return from the exact subscription', async () => {
  http.get.mockResolvedValueOnce(ok({ ...page, items: [{ ...row, ruleCount: 51 }] }))
    .mockResolvedValueOnce(ok({ items: [{ ...rule, id: 101, name: 'Overflow rule' }], page: 2, size: 50, total: 51 }));
  visit('/monitor?tab=rules');
  await screen.findByText('Queue delay');
  expect(http.get).toHaveBeenCalledTimes(1);
  fireEvent.click(document.querySelector('.monitor-rules .ant-pagination-next button')!);
  const line = await screen.findByRole('article', { name: 'Overflow rule' });
  expect(http.get).toHaveBeenCalledTimes(2);
  expect(http.get).toHaveBeenLastCalledWith('/v1/monitor/probes/21/triggers', { params: { page: 2, size: 50 } });
  const plan = within(line).getByRole('link', { name: 'Production' }) as HTMLAnchorElement;
  expect(readMonitorReturn(new URL(plan.href).searchParams)).toContain('childPage=2');
});

it('uses the plan wake version independently and deletes only the selected trigger after confirmation', async () => {
  http.post.mockResolvedValue(ok(null));
  http.delete.mockResolvedValue(ok(null));
  visit('/monitor?tab=rules&planId=19');
  fireEvent.click(await screen.findByRole('switch', { name: 'Allow alerts to wake this plan' }));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/plans/19/wake', { version: 9, enabled: true }));
  const line = screen.getByRole('article', { name: 'Queue delay' });
  fireEvent.click(within(line).getByText('Delete'));
  const modal = (await screen.findByText(i18n.t('aiOps.deleteRule'), { selector: '.ant-modal-confirm-title' }))
    .closest<HTMLElement>('.ant-modal')!;
  expect(http.delete).not.toHaveBeenCalled();
  fireEvent.click(within(modal).getByText('Delete'));
  await waitFor(() => expect(http.delete).toHaveBeenCalledExactlyOnceWith('/v1/monitor/triggers/42', { params: { version: 5 } }));
});

it('edits one condition with both locks, preserving destinations and the request key across an ambiguous retry', async () => {
  http.put.mockRejectedValueOnce(new Error('lost response')).mockResolvedValueOnce(ok(42));
  visit('/monitor?tab=rules');
  fireEvent.click(await screen.findByText('Edit rule'));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByLabelText('Threshold'), { target: { value: '91' } });
  fireEvent.change(dialog.getByLabelText('Window for the last valid scheduled reading'), { target: { value: '120' } });
  fireEvent.click(dialog.getByText('Save'));
  await dialog.findByText(i18n.t('aiOps.ruleSaveFailed'));
  const body = {
    requestKey: expect.any(String), version: 5, probeVersion: 12, name: 'Queue delay', metric: 'age',
    comparator: 'GT', threshold: 91, consecutive: 2, recoveryThreshold: 75, recoveryConsecutive: 3, enabled: true,
    planIds: [19], notifyChannels: ['inapp'], windowSeconds: 120,
  };
  expect(http.put).toHaveBeenCalledExactlyOnceWith('/v1/monitor/triggers/42', body);
  fireEvent.click(dialog.getByText('Save'));
  await waitFor(() => expect(http.put).toHaveBeenCalledTimes(2));
  expect(http.put.mock.calls[1]).toEqual(http.put.mock.calls[0]);
  expect(http.post).not.toHaveBeenCalled();
});

it('focuses a missing trigger destination and clears the error when a plan is selected', async () => {
  render(<I18nextProvider i18n={i18n}><ConfigProvider theme={{ token: { motion: false } }}>
    <TriggerEditor row={row} rule={{ ...rule, subscriptions: [] }} plans={page.plans} close={vi.fn()} saved={vi.fn()} />
  </ConfigProvider></I18nextProvider>);
  fireEvent.click(screen.getByRole('button', { name: 'Save' }));
  const error = i18n.t('monitorRules.chooseDestination');
  await screen.findByText(error);
  const channels = screen.getByRole('combobox', { name: i18n.t('monitor.notifyChannels') });
  await waitFor(() => expect(document.activeElement).toBe(channels));
  expect(http.put).not.toHaveBeenCalled();
  fireEvent.mouseDown(screen.getByRole('combobox', { name: i18n.t('aiOps.plans') }));
  fireEvent.click(await screen.findByText(/Production/, { selector: '.ant-select-item-option-content' }));
  await waitFor(() => expect(screen.queryByText(error)).toBeNull());
});

it('requires explicit Shell consent and creates a notification rule without loading the script or scheduling another probe', async () => {
  http.get.mockResolvedValueOnce(ok({ ...page, items: [{ ...row, shellAllowed: false, rules: [], ruleCount: 0, planCount: 0 }] }));
  http.post.mockResolvedValueOnce(ok(55));
  visit();
  fireEvent.click(await screen.findByText('Add trigger rule'));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByLabelText('Name'), { target: { value: 'Queue size' } });
  fireEvent.change(dialog.getByLabelText('Threshold'), { target: { value: '150' } });
  fireEvent.click(dialog.getByText('Save'));
  await dialog.findByText('Shell measurements need owner permission.');
  expect(http.post).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('checkbox', { name: /revision 4/ }));
  fireEvent.click(dialog.getByText('Save'));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/triggers', {
    requestKey: expect.any(String), probeVersion: 12, name: 'Queue size', metric: 'length', comparator: 'GT', threshold: 150,
    consecutive: 1, recoveryConsecutive: 1, enabled: true, planIds: [], notifyChannels: ['inapp'], allowShell: true,
  }));
  expect(http.get.mock.calls.every(([url]) => url === pageUrl || url === '/v1/ai/config')).toBe(true);
});

it('creates a passive cluster monitor with the cluster ID and aggregation, without using a host as its target', async () => {
  http.get.mockResolvedValueOnce(ok(page)).mockResolvedValueOnce(ok({
    agents: [{ id: 'host-1', name: 'First member' }], clusters: [{ id: '12', name: 'All workers' }],
  }));
  http.post.mockResolvedValueOnce(ok(123));
  visit();
  await screen.findByText('Worker queue');
  fireEvent.click(screen.getByText('New monitor'));
  fireEvent.click(await screen.findByText('Monitor heartbeat metrics'));
  const dialog = within(await screen.findByRole('dialog'));
  const choose = async (name: string, option: string) => {
    fireEvent.mouseDown(dialog.getByRole('combobox', { name }));
    fireEvent.click(await screen.findByText(option, { selector: '.ant-select-item-option-content' }));
  };
  fireEvent.change(dialog.getByLabelText('Name'), { target: { value: 'Fleet CPU' } });
  await choose(i18n.t('aiOps.targetType'), i18n.t('aiOps.scope.CLUSTER'));
  await choose('Target', 'All workers');
  await choose('Cluster evaluation', 'Cluster average');
  expect(dialog.getByRole('spinbutton', { name: 'Interval' }).getAttribute('aria-valuemin')).toBe('10');
  fireEvent.click(dialog.getByText('Create'));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/passive', {
    targetType: 'cluster', targetId: '12', metric: 'cpu_percent', aggregation: 'AVERAGE', intervalSeconds: 60, name: 'Fleet CPU',
  }));
  expect(http.get).toHaveBeenCalledWith('/v1/monitor/passive/targets');
  await waitFor(() => expect(http.get).toHaveBeenCalledWith(pageUrl, expect.objectContaining({
    params: { page: 1, size: 20, probeId: 123 },
  })));
});

it('checks retirement impact before submitting, and uses a fresh token after a conflict', async () => {
  http.get.mockResolvedValueOnce(ok(page))
    .mockResolvedValueOnce(ok({ token: 'old', canRetire: true, ruleCount: 1, planCount: 1 }))
    .mockResolvedValueOnce(ok({ token: 'new', canRetire: false, ruleCount: 2, planCount: 1 }));
  http.post.mockResolvedValueOnce({ code: 409 });
  visit();
  fireEvent.click(await screen.findByLabelText('Actions · Worker queue'));
  fireEvent.click(await screen.findByText('Retire monitor'));
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('Rules: 1 · Plans: 1');
  expect(http.get).toHaveBeenLastCalledWith('/v1/monitor/probes/21/impact');
  fireEvent.click(dialog.getByRole('button', { name: 'Retire monitor' }));
  fireEvent.click(await dialog.findByText(i18n.t('common.retry')));
  await dialog.findByText('Rules: 2 · Plans: 1');
  expect(dialog.getByRole('button', { name: /Retire monitor/ }).hasAttribute('disabled')).toBe(true);
  expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/retire', { token: 'old' });
  expect(http.delete).not.toHaveBeenCalled();
});

it('switches shared and passive sources independently, hides managed controls and blocks a stopped manual run', async () => {
  compact = true;
  const passive = { ...row, probe: { ...row.probe, id: 22, kind: 'HEARTBEAT', name: 'CPU', version: 6, enabled: false },
    canRun: false, canEdit: false };
  const managed = { ...row, probe: { ...row.probe, id: 23, name: 'Plan check', managed: true }, canAddRule: false };
  let enabled = true;
  http.get.mockImplementation(async () => ok({ ...page, total: 3, items: [
    { ...row, planCount: 2, probe: { ...row.probe, enabled } }, passive, managed,
  ] }));
  http.post.mockImplementation(async () => { enabled = false; return ok(null); });
  visit();
  fireEvent.click(await screen.findByRole('switch', { name: 'Collection · Worker queue' }));
  await waitFor(() => expect(screen.getByLabelText('Collection · Worker queue').getAttribute('aria-checked')).toBe('false'));
  expect(screen.queryByLabelText('Collection · Plan check')).toBeNull();
  fireEvent.click(screen.getByLabelText('Collection · CPU'));
  const item = await openAction('Run now');
  expect(item.getAttribute('aria-disabled')).toBe('true');
  fireEvent.click(item);
  expect(http.post.mock.calls).toEqual([
    ['/v1/monitor/probes/21/enabled', { version: 12, enabled: false }],
    ['/v1/monitor/probes/22/enabled', { version: 6, enabled: true }],
  ]);
});

it('shows partial cluster coverage without treating a previous average or a valid zero as the current average', async () => {
  compact = true;
  const cluster = { ...row, expected: 3, covered: 2, probe: { ...row.probe, kind: 'CLUSTER', aggregation: 'ANY',
    resultContractJson: '{"metrics":[{"key":"cpu_percent","unit":"%"}]}' },
    points: [{ metricKey: 'cpu_percent', value: 0, recordedAt: at }] };
  const average = { ...cluster, covered: 0, probe: { ...cluster.probe, id: 22, name: 'Fleet', aggregation: 'AVERAGE' },
    points: [{ ...cluster.points[0], value: 91 }] };
  http.get.mockResolvedValueOnce(ok({ ...page, items: [cluster, average], total: 2 }));
  visit();
  await screen.findByText('Hosts reporting: 2/3');
  expect(screen.getByText('Max')).toBeTruthy();
  expect(screen.getByText('0%', { selector: 'strong' })).toBeTruthy();
  expect(screen.getByText('Hosts reporting: 0/3')).toBeTruthy();
  expect(screen.queryByText('91%')).toBeNull();
});

it('retries an ambiguous manual run with the original key and rotates it after acceptance', async () => {
  http.post.mockRejectedValueOnce(new Error('response lost')).mockResolvedValue(ok(null));
  visit();
  fireEvent.click(await openAction('Run now'));
  await screen.findByText(i18n.t('monitorRules.runUnknown'));
  fireEvent.click(await openAction('Run now'));
  await screen.findByText(i18n.t('monitor.runAccepted'));
  fireEvent.click(await openAction('Run now'));
  await waitFor(() => expect(http.post).toHaveBeenCalledTimes(3));
  const first = http.post.mock.calls[0];
  expect(first).toEqual(['/v1/monitor/probes/21/run', null, { headers: { 'Idempotency-Key': expect.any(String) } }]);
  expect(http.post.mock.calls[1]).toEqual(first);
  expect(http.post.mock.calls[2][2].headers['Idempotency-Key']).not.toEqual(first[2].headers['Idempotency-Key']);
});

it('explains the scope before withdrawing Shell consent for the displayed version', async () => {
  http.delete.mockResolvedValue(ok(null));
  visit();
  fireEvent.click(await openAction('Withdraw Shell consent'));
  await screen.findByText(/all trigger rules from using Shell revision 4/);
  expect(http.delete).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: i18n.t('aiOps.revoke') }));
  await waitFor(() => expect(http.delete).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/shell-consent',
    { params: { probeVersion: 12 } }));
  expect(http.post).not.toHaveBeenCalled();
});

it('loads uncertain notifications on demand and acknowledges the original binding without resending', async () => {
  const delivery = { id: 100, probeId: 21, triggerId: 42, subscriptionId: 82, bindingRevision: 3, episode: 2,
    edge: 'FIRING', destination: 'NOTIFY:slack', status: 'UNKNOWN', error: 'SEND_INTERRUPTED', createdAt: at };
  http.get.mockResolvedValueOnce(ok(page)).mockResolvedValueOnce(ok([delivery, { ...delivery, id: 101, probeId: 31 }]));
  http.post.mockResolvedValue(ok(null));
  visit();
  const action = await openAction('Unconfirmed deliveries');
  expect(http.get).toHaveBeenCalledTimes(1);
  fireEvent.click(action);
  await screen.findByText('Sending was interrupted.');
  expect(http.get).toHaveBeenLastCalledWith('/v1/monitor/probes/21/deliveries/unknown', { params: { afterId: 0 } });
  expect(http.post).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'Mark reviewed' }));
  await screen.findByText('No unconfirmed deliveries');
  expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/deliveries/100/acknowledge',
    { subscriptionId: 82, bindingRevision: 3 });
});

it('requires separate owner confirmation for comparison and cutover of a standalone Shell alert', async () => {
  let shadow = false;
  const base = { ...rule, firing: false, consecutive: 1, recoveryConsecutive: 1, recoveryThreshold: undefined,
    subscriptions: [rule.subscriptions[1]] };
  const alert = { ...base, id: null, source: 'ALERT', canEdit: false };
  http.get.mockImplementation(async (url: string) => {
    const probe = { ...row.probe, version: shadow ? 13 : 12 };
    const rules = shadow ? [alert, { ...base, reason: 'SHADOW', eligible: false }] : [alert];
    if (url === pageUrl) return ok({ ...page, items: [{ ...row, probe, rules, ruleCount: rules.length, planCount: 0,
      firing: false, shellAllowed: shadow }] });
    if (url === '/v1/monitor/probes/21') return ok({ ...probe, scriptContent: 'echo 1', triggerMode: shadow ? 'SHADOW' : 'LEGACY',
      alertJson: '{"metric":"age","comparator":"GT","threshold":80}' });
    return ok([]);
  });
  http.post.mockImplementationOnce(async () => { shadow = true; return ok({ mode: 'SHADOW', triggerId: 42 }); })
    .mockResolvedValueOnce({ code: 409, message: 'MONITOR_SHADOW_READING_REQUIRED' });
  visit('/monitor?probeId=21');
  fireEvent.click(await screen.findByRole('button', { name: 'Start comparison' }));
  await screen.findByText(/Allow rules to use measurements from Shell collection revision 4/);
  expect(http.post).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'Confirm' }));
  const cutover = await screen.findByRole('button', { name: 'Switch to rule' });
  expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/adoption',
    { action: 'SHADOW', probeVersion: 12, collectionRevision: 4, allowShell: true });
  fireEvent.click(cutover);
  const content = await screen.findByText(i18n.t('monitorRules.CUTOVERHint'));
  fireEvent.click(within(content.closest<HTMLElement>('.ant-modal')!).getByText('Confirm'));
  await waitFor(() => expect(http.post).toHaveBeenLastCalledWith('/v1/monitor/probes/21/adoption',
    { action: 'CUTOVER', probeVersion: 13, collectionRevision: 4, triggerId: 42, allowShell: true }));
  await waitFor(() => expect(screen.getAllByText(i18n.t('monitorRules.shadowReading'))).toHaveLength(2));
  expect(screen.getByRole('button', { name: 'Restore existing alert' })).toBeTruthy();
});

it('previews the current impact and pins the original handoff before freezing shared rules', async () => {
  http.get.mockImplementation(async (url: string) => {
    if (url === pageUrl) return ok({ ...page, items: [{ ...row, firing: false, ruleCount: 2,
      rules: [{ ...rule, firing: false }, { ...rule, id: 51, firing: false }] }] });
    if (url === '/v1/monitor/probes/21') return ok({ ...row.probe, triggerMode: 'ACTIVE', scriptContent: 'echo 1',
      alertJson: '{"metric":"age","comparator":"GT","threshold":80}' });
    if (url === '/v1/monitor/probes/21/impact') return ok({ ruleCount: 3, planCount: 2, token: 'preview', adoptionTriggerId: 51 });
    return ok([]);
  });
  http.post.mockResolvedValueOnce(ok({ frozen: true }));
  visit('/monitor?probeId=21');
  fireEvent.click(await screen.findByRole('button', { name: 'Freeze monitoring' }));
  const dialog = (await screen.findByText(i18n.t('monitorRules.FREEZEHint'))).closest<HTMLElement>('.ant-modal')!;
  expect(within(dialog).getByText('Rules: 3 · Plans: 2')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'Restore existing alert' })).toBeNull();
  expect(http.post).not.toHaveBeenCalled();
  fireEvent.click(within(dialog).getByText('Confirm'));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21/adoption',
    { action: 'FREEZE', probeVersion: 12, collectionRevision: 4, triggerId: 51, impactToken: 'preview' }));
});

const webProbe: MonitorProbe = {
  ...row.probe, name: 'Web', kind: 'HTTP', target: 'https://example.test/', targetAgentId: null, targetGeneration: null,
  resultContractJson: null, configJson: '{"expectedStatus":204,"custom":true}', scriptContent: null, alertJson: null,
  nextRunAt: null, createdBy: 1, createdAt: at, updatedAt: at,
};

function editMonitor(probe?: MonitorProbe, onClose = vi.fn()) {
  render(<I18nextProvider i18n={i18n}><ConfigProvider theme={{ token: { motion: false } }}>
    <MonitorProbeEditor networkOnly probe={probe} onClose={onClose} onSaved={vi.fn()} />
  </ConfigProvider></I18nextProvider>);
  return within(screen.getByRole('dialog'));
}

it('only guards actual probe edits and reveals hidden retention errors on submission', async () => {
  const close = vi.fn();
  const editor = editMonitor(webProbe, close);
  const advanced = editor.getByText('Advanced');
  fireEvent.click(advanced);
  const days = editor.getByLabelText<HTMLInputElement>(i18n.t('aiOps.retentionDays'));
  const original = days.value;
  fireEvent.change(days, { target: { value: '' } });
  fireEvent.click(advanced);
  expect(advanced.closest('details')?.open).toBe(false);
  fireEvent.click(editor.getByRole('button', { name: 'OK' }));
  await waitFor(() => expect(document.activeElement).toBe(days));
  expect(advanced.closest('details')?.open).toBe(true);
  fireEvent.click(editor.getByRole('button', { name: 'Cancel' }));
  const prompt = (await screen.findByText(i18n.t('script.unsavedBody'))).closest<HTMLElement>('[role=dialog]')!;
  expect(close).not.toHaveBeenCalled();
  fireEvent.click(within(prompt).getByText('Cancel'));
  await waitFor(() => expect(screen.queryByText(i18n.t('script.unsavedBody'))).toBeNull());
  fireEvent.change(days, { target: { value: original } });
  fireEvent.click(editor.getByRole('button', { name: 'Cancel' }));
  expect(close).toHaveBeenCalledOnce();
  expect(http.put).not.toHaveBeenCalled();
});

it('keeps a probe edit locked during the preflight version check and accepts a successful save directly', async () => {
  let resolve!: (response: ReturnType<typeof ok>) => void;
  http.get.mockReturnValueOnce(new Promise(done => { resolve = done; }));
  http.put.mockResolvedValue(ok(webProbe));
  const close = vi.fn();
  const saved = vi.fn();
  render(<I18nextProvider i18n={i18n}><MonitorProbeEditor probe={webProbe} onClose={close} onSaved={saved} /></I18nextProvider>);
  const editor = within(screen.getByRole('dialog'));
  fireEvent.change(editor.getByLabelText('Name'), { target: { value: 'Edited' } });
  fireEvent.click(editor.getByRole('button', { name: 'OK' }));
  await waitFor(() => expect(http.get).toHaveBeenCalledOnce());
  expect(editor.getByRole<HTMLButtonElement>('button', { name: 'Cancel' }).disabled).toBe(true);
  fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape', keyCode: 27 });
  expect(close).not.toHaveBeenCalled();
  await act(async () => resolve(ok(webProbe)));
  await waitFor(() => expect(saved).toHaveBeenCalledExactlyOnceWith(webProbe));
  expect(screen.queryByText(i18n.t('script.unsavedTitle'))).toBeNull();
});

it('keeps creation enabled by default and uses cold HTTP connections unless explicitly changed', async () => {
  http.post.mockResolvedValue(ok(webProbe));
  const editor = editMonitor();
  fireEvent.change(editor.getByLabelText('Name'), { target: { value: webProbe.name } });
  fireEvent.change(editor.getByRole('combobox', { name: 'Target' }), { target: { value: webProbe.target } });
  expect(editor.getByLabelText('Enabled').getAttribute('aria-checked')).toBe('true');
  fireEvent.click(editor.getByLabelText('Enabled'));
  fireEvent.click(editor.getByRole('button', { name: 'OK' }));
  await waitFor(() => expect(http.post).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes',
    expect.objectContaining({ enabled: false, kind: 'HTTP', configJson: '{"expectedStatus":200}' })));
});

it('preserves a stopped source and unrelated config when opting into connection reuse', async () => {
  const stopped = { ...webProbe, enabled: false };
  http.get.mockResolvedValue(ok(stopped));
  http.put.mockResolvedValue(ok(stopped));
  const editor = editMonitor(stopped);
  expect(editor.queryByLabelText('Enabled')).toBeNull();
  fireEvent.click(editor.getByText('Advanced'));
  fireEvent.mouseDown(editor.getByRole('combobox', { name: 'HTTP connection' }));
  fireEvent.click(await screen.findByText('Reuse connections', { selector: '.ant-select-item-option-content' }));
  fireEvent.click(editor.getByRole('button', { name: 'OK' }));
  await waitFor(() => expect(http.put).toHaveBeenCalledExactlyOnceWith('/v1/monitor/probes/21',
    expect.objectContaining({ enabled: false })));
  expect(JSON.parse(http.put.mock.calls[0][1].configJson)).toEqual({ expectedStatus: 204, custom: true, connectionMode: 'REUSE' });
  expect(http.post).not.toHaveBeenCalled();
});

it('refuses to submit an edit after the owner stopped the source in another session', async () => {
  http.get.mockResolvedValue(ok({ ...webProbe, version: 13, enabled: false }));
  const editor = editMonitor(webProbe);
  fireEvent.change(editor.getByLabelText('Name'), { target: { value: 'Changed' } });
  fireEvent.click(editor.getByRole('button', { name: 'OK' }));
  await screen.findByText(i18n.t('errors.VERSION_CONFLICT'));
  expect(http.put).not.toHaveBeenCalled();
  expect(http.post).not.toHaveBeenCalled();
});
