import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import en from '../../i18n/locales/en-US.json';
import { classificationGuideFor } from '../../i18n/classificationGuide';
import { inventoryDetailExperienceFor } from '../../i18n/inventoryDetailExperience';
import ClusterPage from './index';
import ClusterRuleEditor from './ClusterRuleEditor';
import ClusterDetailPage from './ClusterDetailPage';
import { getClassificationPreview, getClusterDetail, getClusterList } from '../../api/cluster';
import {
  getClusterRule, getClusterRuleBatches, getClusterRuleBatchHosts, getClusterRulePreviewHosts, pauseClusterRule,
  getRuleTemplates, pinClusterRuleHost, previewClusterRule, publishClusterRule, resumeClusterRule, retryClusterRule, unpinClusterRuleHost,
  saveRuleTemplate, startRuleShellTest,
} from '../../api/clusterRules';
import { getHostList } from '../../api/host';
import { getTagList } from '../../api/tag';
import { getScript, getScriptList } from '../../api/script';
import { getUserDirectory } from '../../api/system';
import type { Agent, ApiResponse, ClusterCustomField, ClusterDetailVO, Script } from '../../types';
import type { ClusterRule, RuleBatch, RuleHostResult, RulePreview } from '../../types/clusterRules';

vi.mock('../../api/cluster', () => ({
  getClassificationPreview: vi.fn(), getClusterDetail: vi.fn(), getClusterList: vi.fn(), deleteCluster: vi.fn(), updateCluster: vi.fn(),
  removeClusterAgent: vi.fn(), removeClusterAgents: vi.fn(), createCluster: vi.fn(),
}));
vi.mock('../../api/clusterRules', () => ({
  getClusterRule: vi.fn(), getClusterRuleBatches: vi.fn(), getClusterRuleBatchHosts: vi.fn(), getClusterRulePreviewHosts: vi.fn(),
  pauseClusterRule: vi.fn(), resumeClusterRule: vi.fn(), refreshClusterRule: vi.fn(), retryClusterRule: vi.fn(),
  previewClusterRule: vi.fn(), publishClusterRule: vi.fn(), pinClusterRuleHost: vi.fn(), unpinClusterRuleHost: vi.fn(),
  getRuleTemplates: vi.fn(), saveRuleTemplate: vi.fn(), deleteRuleTemplate: vi.fn(),
  startRuleShellTest: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../../api/script', () => ({ getScript: vi.fn(), getScriptList: vi.fn() }));
vi.mock('../../api/system', () => ({ getUserDirectory: vi.fn() }));
Object.defineProperty(window, 'matchMedia', {
  writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
});
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const text = en.ruleCluster;
const guide = classificationGuideFor('en-US');
const detailText = inventoryDetailExperienceFor('en-US');
const conditions = en.ruleConditions;
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: {
  ...en, classificationGuide: guide, inventoryDetailExperience: detailText,
} } } });

