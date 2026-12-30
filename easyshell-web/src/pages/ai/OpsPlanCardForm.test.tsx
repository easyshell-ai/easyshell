import { act, cleanup, configure, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { Modal } from 'antd';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import type { BusinessFormProps, DraftFields } from '../../api/businessDrafts';
import type { OpsPlan } from '../../api/aiOps';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import monitoring from '../../i18n/planMonitoring.json';
import targetCopy from '../../i18n/planTargets.json';
import { SUPPORTED_LANGUAGES } from '../../i18n/localeResources';
import OpsPlanEditor, { OpsPlanCardForm } from './OpsPlanEditor';

const http = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn(), epoch: 1 }));
vi.mock('../../api/request', () => ({ default: http, getSessionEpoch: () => http.epoch, subscribeSessionEpoch: () => () => {} }));
vi.mock('react-i18next', async original => ({
  ...await original<typeof import('react-i18next')>(),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock('../../hooks/useAiReadiness', () => ({ useAiReadiness: () => ({
  readiness: { aiEnabled: true, chatReady: true }, loading: false,
}) }));
vi.mock('../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'ready', groups: [
    { provider: 'primary', models: [{ provider: 'primary', model: 'watch-v1', label: 'Monitor model' }] },
    { provider: 'other', models: [{ provider: 'other', model: 'watch-v2', label: 'Alternate model' }] },
  ],
}) }));
vi.mock('../../api/host', () => ({ getHostList: async () => ({
  code: 200, data: [
    { id: 'h1', hostname: 'Alpha', generation: 7, status: 0 }, { id: 'h2', hostname: 'Beta', generation: 8, status: 1 },
    { id: 'h3', hostname: 'Gamma', generation: 9, status: 2 }, { id: 'h4', hostname: 'Gamma', generation: 10 },
  ],
}) }));
vi.mock('../../api/cluster', () => ({
  getClusterList: async () => ({ code: 200, data: [{ id: 7, name: 'Production' }] }),
  getClusterDetail: vi.fn(),
}));
vi.mock('../../api/ai', () => ({ getAiConfig: async () => ({
  code: 200, data: { channels: { slack: { enabled: true } } },
}) }));
vi.mock('../monitor/MonitorProbeEditor', () => ({ default: () => null }));

const key = 'ops-plan-evidence-step';
const scopeCopy = monitoring['en-US'];
const sources = targetCopy['en-US'];
const scopePreview = () => screen.getByRole('region', { name: scopeCopy.scope });
const path = '/v1/ai/ops/plans';
const plan: OpsPlan = {
  id: 18, actorId: 12, version: 8, approvalRevision: 3, name: 'CPU alarms', objective: 'Monitor CPU usage',
  targetType: 'agent', targetIds: ['h1'], enabled: false, probeIds: [], wakeEnabled: true, wakeVersion: 1,
  notifyCompleted: false, notifyChannels: ['inapp'],
};
const ok = (data: unknown) => ({ code: 200, message: '', data });

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(done => { resolve = done; });
  return { promise, resolve };
}

function props(fields: DraftFields = {}) {
  return {
    draft: { id: key, type: 'OPS_PLAN', version: 1, fields: {
      objective: 'Watch CPU', targetType: 'agent', targetIds: ['h1'], ...fields,
    } },
    onEdit: vi.fn(), onCancel: vi.fn(), onAccepted: vi.fn(), beforeSubmit: vi.fn(async () => ({ id: key, version: 4 })),
  } satisfies BusinessFormProps;
}

function editorFor(card: BusinessFormProps) {
  return <MemoryRouter><VerifiedSessionContext.Provider value={{ userId: 12, epoch: http.epoch }}>
    <OpsPlanCardForm {...card} />
  </VerifiedSessionContext.Provider></MemoryRouter>;
}

function mount(card: BusinessFormProps) {
  return render(editorFor(card));
}

async function choose(label: string, option: string) {
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: label }));
  fireEvent.click(await screen.findByText(option, { selector: '.ant-select-item-option-content' }));
}

const submitButton = () => screen.getByRole<HTMLButtonElement>('button', { name: /opsPlanForm.create|aiOps.savePaused/ });
async function ready() {
  await waitFor(() => expect(submitButton().disabled).toBe(false));
}

