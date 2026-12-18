import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { message } from 'antd';
import AiConfig from './ai';
import { getAiConfig, saveAiConfig, testAiConnection, copilotRequestDeviceCode, copilotPollToken, getCopilotModels } from '../../api/ai';
import { clearSession } from '../../api/request';
import { getSettingCatalog } from '../../api/system';
import type { AiConfigVO } from '../../types';
vi.mock('../../api/ai', () => ({ getAiConfig: vi.fn(), saveAiConfig: vi.fn(), copilotGetStatus: vi.fn().mockResolvedValue({ code: 200, data: { authenticated: false } }), getProviderModels: vi.fn().mockResolvedValue({ code: 200, data: [] }), getProviderCatalog: vi.fn().mockResolvedValue({ code: 200, data: [] }), getProviderConnections: vi.fn().mockResolvedValue({ code: 200, data: [] }), getModelDefaults: vi.fn().mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } }), getCopilotModels: vi.fn().mockResolvedValue({ code: 200, data: [] }), testAiConnection: vi.fn(), copilotRequestDeviceCode: vi.fn(), copilotPollToken: vi.fn(), copilotLogout: vi.fn() }));
vi.mock('../../api/system', () => ({ getSettingCatalog: vi.fn() }));
const translation = vi.hoisted(() => ({ t: (key: string) => key }));
vi.mock('react-i18next', () => ({ useTranslation: () => translation }));
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const config: AiConfigVO = {
  enabled: true,
  defaultProvider: 'openai',
  providers: { openai: { provider: 'openai', apiKey: '***', baseUrl: 'https://example.test', model: 'gpt-4o', maxTokens: 8192 } },
  channels: {},
  orchestrator: { sopEnabled: true, memoryEnabled: true, systemPromptOverride: '' },
};
beforeEach(() => { vi.clearAllMocks(); vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'ai.enabled', supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'], applicability: null }] } as never); });
afterEach(async () => { cleanup(); vi.useRealTimers(); vi.restoreAllMocks(); await act(async () => { message.destroy(); await new Promise(resolve => setTimeout(resolve, 350)); }); });
it('blocks save after initial config failure even when catalog succeeds', async () => {
  vi.mocked(getAiConfig).mockRejectedValue(new Error('offline'));
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  await screen.findByText('aiConfig.fetchError');
  expect((screen.getByRole('button', { name: /aiConfig.saveConfig$/ }) as HTMLButtonElement).disabled).toBe(true);
});
it('keeps Save disabled while a failed catalog request is retried and unresolved', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  let resolve!: (value: never) => void;
  vi.mocked(getSettingCatalog).mockRejectedValueOnce(new Error('offline')).mockReturnValueOnce(new Promise(done => { resolve = done; }));
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  await screen.findByText('config.catalogFailed');
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  await waitFor(() => expect(getSettingCatalog).toHaveBeenCalledTimes(2));
  const save = screen.getByRole('button', { name: /aiConfig.saveConfig$/ });
  expect((save as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(save);
  expect(saveAiConfig).not.toHaveBeenCalled();
  await act(async () => resolve({ code: 200, data: [{ key: 'ai.enabled', supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'], applicability: null }] } as never));
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
});
it('freezes the admission switch during a deferred save', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  let resolve!: (value: never) => void;
  vi.mocked(saveAiConfig).mockReturnValue(new Promise(done => { resolve = done; }));
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  const save = await screen.findByRole('button', { name: /aiConfig.saveConfig$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledOnce());
  expect((screen.getAllByRole('switch')[0] as HTMLButtonElement).disabled).toBe(true);
  await act(async () => resolve({ code: 200 } as never));
  await waitFor(() => expect((screen.getByRole('button', { name: /aiConfig.saveConfig$/ }) as HTMLButtonElement).disabled).toBe(false));
});

it('saves the current DTO fields while preserving provider output settings and masked secrets', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  vi.mocked(saveAiConfig).mockResolvedValue({ code: 200, message: '', data: null });
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  const save = await screen.findByRole('button', { name: /aiConfig.saveConfig$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  expect(screen.queryByText('aiConfig.quota.title')).toBeNull();
  expect(screen.queryByText('aiConfig.orchestrator.maxIterations')).toBeNull();
  expect(screen.queryByText('aiConfig.orchestrator.maxToolCalls')).toBeNull();
  expect(screen.queryByText('aiConfig.orchestrator.maxConsecutiveErrors')).toBeNull();
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledOnce());
  const request = vi.mocked(saveAiConfig).mock.calls[0][0];
  expect(Object.keys(request).sort()).toEqual(['defaultProvider', 'enabled', 'providers']);
  expect(request.providers?.openai).toEqual({ baseUrl: 'https://example.test', model: 'gpt-4o', maxTokens: 8192 });
});

it('tests with the saved credential and sends only an explicit replacement secret', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  vi.mocked(testAiConnection).mockResolvedValue({ code: 200, message: '', data: { success: true, message: 'connected', responseTimeMs: 10, modelInfo: 'gpt-4o' } });
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  const manage = await screen.findByRole('button', { name: 'aiConfig.manageConnection' });
  fireEvent.click(manage);
  const test = await screen.findByRole('button', { name: /aiConfig.provider.testConnection$/ });
  await waitFor(() => expect((test as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(test);
  await waitFor(() => expect(testAiConnection).toHaveBeenCalledWith({ provider: 'openai', apiKey: undefined, baseUrl: 'https://example.test', model: 'gpt-4o' }));
  await screen.findByText('connected');
  fireEvent.change(screen.getByPlaceholderText('aiConfig.provider.apiKeyPlaceholder'), { target: { value: 'replacement-key' } });
  fireEvent.click(test);
  await waitFor(() => expect(testAiConnection).toHaveBeenLastCalledWith({ provider: 'openai', apiKey: 'replacement-key', baseUrl: 'https://example.test', model: 'gpt-4o' }));
});

it('keeps provider details selectable and Copilot authorization separate from API keys', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  vi.mocked(copilotRequestDeviceCode).mockResolvedValue({ code: 200, message: '', data: { deviceCode: 'device', userCode: 'ABCD', verificationUri: 'https://github.com/login/device', interval: 8, expiresIn: 900 } });
  const open = vi.spyOn(window, 'open').mockImplementation(() => null);
  render(<MemoryRouter><AiConfig /></MemoryRouter>);
  const copilotCard = (await screen.findByText('GitHub Copilot')).closest('.ant-card') as HTMLElement;
  fireEvent.click(within(copilotCard).getByRole('button', { name: 'aiConfig.configureConnection' }));
  const login = await screen.findByRole('button', { name: /aiConfig.provider.copilotLogin/ });
  await waitFor(() => expect((login as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(login);
  await screen.findByText('ABCD');
  expect(open).toHaveBeenCalledWith('https://github.com/login/device', '_blank', 'noopener,noreferrer');
  expect(screen.queryByRole('button', { name: /aiConfig.provider.testConnection$/ })).toBeNull();
  open.mockRestore();
});

const device = (code: string) => ({ code: 200, message: '', data: {
  deviceCode: code, userCode: `code-${code}`, verificationUri: 'https://example.test/device', interval: 8, expiresIn: 900,
} });

async function openCopilot() {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, message: '', data: config });
  const open = vi.spyOn(window, 'open').mockImplementation(() => null);
  const view = render(<MemoryRouter><AiConfig highlightKey="ai.github-copilot.model" /></MemoryRouter>);
  const login = await screen.findByRole('button', { name: /aiConfig.provider.copilotLogin/ });
  await waitFor(() => expect((login as HTMLButtonElement).disabled).toBe(false));
  vi.useFakeTimers();
  return { ...view, open, login };
}

it('does not open a late device authorization or start a poll after switching accounts', async () => {
  let resolve!: (value: ReturnType<typeof device>) => void;
  vi.mocked(copilotRequestDeviceCode).mockReturnValueOnce(new Promise(done => { resolve = done; }));
  const { open, login } = await openCopilot();
  fireEvent.click(login);
  expect(copilotRequestDeviceCode).toHaveBeenCalledOnce();
  await act(async () => { clearSession(); resolve(device('old')); });
  await act(async () => { await vi.advanceTimersByTimeAsync(9000); });
  expect(open).not.toHaveBeenCalled();
  expect(copilotPollToken).not.toHaveBeenCalled();
  expect(screen.queryByText('code-old')).toBeNull();
});

it.each(['unmount', 'account', 'replacement'])('discards an outstanding device poll after %s', async reason => {
  let resolve!: (value: Awaited<ReturnType<typeof copilotPollToken>>) => void;
  let reject!: (error: Error) => void;
  vi.mocked(copilotRequestDeviceCode).mockResolvedValueOnce(device('old')).mockResolvedValue(device('new'));
  vi.mocked(copilotPollToken).mockReturnValueOnce(new Promise((done, fail) => { resolve = done; reject = fail; }))
    .mockResolvedValue({ code: 200, message: '', data: { status: 'access_denied', message: '' } });
  const { login, unmount } = await openCopilot();
  await act(async () => { fireEvent.click(login); });
  await act(async () => { await vi.advanceTimersByTimeAsync(8000); });
  expect(copilotPollToken).toHaveBeenCalledWith('old');
  if (reason === 'unmount') unmount();
  else if (reason === 'account') await act(async () => { clearSession(); });
  else await act(async () => { fireEvent.click(login); });
  await act(async () => {
    if (reason === 'unmount') reject(new Error('offline'));
    else resolve({ code: 200, message: '', data: { status: reason === 'account' ? 'slow_down' : 'success', message: '' } });
  });
  if (reason === 'replacement') expect(screen.getByText('code-new')).toBeTruthy();
  expect(getCopilotModels).not.toHaveBeenCalled();
  await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
  expect(vi.mocked(copilotPollToken).mock.calls).toEqual(reason === 'replacement' ? [['old'], ['new']] : [['old']]);
});
