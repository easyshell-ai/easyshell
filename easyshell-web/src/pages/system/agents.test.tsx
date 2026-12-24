import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ConfigProvider, message } from 'antd';
import AgentConfig from './agents';
import { getAgentDefaults, resetAgentDefault, saveAgentDefault, selectDefaultAgent } from '../../api/agent';
import type { WorkspaceAgentSettings } from '../../api/agent';
import { getProviderCatalog } from '../../api/ai';

vi.mock('../../api/agent', () => ({ getAgentDefaults: vi.fn(), resetAgentDefault: vi.fn(), saveAgentDefault: vi.fn(), selectDefaultAgent: vi.fn() }));
vi.mock('../../api/ai', () => ({ getProviderCatalog: vi.fn() }));
vi.mock('react-i18next', async () => {
  const bundle = (await import('../../i18n/locales/en-US.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: Record<string, unknown>) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    const fallback = typeof options?.defaultValue === 'string' ? options.defaultValue : key;
    if (typeof value !== 'string') return fallback;
    return Object.entries(options || {}).reduce((text, [name, item]) => name === 'defaultValue' ? text : text.replaceAll(`{{${name}}}`, String(item)), value);
  };
  return { useTranslation: () => ({ t: translate, i18n: { resolvedLanguage: 'en', language: 'en' } }) };
});
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const settings: WorkspaceAgentSettings = {
  slots: ['expert', 'operations', 'security'].map(key => ({ key, displayName: key, systemPrompt: `${key} responsibilities`, modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true })) as WorkspaceAgentSettings['slots'],
  defaultAgentKey: 'expert', legacyRoleMapping: { orchestrator: 'expert' }, legacyExecutionIntegrated: false,
};
beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'error').mockImplementation(() => undefined as never);
  vi.spyOn(message, 'success').mockImplementation(() => undefined as never);
  vi.mocked(getAgentDefaults).mockResolvedValue({ code: 200, data: structuredClone(settings) } as never);
  vi.mocked(getProviderCatalog).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

async function editExpert() {
  render(<AgentConfig />);
  fireEvent.click(await screen.findByRole('button', { name: 'Edit expert' }));
  return screen.getByRole('dialog');
}

it('shows exactly three fixed identities and honestly reports pending integration', async () => {
  render(<AgentConfig />);
  await screen.findByText('Configuration is saved only; execution does not yet use these settings.');
  expect(screen.getAllByRole('button', { name: /^Edit / })).toHaveLength(3);
  expect(screen.queryByRole('button', { name: /create|delete/i })).toBeNull();
  expect(screen.queryByText(/iterations/i)).toBeNull();
  expect(screen.getAllByText('Default role')).toHaveLength(1);
});

it('retries initial load errors without exposing editable defaults', async () => {
  vi.mocked(getAgentDefaults).mockRejectedValueOnce(new Error('offline'));
  render(<AgentConfig />);
  await screen.findByText('Unable to load agent settings');
  expect(screen.queryByRole('button', { name: 'Edit expert' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
  await screen.findByRole('button', { name: 'Edit expert' });
  expect(getAgentDefaults).toHaveBeenCalledTimes(2);
});

it('validates provider/model together, preserves a failed draft, and sends only editable fields', async () => {
  vi.mocked(saveAgentDefault).mockResolvedValueOnce({ code: 500 } as never);
  const dialog = await editExpert();
  fireEvent.change(within(dialog).getByLabelText('Name'), { target: { value: 'My expert' } });
  fireEvent.change(within(dialog).getByLabelText('Model', { exact: true }), { target: { value: 'custom-model' } });
  fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }));
  await screen.findAllByText('Provide both provider and model, or clear both to inherit the default model.');
  expect(saveAgentDefault).not.toHaveBeenCalled();
  fireEvent.change(within(dialog).getByLabelText('Model', { exact: true }), { target: { value: '' } });
  fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }));
  await waitFor(() => expect(saveAgentDefault).toHaveBeenCalledOnce());
  await waitFor(() => expect(message.error).toHaveBeenCalledWith('Save failed. Your draft is preserved; please retry.'));
  expect((within(dialog).getByLabelText('Name') as HTMLInputElement).value).toBe('My expert');
  expect(saveAgentDefault).toHaveBeenCalledWith('expert', { displayName: 'My expert', systemPrompt: 'expert responsibilities', modelProvider: null, modelName: null });
  vi.mocked(saveAgentDefault).mockResolvedValueOnce({ code: 200, data: { ...settings.slots[0], displayName: 'My expert' } } as never);
  fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }));
  await screen.findByRole('button', { name: 'Edit My expert' });
});