beforeAll(() => {
  configure({ asyncUtilTimeout: 4000 });
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({
    matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  http.get.mockResolvedValue(ok([]));
  http.post.mockResolvedValue(ok({ ...plan, id: 31 }));
});
afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.resetAllMocks();
});

it('distinguishes captured online hosts by ID and latest status without expanding to other online hosts', async () => {
  const card = props({ targetIds: ['h3', 'h1', 'h4'] });
  mount({ ...card, draft: { ...card.draft, targetSource: 'ONLINE_SCOPED' } });
  await ready();
  expect(screen.getByText(sources.ONLINE_SCOPED)).toBeTruthy();
  const preview = scopePreview();
  expect(preview.textContent).toContain('Gamma (h3) · Latest status: status.host.unstable');
  expect(preview.textContent).toContain('Alpha (h1) · Latest status: status.host.offline');
  expect(preview.textContent).toContain('Gamma (h4) · Latest status: common.unknown');
  expect(preview.textContent).not.toContain('h2');
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'New name' } });
  expect(screen.getByText(sources.ONLINE_SCOPED)).toBeTruthy();
  expect(card.onEdit.mock.lastCall?.[0]).not.toHaveProperty('targetSource');
  fireEvent.click(submitButton());
  await waitFor(() => expect(card.onAccepted).toHaveBeenCalledWith(31));
  expect(http.post.mock.calls[0][1].targetIds).toEqual(['h3', 'h1', 'h4']);
  expect(http.post.mock.calls[0][1]).not.toHaveProperty('targetSource');
  expect(http.post.mock.calls[0][1]).not.toHaveProperty('targetSelector');
});

it('retires captured provenance on a target edit and uses only the matching saved selection afterward', async () => {
  const card = props();
  const view = mount({ ...card, draft: { ...card.draft, targetSource: 'ONLINE_GLOBAL' } });
  await ready();
  expect(screen.getByText(sources.ONLINE_GLOBAL)).toBeTruthy();
  await choose('aiOps.hosts', 'Gamma (h3)');
  await waitFor(() => expect(scopePreview().textContent).toContain('Gamma (h3)'));
  expect(screen.queryByText(sources.ONLINE_GLOBAL)).toBeNull();
  expect(screen.getByText(sources.edited)).toBeTruthy();
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetIds: ['h1', 'h3'], expectedGenerations: { h1: 7, h3: 9 } });
  view.rerender(editorFor({ ...card, draft: { ...card.draft, version: 2, targetSource: 'HINT' } }));
  expect(screen.queryByText(sources.HINT)).toBeNull();
  expect(screen.getByText(sources.edited)).toBeTruthy();
  view.rerender(editorFor({ ...card, draft: { ...card.draft, version: 3, targetSource: 'MANUAL',
    fields: { ...card.draft.fields, targetIds: ['h1', 'h3'] } } }));
  expect(screen.getByText(sources.MANUAL)).toBeTruthy();
  expect(screen.queryByText(sources.edited)).toBeNull();
  await choose('aiOps.targetType', 'aiOps.networkOnly');
  expect(screen.getByText(sources.edited)).toBeTruthy();
  await waitFor(() => expect(scopePreview().textContent).toContain(scopeCopy.network));
  expect(scopePreview().textContent).not.toContain(sources.current);
});

it.each(['ONLINE_EMPTY', 'ONLINE_LIMIT'] as const)('leaves %s empty until explicit selection', async targetSource => {
  const card = props({ targetIds: [], targetType: undefined });
  mount({ ...card, draft: { ...card.draft, targetSource } });
  expect(screen.getByText(sources[targetSource])).toBeTruthy();
  expect(submitButton().disabled).toBe(true);
  expect(card.onEdit).not.toHaveBeenCalled();
  await choose('aiOps.hosts', 'Beta (h2)');
  await ready();
  expect(screen.queryByText(sources[targetSource])).toBeNull();
  expect(scopePreview().textContent).toContain('Beta (h2) · Latest status: status.host.online');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetIds: ['h2'], expectedGenerations: { h2: 8 } });
});