const now = '2026-12-08T09:30:00Z';
const member = { id: 'a', hostname: 'current-worker', generation: 2, status: 1 } as Agent;
const candidate = { id: 'b', hostname: 'new-worker', generation: 3, status: 1 } as Agent;
const environment: ClusterCustomField = { id: 4, label: 'Environment', required: true, type: 'text', options: [], sortOrder: 0 };
const createDetail = (agents = [member]): ClusterDetailVO => ({
  id: 32, name: 'Rule cluster', description: '', createdBy: 1, agents, customFields: [environment],
  ruleSummary: { type: 'RULE', status: 'ENABLED', schedule: { frequency: 'DAILY', time: '03:00', zone: 'UTC' }, nextRefreshAt: now, reason: null },
});
const createRule = (changes: Partial<ClusterRule> = {}): ClusterRule => ({
  clusterId: 32, name: 'Rule cluster', description: '', ruleVersion: 4, executorId: 1, status: 'ENABLED', reason: null,
  rule: { operator: 'ALL', conditions: [{ type: 'UBUNTU' }] },
  schedule: { frequency: 'DAILY', time: '03:00', zone: 'UTC' }, autoAddFieldValues: { '4': 'Production' },
  membershipRevision: 2, nextRefreshAt: now, activeBatch: null, latestSuccessfulBatch: null, pinnedAgentIds: [], ...changes,
});
const batch = (status: RuleBatch['status'], id: number, changes: Partial<RuleBatch> = {}): RuleBatch => ({
  id, ruleVersion: 4, trigger: 'MANUAL', status, queuedAt: now, finishedAt: now, reason: null,
  counts: null, membershipRevision: null, retryOfBatchId: null, ...changes,
});
const counts = { add: 1, remove: 0, retain: 0, unknown: 1 };
const resultHost: RuleHostResult = {
  agentId: member.id, hostname: member.hostname, generation: member.generation!, member: true, fixed: false,
  decision: 'UNKNOWN', impact: 'UNKNOWN', reason: 'AGENT_NOT_CONNECTED', source: null, observedAt: null,
};
const ok = <T,>(data: T): ApiResponse<T> => ({ code: 200, message: '', data });
const paged = <T,>(items: T[]) => ok({ items, page: 1, size: 20, total: items.length });
const preview = (previewId = 'preview-1'): RulePreview => ({
  previewId, counts, expiresAt: new Date(Date.now() + 60_000).toISOString(), evaluatedAt: now, membershipRevision: 2,
  nextRefreshAt: now, taskReferences: { complete: false, items: [] },
});

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getClusterDetail).mockResolvedValue(ok(createDetail()));
  vi.mocked(getClusterRule).mockResolvedValue(ok(createRule()));
  vi.mocked(getClusterRuleBatches).mockResolvedValue(paged([]));
  vi.mocked(getClusterRuleBatchHosts).mockResolvedValue(paged([resultHost]));
  vi.mocked(getClusterRulePreviewHosts).mockImplementation(async (_, impact) => paged(impact === 'UNKNOWN' ? [resultHost] : []));
  vi.mocked(getHostList).mockResolvedValue(ok([member, candidate]));
  vi.mocked(getTagList).mockResolvedValue(ok([]));
  vi.mocked(getRuleTemplates).mockResolvedValue(ok([]));
  vi.mocked(getUserDirectory).mockResolvedValue(ok([]));
});
afterEach(cleanup);

function show(path: string) {
  render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={[path]}><Routes>
    <Route path="/cluster" element={<ClusterPage />} />
    <Route path="/cluster/rules/new" element={<ClusterRuleEditor />} />
    <Route path="/cluster/:id/rule/edit" element={<ClusterRuleEditor />} />
    <Route path="/cluster/:id" element={<ClusterDetailPage />} />
  </Routes></MemoryRouter></I18nextProvider>);
}

it('carries manual fields into a new rule and keeps them in preview after collapsing advanced settings', async () => {
  vi.mocked(getClusterList).mockResolvedValue(ok([]));
  vi.mocked(previewClusterRule).mockResolvedValueOnce(ok(preview()));
  show('/cluster');
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(en.cluster.create) }));
  const dialog = within(screen.getByRole('dialog'));
  fireEvent.change(dialog.getByLabelText(en.cluster.field.name), { target: { value: 'Fleet' } });
  fireEvent.click(dialog.getByRole('button', { name: new RegExp(en.cluster.customFields.addField) }));
  fireEvent.change(dialog.getByLabelText(en.cluster.customFields.label), { target: { value: 'Environment' } });
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: text.type.label }));
  fireEvent.click(await screen.findByText(text.type.RULE, { selector: '.ant-select-item-option-content' }));
  fireEvent.click(dialog.getByRole('button', { name: text.configure }));
  expect(await screen.findByDisplayValue('Environment')).toBeTruthy();
  fireEvent.click(screen.getByText(en.clusterCustomRule.advanced));
  fireEvent.click(screen.getByRole('button', { name: text.addCondition }));
  fireEvent.click(await screen.findByRole('menuitem', { name: conditions.OPERATING_SYSTEM }));
  fireEvent.change(screen.getByRole('textbox', { name: conditions.containsText }), { target: { value: 'Ubuntu' } });
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  await waitFor(() => expect(previewClusterRule).toHaveBeenCalledWith(undefined, expect.objectContaining({
    name: 'Fleet', customFields: [expect.objectContaining({ key: 'field-1', label: 'Environment', type: 'text' })],
  }), expect.any(AbortSignal)));
});