it('blocks duplicate save and editing during an unresolved request', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(saveAgentDefault).mockReturnValueOnce(new Promise(done => { resolve = done; }));
  const dialog = await editExpert();
  const save = within(dialog).getByRole('button', { name: 'Save' });
  fireEvent.click(save);
  fireEvent.click(save);
  await waitFor(() => expect(saveAgentDefault).toHaveBeenCalledOnce());
  expect((within(dialog).getByLabelText('Name') as HTMLInputElement).disabled).toBe(true);
  expect((within(dialog).getByRole('button', { name: 'Cancel' }) as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(save);
  expect(saveAgentDefault).toHaveBeenCalledOnce();
  await act(async () => resolve({ code: 200, data: settings.slots[0] } as never));
});

it('requires confirmation before leaving a changed agent and isolates the next role', async () => {
  render(<ConfigProvider theme={{ token: { motion: false } }}><AgentConfig /></ConfigProvider>);
  fireEvent.click(await screen.findByRole('button', { name: 'Edit expert' }));
  const dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByLabelText('Name'), { target: { value: 'Unsaved' } });
  fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
  fireEvent.click(await screen.findByRole('button', { name: 'Discard and leave' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  fireEvent.click(screen.getByRole('button', { name: 'Edit operations' }));
  const next = within(await screen.findByRole('dialog'));
  expect((next.getByLabelText('Name') as HTMLInputElement).value).toBe('operations');
  expect((next.getByLabelText('Responsibility prompt') as HTMLTextAreaElement).value).toBe('operations responsibilities');
  expect(saveAgentDefault).not.toHaveBeenCalled();
});

it('saves an explicit provider/model pair using the fixed slot key', async () => {
  const custom = { ...settings.slots[0], modelProvider: 'github-copilot', modelName: 'old-model' };
  vi.mocked(getAgentDefaults).mockResolvedValueOnce({ code: 200, data: { ...settings, slots: [custom, ...settings.slots.slice(1)] } } as never);
  vi.mocked(saveAgentDefault).mockResolvedValueOnce({ code: 200, data: { ...custom, modelName: 'new-model' } } as never);
  const dialog = await editExpert();
  fireEvent.change(within(dialog).getByLabelText('Model', { exact: true }), { target: { value: 'new-model' } });
  fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }));
  await waitFor(() => expect(saveAgentDefault).toHaveBeenCalledWith('expert', { displayName: 'expert', systemPrompt: 'expert responsibilities', modelProvider: 'github-copilot', modelName: 'new-model' }));
  await screen.findByText('GitHub Copilot / new-model');
});

