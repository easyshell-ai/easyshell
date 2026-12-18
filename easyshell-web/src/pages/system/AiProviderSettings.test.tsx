import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import AiProviderSettings from './AiProviderSettings';
import { getAiConfig, getAiReadiness, getBuiltInPrompts, saveAiConfig, type BuiltInPrompt } from '../../api/ai';
import { clearSession } from '../../api/request';
import { notifyAiReadinessChanged } from '../../utils/settingsNavigation';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../i18n/testTranslate');
  return { useTranslation: () => ({ i18n: { language: 'en-US', resolvedLanguage: 'en-US' }, t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }), initReactI18next: { type: '3rdParty', init: () => {} } };
});
vi.mock('../../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/ai')>(),
  getAiConfig: vi.fn(), getAiReadiness: vi.fn(), getBuiltInPrompts: vi.fn(), saveAiConfig: vi.fn(),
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

describe('built-in prompts', () => {
  const prompt: BuiltInPrompt = {
    module: 'core', id: 'shared', version: 3, sha256: 'a'.repeat(64),
    content: 'Keep spacing.\n  <img src="example">\n{{variable}}',
  };
  const toggle = () => screen.getByRole('button', { name: 'Built-in prompts' });

  it('loads once on expansion and shows exact read-only text and metadata for module-scoped IDs', async () => {
    vi.mocked(getBuiltInPrompts).mockResolvedValue({ code: 200, message: '', data: [
      { ...prompt, module: 'agents', content: 'Agent instructions' }, prompt,
    ] });
    render(<AiProviderSettings />);
    expect(toggle().getAttribute('aria-expanded')).toBe('false');
    expect(getBuiltInPrompts).not.toHaveBeenCalled();
    fireEvent.click(toggle());
    const core = await screen.findByRole('region', { name: 'Core rules' });
    const agents = screen.getByRole('region', { name: 'Default agent roles' });
    expect(within(agents).getByText('shared')).toBeTruthy();
    const summary = within(core).getByText('shared').closest('summary')!;
    fireEvent.click(summary);
    expect(summary.closest('details')?.open).toBe(true);
    expect(within(summary).getByText('Version 3')).toBeTruthy();
    expect(within(core).getByText(prompt.sha256)).toBeTruthy();
    expect(within(core).getByText(prompt.content, { normalizer: text => text }).textContent).toBe(prompt.content);
    expect(core.querySelector('img, textarea, input, [contenteditable]')).toBeNull();
    expect(within(core).queryByText('Agent instructions')).toBeNull();
    fireEvent.click(toggle());
    expect(screen.queryByRole('region', { name: 'Core rules' })).toBeNull();
    fireEvent.click(toggle());
    expect(getBuiltInPrompts).toHaveBeenCalledOnce();
    expect(saveAiConfig).not.toHaveBeenCalled();
  });

  it('keeps failures local, offers a retry and distinguishes an empty catalog', async () => {
    vi.mocked(getBuiltInPrompts).mockResolvedValueOnce({ code: 403, message: 'raw error', data: [prompt] })
      .mockResolvedValueOnce({ code: 200, message: '', data: [] });
    render(<AiProviderSettings />);
    fireEvent.click(toggle());
    await screen.findByText('Unable to load built-in prompts');
    expect(screen.queryByText('raw error')).toBeNull();
    expect(screen.queryByText('shared')).toBeNull();
    expect(screen.getByText('provider connections')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await screen.findByText('No built-in prompts are available.');
  });

  it('discards late and already displayed prompts on session changes', async () => {
    let finish!: (value: Awaited<ReturnType<typeof getBuiltInPrompts>>) => void;
    vi.mocked(getBuiltInPrompts).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce({ code: 200, message: '', data: [{ ...prompt, id: 'current' }] });
    render(<AiProviderSettings />);
    fireEvent.click(toggle());
    expect(screen.getByRole('status').textContent).toBe('Loading...');
    await act(async () => { clearSession(); });
    expect(toggle().getAttribute('aria-expanded')).toBe('false');
    expect(getBuiltInPrompts).toHaveBeenCalledOnce();
    fireEvent.click(toggle());
    await screen.findByText('current');
    await act(async () => { finish({ code: 200, message: '', data: [prompt] }); });
    expect(screen.queryByText('shared')).toBeNull();
    expect(screen.getByText('current')).toBeTruthy();
    await act(async () => { clearSession(); });
    expect(screen.queryByText('current')).toBeNull();
  });
});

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