it('creates a rule from the type picker, preserves a stale draft and publishes only the new preview ID', async () => {
  vi.mocked(getClusterList).mockResolvedValue(ok([]));
  vi.mocked(previewClusterRule).mockResolvedValueOnce(ok(preview())).mockResolvedValueOnce(ok(preview('preview-2')));
  vi.mocked(publishClusterRule).mockResolvedValueOnce({ code: 409, errorCode: 'RULE_PREVIEW_CHANGED', message: '', data: null! })
    .mockResolvedValueOnce(ok({ clusterId: 32, ruleVersion: 4, batchId: 1 }));
  show('/cluster');
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(en.cluster.create) }));
  const dialog = within(screen.getByRole('dialog'));
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: text.type.label }));
  fireEvent.click(await screen.findByText(text.type.RULE, { selector: '.ant-select-item-option-content' }));
  fireEvent.click(dialog.getByRole('button', { name: text.configure }));
  const name = await screen.findByRole('textbox', { name: en.cluster.field.name });
  fireEvent.change(name, { target: { value: 'Ubuntu fleet' } });
  fireEvent.click(screen.getByRole('button', { name: text.addCondition }));
  fireEvent.click(await screen.findByRole('menuitem', { name: conditions.OPERATING_SYSTEM }));
  fireEvent.change(screen.getByRole('textbox', { name: conditions.containsText }), { target: { value: 'Ubuntu' } });
  expect(screen.queryByRole('combobox', { name: en.clusterCustomRule.matchMode })).toBeNull();
  const refreshSchedule = screen.getByRole('button', { name: new RegExp(text.schedule.title) });
  expect(refreshSchedule.getAttribute('aria-expanded')).toBe('false');
  expect(refreshSchedule.textContent).toContain('03:00');
  expect(screen.queryByRole('combobox', { name: text.schedule.frequency })).toBeNull();
  fireEvent.click(refreshSchedule);
  expect(screen.getByRole('combobox', { name: text.schedule.frequency })).toBeTruthy();
  fireEvent.click(refreshSchedule);
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  expect(await screen.findByText(text.previewOnly)).toBeTruthy();
  expect(screen.getByText(text.referencesIncomplete)).toBeTruthy();
  expect(await screen.findByText(text.unknownRetained)).toBeTruthy();
  for (const name of Object.values(text.impact)) expect(screen.getByText(name)).toBeTruthy();
  expect(publishClusterRule).not.toHaveBeenCalled();
  expect(previewClusterRule).toHaveBeenCalledWith(undefined, expect.objectContaining({
    name: 'Ubuntu fleet', rule: { operator: 'ALL', conditions: [{ type: 'OPERATING_SYSTEM', fact: { text: 'Ubuntu' } }] },
    autoAddFieldValues: {},
  }), expect.any(AbortSignal));
  fireEvent.click(screen.getByRole('button', { name: text.publish }));
  expect(await screen.findByText(text.error.RULE_PREVIEW_CHANGED)).toBeTruthy();
  expect((screen.getByRole('button', { name: text.publish }) as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: text.backToDraft }));
  expect(await screen.findByDisplayValue('Ubuntu fleet')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  fireEvent.click(await screen.findByRole('button', { name: text.publish }));
  expect(await screen.findByRole('tab', { name: en.clusterWorkspace.memberTab, selected: true })).toBeTruthy();
  expect(publishClusterRule).toHaveBeenLastCalledWith(undefined, 'preview-2', expect.any(AbortSignal));
});

it('opens the shared guide from the list and editor with steps, preserved input and direct links', async () => {
  vi.mocked(getClusterList).mockResolvedValue(ok([]));
  show('/cluster');
  fireEvent.click(await screen.findByRole('button', { name: guide.title }));
  const listGuide = within(await screen.findByRole('dialog'));
  expect(listGuide.getByText(guide.listIntro)).toBeTruthy();
  expect(listGuide.getAllByRole('listitem')).toHaveLength(6);
  expect(listGuide.getByRole('link', { name: guide.knowledge }).getAttribute('href'))
    .toBe('/knowledge?base=kb_system_platform&entry=kbe_system_rule_clusters');
  expect(listGuide.getByRole('link', { name: guide.openChat }).getAttribute('href')).toBe('/ai/chat?ruleCluster=create');
  fireEvent.click(listGuide.getByRole('link', { name: guide.openEditor }));
  const name = await screen.findByRole('textbox', { name: en.cluster.field.name });
  fireEvent.change(name, { target: { value: 'In progress' } });
  fireEvent.click(screen.getByRole('button', { name: guide.title }));
  const editorGuide = within(await screen.findByRole('dialog'));
  expect(editorGuide.getByText(guide.editorIntro)).toBeTruthy();
  expect(editorGuide.getByText(guide.aiApprove)).toBeTruthy();
  fireEvent.click(editorGuide.getByRole('button', { name: guide.returnToEditor }));
  expect(screen.getByDisplayValue('In progress')).toBeTruthy();
  expect(previewClusterRule).not.toHaveBeenCalled();
  expect(publishClusterRule).not.toHaveBeenCalled();
});

