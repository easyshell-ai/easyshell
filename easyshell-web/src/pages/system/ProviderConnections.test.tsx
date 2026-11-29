import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import ProviderConnections from './ProviderConnections';
import { getConnectionModels, getModelDefaults, getProviderConnections } from '../../api/ai';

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
