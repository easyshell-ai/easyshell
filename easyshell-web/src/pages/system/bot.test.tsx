import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import BotConfig from './bot';
import { getAiConfig, saveAiConfig } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
vi.mock('../../api/ai', () => ({ getAiConfig: vi.fn(), saveAiConfig: vi.fn() }));
vi.mock('../../api/system', () => ({ getSettingCatalog: vi.fn() }));
const translation = vi.hoisted(() => ({ t: (key: string) => key }));
vi.mock('react-i18next', () => ({ useTranslation: () => translation }));
vi.mock('../../hooks/useResponsive', () => ({ useResponsive: () => ({ isMobile: false }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const config = { enabled: true, defaultProvider: 'openai', providers: {}, quota: {}, channels: { telegram: { enabled: true, settings: { 'bot-token': '***' } } }, channelContext: { contextMode: 'persistent', sessionTimeout: 30, defaultProvider: '', defaultModel: '' } };
beforeEach(() => { vi.resetAllMocks(); vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data: [{ key: 'ai.channel.telegram.enabled', supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'], applicability: null }, { key: 'ai.channel.telegram.bot-token', supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'], applicability: null, secret: true }] } as never); });
afterEach(async () => { cleanup(); await act(async () => { message.destroy(); await new Promise(resolve => setTimeout(resolve, 350)); }); });
it('cannot save initialized defaults after configuration load fails', async () => {
  vi.mocked(getAiConfig).mockRejectedValue(new Error('offline'));
  render(<BotConfig />);
  await screen.findByText('aiConfig.fetchError');
  expect((screen.getByRole('button', { name: /common.save$/ }) as HTMLButtonElement).disabled).toBe(true);
  expect(saveAiConfig).not.toHaveBeenCalled();
});
it.each(['reject', 'non200'])('keeps metadata failure separate from successful config loading: %s', async failure => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, data: config } as never);
  if (failure === 'reject') vi.mocked(getSettingCatalog).mockRejectedValue(new Error('metadata offline'));
  else vi.mocked(getSettingCatalog).mockResolvedValue({ code: 503 } as never);
  render(<BotConfig />);
  await screen.findByText('config.catalogFailed');
  expect((screen.getByRole('button', { name: /common.save$/ }) as HTMLButtonElement).disabled).toBe(true);
  expect(saveAiConfig).not.toHaveBeenCalled();
});
it('freezes controls during deferred save and sends no unrelated provider payload', async () => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, data: config } as never);
  let resolve!: (value: never) => void;
  vi.mocked(saveAiConfig).mockReturnValue(new Promise(done => { resolve = done; }));
  render(<BotConfig />);
  const save = await screen.findByRole('button', { name: /common.save$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledOnce());
  expect((screen.getAllByRole('switch')[0] as HTMLButtonElement).disabled).toBe(true);
  const payload = vi.mocked(saveAiConfig).mock.calls[0][0];
  expect(payload.providers).toBeUndefined();
  expect(payload.channels?.telegram.settings?.['bot-token']).toBeUndefined();
  await act(async () => resolve({ code: 200 } as never));
  await waitFor(() => expect((screen.getByRole('button', { name: /common.save$/ }) as HTMLButtonElement).disabled).toBe(false));
});
it('preserves an edit during post-save reload and restores readiness after completion and retry', async () => {
  let finishReload!: (value: never) => void;
  vi.mocked(getAiConfig).mockResolvedValueOnce({ code: 200, data: config } as never)
    .mockResolvedValueOnce({ code: 200, data: config } as never)
    .mockReturnValueOnce(new Promise(resolve => { finishReload = resolve; }))
    .mockResolvedValue({ code: 200, data: config } as never);
  vi.mocked(saveAiConfig).mockResolvedValue({ code: 200 } as never);
  render(<BotConfig />);
  const save = await screen.findByRole('button', { name: /common.save$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(save);
  await waitFor(() => expect(getAiConfig).toHaveBeenCalledTimes(3));
  const channelSwitch = screen.getAllByRole('switch')[0];
  await waitFor(() => expect((channelSwitch as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(channelSwitch);
  await act(async () => finishReload({ code: 200, data: config } as never));
  expect(channelSwitch.getAttribute('aria-checked')).toBe('false');
  expect((save as HTMLButtonElement).disabled).toBe(false);
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledTimes(2));
  expect(vi.mocked(saveAiConfig).mock.calls[1][0].channels?.telegram.enabled).toBe(false);
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
});