it('returns a configured software-tag template to the same manual cluster after saving', async () => {
  const rule = { operator: 'ALL' as const, conditions: [{ type: 'SOFTWARE_TAG' as const, fact: { text: 'PostgreSQL' } }] };
  const saved = { id: 'new-software-check', name: 'My software check', rule };
  vi.mocked(getClusterDetail).mockResolvedValue(ok({ ...createDetail(), ruleSummary: undefined }));
  vi.mocked(getClassificationPreview).mockResolvedValue(ok({
    template: 'custom:new-software-check', items: [], page: 1, size: 20, total: 0,
    evaluatedAt: now, membershipRevision: 0, counts: { match: 0, miss: 0, unknown: 0, members: 0 },
  }));
  vi.mocked(saveRuleTemplate).mockImplementation(async () => {
    vi.mocked(getRuleTemplates).mockResolvedValue(ok([saved]));
    return ok(saved);
  });
  show('/cluster/rules/new?returnCluster=32&template=software-tag');
  fireEvent.change(await screen.findByRole('textbox', { name: conditions.containsText }), { target: { value: 'PostgreSQL' } });
  fireEvent.click(screen.getByRole('button', { name: en.clusterCustomRule.saveTemplate }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByRole('textbox'), { target: { value: saved.name } });
  fireEvent.click(dialog.getByRole('button', { name: en.common.confirm }));
  const back = screen.getByRole('link', { name: guide.returnToPreview });
  await waitFor(() => expect(back.getAttribute('href')).toBe('/cluster/32?classification=1&savedTemplate=new-software-check'));
  fireEvent.click(back);
  const previewPanel = within(await screen.findByRole('region', { name: en.classification.title }));
  expect(await previewPanel.findByText(saved.name)).toBeTruthy();
  expect(getClassificationPreview).toHaveBeenCalledWith(32, 'custom:new-software-check', 1, 20, expect.any(AbortSignal));
  expect(getTagList).not.toHaveBeenCalled();
  expect(publishClusterRule).not.toHaveBeenCalled();
});

it('shows only the blank option and saved templates and still validates manual conditions', async () => {
  vi.mocked(getRuleTemplates).mockResolvedValue(ok([{
    id: 'saved-1', name: 'My database check', rule: { operator: 'ALL', conditions: [{ type: 'MYSQL_SYSTEMD_RUNNING' }] },
  }]));
  vi.mocked(previewClusterRule).mockResolvedValue(ok(preview()));
  show('/cluster/rules/new');
  fireEvent.change(await screen.findByRole('textbox', { name: en.cluster.field.name }), { target: { value: 'Database fleet' } });
  const picker = screen.getByRole('combobox', { name: en.clusterCustomRule.template });
  fireEvent.mouseDown(picker);
  expect((await screen.findAllByRole('option')).map(item => item.textContent))
    .toEqual([en.clusterCustomRule.blank, 'My database check']);
  expect(screen.queryByText('Official templates')).toBeNull();
  fireEvent.click(screen.getByRole('option', { name: en.clusterCustomRule.blank }));
  fireEvent.click(screen.getByRole('button', { name: text.addCondition }));
  fireEvent.click(await screen.findByRole('menuitem', { name: conditions.SOFTWARE_TAG }));
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  expect(await screen.findByText(text.error.DRAFT_INVALID)).toBeTruthy();
  expect(previewClusterRule).not.toHaveBeenCalled();
  fireEvent.change(screen.getByRole('textbox', { name: conditions.containsText }), { target: { value: 'PostgreSQL' } });
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  await waitFor(() => expect(previewClusterRule).toHaveBeenCalledWith(undefined, expect.objectContaining({
    rule: { operator: 'ALL', conditions: [{ type: 'SOFTWARE_TAG', fact: { text: 'PostgreSQL' } }] },
  }), expect.any(AbortSignal)));
});

it('opens Shell incomplete from a starter link, and allows a library script without executing it', async () => {
  const script = { id: 8, name: 'Readiness check', scriptType: 'shell', content: "printf '%s\\n' ready" } as Script;
  vi.mocked(getScriptList).mockResolvedValue(ok([script]));
  vi.mocked(getScript).mockResolvedValue(ok(script));
  show('/cluster/rules/new?template=shell');
  fireEvent.change(await screen.findByRole('textbox', { name: en.cluster.field.name }), { target: { value: 'Ready hosts' } });
  const save = screen.getByRole<HTMLButtonElement>('button', { name: en.clusterCustomRule.saveTemplate });
  expect(save.disabled).toBe(true);
  expect(screen.getByRole<HTMLButtonElement>('button', { name: en.clusterCustomRule.tryOnHost }).disabled).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  expect(await screen.findByText(text.error.DRAFT_INVALID)).toBeTruthy();
  expect(previewClusterRule).not.toHaveBeenCalled();
  fireEvent.mouseDown(screen.getByRole('combobox', { name: en.clusterCustomRule.scriptSource }));
  fireEvent.click(await screen.findByText(en.clusterCustomRule.library, { selector: '.ant-select-item-option-content' }));
  const scriptPicker = await screen.findByRole('combobox', { name: en.clusterCustomRule.chooseScript });
  fireEvent.mouseDown(scriptPicker);
  fireEvent.click(await screen.findByText(script.name, { selector: '.ant-select-item-option-content' }));
  expect(await screen.findByDisplayValue(script.content)).toBeTruthy();
  expect(screen.queryByRole('combobox', { name: en.clusterCustomRule.comparison })).toBeNull();
  expect(save.disabled).toBe(true);
  fireEvent.change(screen.getByRole('textbox', { name: conditions.containsText }), { target: { value: 'ready' } });
  expect(save.disabled).toBe(false);
  expect(startRuleShellTest).not.toHaveBeenCalled();
  expect(publishClusterRule).not.toHaveBeenCalled();
});

it('offers only the two new condition groups and previews a disk threshold', async () => {
  vi.mocked(previewClusterRule).mockResolvedValue(ok(preview()));
  show('/cluster/rules/new');
  fireEvent.change(await screen.findByRole('textbox', { name: en.cluster.field.name }), { target: { value: 'Large disks' } });
  const addCondition = screen.getByRole('button', { name: text.addCondition });
  fireEvent.click(addCondition);
  const menu = within(await screen.findByRole('menu'));
  const groups = Array.from(document.querySelectorAll('.ant-dropdown-menu-item-group-title')).map(group => group.textContent);
  expect(groups).toEqual([conditions.systemGroup, conditions.shellGroup]);
  expect(menu.getAllByRole('menuitem').map(option => option.textContent)).toEqual([
    conditions.OPERATING_SYSTEM, conditions.CPU_CORES, conditions.RAM_TOTAL, conditions.DISK_TOTAL,
    conditions.SOFTWARE_TAG, conditions.shellContains,
  ]);
  fireEvent.click(menu.getByRole('menuitem', { name: conditions.DISK_TOTAL }));
  expect(screen.getByRole('button', { name: text.addCondition })).toBe(addCondition);
  fireEvent.change(screen.getByRole('spinbutton', { name: conditions.sizeGiB }), { target: { value: '512.5' } });
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  await waitFor(() => expect(previewClusterRule).toHaveBeenCalledWith(undefined, expect.objectContaining({
    rule: { operator: 'ALL', conditions: [{ type: 'DISK_TOTAL', fact: { comparison: 'AT_LEAST', amount: 512.5 } }] },
  }), expect.any(AbortSignal)));
  expect(await screen.findByText(`${conditions.DISK_TOTAL} · ${conditions.AT_LEAST} 512.5 GiB`)).toBeTruthy();
});

it('keeps Add condition visible after each addition inside a condition group', async () => {
  show('/cluster/rules/new');
  fireEvent.click(await screen.findByRole('button', { name: text.addGroup }));
  const group = within(screen.getByRole('group', { name: text.conditionGroup }));
  const addCondition = group.getByRole('button', { name: text.addCondition });
  fireEvent.click(addCondition);
  fireEvent.click(await screen.findByRole('menuitem', { name: conditions.OPERATING_SYSTEM }));
  expect(group.getByRole('combobox', { name: text.conditionNumber.replace('{{number}}', '1') })).toBeTruthy();
  fireEvent.click(group.getByRole('button', { name: text.addCondition }));
  fireEvent.click(await screen.findByRole('menuitem', { name: conditions.CPU_CORES }));
  expect(group.getByRole('combobox', { name: text.conditionNumber.replace('{{number}}', '2') })).toBeTruthy();
  expect(group.getByRole('button', { name: text.addCondition })).toBe(addCondition);
});

it('loads and updates a legacy saved template without converting its MySQL or Shell conditions', async () => {
  const existing = {
    id: 'saved-legacy', name: 'Old classifier',
    rule: { operator: 'ANY' as const, conditions: [
      { type: 'MYSQL_DOCKER_RUNNING' as const },
      { type: 'SHELL' as const, shell: { script: 'echo ready', comparison: 'NOT_EQUALS' as const, expected: 'waiting' } },
    ] },
  };
  vi.mocked(getRuleTemplates).mockResolvedValue(ok([existing]));
  vi.mocked(saveRuleTemplate).mockResolvedValue(ok(existing));
  show('/cluster/rules/new');
  fireEvent.mouseDown(await screen.findByRole('combobox', { name: en.clusterCustomRule.template }));
  fireEvent.click(await screen.findByRole('option', { name: existing.name }));
  expect(await screen.findByText(text.condition.MYSQL_DOCKER_RUNNING)).toBeTruthy();
  expect(screen.getByText(en.clusterCustomRule.compare.NOT_EQUALS)).toBeTruthy();
  expect(screen.queryByText(conditions.shellContains)).toBeNull();
  expect(screen.getByDisplayValue('echo ready')).toBeTruthy();
  fireEvent.change(screen.getByRole('textbox', { name: en.clusterCustomRule.expected }), { target: { value: 'paused' } });
  fireEvent.click(screen.getByRole('button', { name: en.clusterCustomRule.updateTemplate }));
  fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: en.common.confirm }));
  await waitFor(() => expect(saveRuleTemplate).toHaveBeenCalledWith({ name: existing.name, rule: {
    operator: 'ANY', conditions: [
      { type: 'MYSQL_DOCKER_RUNNING' },
      { type: 'SHELL', shell: { script: 'echo ready', comparison: 'NOT_EQUALS', expected: 'paused' } },
    ],
  } }, existing.id));
  expect(startRuleShellTest).not.toHaveBeenCalled();
});

