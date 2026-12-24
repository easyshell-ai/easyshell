import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ProviderConnections from './ProviderConnections';
import { clearSession } from '../../api/request';
import { createProviderConnection, getConnectionModels, getModelDefaults, getProviderConnections, importLegacyConnections, patchProviderModel, saveModelDefaults, updateProviderConnection, syncProviderModels } from '../../api/ai';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});
vi.mock('../../api/ai', () => ({
  getProviderConnections: vi.fn(), getModelDefaults: vi.fn(), getConnectionModels: vi.fn(),
  createProviderConnection: vi.fn(), updateProviderConnection: vi.fn(), archiveProviderConnection: vi.fn(),
  syncProviderModels: vi.fn(), patchProviderModel: vi.fn(), deleteProviderModel: vi.fn(),
  saveModelDefaults: vi.fn(), testProviderConnection: vi.fn(), importLegacyConnections: vi.fn(),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(cleanup);

describe('credential edit isolation', () => {
  const first = { id: 'one', displayName: 'First gateway', revision: 1, enabled: true, credentialPresent: true,
    baseUrl: 'https://one.test', protocol: 'OPENAI_CHAT_COMPATIBLE', archived: false };
  const second = { ...first, id: 'two', displayName: 'Second gateway', revision: 8, baseUrl: 'https://two.test' };

  async function setup() {
    vi.mocked(createProviderConnection).mockReset();
    vi.mocked(updateProviderConnection).mockReset();
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [first, second] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } } as never);
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: [] } as never);
    render(<ProviderConnections />);
    await screen.findByText(first.displayName);
  }

  it('imports legacy providers once and permits a retry when the request fails', async () => {
    await setup();
    let fail!: (error: Error) => void;
    vi.mocked(importLegacyConnections).mockReturnValueOnce(new Promise((_, reject) => { fail = reject; }))
      .mockResolvedValueOnce({ code: 200, message: '', data: [] });
    const button = screen.getByRole('button', { name: 'Import legacy providers' });
    act(() => { fireEvent.click(button); fireEvent.click(button); });
    expect(importLegacyConnections).toHaveBeenCalledOnce();
    await act(async () => fail(new Error('offline')));
    fireEvent.click(button);
    await waitFor(() => expect(importLegacyConnections).toHaveBeenCalledTimes(2));
  });

  it('keeps embedding help outside the selector label and dismisses it with Escape', async () => {
    await setup();
    const hint = screen.getByRole('button', { name: 'Embedding · Help' });
    expect(hint.closest('label')).toBeNull();
    expect(screen.getByRole('combobox', { name: 'Embedding' })).toBeTruthy();
    fireEvent.click(hint);
    expect(hint.getAttribute('aria-expanded')).toBe('true');
    fireEvent.keyDown(hint, { key: 'Escape' });
    expect(hint.getAttribute('aria-expanded')).toBe('false');
  });

  it('keeps add validation inline and locks a pending create until the request settles', async () => {
    await setup();
    let resolve!: (value: never) => void;
    vi.mocked(createProviderConnection).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    fireEvent.click(screen.getByRole('button', { name: /Add connection$/ }));
    const dialog = within(await screen.findByRole('dialog'));
    const name = dialog.getByLabelText('Connection name') as HTMLInputElement;
    const save = dialog.getByRole('button', { name: 'OK' });
    fireEvent.click(save);
    expect(await dialog.findByText('Please enter provider name')).toBeTruthy();
    expect(createProviderConnection).not.toHaveBeenCalled();
    fireEvent.change(name, { target: { value: 'Local gateway' } });
    fireEvent.mouseDown(dialog.getByRole('combobox', { name: 'Protocol' }));
    fireEvent.click(await screen.findByText('Ollama'));
    fireEvent.click(save);
    fireEvent.click(save);
    await waitFor(() => expect(createProviderConnection).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      displayName: 'Local gateway', protocol: 'OLLAMA', baseUrl: 'http://localhost:11434', authType: 'NONE',
    })));
    expect(name.disabled).toBe(true);
    expect((dialog.getByRole('button', { name: 'Cancel' }) as HTMLButtonElement).disabled).toBe(true);
    await act(async () => resolve({ code: 503 } as never));
    expect(name.disabled).toBe(false);
    expect(name.value).toBe('Local gateway');
  });

  it('keeps an edit locked across a parallel sync and separates key replacement from removal', async () => {
    await setup();
    let finishSync!: (value: never) => void;
    let finishEdit!: (value: never) => void;
    vi.mocked(syncProviderModels).mockReturnValueOnce(new Promise(done => { finishSync = done; }));
    vi.mocked(updateProviderConnection).mockReturnValueOnce(new Promise(done => { finishEdit = done; }))
      .mockResolvedValueOnce({ code: 200, data: first } as never);
    fireEvent.click(screen.getAllByRole('button', { name: /Sync/i })[0]);
    const draft = await edit(0);
    fireEvent.change(draft.key, { target: { value: 'replacement' } });
    fireEvent.click(draft.clear);
    await waitFor(() => expect(draft.key.disabled).toBe(true));
    fireEvent.click(draft.save);
    await waitFor(() => expect(updateProviderConnection).toHaveBeenCalledExactlyOnceWith('one', expect.objectContaining({
      clearCredential: true, replaceApiKey: false, apiKey: undefined, revision: 1,
    })));
    await act(async () => finishSync({ code: 200 } as never));
    expect((draft.cancel as HTMLButtonElement).disabled).toBe(true);
    expect((draft.clear as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(draft.cancel);
    fireEvent.click(draft.save);
    expect(updateProviderConnection).toHaveBeenCalledOnce();
    await act(async () => finishEdit({ code: 500 } as never));
    fireEvent.click(draft.clear);
    expect(draft.key.value).toBe('replacement');
    fireEvent.click(draft.save);
    await waitFor(() => expect(updateProviderConnection).toHaveBeenLastCalledWith('one', expect.objectContaining({
      clearCredential: false, replaceApiKey: true, apiKey: 'replacement', revision: 1,
    })));
  });

  async function edit(index: number) {
    fireEvent.click(screen.getAllByRole('button', { name: /Manage$/ })[index]);
    const dialog = within(await screen.findByRole('dialog'));
    return {
      key: dialog.getByLabelText(/Replace API key/) as HTMLInputElement,
      clear: dialog.getAllByRole('switch')[0],
      cancel: dialog.getByRole('button', { name: /Cancel/i }),
      save: dialog.getByRole('button', { name: /^OK$/i }),
    };
  }

  it('discards replacement and clear intent on cancel even if the next editor is the same connection', async () => {
    await setup();
    const original = await edit(0);
    fireEvent.change(original.key, { target: { value: 'discard-this' } });
    fireEvent.click(original.clear);
    expect(original.clear.getAttribute('aria-checked')).toBe('true');
    fireEvent.click(original.cancel);
    const reopened = await edit(0);
    expect(reopened.key.value).toBe('');
    expect(reopened.clear.getAttribute('aria-checked')).toBe('false');
    fireEvent.click(reopened.clear);
    fireEvent.click(reopened.cancel);
    const next = await edit(1);
    vi.mocked(updateProviderConnection).mockResolvedValueOnce({ code: 200, data: second } as never);
    fireEvent.click(next.save);
    await waitFor(() => expect(updateProviderConnection).toHaveBeenCalledWith('two', {
      displayName: second.displayName, baseUrl: second.baseUrl, enabled: true, revision: 8,
      apiKey: undefined, replaceApiKey: false, clearCredential: false,
    }));
  });

  it('does not close a new account’s editor when the previous account’s request completes', async () => {
    await setup();
    let resolve!: (value: never) => void;
    vi.mocked(updateProviderConnection).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const original = await edit(0);
    fireEvent.click(original.clear);
    fireEvent.click(original.save);
    await waitFor(() => expect(updateProviderConnection).toHaveBeenCalledOnce());
    await act(async () => { clearSession(); });
    await screen.findByText(first.displayName);
    const next = await edit(1);
    fireEvent.change(next.key, { target: { value: 'new-draft' } });
    await act(async () => resolve({ code: 200, data: first } as never));
    expect(screen.getByRole('dialog').contains(next.key)).toBe(true);
    expect(next.key.value).toBe('new-draft');
    expect(next.clear.getAttribute('aria-checked')).toBe('false');
  });

  it('drops the old credential draft when a pending sync changes the revision', async () => {
    await setup();
    let resolve!: (value: never) => void;
    vi.mocked(syncProviderModels).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    fireEvent.click(screen.getAllByRole('button', { name: /Sync/i })[0]);
    const original = await edit(0);
    fireEvent.click(original.clear);
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{ ...first, revision: 2 }] } as never);
    await act(async () => resolve({ code: 200 } as never));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const next = await edit(0);
    expect(next.clear.getAttribute('aria-checked')).toBe('false');
    expect(updateProviderConnection).not.toHaveBeenCalled();
  });
});