it('preserves reset failure drafts then replaces fields and model overrides with returned defaults', async () => {
  const custom = { ...settings.slots[0], modelProvider: 'openai', modelName: 'custom' };
  vi.mocked(getAgentDefaults).mockResolvedValueOnce({ code: 200, data: { ...settings, slots: [custom, ...settings.slots.slice(1)] } } as never);
  vi.mocked(resetAgentDefault).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ code: 200, data: { ...settings.slots[0], displayName: 'Restored expert' } } as never);
  const dialog = await editExpert();
  fireEvent.change(within(dialog).getByLabelText('Name'), { target: { value: 'Unsaved draft' } });
  // Confirm explicitly: the drawer button and confirmation button share the label.
  fireEvent.click(within(dialog).getByRole('button', { name: 'Restore defaults' }));
  fireEvent.click((await screen.findAllByRole('button', { name: 'Restore defaults' })).at(-1)!);
  await waitFor(() => expect(message.error).toHaveBeenCalledWith('Save failed. Your draft is preserved; please retry.'));
  expect((within(dialog).getByLabelText('Name') as HTMLInputElement).value).toBe('Unsaved draft');
  fireEvent.click(within(dialog).getByRole('button', { name: 'Restore defaults' }));
  await waitFor(() => expect(screen.getAllByRole('button', { name: 'Restore defaults' })).toHaveLength(2));
  fireEvent.click(screen.getAllByRole('button', { name: 'Restore defaults' }).at(-1)!);
  await waitFor(() => expect((within(dialog).getByLabelText('Name') as HTMLInputElement).value).toBe('Restored expert'));
  expect((within(dialog).getByLabelText('Model', { exact: true }) as HTMLInputElement).value).toBe('');
  expect(resetAgentDefault).toHaveBeenNthCalledWith(2, 'expert');
  expect(screen.getByRole('button', { name: 'Edit Restored expert' })).toBeTruthy();
});

it('changes default only after success and prevents repeated selection', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(selectDefaultAgent).mockResolvedValueOnce({ code: 500 } as never).mockReturnValueOnce(new Promise(done => { resolve = done; }));
  render(<AgentConfig />);
  await screen.findByRole('button', { name: 'Edit operations' });
  const choices = screen.getAllByRole('button', { name: 'Set as default role' });
  fireEvent.click(choices[1]);
  await waitFor(() => expect(selectDefaultAgent).toHaveBeenCalledOnce());
  expect((choices[0] as HTMLButtonElement).disabled).toBe(true);
  await waitFor(() => expect((choices[1] as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(choices[1]);
  fireEvent.click(choices[1]);
  await waitFor(() => expect(selectDefaultAgent).toHaveBeenCalledTimes(2));
  expect((choices[0] as HTMLButtonElement).disabled).toBe(true);
  await act(async () => resolve({ code: 200 } as never));
  await waitFor(() => expect((choices[0] as HTMLButtonElement).disabled).toBe(false));
  expect((choices[1] as HTMLButtonElement).disabled).toBe(true);
  expect(selectDefaultAgent).toHaveBeenLastCalledWith('operations');
});

it('shows connection display names and restricts models to the selected connection', async () => {
  const custom = { ...settings.slots[0], modelProvider: 'conn_a', modelName: 'model-a' };
  vi.mocked(getAgentDefaults).mockResolvedValueOnce({ code: 200, data: { ...settings, slots: [custom, ...settings.slots.slice(1)] } } as never);
  vi.mocked(getProviderCatalog).mockResolvedValueOnce({ code: 200, data: [{
    connection: { id: 'conn_a', displayName: 'Company gateway', preset: null, protocol: 'OPENAI_CHAT_COMPATIBLE',
      authType: 'API_KEY', baseUrl: 'https://gateway.example/v1', credentialPresent: true, enabled: true,
      archived: false, revision: 1, discoveryStatus: 'SUCCESS', discoveryError: null,
      lastDiscoveryAt: null, createdAt: null, updatedAt: null },
    models: [{ id: 1, connectionId: 'conn_a', modelId: 'model-a', displayName: 'Model A', source: 'PROVIDER',
      enabled: true, missing: false, capabilitiesJson: null, contextWindow: null, maxOutputTokens: null,
      paramsJson: null, firstSeenAt: null, lastSeenAt: null }],
  }] } as never);

  render(<AgentConfig />);
  await screen.findByText('Company gateway / model-a');
  fireEvent.click(screen.getByRole('button', { name: 'Edit expert' }));
  const dialog = screen.getByRole('dialog');
  expect(within(dialog).getByText('Company gateway')).toBeTruthy();
  expect(within(dialog).getByText('Model A')).toBeTruthy();
});