it('previews an explicit field removal with no remaining defaults before publishing edits', async () => {
  vi.mocked(previewClusterRule).mockResolvedValueOnce(ok(preview()));
  show('/cluster/32/rule/edit');
  fireEvent.click(await screen.findByText(en.clusterCustomRule.advanced));
  fireEvent.click(await screen.findByRole('checkbox', { name: text.editFieldDefinitions }));
  expect(await screen.findByDisplayValue('Environment')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: en.cluster.customFields.removeField }));
  fireEvent.click(screen.getByRole('button', { name: text.preview }));
  expect(await screen.findByText(text.fieldsRemoved)).toBeTruthy();
  expect(screen.getByText(text.fieldsRemovedHint.replace('{{fields}}', 'Environment'))).toBeTruthy();
  expect(previewClusterRule).toHaveBeenCalledWith(32, expect.objectContaining({
    baseRuleVersion: 4, execution: 'KEEP', customFields: [], autoAddFieldValues: {},
  }), expect.any(AbortSignal));
  expect(publishClusterRule).not.toHaveBeenCalled();
});

it('lets a paused rule publish directly, explaining that confirmation resumes the schedule and refreshes', async () => {
  vi.mocked(getClusterRule).mockResolvedValue(ok(createRule({ status: 'PAUSED', activeBatch: null, nextRefreshAt: null })));
  vi.mocked(previewClusterRule).mockResolvedValue(ok(preview()));
  vi.mocked(publishClusterRule).mockResolvedValue(ok({ clusterId: 32, ruleVersion: 5, batchId: 10 }));
  show('/cluster/32/rule/edit');
  fireEvent.click(await screen.findByRole('button', { name: text.preview }));
  expect(await screen.findByText(text.publishPausedHint)).toBeTruthy();
  const publish = screen.getByRole('button', { name: text.publish }) as HTMLButtonElement;
  expect(publish.disabled).toBe(false);
  fireEvent.click(publish);
  await waitFor(() => expect(publishClusterRule).toHaveBeenCalledWith(32, 'preview-1', expect.any(AbortSignal)));
  expect(resumeClusterRule).not.toHaveBeenCalled();
});