it('does not infer legacy sources from the objective or display an online source for a cluster', async () => {
  const card = props({ objective: sources.ONLINE_GLOBAL, targetType: 'cluster', targetIds: ['7'] });
  const view = mount(card);
  await ready();
  expect(screen.getByText(sources.unknown)).toBeTruthy();
  view.rerender(editorFor({ ...card, draft: { ...card.draft, targetSource: 'ONLINE_GLOBAL' } }));
  expect(screen.getByText(sources.unknown)).toBeTruthy();
  expect(scopePreview().textContent).not.toContain(sources.current);
  expect(scopePreview().textContent).toContain('Production (7)');
});

it('provides distinct source and status copy in each supported language', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    expect(Object.keys(targetCopy[code]).sort()).toEqual(Object.keys(sources).sort());
    expect(new Set(Object.values(targetCopy[code]).map(value => value.trim()).filter(Boolean)).size).toBe(Object.keys(sources).length);
  }
});

it('offers a same-target plan without claiming it, then flushes edits and submits one new AI setup', async () => {
  http.get.mockResolvedValue(ok([plan, { ...plan, id: 23, targetIds: ['h2'] },
    { ...plan, id: 27, name: 'Disk', objective: 'Monitor disk' }]));
  const card = props({ model: 'watch-v1', reasoningEffort: 'high' });
  const flush = deferred<{ id: string; version: number }>();
  card.beforeSubmit.mockReturnValueOnce(flush.promise);
  mount(card);
  const link = await screen.findByRole('link', { name: /CPU alarms/ });
  expect(link.getAttribute('href')).toBe('/ai/ops/plans/18');
  expect(screen.getAllByRole('link')).toHaveLength(1);
  expect(screen.getByText('aiOps.paused')).toBeTruthy();
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(screen.queryByText('aiOps.manualSetup')).toBeNull();
  expect(screen.getByText('Monitor model')).toBeTruthy();
  expect(screen.getByText(/opsPlanForm.thisPlan/)).toBeTruthy();
  expect(card.onEdit).not.toHaveBeenCalled();
  const approve = screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' });
  expect(approve.getAttribute('aria-checked')).toBe('true');
  for (const level of ['low', 'medium', 'high']) {
    expect(screen.getByRole<HTMLInputElement>('checkbox', { name: `workspace.autoApprove.risk.${level}.label` }).checked)
      .toBe(level !== 'high');
  }
  expect(card.onEdit).not.toHaveBeenCalled();
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'Another watch' } });
  expect(card.onEdit.mock.lastCall?.[0]).not.toHaveProperty('autoApproveLevels');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ name: 'Another watch', model: 'watch-v1', provider: 'primary' });
  const button = screen.getByRole('button', { name: 'opsPlanForm.createAnyway' });
  fireEvent.click(button);
  fireEvent.click(button);
  await waitFor(() => expect(card.beforeSubmit).toHaveBeenCalledTimes(1));
  expect(http.post).not.toHaveBeenCalled();
  await act(async () => flush.resolve({ id: key, version: 5 }));
  expect(http.post).toHaveBeenCalledExactlyOnceWith(path, {
    name: 'Another watch', objective: 'Watch CPU', targetType: 'agent', targetIds: ['h1'], probeIds: [],
    provider: 'primary', model: 'watch-v1', reasoningEffort: 'high', autoConfigure: true,
    enabled: true, notifyCompleted: false, notifyChannels: ['inapp'], autoApproveLevels: ['LOW', 'MEDIUM'],
    incidentScriptLevels: ['LOW', 'MEDIUM'],
  }, { headers: { 'Idempotency-Key': key, 'X-Chat-Draft': key, 'X-Chat-Draft-Version': '5' } });
  expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(31);
  expect(http.put).not.toHaveBeenCalled();
});

