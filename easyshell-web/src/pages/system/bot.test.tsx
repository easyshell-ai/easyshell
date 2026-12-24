import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { message } from 'antd';
import BotConfig from './bot';
import { getAiConfig, saveAiConfig } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
import { clearSession } from '../../api/request';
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
  expect(payload).not.toHaveProperty('channelContext');
  expect(payload).not.toHaveProperty('defaultProvider');
  expect(payload.channels?.telegram.settings?.['bot-token']).toBeUndefined();
  await act(async () => resolve({ code: 200 } as never));
  await waitFor(() => expect((screen.getByRole('button', { name: /common.save$/ }) as HTMLButtonElement).disabled).toBe(false));
});
it('does not send a draft credential if the account changes during the pre-save read', async () => {
  let finish!: (value: never) => void;
  vi.mocked(getAiConfig).mockResolvedValueOnce({ code: 200, data: config } as never)
    .mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
    .mockResolvedValue({ code: 200, data: config } as never);
  render(<BotConfig />);
  const token = await screen.findByLabelText('aiConfig.channel.botToken') as HTMLInputElement;
  await waitFor(() => expect(token.disabled).toBe(false));
  expect(token.value).toBe('');
  expect(token.getAttribute('aria-describedby')).toBe(screen.getByText('config.secretConfigured').id);
  fireEvent.change(token, { target: { value: 'previous-draft' } });
  fireEvent.click(screen.getByRole('button', { name: /common.save$/ }));
  await waitFor(() => expect(getAiConfig).toHaveBeenCalledTimes(2));
  await act(async () => { clearSession(); });
  await act(async () => finish({ code: 200, data: config } as never));
  expect(saveAiConfig).not.toHaveBeenCalled();
  expect(screen.queryByDisplayValue('previous-draft')).toBeNull();
});
it('saves only supported writable channel fields even with old catalog and configuration echoes', async () => {
  const channels = {
    telegram: { enabled: true, settings: { 'bot-token': '***', 'allowed-chat-ids': '1,2', provider: 'old' } },
    discord: { enabled: false, other: 'unknown', settings: { 'guild-id': 'old', 'allowed-channel-ids': '42', future: 'unknown' } },
    dingtalk: { enabled: true, settings: { mode: 'stream', 'client-secret': '***', 'client-id': '***', 'push-targets': 'user:123' } },
    feishu: { enabled: true, settings: { mode: 'stream', 'app-secret': '', 'push-targets': '' } },
    slack: { enabled: true, settings: { 'webhook-url': '***', 'bot-token': '***' } },
    'wechat-work': { enabled: true, settings: { 'webhook-url': '***' } },
    future: { enabled: true, settings: { 'bot-token': 'unknown' } },
  };
  const data = Object.entries(channels).flatMap(([channel, form]) =>
    ['enabled', ...Object.keys(form.settings)].map(field => ({
      key: `ai.channel.${channel}.${field}`,
      supportStatus: channel === 'telegram' && field === 'allowed-chat-ids' ? 'READ_ONLY' : 'SUPPORTED',
      writeSurfaces: channel === 'discord' && field === 'enabled' ? ['GENERIC'] : ['AI_CONFIG'],
    })));
  vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data } as never);
  vi.mocked(getAiConfig).mockResolvedValueOnce({ code: 200, data: { ...config, channels } } as never)
    .mockResolvedValue({ code: 200, data: { ...config, enabled: false, channels } } as never);
  vi.mocked(saveAiConfig).mockResolvedValue({ code: 200 } as never);
  render(<BotConfig />);
  const save = screen.getByRole('button', { name: /common.save$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  fireEvent.mouseEnter(screen.getByLabelText('header.help'));
  expect(await screen.findByText('aiConfig.channel.description')).toBeTruthy();
  expect((screen.getByDisplayValue('1,2') as HTMLInputElement).disabled).toBe(true);
  fireEvent.click(screen.getByRole('tab', { name: 'aiConfig.channel.discord' }));
  expect(screen.queryByText('aiConfig.channel.guildId')).toBeNull();
  expect(screen.queryByDisplayValue('old')).toBeNull();
  fireEvent.change(screen.getByDisplayValue('42'), { target: { value: '43' } });
  for (const channel of ['dingtalk', 'feishu']) {
    fireEvent.click(screen.getByRole('tab', { name: `aiConfig.channel.${channel}` }));
    const tab = within(screen.getByRole('tabpanel', { name: `aiConfig.channel.${channel}` }));
    expect(tab.getByText('aiConfig.channel.modeDirect')).toBeTruthy();
    expect(tab.getByText(`aiConfig.channel.${channel}ApiTips`)).toBeTruthy();
    expect(tab.queryByText('aiConfig.channel.webhookUrl')).toBeNull();
  }
  fireEvent.click(screen.getByRole('tab', { name: 'aiConfig.channel.slack' }));
  const slack = within(screen.getByRole('tabpanel', { name: 'aiConfig.channel.slack' }));
  expect(slack.getByText('aiConfig.channel.webhookUrl')).toBeTruthy();
  fireEvent.change(slack.getByPlaceholderText('aiConfig.channel.botTokenPlaceholder'), { target: { value: 'replacement' } });
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledExactlyOnceWith({
    enabled: false,
    channels: {
      telegram: { enabled: true, settings: {} },
      discord: { settings: { 'allowed-channel-ids': '43' } },
      dingtalk: { enabled: true, settings: { mode: 'stream', 'push-targets': 'user:123' } },
      feishu: { enabled: true, settings: { mode: 'stream', 'push-targets': '' } },
      slack: { enabled: true, settings: { 'bot-token': 'replacement' } },
      'wechat-work': { enabled: true, settings: {} },
    },
  }));
});

it('preserves explicit webhook mode while omitting an unsupported mode and unavailable fields', async () => {
  const channels = {
    dingtalk: { enabled: true, settings: { mode: 'webhook', 'webhook-url': '***', 'push-targets': 'user:123' } },
    feishu: { enabled: true, settings: { mode: 'obsolete' } },
  };
  const data = ['dingtalk.mode', 'dingtalk.webhook-url', 'feishu.mode'].map(key => ({
    key: `ai.channel.${key}`, supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'],
  }));
  vi.mocked(getSettingCatalog).mockResolvedValue({ code: 200, data } as never);
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, data: { ...config, channels } } as never);
  vi.mocked(saveAiConfig).mockResolvedValue({ code: 200 } as never);
  render(<BotConfig />);
  const save = screen.getByRole('button', { name: /common.save$/ });
  await waitFor(() => expect((save as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('tab', { name: 'aiConfig.channel.dingtalk' }));
  expect(screen.getByText('aiConfig.channel.modeWebhook')).toBeTruthy();
  expect(screen.getByText('aiConfig.channel.webhookUrl')).toBeTruthy();
  expect(screen.queryByText('aiConfig.channel.dingtalkApiTips')).toBeNull();
  fireEvent.click(save);
  await waitFor(() => expect(saveAiConfig).toHaveBeenCalledExactlyOnceWith({
    enabled: true, channels: { dingtalk: { settings: { mode: 'webhook' } } },
  }));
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
