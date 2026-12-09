import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router-dom';
import { loadLocale } from '../../i18n/localeResources';
import AiCapabilities from './capabilities';

vi.mock('../../hooks/useAiReadiness', () => ({
  useAiReadiness: () => ({ loading: false, error: false, readiness: { aiEnabled: true, chatReady: true } }),
}));

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it('shows model capabilities and keeps separate workflows and scope explanations in help', async () => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  const i18n = createInstance();
  await i18n.init({
    lng: 'zh-CN',
    resources: { 'zh-CN': { translation: await loadLocale('zh-CN') } },
    interpolation: { escapeValue: false },
  });
  render(<I18nextProvider i18n={i18n}><MemoryRouter><AiCapabilities /></MemoryRouter></I18nextProvider>);

  expect(screen.getByText('查询安全发现')).toBeTruthy();
  expect(screen.getByText('委派子任务与向用户提问')).toBeTruthy();
  expect(screen.getByText('会话待办')).toBeTruthy();
  expect(screen.getByText('执行 Shell 任务')).toBeTruthy();
  expect(screen.getByRole('link', { name: 'MCP' }).getAttribute('href')).toBe('/knowledge?section=mcp');
  expect(screen.queryByText('Shell 风险确认')).toBeNull();
  expect(screen.queryByText('上传私钥认证')).toBeNull();
  expect(screen.queryByText(/批量标签推荐是主机管理里的独立功能/)).toBeNull();

  fireEvent.click(screen.getByRole('button', { name: '主机与标签' }));
  expect(await screen.findByText(/批量标签推荐是主机管理里的独立功能/)).toBeTruthy();
});