it('explains local checks without deriving TCP authority, port or frequency from the objective', async () => {
  const card = props({ objective: 'Check TCP db.example:5432 every 17 seconds from remote.example' });
  mount(card);
  await ready();
  const preview = scopePreview();
  expect(preview.closest('details')).toBeNull();
  expect(preview.textContent).toContain(scopeCopy.local);
  expect(preview.textContent).toContain('Alpha (h1)');
  expect(preview.textContent).toContain(scopeCopy.noTcp);
  expect(document.getElementById(submitButton().getAttribute('aria-describedby')!)?.textContent).toBe(scopeCopy.noTcp);
  expect(preview.textContent).toContain('Frequency: Not set');
  expect(preview.textContent).toContain('monitor.port: Not set');
  expect(preview.textContent).not.toMatch(/db\.example|5432|17|remote\.example/);
  expect(card.onEdit).not.toHaveBeenCalled();
  const risk = (level: string) => screen.getByRole<HTMLInputElement>('checkbox', { name: `workspace.autoApprove.risk.${level}.label` });
  fireEvent.click(risk('medium'));
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  expect(risk('low').checked).toBe(true);
  expect(risk('medium').checked).toBe(false);
  expect(risk('high').checked).toBe(false);
  expect(preview.textContent).toContain(scopeCopy.noTcp);
  await choose('aiOps.targetType', 'aiOps.clusters');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetType: 'cluster', targetIds: [] });
  await waitFor(() => expect(scopePreview().textContent).toContain('aiOps.clusters: Not set'));
  expect(scopePreview().textContent).not.toContain('Alpha');
  await choose('aiOps.clusters', 'Production (7)');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetType: 'cluster', targetIds: ['7'] });
  await waitFor(() => expect(scopePreview().textContent).toContain('Production (7)'));
  expect(scopePreview().textContent).toContain(scopeCopy.cluster);
  expect(scopePreview().textContent).toContain(scopeCopy.noTcp);
  expect(http.post).not.toHaveBeenCalled();
});

it('shows only explicit TCP selections and their ports, keeping the request unchanged', async () => {
  const networkTargets = ['DB.example:05432', '[2001:db8::1]:80', 'https://db.example:8443/path?token=hidden', '2001:db8::2'];
  const card = props({ networkTargets, targetType: null, targetIds: [], objective: 'Check TCP on port 8888' });
  mount(card);
  await ready();
  const preview = scopePreview();
  expect(preview.textContent).toContain(scopeCopy.network);
  expect(preview.textContent).toContain(scopeCopy.tcpOnly);
  expect(preview.textContent).toContain('DB.example:05432 (TCP · monitor.port: 5432)');
  expect(preview.textContent).toContain('[2001:db8::1]:80 (TCP · monitor.port: 80)');
  expect(preview.textContent).not.toMatch(/hidden|8888|monitor.port: 8443|monitor.port: 2/);
  expect(preview.querySelector('button, a, input')).toBeNull();
  expect(card.onEdit).not.toHaveBeenCalled();
  fireEvent.click(submitButton());
  await waitFor(() => expect(card.onAccepted).toHaveBeenCalledWith(31));
  expect(http.post).toHaveBeenCalledOnce();
  expect(http.post.mock.calls[0][1]).toMatchObject({ networkTargets, targetType: null, targetIds: [], probeIds: [] });
});

it('distinguishes URL ports, bare addresses and invalid TCP selections from independent endpoints', async () => {
  mount(props({ targetType: null, targetIds: [], networkTargets: [
    'https://db.example:5432', 'db.example', '2001:db8::10', '[2001:db8::1]', 'db:0', 'db:65536', 'db:000080',
    'user@db.example:80', '[abc]:80', 'db..example:80', 'db?port:80',
  ] }));
  await ready();
  expect(scopePreview().textContent).toContain('TCP monitor.port: Not set');
  expect(scopePreview().textContent).toContain(scopeCopy.noTcp);
  expect(http.post).not.toHaveBeenCalled();
});