describe('additional provider connections', () => {
  it('shows connection models and the current default references', async () => {
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{
      id: 'conn_a', displayName: 'Company gateway', preset: 'openai', protocol: 'OPENAI_CHAT_COMPATIBLE',
      authType: 'API_KEY', baseUrl: 'https://gateway.example/v1', credentialPresent: true,
      enabled: true, archived: false, revision: 2, discoveryStatus: 'SUCCESS', discoveryError: null,
      lastDiscoveryAt: null, createdAt: null, updatedAt: null,
    }] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: {
      chat: 'conn_a|model-a', embedding: '',
    } } as never);
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: [{
      id: 1, connectionId: 'conn_a', modelId: 'model-a', displayName: 'Model A', source: 'PROVIDER',
      enabled: true, missing: false, capabilitiesJson: null, contextWindow: 128000,
      maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
    }] } as never);

    render(<ProviderConnections />);

    expect(await screen.findByText('Company gateway')).toBeTruthy();
    expect(await screen.findByText('model-a')).toBeTruthy();
    expect(screen.getByText('OpenAI compatible')).toBeTruthy();
  });
});

describe('provider model bulk controls', () => {
  it('enables all non-missing models and leaves missing rows untouched', async () => {
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{
      id: 'conn_a', displayName: 'Company gateway', preset: 'openai', protocol: 'OPENAI_CHAT_COMPATIBLE',
      authType: 'API_KEY', baseUrl: 'https://gateway.example/v1', credentialPresent: true,
      enabled: true, archived: false, revision: 2, discoveryStatus: 'SUCCESS', discoveryError: null,
      lastDiscoveryAt: null, createdAt: null, updatedAt: null,
    }] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } } as never);
    const disabledModel = {
      id: 2, connectionId: 'conn_a', modelId: 'model-b', displayName: 'Model B', source: 'PROVIDER',
      enabled: false, missing: false, capabilitiesJson: null, contextWindow: null,
      maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
    };
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: [{
      id: 1, connectionId: 'conn_a', modelId: 'model-a', displayName: 'Model A', source: 'PROVIDER',
      enabled: true, missing: false, capabilitiesJson: null, contextWindow: null,
      maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
    }, disabledModel, { ...disabledModel, id: 3, modelId: 'missing-model', missing: true }] } as never);
    vi.mocked(patchProviderModel).mockResolvedValue({ code: 200, data: { ...disabledModel, enabled: true } } as never);

    render(<ProviderConnections />);
    fireEvent.click(await screen.findByRole('button', { name: 'Enable all models' }));

    await waitFor(() => expect(patchProviderModel).toHaveBeenCalledWith('conn_a', 2, { enabled: true }));
    expect(patchProviderModel).toHaveBeenCalledTimes(1);
  });
});

