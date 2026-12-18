import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import AiProviderSettings from './AiProviderSettings';
import { getAiConfig, getAiReadiness, saveAiConfig } from '../../api/ai';
import { notifyAiReadinessChanged } from '../../utils/settingsNavigation';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ i18n: { language: 'en-US', resolvedLanguage: 'en-US' }, t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }), initReactI18next: { type: '3rdParty', init: () => {} } };
});
vi.mock('../../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/ai')>(),
  getAiConfig: vi.fn(), getAiReadiness: vi.fn(), saveAiConfig: vi.fn(),
}));
vi.mock('./ProviderConnections', () => ({ default: () => <div>provider connections</div> }));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  vi.mocked(getAiConfig).mockResolvedValue({ code: 200, data: { enabled: true } } as never);
  vi.mocked(getAiReadiness).mockResolvedValue({ code: 200, data: {
    aiEnabled: true, chatProvider: '', chatModel: '', chatReady: true,
    embeddingProvider: '', embeddingModel: '', embeddingReady: false, sopReady: false, missing: [],
  } } as never);
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('AI provider settings', () => {
  it('ignores a stale readiness error after the refreshed result arrives', async () => {
    let reject!: (error: Error) => void;
    vi.mocked(getAiReadiness).mockReturnValueOnce(new Promise((_, fail) => { reject = fail; }))
      .mockResolvedValueOnce({ code: 200, data: {
        aiEnabled: true, chatProvider: '', chatModel: '', chatReady: false,
        embeddingProvider: '', embeddingModel: '', embeddingReady: false, sopReady: false, missing: [],
      } } as never);
    render(<AiProviderSettings />);
    await act(async () => { notifyAiReadinessChanged(); });
    await screen.findByText('Chat model not ready');
    await act(async () => reject(new Error('offline')));
    expect(screen.getByText('Chat model not ready')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
  });
  it('shows an actionable warning when AI is enabled but no chat model is ready', async () => {
    vi.mocked(getAiReadiness).mockResolvedValue({ code: 200, data: {
      aiEnabled: true, chatProvider: '', chatModel: '', chatReady: false,
      embeddingProvider: '', embeddingModel: '', embeddingReady: false, sopReady: false,
      missing: ['ai.model-defaults.chat'],
    } } as never);
    render(<AiProviderSettings />);
    expect(await screen.findByText('Chat model not ready')).toBeTruthy();
    expect(screen.getByText('Add a provider connection, sync its models, and choose a default chat model.')).toBeTruthy();
    expect(screen.getByText('provider connections')).toBeTruthy();
  });

  it('saves the master switch and re-checks readiness', async () => {
    vi.mocked(saveAiConfig).mockResolvedValue({ code: 200, data: null } as never);
    render(<AiProviderSettings />);
    const toggle = await screen.findByRole('switch', { name: 'Enable AI Features' });
    fireEvent.click(toggle);
    await waitFor(() => expect(saveAiConfig).toHaveBeenCalledWith({ enabled: false }));
    await waitFor(() => expect(getAiReadiness).toHaveBeenCalledTimes(2));
  });

  it('shows a retry when the master-switch configuration cannot be loaded', async () => {
    vi.mocked(getAiConfig).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ code: 200, data: { enabled: true } } as never);
    render(<AiProviderSettings />);
    expect(await screen.findByText('Failed to fetch AI configuration')).toBeTruthy();
    const retry = screen.getByRole('button', { name: 'Retry' });
    fireEvent.click(retry);
    await waitFor(() => expect(getAiConfig).toHaveBeenCalledTimes(2));
    expect(await screen.findByRole('switch', { name: 'Enable AI Features' })).toBeTruthy();
  });
});
