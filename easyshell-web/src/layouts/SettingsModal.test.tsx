import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { useState } from 'react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import SettingsModal from './SettingsModal';
import { getSettingCatalog, getSystemConfigList } from '../api/system';
import type { SettingDefinitionVO } from '../types';

vi.mock('react-i18next', async () => {
  const bundle = (await import('../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    return typeof value === 'string' ? value : key;
  };
  const exists = (key: string) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    return typeof value === 'string';
  };
  return { useTranslation: () => ({ t: translate, i18n: { exists } }) };
});
vi.mock('../api/system', () => ({ getSettingCatalog: vi.fn(), getSystemConfigList: vi.fn(), saveSystemConfig: vi.fn() }));
vi.mock('../pages/system/AppearanceSettings', () => ({ default: () => <div>appearance pane</div> }));
vi.mock('../pages/system/UsageSettings', () => ({ default: () => <div>usage pane</div> }));
vi.mock('../pages/system/AiProviderSettings', () => ({ default: () => <div>ai pane</div> }));
vi.mock('../pages/system/bot', () => ({ default: () => <div>bot pane</div> }));
vi.mock('../pages/system/risk', () => ({ default: () => <div>risk pane</div> }));
vi.mock('../pages/system/agents', () => ({ default: () => <div>agents pane</div> }));
vi.mock('../pages/system/users', () => ({ default: () => <div>users pane</div> }));

beforeAll(() => {
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  Object.defineProperty(Element.prototype, 'scrollIntoView', { configurable: true, value: vi.fn() });
});

beforeEach(() => {
  window.history.replaceState(null, '', '/overview?view=grid');
  vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [], message: '' });
  vi.mocked(getSystemConfigList).mockResolvedValue({ code: 200, data: [], message: '' });
});
afterEach(cleanup);

function DialogHarness() {
  const [open, setOpen] = useState(true);
  const { pathname, search } = useLocation();
  return <>
    <output>{pathname}{search}</output>
    <SettingsModal open={open} onClose={() => setOpen(false)} />
  </>;
}

function showDialog() {
  render(<MemoryRouter initialEntries={['/overview?view=grid']}>
    <ConfigProvider theme={{ token: { motion: false } }}><DialogHarness /></ConfigProvider>
  </MemoryRouter>);
}

const memoryDefinition = (key: string, extra: Partial<SettingDefinitionVO> = {}): SettingDefinitionVO => ({
  key, type: 'string', minimum: null, maximum: null, allowedValues: [], consumer: 'Test consumer',
  applicationTiming: 'NEXT_READ', secret: false, supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'],
  applicability: null, visibility: 'advanced', ownerPage: 'memory', section: 'memory', ...extra,
});

const retrieval = memoryDefinition('ai.memory.retrieval-top-k', {
  type: 'integer', minimum: 1, maximum: 100, defaultValue: '5', aliases: ['retrieval'],
  labelKey: 'config.label.ai_memory_retrieval_top_k', descriptionKey: 'config.desc.ai_memory_retrieval_top_k',
});
const retiredSop = memoryDefinition('ai.sop.enabled', { section: 'sop', defaultValue: 'true' });
const legacyEmbedding = memoryDefinition('ai.memory.embedding-model', { ownerPage: 'advanced', section: 'embedding', visibility: 'diagnostic' });

describe('settings dialog', () => {
  it('detaches the catalog and resets search across separate openings', async () => {
    const dialog = (open: boolean) => <MemoryRouter>
      <ConfigProvider theme={{ token: { motion: false } }}><SettingsModal open={open} onClose={vi.fn()} /></ConfigProvider>
    </MemoryRouter>;
    vi.mocked(getSettingCatalog).mockImplementationOnce(() => new Promise(() => {}));
    const { rerender } = render(dialog(true));
    fireEvent.change(await screen.findByLabelText('搜索设置'), { target: { value: 'retrieval' } });
    const signal = vi.mocked(getSettingCatalog).mock.lastCall?.[0];
    expect(signal?.aborted).toBe(false);
    rerender(dialog(false));
    await waitFor(() => expect(signal?.aborted).toBe(true));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    window.history.replaceState(null, '', '/overview?settings=usage');
    rerender(dialog(true));
    expect(await screen.findByText('usage pane')).toBeTruthy();
    expect((screen.getByLabelText('搜索设置') as HTMLInputElement).value).toBe('');
  });

  it('shows categories on the left and the selected page on the right', async () => {
    showDialog();
    expect(await screen.findByText('appearance pane')).toBeTruthy();
    expect(screen.getByText('通用与外观')).toBeTruthy();
    const categories = Array.from(document.querySelectorAll('.settings-dialog-nav-item')).map(item => item.textContent);
    expect(categories.at(-1)).toContain('系统与账号');
    const advanced = screen.getByRole('button', { name: /高级设置/ });
    fireEvent.click(advanced);
    expect(advanced.getAttribute('aria-current')).toBe('page');
    expect(await screen.findByRole('heading', { level: 4 })).toBeTruthy();
  });

  it('only shows memory configuration and links directly to Experience', async () => {
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [retrieval, retiredSop, legacyEmbedding], message: '' });
    window.history.replaceState(null, '', '/overview?view=grid&settings=memory');
    showDialog();
    expect(await screen.findByRole('heading', { name: '记忆检索参数配置' })).toBeTruthy();
    const editor = await screen.findByRole('spinbutton', { name: '记忆检索返回条数' });
    expect((editor as HTMLInputElement).disabled).toBe(false);
    expect(editor.closest('.settings-sections')?.querySelectorAll('[data-setting-key]')).toHaveLength(1);
    expect(screen.queryByRole('tab')).toBeNull();
    expect(screen.queryByRole('table')).toBeNull();

    const link = screen.getByRole('link', { name: '经验' });
    expect(link.getAttribute('href')).toBe('/knowledge?section=experience');
    fireEvent.click(link);
    expect(await screen.findByText('/knowledge?section=experience')).toBeTruthy();
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(window.location.search).toBe('?view=grid');
  });
});

describe('settings search', () => {
  it('uses a readable description and highlights the editor after memory settings load', async () => {
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [retrieval], message: '' });
    showDialog();
    fireEvent.change(screen.getByLabelText('搜索设置'), { target: { value: 'retrieval' } });
    const result = await screen.findByRole('option');
    expect(result.textContent).not.toContain('config.label.');
    expect(result.textContent).toContain('记忆检索返回条数');
    fireEvent.click(result);
    const editor = await screen.findByRole('spinbutton', { name: '记忆检索返回条数' });
    await waitFor(() => expect(editor.closest('[data-setting-key]')?.classList.contains('settings-row-focus')).toBe(true));
    expect(new URLSearchParams(window.location.search).get('settings')).toBe('memory');
  });

  it.each(['ai.sop.enabled', 'ai.memory.embedding-model'])('omits retired configuration %s from results', async key => {
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [retrieval, retiredSop, legacyEmbedding], message: '' });
    showDialog();
    const input = screen.getByLabelText('搜索设置');
    fireEvent.change(input, { target: { value: 'retrieval' } });
    await screen.findByRole('option');
    fireEvent.change(input, { target: { value: key } });
    expect(screen.getByText('没有匹配的设置')).toBeTruthy();
    expect(screen.queryByRole('option')).toBeNull();
  });
});
