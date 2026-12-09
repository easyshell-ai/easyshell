import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { getClusterDetail } from '../../api/cluster';
import { getClusterRule, getRuleTemplates, previewClusterRule, publishClusterRule } from '../../api/clusterRules';
import { getAssetAppearance, updateAssetAppearance } from '../../api/inventoryAppearance';
import { getTagList } from '../../api/tag';
import { inventoryAppearanceFor } from '../../i18n/inventoryAppearance';
import en from '../../i18n/locales/en-US.json';
import type { ApiResponse, ClusterDetailVO } from '../../types';
import type { ClusterRule } from '../../types/clusterRules';
import ClusterFormModal from './ClusterFormModal';
import ClusterRuleEditor from './ClusterRuleEditor';

vi.mock('../../api/cluster', () => ({ getClusterDetail: vi.fn(), createCluster: vi.fn(), updateCluster: vi.fn() }));
vi.mock('../../api/clusterRules', () => ({
  getClusterRule: vi.fn(), previewClusterRule: vi.fn(), publishClusterRule: vi.fn(),
  getRuleTemplates: vi.fn(), saveRuleTemplate: vi.fn(), deleteRuleTemplate: vi.fn(),
  startRuleShellTest: vi.fn(), readRuleShellTest: vi.fn(),
}));
vi.mock('../../api/inventoryAppearance', () => ({ getAssetAppearance: vi.fn(), updateAssetAppearance: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));

const text = inventoryAppearanceFor('en-US');
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: { ...en, inventoryAppearance: text } } } });

Object.defineProperty(window, 'matchMedia', {
  writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
});
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const ok = <T,>(data: T): ApiResponse<T> => ({ code: 200, message: '', data });

it('keeps named icon and palette choices when the manual draft becomes a rule draft', async () => {
  const onCreateRule = vi.fn();
  render(<I18nextProvider i18n={i18n}>
    <ClusterFormModal open cluster={null} onClose={vi.fn()} onSaved={vi.fn()} onCreateRule={onCreateRule} />
  </I18nextProvider>);

  const dialog = within(screen.getByRole('dialog'));
  fireEvent.change(dialog.getByRole('textbox', { name: en.cluster.field.name }), { target: { value: 'Primary database' } });
  fireEvent.click(dialog.getByText(text.optional));
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: text.icon }));
  fireEvent.click(await screen.findByText(text.icons.database, { selector: '.asset-appearance-choice span:last-child' }));
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: text.color }));
  fireEvent.click(await screen.findByText(text.colors.teal, { selector: '.asset-appearance-choice span:last-child' }));
  expect(dialog.getByText('Primary database').previousElementSibling?.getAttribute('data-icon')).toBe('database');
  expect(dialog.getByText('Primary database').previousElementSibling?.getAttribute('data-color')).toBe('teal');
  fireEvent.mouseDown(dialog.getByRole('combobox', { name: en.ruleCluster.type.label }));
  fireEvent.click(await screen.findByText(en.ruleCluster.type.RULE, { selector: '.ant-select-item-option-content' }));
  fireEvent.click(dialog.getByRole('button', { name: en.ruleCluster.configure }));

  expect(onCreateRule).toHaveBeenCalledWith({
    name: 'Primary database', description: '', appearance: { icon: 'database', color: 'teal' },
  });
});

it('restores a published rule cluster appearance without running preview or publication', async () => {
  const appearance = { icon: 'database', color: 'blue' } as const;
  vi.mocked(getClusterDetail).mockResolvedValue(ok({
    id: 9, name: 'Published', description: '', createdBy: 1, agents: [], appearance,
    ruleSummary: {
      type: 'RULE', status: 'ENABLED', schedule: { frequency: 'DAILY', time: '03:00', zone: 'UTC' },
      nextRefreshAt: null, reason: null,
    },
  } satisfies ClusterDetailVO));
  vi.mocked(getClusterRule).mockResolvedValue(ok({
    clusterId: 9, ruleVersion: 8, executorId: 1, rule: { operator: 'ALL', conditions: [{ type: 'UBUNTU' }] },
    schedule: { frequency: 'DAILY', time: '03:00', zone: 'UTC' },
  } as ClusterRule));
  vi.mocked(getTagList).mockResolvedValue(ok([]));
  vi.mocked(getRuleTemplates).mockResolvedValue(ok([]));
  vi.mocked(getAssetAppearance).mockResolvedValue(ok({ appearance, generation: null }));
  vi.mocked(updateAssetAppearance).mockResolvedValue(ok({ icon: null, color: null }));
  render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={['/cluster/9/rule/edit']}>
    <Routes><Route path="/cluster/:id/rule/edit" element={<ClusterRuleEditor />} /></Routes>
  </MemoryRouter></I18nextProvider>);

  fireEvent.click(await screen.findByRole('button', { name: text.edit }));
  fireEvent.click(await screen.findByRole('button', { name: text.restore }));
  fireEvent.click(screen.getByRole('button', { name: text.save }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

  expect(updateAssetAppearance).toHaveBeenCalledWith({ kind: 'clusters', id: 9 }, { icon: null, color: null }, null);
  expect(previewClusterRule).not.toHaveBeenCalled();
  expect(publishClusterRule).not.toHaveBeenCalled();
});