describe('provider model bulk controls', () => {
  it('keeps successful model updates when another request fails', async () => {
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{
      id: 'conn_a', displayName: 'Company gateway', preset: 'openai', protocol: 'OPENAI_CHAT_COMPATIBLE',
      authType: 'API_KEY', baseUrl: 'https://gateway.example/v1', credentialPresent: true,
      enabled: true, archived: false, revision: 2, discoveryStatus: 'SUCCESS', discoveryError: null,
      lastDiscoveryAt: null, createdAt: null, updatedAt: null,
    }] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } } as never);
    const modelA = {
      id: 1, connectionId: 'conn_a', modelId: 'chat-a', displayName: 'Chat A', source: 'PROVIDER',
      enabled: false, missing: false, capabilitiesJson: null, contextWindow: null,
      maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
    };
    const modelB = { ...modelA, id: 2, modelId: 'chat-b', displayName: 'Chat B' };
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: [modelA, modelB] } as never);
    vi.mocked(patchProviderModel)
      .mockResolvedValueOnce({ code: 200, data: { ...modelA, enabled: true } } as never)
      .mockRejectedValueOnce(new Error('network'));

    render(<ProviderConnections />);
    fireEvent.click(await screen.findByRole('button', { name: 'Enable all models' }));

    await waitFor(() => expect(patchProviderModel).toHaveBeenCalledTimes(2));
    const row = screen.getByText('chat-a').closest('tr');
    expect(row).not.toBeNull();
    expect(within(row!).getByRole('switch').getAttribute('aria-checked')).toBe('true');
  });
});