it('requires stale targets and an unavailable model to be reselected and keeps a paused plan paused', async () => {
  const card = props({ enabled: false, model: 'missing', provider: 'primary' });
  mount({ ...card, draft: { ...card.draft, staleTargets: true, targetSource: 'ONLINE_GLOBAL' } });
  expect(screen.queryByText(sources.ONLINE_GLOBAL)).toBeNull();
  expect(screen.getByText('opsPlanForm.staleTargets')).toBeTruthy();
  expect(scopePreview().textContent).toContain('aiOps.hosts: Not set');
  expect(screen.getByText('opsPlanForm.modelUnavailable')).toBeTruthy();
  expect(submitButton().disabled).toBe(true);
  await choose('aiOps.hosts', 'Beta (h2)');
  expect(await screen.findByText(sources.edited)).toBeTruthy();
  expect(submitButton().disabled).toBe(true);
  await choose('workspaceModels.formLabel', 'Alternate model');
  fireEvent.click(screen.getByText('workspace.reasoningEffort.low'));
  await ready();
  expect(scopePreview().textContent).toContain('Beta (h2)');
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  fireEvent.click(submitButton());
  await waitFor(() => expect(card.onAccepted).toHaveBeenCalledWith(31));
  expect(http.post.mock.calls[0][1]).toMatchObject({
    enabled: false, autoConfigure: true, targetIds: ['h2'], provider: 'other', model: 'watch-v2', reasoningEffort: 'low',
  });
  expect(http.post.mock.calls[0][1]).not.toHaveProperty('autoApproveLevels');
});

it('keeps the plan defaults, notification edits and network-only scope without saving approval data to drafts', async () => {
  const address = 'https://example.test/status';
  const card = props({ targetType: undefined, targetIds: [], networkTargets: [address] });
  mount(card);
  expect(screen.queryByRole('combobox', { name: 'aiOps.hosts' })).toBeNull();
  expect(screen.getByText('workspaceModels.formInherit')).toBeTruthy();
  expect(screen.getByText('aiOps.notifyRecoveryOff').closest('details')).toBeNull();
  expect(screen.getByText('aiOps.notifyInApp').closest('details')).toBeNull();
  expect(screen.getByText('aiOps.notifyExternalNone').closest('details')).toBeNull();
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  await choose('monitor.notifyChannels', 'scheduled.channel.slack');
  await screen.findByText('aiOps.notifyExternalSelected');
  expect(screen.getByText('aiOps.notifyRecoveryOff')).toBeTruthy();
  fireEvent.click(screen.getByRole('switch', { name: 'aiOps.notifyCompleted' }));
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  expect((await screen.findByText('aiOps.notifyRecoveryOn')).closest('details')).toBeNull();
  expect(screen.getByText('aiOps.notifyExternalSelected').closest('details')).toBeNull();
  expect(screen.queryByText('aiOps.notifyRecoveryOff')).toBeNull();
  expect(screen.queryByText('aiOps.notifyExternalNone')).toBeNull();
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({
    targetType: null, targetIds: [], networkTargets: [address], notifyCompleted: true, notifyChannels: ['inapp', 'slack'],
  });
  await ready();
  fireEvent.click(submitButton());
  await waitFor(() => expect(card.onAccepted).toHaveBeenCalledWith(31));
  expect(http.post.mock.calls[0][1]).toEqual({
    name: 'Watch CPU', objective: 'Watch CPU', targetType: null, targetIds: [], networkTargets: [address], probeIds: [],
    autoApproveLevels: ['LOW', 'MEDIUM'],
    incidentScriptLevels: ['LOW', 'MEDIUM'],
    enabled: true, autoConfigure: true, notifyChannels: ['inapp', 'slack'], notifyCompleted: true,
  });
});

it('protects a model-only change and closes without confirmation after reverting it', async () => {
  const confirm = vi.spyOn(Modal, 'confirm').mockImplementation(() => ({ destroy: vi.fn(), update: vi.fn() }));
  const close = vi.fn();
  render(<MemoryRouter><OpsPlanEditor plan={plan} close={close} saved={vi.fn()} /></MemoryRouter>);
  fireEvent.click(screen.getByText('workspace.reasoningEffort.high'));
  fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
  expect(confirm).toHaveBeenCalledOnce();
  expect(close).not.toHaveBeenCalled();
  act(() => { confirm.mock.calls[0][0].onCancel?.(); });
  fireEvent.click(screen.getByText('workspace.reasoningEffort.default'));
  fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
  expect(close).toHaveBeenCalledTimes(1);
  confirm.mockRestore();
});

