import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import en from '../../i18n/locales/en-US.json';
import { classificationGuideFor } from '../../i18n/classificationGuide';
import { inventoryDetailExperienceFor } from '../../i18n/inventoryDetailExperience';
import ClusterDetailPage from './ClusterDetailPage';
import { addClusterAgents, deleteCluster, getClassificationPreview, getClusterDetail, removeClusterAgents, updateCluster } from '../../api/cluster';
import type { ClassificationPreview, ClassificationPreviewItem } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getRuleTemplates } from '../../api/clusterRules';

vi.mock('../../api/cluster', () => ({
  getClusterDetail: vi.fn(),
  getClassificationPreview: vi.fn(),
  createCluster: vi.fn(),
  updateCluster: vi.fn(),
  deleteCluster: vi.fn(),
  removeClusterAgent: vi.fn(),
  removeClusterAgents: vi.fn(),
  addClusterAgents: vi.fn(),
  updateClusterAgentFields: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/clusterRules', () => ({ getRuleTemplates: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const i18n = createInstance();
const guide = classificationGuideFor('en-US');
const detailText = inventoryDetailExperienceFor('en-US');
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: {
  ...en, classificationGuide: guide, inventoryDetailExperience: detailText,
} } } });

const detail = {
  code: 200,
  data: {
    id: 3, name: 'Real cluster', description: 'Summary', createdBy: 1,
    createdAt: '2026-11-28T10:00:00',
    agents: [
      { id: 'a', hostname: 'host-a', ip: '10.0.0.1', status: 1, cpuUsage: 20, memUsage: 40, diskUsage: 60, agentVersion: '1.2.2' },
      { id: 'b', hostname: 'host-b', ip: '10.0.0.2', status: 0, agentVersion: '1.2.2' },
    ],
    customFields: [{ id: 10, label: 'Environment', type: 'text', options: [], required: true, sortOrder: 0 }],
    memberFieldValues: { a: { '10': 'production' }, b: { '10': 'staging' } },
  },
};

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getClusterDetail).mockResolvedValue(detail as never);
  vi.mocked(removeClusterAgents).mockResolvedValue({ code: 200 } as never);
  vi.mocked(deleteCluster).mockResolvedValue({ code: 200 } as never);
  vi.mocked(updateCluster).mockResolvedValue({ code: 200 } as never);
  vi.mocked(getRuleTemplates).mockResolvedValue({ code: 200, message: '', data: [] });
});
afterEach(cleanup);

function show() {
  render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={['/cluster/3']}><Routes>
    <Route path="/cluster/:id" element={<ClusterDetailPage />} />
    <Route path="/cluster/rules/new" element={<EditorLocation />} />
    <Route path="/cluster" element={<div>cluster-list</div>} />
  </Routes></MemoryRouter></I18nextProvider>);
}

function EditorLocation() {
  const { pathname, search } = useLocation();
  return <div>{pathname + search}</div>;
}

it('shows the roster, connection totals, host fields and average resource usage', async () => {
  show();
  expect((await screen.findAllByText('Real cluster')).length).toBeGreaterThan(0);
  expect(screen.getByText('Summary')).toBeTruthy();
  expect(screen.getByText('1 online')).toBeTruthy();
  expect(screen.getByText('1 offline')).toBeTruthy();
  const first = (await screen.findByRole('button', { name: 'host-a' })).closest('tr')!;
  const second = (await screen.findByRole('button', { name: 'host-b' })).closest('tr')!;
  fireEvent.click(within(first).getByText(en.cluster.customFields.title));
  fireEvent.click(within(second).getByText(en.cluster.customFields.title));
  expect(within(first).getByText('production')).toBeTruthy();
  expect(within(second).getByText('staging')).toBeTruthy();
  expect(screen.getAllByText('CPU').length).toBeGreaterThan(0);
  expect(screen.getByText('host-a')).toBeTruthy();
  expect(screen.getByText('host-b')).toBeTruthy();
});

it('edits the cluster from its detail page', async () => {
  show();
  fireEvent.click(await screen.findByRole('button', { name: en.common.actions }));
  fireEvent.click(await screen.findByRole('menuitem', { name: en.cluster.edit }));
  const dialog = await screen.findByRole('dialog');
  fireEvent.change(within(dialog).getByLabelText(en.cluster.field.name), { target: { value: 'Renamed cluster' } });
  fireEvent.click(within(dialog).getByRole('button', { name: en.common.confirm }));
  await waitFor(() => expect(updateCluster).toHaveBeenCalledWith(3, expect.objectContaining({ name: 'Renamed cluster' })));
});