it('keeps the current roster through syncing, pause and resume, and separates a failed retry from an applied receipt', async () => {
  const active = batch('SYNCING', 9, { trigger: 'PUBLISH', finishedAt: null });
  const failed = batch('FAILED', 9, { reason: 'RULE_REFRESH_FAILED' });
  const applied = batch('APPLIED', 8, { counts, membershipRevision: 2 });
  let state = createRule({ activeBatch: active, latestSuccessfulBatch: applied });
  let rows = [active, applied];
  vi.mocked(getClusterRule).mockImplementation(async () => ok(state));
  vi.mocked(getClusterRuleBatches).mockImplementation(async (_, __, size) => paged(rows.slice(0, size)));
  vi.mocked(pauseClusterRule).mockImplementation(async () => {
    state = { ...state, activeBatch: null, status: 'PAUSED' };
    rows = [failed, applied];
    return ok(null);
  });
  vi.mocked(resumeClusterRule).mockImplementation(async () => {
    state = { ...state, status: 'ENABLED' };
    return ok(null);
  });
  vi.mocked(retryClusterRule).mockResolvedValue(ok({ batchId: 10 }));
  await act(async () => { show('/cluster/32'); });
  expect(screen.getByText(text.publishedProgress)).toBeTruthy();
  expect(screen.getByText(text.currentRosterHint)).toBeTruthy();
  const overview = within(screen.getByRole('region', { name: text.overview }));
  expect(overview.getByText(text.batch.SYNCING)).toBeTruthy();
  expect(overview.getByText('Times: UTC')).toBeTruthy();
  const roster = en.clusterWorkspace.roster.replace('{{count}}', '1');
  expect(screen.getByRole('heading', { name: roster })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: en.common.actions }));
  fireEvent.click(await screen.findByRole('menuitem', { name: text.pause }));
  const pause = within(await screen.findByRole('dialog')).getByRole('button', { name: text.pause });
  await act(async () => { fireEvent.click(pause); });
  expect(screen.getByText(text.pausedHint)).toBeTruthy();
  expect(overview.getByText(detailText.notScheduled)).toBeTruthy();
  expect(overview.getByText(text.batch.FAILED)).toBeTruthy();
  expect(overview.queryByRole('button', { name: text.retryRefresh })).toBeNull();
  expect(screen.getByRole('heading', { name: roster })).toBeTruthy();
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: text.resume })); });
  expect(resumeClusterRule).toHaveBeenCalledWith(32, expect.any(AbortSignal));
  fireEvent.click(overview.getByRole('button', { name: text.retryRefresh }));
  expect(retryClusterRule).toHaveBeenCalledWith(32, 9, expect.any(AbortSignal));
  fireEvent.click(screen.getByRole('tab', { name: text.history }));
  const appliedRow = (await screen.findByText(/^#8 · .*GMT.* · Rule v4$/)).closest('li')!;
  fireEvent.click(within(appliedRow).getByRole('button', { name: text.actualReceipt }));
  expect(await screen.findByText(text.reason.AGENT_NOT_CONNECTED)).toBeTruthy();
  expect(getClusterRuleBatchHosts).toHaveBeenCalledWith(32, 8, 1, 20, expect.any(AbortSignal));
  expect(getClusterRuleBatchHosts).not.toHaveBeenCalledWith(32, 9, expect.anything(), expect.anything(), expect.anything());
});