it('reveals retained website addresses and focuses the invalid field from the plan summary', async () => {
  http.put.mockResolvedValueOnce({ code: 400, errorCode: 'AI_OPS_NETWORK_TARGET_INVALID' });
  render(<MemoryRouter><OpsPlanEditor plan={{ ...plan, networkTargets: ['https://old.example'] }}
    close={vi.fn()} saved={vi.fn()} /></MemoryRouter>);
  const advanced = screen.getByText('settingsDialog.advanced').closest('details');
  expect(advanced?.open).toBe(false);
  fireEvent.click(submitButton());
  const link = await screen.findByRole('link', { name: 'aiOps.planView.networkTargets' });
  expect(advanced?.open).toBe(true);
  fireEvent.click(link);
  const field = screen.getByRole('combobox', { name: 'aiOps.planView.networkTargets' });
  await waitFor(() => expect(document.activeElement).toBe(field));
  expect(http.put.mock.calls[0][1].networkTargets).toEqual(['https://old.example']);
});

it('keeps in-app notices visible in the modal even when the saved channel list is empty', async () => {
  render(<MemoryRouter><OpsPlanEditor plan={{ ...plan, notifyCompleted: true, notifyChannels: [] }}
    close={vi.fn()} saved={vi.fn()} /></MemoryRouter>);
  expect(screen.getByText('settingsDialog.advanced').closest('details')?.open).toBe(false);
  expect(screen.getByText('aiOps.notifyRecoveryOn').closest('details')).toBeNull();
  expect(screen.getByText('aiOps.notifyExternalNone').closest('details')).toBeNull();
  expect(screen.getByText('aiOps.notifyInApp').closest('details')).toBeNull();
  fireEvent.click(screen.getByText('settingsDialog.advanced'));
  fireEvent.click(screen.getByRole('switch', { name: 'aiOps.notifyCompleted' }));
  await screen.findByText('aiOps.notifyRecoveryOff');
  expect(screen.getByText('aiOps.notifyInApp')).toBeTruthy();
  await choose('monitor.notifyChannels', 'scheduled.channel.slack');
  await screen.findByText('aiOps.notifyExternalSelected');
  expect(screen.getByText('aiOps.notifyInApp')).toBeTruthy();
  expect(http.put).not.toHaveBeenCalled();
});

it('refreshes similar plans on a scope change and ignores an obsolete response', async () => {
  const first = deferred<unknown>();
  http.get.mockReturnValueOnce(first.promise).mockResolvedValueOnce(ok([{ ...plan, id: 46, name: 'Cluster CPU',
    targetType: 'cluster', targetIds: ['7'], enabled: true }]));
  const card = props();
  mount(card);
  await waitFor(() => expect(http.get).toHaveBeenCalledWith(path));
  await choose('aiOps.targetType', 'aiOps.clusters');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetType: 'cluster', targetIds: [] });
  expect(submitButton().disabled).toBe(true);
  await choose('aiOps.clusters', 'Production (7)');
  const link = await screen.findByRole('link', { name: /Cluster CPU/ });
  await act(async () => first.resolve(ok([plan])));
  expect(screen.queryByText(/CPU alarms/)).toBeNull();
  expect(link.getAttribute('href')).toBe('/ai/ops/plans/46');
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetType: 'cluster', targetIds: ['7'] });
  expect(http.post).not.toHaveBeenCalled();
});

it('keeps a lost response check-only even after a 404 and accepts only its own key', async () => {
  const card = props();
  http.post.mockRejectedValueOnce(new Error('lost'));
  const editor = mount(card);
  await ready();
  http.get.mockResolvedValueOnce({ code: 404 }).mockResolvedValueOnce(ok({ ...plan, id: 99, objective: 'Renamed after acceptance' }));
  fireEvent.click(submitButton());
  await screen.findByText('aiOps.saveOutcomeUnknown');
  await screen.findByText('aiOps.saveNotFound');
  expect(submitButton().disabled).toBe(true);
  expect(screen.queryByText('common.edit')).toBeNull();
  expect(card.onAccepted).not.toHaveBeenCalled();
  editor.unmount();
  mount(card);
  expect(submitButton().disabled).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.checkSave' }));
  await waitFor(() => expect(card.onAccepted).toHaveBeenCalledExactlyOnceWith(99));
  expect(http.get.mock.calls.slice(-2)).toEqual([[`${path}/submission/${key}`], [`${path}/submission/${key}`]]);
  expect(http.post).toHaveBeenCalledTimes(1);
});

