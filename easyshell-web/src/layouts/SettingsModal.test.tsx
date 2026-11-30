import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import SettingsModal from './SettingsModal';
import { getSettingCatalog } from '../api/system';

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
vi.mock('../api/system', () => ({ getSettingCatalog: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('../pages/system/AppearanceSettings', () => ({ default: () => <div>appearance pane</div> }));
vi.mock('../pages/system/UsageSettings', () => ({ default: () => <div>usage pane</div> }));
vi.mock('../pages/system/config', () => ({ default: () => <div>config pane</div> }));
vi.mock('../pages/system/AiProviderSettings', () => ({ default: () => <div>ai pane</div> }));
vi.mock('../pages/system/bot', () => ({ default: () => <div>bot pane</div> }));
vi.mock('../pages/system/risk', () => ({ default: () => <div>risk pane</div> }));
vi.mock('../pages/system/agents', () => ({ default: () => <div>agents pane</div> }));
vi.mock('../pages/system/memory', () => ({ default: () => <div>memory pane</div> }));
vi.mock('../pages/system/sop', () => ({ default: () => <div>sop pane</div> }));
vi.mock('../pages/system/users', () => ({ default: () => <div>users pane</div> }));

beforeAll(() => {
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

describe('settings dialog', () => {
  afterEach(cleanup);
  it('shows categories on the left and the selected page on the right', async () => {
    render(<SettingsModal open onClose={() => {}} />);
    expect(await screen.findByText('appearance pane')).toBeTruthy();
    expect(screen.getByText('通用与外观')).toBeTruthy();
    const categories = Array.from(document.querySelectorAll('.settings-dialog-nav-item')).map(item => item.textContent);
    expect(categories.at(-1)).toContain('系统与账号');
    fireEvent.click(screen.getByText('高级设置'));
    expect(await screen.findByText('config pane')).toBeTruthy();
  });
});

describe('settings search', () => {
  afterEach(cleanup);
  it('uses a readable description when a dedicated label is missing and routes memory settings to the memory page', async () => {
    vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{
      key: 'ai.memory.retrieval-top-k', type: 'integer', minimum: 1, maximum: 100,
      allowedValues: [], consumer: 'MemoryRetriever', applicationTiming: 'NEXT_READ',
      secret: false, supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'],
      visibility: 'advanced', ownerPage: 'memory', section: 'memory',
      labelKey: 'config.label.ai_memory_retrieval_top_k',
      descriptionKey: 'config.desc.ai_memory_retrieval_top_k',
      aliases: ['retrieval'], defaultValue: '5',
    }] } as never);
    render(<SettingsModal open onClose={() => {}} />);
    fireEvent.change(screen.getByLabelText('搜索设置'), { target: { value: 'retrieval' } });
    const result = await screen.findByRole('option');
    expect(result.textContent).not.toContain('config.label.');
    expect(result.textContent).toContain('记忆检索返回条数');
    fireEvent.click(result);
    expect(await screen.findByText('memory pane')).toBeTruthy();
  });
});