it('batch-removes selected hosts and deletes the cluster from the detail page', async () => {
  show();
  await screen.findByText('host-a');
  const checks = screen.getAllByRole('checkbox');
  fireEvent.click(checks[1]);
  fireEvent.click(screen.getByRole('button', { name: new RegExp(en.cluster.detail.removeSelected) }));
  fireEvent.click((await screen.findAllByRole('button', { name: en.common.confirm })).at(-1)!);
  await waitFor(() => expect(removeClusterAgents).toHaveBeenCalledWith(3, ['a']));

  fireEvent.click(screen.getByRole('button', { name: en.common.actions }));
  fireEvent.click(await screen.findByRole('menuitem', { name: en.cluster.detail.delete }));
  fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: en.common.confirm }));
  await waitFor(() => expect(deleteCluster).toHaveBeenCalledWith(3));
  expect(await screen.findByText('cluster-list')).toBeTruthy();
});

it('filters cluster member hosts by hostname query', async () => {
  show();
  await screen.findByText('host-a');
  const search = screen.getByLabelText(en.cluster.addHosts.search);
  fireEvent.change(search, { target: { value: 'host-b' } });
  expect(screen.queryByText('host-a')).toBeNull();
  expect(screen.getByText('host-b')).toBeTruthy();
});

it('jumps to the last roster page, resets on a version filter, and exposes shared table settings', async () => {
  const agents = Array.from({ length: 48 }, (_, index) => ({
    ...detail.data.agents[0],
    id: `agent-${index + 1}`, hostname: `node-${index + 1}`, agentVersion: index === 47 ? '9.9.9' : '1.2.2',
  }));
  vi.mocked(getClusterDetail).mockResolvedValue({ ...detail, data: { ...detail.data, agents } } as never);
  show();
  expect(await screen.findByText('1–20 / 48')).toBeTruthy();
  const jump = screen.getByRole('textbox', { name: 'Go to' });
  fireEvent.change(jump, { target: { value: '3' } });
  fireEvent.keyDown(jump, { key: 'Enter', keyCode: 13 });
  fireEvent.keyUp(jump, { key: 'Enter', keyCode: 13 });
  expect(await screen.findByText('41–48 / 48')).toBeTruthy();
  expect(screen.getByRole('button', { name: 'node-48' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'node-1' })).toBeNull();

  fireEvent.change(screen.getByLabelText(en.cluster.addHosts.search), { target: { value: '9.9.9' } });
  expect(screen.getByText('1 total')).toBeTruthy();
  expect(screen.getByRole('button', { name: 'node-48' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Table settings' }));
  const settings = await screen.findByRole('dialog', { name: 'Table settings' });
  fireEvent.click(within(settings).getByRole('checkbox', { name: en.cluster.agent.status }));
  expect(screen.queryByRole('columnheader', { name: en.cluster.agent.status })).toBeNull();
  expect(screen.getByRole('button', { name: detailText.clearFilters })).toBeTruthy();
  fireEvent.click(within(settings).getByRole('button', { name: 'Restore defaults' }));
  expect(screen.getByRole('columnheader', { name: en.cluster.agent.status })).toBeTruthy();
});

const evaluatedAt = '2026-12-08T06:00:00Z';
const match = (agentId: string, hostname: string, member = false): ClassificationPreviewItem => ({
  agentId, hostname, member, generation: 1, decision: 'MATCH', reason: 'DISTRIBUTION_UBUNTU', source: 'OS_RELEASE', observedAt: evaluatedAt,
});
const preview = (template: ClassificationPreview['template'], items: ClassificationPreviewItem[]) => ({
  code: 200,
  message: '',
  data: {
    template, items, page: 1, size: 20, total: items.length, evaluatedAt, membershipRevision: 2,
    counts: {
      match: items.filter(item => item.decision === 'MATCH').length,
      miss: items.filter(item => item.decision === 'MISS').length,
      unknown: items.filter(item => item.decision === 'UNKNOWN').length,
      members: items.filter(item => item.member).length,
    },
  },
});

async function openPreview() {
  const trigger = await screen.findByRole('button', { name: en.classification.title });
  expect(getClassificationPreview).not.toHaveBeenCalled();
  fireEvent.click(trigger);
  return screen.getByRole('region', { name: en.classification.title });
}

async function choosePreview(region: ReturnType<typeof within>, name: string) {
  fireEvent.mouseDown(region.getByRole('combobox', { name: en.classification.templateLabel }));
  fireEvent.click(await screen.findByRole('option', { name: new RegExp(`^${name}`) }));
}

it('offers the shared guide, directs incomplete starters to the editor, and previews only supported template IDs', async () => {
  vi.mocked(getRuleTemplates).mockResolvedValue({ code: 200, message: '', data: [{
    id: 'saved-7', name: 'Saved detection rule', rule: { operator: 'ALL', conditions: [{ type: 'TAG', tagId: 7 }] },
  }] });
  vi.mocked(getClassificationPreview).mockResolvedValueOnce(preview('UBUNTU', []))
    .mockResolvedValueOnce(preview('custom:saved-7', []));
  show();
  const region = within(await openPreview());
  fireEvent.click(region.getByRole('button', { name: guide.title }));
  const modal = within(await screen.findByRole('dialog'));
  expect(modal.getByText(guide.previewIntro)).toBeTruthy();
  expect(modal.getByText(guide.manualPreviewAdd)).toBeTruthy();
  expect(modal.getByRole('link', { name: guide.openEditor }).getAttribute('href')).toBe('/cluster/rules/new?returnCluster=3');
  expect(modal.getByRole('link', { name: guide.openChat }).getAttribute('href')).toBe('/ai/chat?ruleCluster=create');
  fireEvent.click(modal.getByRole('button', { name: en.common.close }));
  expect(region.getAllByRole('combobox')).toHaveLength(1);
  expect(getClassificationPreview).not.toHaveBeenCalled();
  await choosePreview(region, 'Operating System');
  expect(getClassificationPreview).toHaveBeenCalledWith(3, 'UBUNTU', 1, 20, expect.any(AbortSignal));
  await choosePreview(region, 'Saved detection rule');
  expect(getClassificationPreview).toHaveBeenCalledTimes(2);
  expect(getClassificationPreview).toHaveBeenLastCalledWith(3, 'custom:saved-7', 1, 20, expect.any(AbortSignal));
  await choosePreview(region, 'Software Tag Detection');
  expect(await screen.findByText('/cluster/rules/new?returnCluster=3&template=software-tag')).toBeTruthy();
  expect(getClassificationPreview).toHaveBeenCalledTimes(2);
  expect(addClusterAgents).not.toHaveBeenCalled();
});

it('previews matches and unknowns read-only and validates the selected candidates in the existing add flow', async () => {
  const hosts = [
    { id: 'c', hostname: 'new-ubuntu', generation: 1, status: 1 },
    { id: 'd', hostname: 'replaced-ubuntu', generation: 2, status: 1 },
    { id: 'e', hostname: 'another-ubuntu', generation: 1, status: 1 },
  ];
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: hosts } as never);
  let added = false;
  const addedDetail = { ...detail, data: { ...detail.data, agents: [...detail.data.agents, hosts[0]] } };
  vi.mocked(getClusterDetail).mockImplementation(async () => (added ? addedDetail : detail) as never);
  vi.mocked(addClusterAgents).mockImplementation(async () => {
    added = true;
    return { code: 200 } as never;
  });
  vi.mocked(getClassificationPreview).mockResolvedValue(preview('UBUNTU', [
    { agentId: 'u', hostname: 'unknown-host', generation: 1, member: false, decision: 'UNKNOWN', reason: 'EVIDENCE_STALE' },
    match('a', 'host-a', true),
    ...hosts.map(host => match(host.id, host.hostname)),
  ]));
  show();
  const region = within(await openPreview());
  expect(getClassificationPreview).not.toHaveBeenCalled();
  await choosePreview(region, 'Operating System');
  expect(await region.findByText(en.classification.reason.EVIDENCE_STALE)).toBeTruthy();
  expect(region.getByText(en.classification.member)).toBeTruthy();
  expect(region.queryByRole('checkbox', { name: 'host-a' })).toBeNull();
  expect(region.queryByRole('checkbox', { name: 'unknown-host' })).toBeNull();
  fireEvent.click(region.getByRole('checkbox', { name: guide.selectPageMatches }));
  for (const host of hosts) expect((region.getByRole('checkbox', { name: host.hostname }) as HTMLInputElement).checked).toBe(true);
  expect(getClassificationPreview).toHaveBeenCalledWith(3, 'UBUNTU', 1, 20, expect.any(AbortSignal));
  expect(addClusterAgents).not.toHaveBeenCalled();
  fireEvent.click(region.getByRole('button', { name: en.classification.review }));
  const dialog = within(await screen.findByRole('dialog'));
  expect((await dialog.findByRole('checkbox', { name: 'new-ubuntu' }) as HTMLInputElement).checked).toBe(true);
  expect(dialog.queryByRole('checkbox', { name: 'replaced-ubuntu' })).toBeNull();
  expect(dialog.getByText(en.classification.candidatesChanged)).toBeTruthy();
  fireEvent.click(dialog.getByRole('button', { name: en.cluster.addHosts.submit }));
  expect(await dialog.findByText('Fill required fields: Environment')).toBeTruthy();
  expect(addClusterAgents).not.toHaveBeenCalled();
  fireEvent.change(dialog.getByRole('textbox', { name: 'Environment' }), { target: { value: 'production' } });
  await act(async () => { fireEvent.click(dialog.getByRole('button', { name: en.cluster.addHosts.submit })); });
  expect(addClusterAgents).toHaveBeenCalledWith(3, ['c', 'e'], { '10': 'production' }, { c: 1, e: 1 });
  expect(await screen.findByText(en.cluster.partial)).toBeTruthy();
  expect(screen.queryByText(en.classification.membersVerified)).toBeNull();
  expect(await screen.findByRole('button', { name: 'new-ubuntu' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'another-ubuntu' })).toBeNull();
});

it('cancels an older template request and ignores its late response', async () => {
  let finish!: (value: ReturnType<typeof preview>) => void;
  vi.mocked(getClassificationPreview).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
    .mockResolvedValueOnce(preview('MYSQL_SYSTEM_PACKAGE', [
      { agentId: 'x', hostname: 'missing-package-source', generation: 1, member: false, decision: 'UNKNOWN', reason: 'SOURCE_UNSUPPORTED' },
    ]));
  show();
  const region = within(await openPreview());
  await choosePreview(region, 'Operating System');
  await choosePreview(region, en.classification.template.MYSQL_SYSTEM_PACKAGE);
  expect(await region.findByText(en.classification.reason.SOURCE_UNSUPPORTED)).toBeTruthy();
  expect(vi.mocked(getClassificationPreview).mock.calls[0][4].aborted).toBe(true);
  await act(async () => { finish(preview('UBUNTU', [match('x', 'old-ubuntu-result')])); });
  expect(region.queryByText('old-ubuntu-result')).toBeNull();
  expect(region.getByText('missing-package-source')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: en.classification.title }));
  expect(screen.queryByRole('region', { name: en.classification.title })).toBeNull();
  expect(vi.mocked(getClassificationPreview).mock.calls[1][4].aborted).toBe(true);
  expect(addClusterAgents).not.toHaveBeenCalled();
});