it('retains draft opt-outs across remounts without restoring higher privileges', async () => {
  const card = props();
  const first = mount(card);
  const risk = (level: string) => screen.getByRole<HTMLInputElement>('checkbox', { name: `workspace.autoApprove.risk.${level}.label` });
  fireEvent.click(risk('medium'));
  fireEvent.click(risk('high'));
  first.unmount();
  const reopened = mount(card);
  expect(risk('low').checked).toBe(true);
  expect(risk('medium').checked).toBe(false);
  expect(risk('high').checked).toBe(false);
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  reopened.unmount();
  mount(card);
  expect(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }).getAttribute('aria-checked')).toBe('false');
  expect(card.onEdit).not.toHaveBeenCalled();
  await ready();
});

it('clears approval for a separate plan request in the same open editor', async () => {
  http.post.mockRejectedValueOnce(new Error('Response lost'));
  http.get.mockRejectedValueOnce(new Error('Offline'));
  const saved = vi.fn();
  render(<MemoryRouter><VerifiedSessionContext.Provider value={{ userId: 12, epoch: http.epoch }}>
    <OpsPlanEditor plan={null} close={vi.fn()} saved={saved} />
  </VerifiedSessionContext.Provider></MemoryRouter>);
  await choose('aiOps.hosts', 'Alpha');
  fireEvent.change(screen.getByLabelText('aiOps.objective'), { target: { value: 'Watch CPU' } });
  const submit = () => screen.getByRole('button', { name: 'aiOps.saveAndInitialize' });
  const high = () => screen.getByRole<HTMLInputElement>('checkbox', { name: 'workspace.autoApprove.risk.high.label' });
  fireEvent.click(high());
  fireEvent.click(submit());
  await screen.findByText('aiOps.plansUnavailable');
  const [, first, config] = http.post.mock.calls[0];
  const firstKey = config.headers['Idempotency-Key'];
  expect(firstKey).toMatch(/^[\w.:-]{16,128}$/);
  expect(first.autoApproveLevels).toEqual(['LOW', 'MEDIUM', 'HIGH']);
  expect(http.get).toHaveBeenCalledExactlyOnceWith(`${path}/submission/${firstKey}`);

  fireEvent.click(screen.getByRole('button', { name: 'Start a separate request' }));
  expect(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }).getAttribute('aria-checked')).toBe('false');
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  expect(high().checked).toBe(false);
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  expect(http.post).toHaveBeenCalledOnce();
  fireEvent.click(submit());
  await waitFor(() => expect(saved).toHaveBeenCalledOnce());
  expect(http.post).toHaveBeenCalledTimes(2);
  const [, second, nextConfig] = http.post.mock.calls[1];
  expect(nextConfig.headers['Idempotency-Key']).toMatch(/^[\w.:-]{16,128}$/);
  expect(nextConfig.headers['Idempotency-Key']).not.toBe(firstKey);
  expect(second).toMatchObject({ objective: 'Watch CPU', targetIds: ['h1'] });
  expect(second).not.toHaveProperty('autoApproveLevels');
});

it('reports a plan draft conflict after a rejected creation without locking the reopened card', async () => {
  http.post.mockResolvedValueOnce({ code: 409, errorCode: 'CHAT_DRAFT_CHANGED' });
  const card = { ...props(), onConflict: vi.fn() };
  const editor = mount(card);
  await ready();
  fireEvent.click(submitButton());
  await screen.findByText('opsPlanForm.draftChanged');
  expect(card.onConflict).toHaveBeenCalledOnce();
  expect(card.onAccepted).not.toHaveBeenCalled();
  editor.unmount();
  mount(card);
  await ready();
  expect(screen.queryByText('aiOps.saveOutcomeUnknown')).toBeNull();
  expect(http.get).not.toHaveBeenCalledWith(`${path}/submission/${key}`);
  expect(http.post).toHaveBeenCalledOnce();
});