describe('provider defaults', () => {
  it('shows the server-selected automatic model without saving a default', async () => {
    vi.mocked(saveModelDefaults).mockClear();
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{
      id: 'conn_a', displayName: 'Gateway', enabled: true, archived: false, protocol: 'OLLAMA',
    }] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: {
      chat: '', embedding: '', automaticChat: 'conn_a|second',
    } } as never);
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: ['first', 'second'].map((modelId, id) =>
      ({ id, modelId, displayName: modelId, connectionId: 'conn_a', enabled: true, missing: false })) } as never);
    render(<ProviderConnections />);
    expect(await screen.findByText('Automatic · second · Gateway')).toBeTruthy();
    expect(saveModelDefaults).not.toHaveBeenCalled();
  });

  it('warns about a default that points to a missing model and can clear it', async () => {
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [{
      id: 'conn_a', displayName: 'Company gateway', preset: 'openai', protocol: 'OPENAI_CHAT_COMPATIBLE',
      authType: 'API_KEY', baseUrl: 'https://gateway.example/v1', credentialPresent: true,
      enabled: true, archived: false, revision: 2, discoveryStatus: 'SUCCESS', discoveryError: null,
      lastDiscoveryAt: null, createdAt: null, updatedAt: null,
    }] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: {
      chat: 'conn_a|removed-model', embedding: '',
    } } as never);
    vi.mocked(getConnectionModels).mockResolvedValue({ code: 200, data: [{
      id: 1, connectionId: 'conn_a', modelId: 'model-a', displayName: 'Model A', source: 'PROVIDER',
      enabled: true, missing: false, capabilitiesJson: null, contextWindow: 128000,
      maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
    }] } as never);
    vi.mocked(saveModelDefaults).mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } } as never);

    render(<ProviderConnections />);

    expect(await screen.findByText('Saved default is unavailable')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Clear unavailable defaults' }));
    await waitFor(() => expect(saveModelDefaults).toHaveBeenCalledWith({ chat: '' }));
    expect(await screen.findByText('Unavailable defaults cleared')).toBeTruthy();
  });

  it('shows an add-connection placeholder instead of a sync hint when no connection exists', async () => {
    vi.mocked(getProviderConnections).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getModelDefaults).mockResolvedValue({ code: 200, data: { chat: '', embedding: '' } } as never);

    render(<ProviderConnections />);

    expect(await screen.findByText('No additional connections yet')).toBeTruthy();
    expect(screen.queryByText('Saved default is unavailable')).toBeNull();
    expect(screen.getAllByText('Add a connection to choose a model').length).toBe(2);
  });
});
