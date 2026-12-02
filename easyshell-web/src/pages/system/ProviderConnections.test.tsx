import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ProviderConnections from './ProviderConnections';
import { getConnectionModels, getModelDefaults, getProviderConnections, patchProviderModel, saveModelDefaults } from '../../api/ai';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options), i18n: { language: 'en-US', resolvedLanguage: 'en-US' } }) };
});
vi.mock('../../api/ai', () => ({
  getProviderConnections: vi.fn(), getModelDefaults: vi.fn(), getConnectionModels: vi.fn(),
  createProviderConnection: vi.fn(), updateProviderConnection: vi.fn(), archiveProviderConnection: vi.fn(),
  syncProviderModels: vi.fn(), patchProviderModel: vi.fn(), deleteProviderModel: vi.fn(),
  saveModelDefaults: vi.fn(), testProviderConnection: vi.fn(),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(cleanup);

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
    expect(screen.getAllByText('Add a connection to choose a model').length).toBe(2);
  });
});