it('releases a reopened plan card when the detached editor receives a rollback', async () => {
  const reply = deferred<{ code: number; errorCode: string }>();
  http.post.mockReturnValueOnce(reply.promise);
  const card = { ...props(), onConflict: vi.fn() };
  const editor = mount(card);
  await ready();
  fireEvent.click(submitButton());
  await waitFor(() => expect(http.post).toHaveBeenCalledOnce());
  editor.unmount();
  mount({ ...card, draft: { ...card.draft, version: 5 } });
  expect(submitButton().disabled).toBe(true);
  await act(async () => reply.resolve({ code: 409, errorCode: 'CHAT_DRAFT_CHANGED' }));
  await ready();
  expect(screen.queryByText('aiOps.saveOutcomeUnknown')).toBeNull();
  expect(card.onConflict).not.toHaveBeenCalled();
  expect(card.onAccepted).not.toHaveBeenCalled();
  expect(http.post).toHaveBeenCalledOnce();
});

it('retains local input and focuses the summary only after an unsuccessful draft check', async () => {
  const card = props({ targetIds: ['gone'] });
  card.beforeSubmit.mockRejectedValueOnce(new Error('conflict'));
  mount(card);
  await screen.findByText('aiOps.feedback.targetUnavailable');
  expect(submitButton().disabled).toBe(true);
  fireEvent.click(screen.getByTitle('gone').querySelector('.ant-select-selection-item-remove')!);
  await choose('aiOps.hosts', 'Alpha (h1)');
  const name = screen.getByLabelText<HTMLInputElement>('aiOps.name');
  fireEvent.change(name, { target: { value: 'Still my edits' } });
  expect(card.onEdit.mock.lastCall?.[0]).toMatchObject({ targetIds: ['h1'], expectedGenerations: { h1: 7 } });
  await ready();
  expect(screen.queryByText('opsPlanForm.draftChanged')).toBeNull();
  fireEvent.click(submitButton());
  const error = await screen.findByText('opsPlanForm.draftChanged');
  expect(document.activeElement).toBe(error.closest('[tabindex="-1"]'));
  expect(name.value).toBe('Still my edits');
  expect(http.post).not.toHaveBeenCalled();
});

it('does not submit a delayed draft verification after the session changes', async () => {
  const card = props();
  const pending = deferred<{ id: string; version: number }>();
  card.beforeSubmit.mockReturnValue(pending.promise);
  mount(card);
  await ready();
  fireEvent.click(submitButton());
  await waitFor(() => expect(card.beforeSubmit).toHaveBeenCalledTimes(1));
  http.epoch++;
  await act(async () => pending.resolve({ id: key, version: 1 }));
  expect(http.post).not.toHaveBeenCalled();
  expect(card.onAccepted).not.toHaveBeenCalled();
});

it('fences edits with the opened approval revision and preserves edits after a conflict', async () => {
  const saved = vi.fn();
  http.put.mockResolvedValueOnce({ code: 409, errorCode: 'AI_OPS_PLAN_CHANGED' }).mockResolvedValueOnce(ok(plan));
  render(<MemoryRouter><OpsPlanEditor plan={{ ...plan, autoApproveLevels: ['LOW', 'MEDIUM'] }} close={vi.fn()} saved={saved} /></MemoryRouter>);
  fireEvent.change(screen.getByLabelText('aiOps.name'), { target: { value: 'Name edit' } });
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  fireEvent.click(submitButton());
  await screen.findByText('opsPlanForm.approvalChanged');
  expect(http.put).toHaveBeenCalledExactlyOnceWith(`${path}/18`, expect.objectContaining({
    name: 'Name edit', autoApproveLevels: [],
  }), { headers: { 'X-Plan-Version': '8', 'X-Approval-Revision': '3' } });
  expect(saved).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' }));
  fireEvent.click(submitButton());
  await waitFor(() => expect(saved).toHaveBeenCalledWith(plan));
  expect(http.put.mock.calls[1][2]).toEqual({ headers: { 'X-Plan-Version': '8', 'X-Approval-Revision': '3' } });
  expect(http.put.mock.calls[1][1]).not.toHaveProperty('autoApproveLevels');
  expect(http.put.mock.calls[1][1].name).toBe('Name edit');
});