it.each([1, 2])('keeps manual add usable for %i host(s) without a classification preview', async count => {
  const manualHosts = [
    { id: 'x', hostname: 'manual-x', status: 1 },
    { id: 'y', hostname: 'manual-y', status: 0 },
  ];
  const selected = manualHosts.slice(0, count);
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [...detail.data.agents, ...manualHosts] } as never);
  vi.mocked(getClusterDetail).mockResolvedValueOnce(detail as never)
    .mockResolvedValue({ ...detail, data: { ...detail.data, agents: [...detail.data.agents, ...selected] } } as never);
  vi.mocked(addClusterAgents).mockResolvedValue({ code: 200 } as never);
  show();
  const add = await screen.findByRole('button', { name: new RegExp(en.cluster.detail.addHosts) });
  await waitFor(() => expect((add as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(add);
  const dialog = within(await screen.findByRole('dialog'));
  for (const host of selected) fireEvent.click(await dialog.findByRole('checkbox', { name: host.hostname }));
  expect(dialog.queryByRole('checkbox', { name: /host-a/ })).toBeNull();
  fireEvent.change(dialog.getByRole('textbox', { name: 'Environment' }), { target: { value: 'test' } });
  fireEvent.click(dialog.getByRole('button', { name: en.cluster.addHosts.submit }));
  await waitFor(() => expect(addClusterAgents).toHaveBeenCalledWith(3, selected.map(host => host.id), { '10': 'test' }));
  expect(await screen.findByText(en.classification.membersVerified)).toBeTruthy();
  expect(getClassificationPreview).not.toHaveBeenCalled();
});