it('summarizes an applied refresh and opens its receipt from refresh history', async () => {
  const applied = batch('APPLIED', 8, { counts, membershipRevision: 2 });
  vi.mocked(getClusterRuleBatches).mockResolvedValue(paged([applied]));
  show('/cluster/32');
  const heading = await screen.findByRole('heading', { name: text.latestRefresh });
  const overview = screen.getByRole('region', { name: text.overview });
  const roster = screen.getByRole('region', { name: en.clusterWorkspace.roster.replace('{{count}}', '1') });
  expect(heading.compareDocumentPosition(roster) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(await within(overview).findByText(text.batch.review)).toBeTruthy();
  expect(within(overview).getByText(text.actual.UNKNOWN).textContent).toBe('Needs review 1');
  expect(within(overview).getAllByText('Times: UTC')).toHaveLength(1);
  expect(within(overview).queryByText(text.trigger.MANUAL)).toBeNull();
  expect(within(overview).queryByRole('button')).toBeNull();
  expect(screen.queryByRole('dialog')).toBeNull();
  fireEvent.click(screen.getByRole('tab', { name: text.history }));
  expect(screen.queryByRole('dialog')).toBeNull();
  fireEvent.click(await screen.findByRole('button', { name: text.actualReceipt }));
  expect(await screen.findByText('Refresh #8')).toBeTruthy();
  expect(await screen.findByText(text.reason.AGENT_NOT_CONNECTED)).toBeTruthy();
});

it('distinguishes no refresh history and uses a matching directory account name for the rule', async () => {
  vi.mocked(getUserDirectory).mockResolvedValue(ok([
    { id: 2, username: 'other-account', status: 1 },
    { id: 1, username: 'rule-operator', status: 1 },
  ]));
  show('/cluster/32');
  const overview = within(await screen.findByRole('region', { name: text.overview }));
  expect(await overview.findByText(text.noHistory)).toBeTruthy();
  expect(getUserDirectory).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('tab', { name: text.ruleTab }));
  const schedule = await screen.findByRole('region', { name: text.schedule.title });
  expect(await within(schedule).findByText('rule-operator')).toBeTruthy();
  expect(within(schedule).queryByText('Account #1')).toBeNull();
  expect(within(schedule).getAllByText(/UTC/)).toHaveLength(1);
});

it('pins using a current generation and required values, reloads the roster, and unpins without removing the host', async () => {
  let detail = createDetail();
  let rule = createRule();
  vi.mocked(getClusterDetail).mockImplementation(async () => ok(detail));
  vi.mocked(getClusterRule).mockImplementation(async () => ok(rule));
  vi.mocked(pinClusterRuleHost).mockImplementation(async () => {
    detail = createDetail([member, candidate]);
    rule = createRule({ pinnedAgentIds: [candidate.id] });
    return ok(null);
  });
  vi.mocked(unpinClusterRuleHost).mockImplementation(async () => {
    rule = createRule();
    return ok(null);
  });
  await act(async () => { show('/cluster/32?tab=members&action=pin'); });
  const modal = within(screen.getByRole('dialog'));
  const selector = modal.getByRole('combobox', { name: en.cluster.agent.hostname });
  await act(async () => { fireEvent.mouseDown(selector); });
  fireEvent.click(await screen.findByText(candidate.hostname, { selector: '.ant-select-item-option-content' }));
  fireEvent.click(modal.getByRole('button', { name: text.pin }));
  expect(await modal.findByText(text.error.RULE_FIELDS_INVALID)).toBeTruthy();
  expect(pinClusterRuleHost).not.toHaveBeenCalled();
  fireEvent.change(modal.getByRole('textbox', { name: 'Environment' }), { target: { value: 'Staging' } });
  fireEvent.click(modal.getByRole('button', { name: text.pin }));
  expect(await screen.findByText(text.pinned)).toBeTruthy();
  expect(pinClusterRuleHost).toHaveBeenCalledWith(32, 'b', 3, { '4': 'Staging' }, expect.any(AbortSignal));
  fireEvent.click(screen.getByRole('button', { name: `${en.common.actions} · ${candidate.hostname}` }));
  fireEvent.click(await screen.findByRole('menuitem', { name: text.unpin }));
  fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: text.unpin }));
  await waitFor(() => expect(unpinClusterRuleHost).toHaveBeenCalledWith(32, 'b', 3, expect.any(AbortSignal)));
  await waitFor(() => expect(screen.queryByText(text.pinned)).toBeNull());
  expect(screen.getByRole('link', { name: candidate.hostname })).toBeTruthy();
});

it('opens the Members tab by default and prefers live connection over the last heartbeat flag', async () => {
  vi.mocked(getClusterDetail).mockResolvedValue(ok(createDetail([
    { ...member, status: 0, connected: true },
    { ...candidate, status: 1, connected: false },
  ])));
  show('/cluster/32');
  const roster = await screen.findByRole('region', { name: en.clusterWorkspace.roster.replace('{{count}}', '2') });
  expect(within(roster).getByText('1 online')).toBeTruthy();
  expect(within(roster).getByText('1 offline')).toBeTruthy();
  const first = within(roster).getByRole('link', { name: member.hostname }).closest('tr')!;
  const second = within(roster).getByRole('link', { name: candidate.hostname }).closest('tr')!;
  expect(within(first).getByText(en.cluster.agent.online)).toBeTruthy();
  expect(within(second).getByText(en.cluster.agent.offline)).toBeTruthy();
  fireEvent.mouseDown(within(roster).getByRole('combobox', { name: text.memberFilter }));
  fireEvent.click(await screen.findByText(en.cluster.agent.offline, { selector: '.ant-select-item-option-content' }));
  expect(within(roster).queryByRole('link', { name: member.hostname })).toBeNull();
  expect(within(roster).getByRole('link', { name: candidate.hostname })).toBeTruthy();
});
