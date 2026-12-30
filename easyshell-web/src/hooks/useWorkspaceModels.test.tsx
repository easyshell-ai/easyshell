import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useWorkspaceModels } from './useWorkspaceModels';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';

const mocks = vi.hoisted(() => ({ available: vi.fn(), config: vi.fn(), models: vi.fn(), copilot: vi.fn(), catalog: vi.fn(),
  epoch: 0, listeners: new Set<() => void>() }));
vi.mock('../api/agent', () => ({ getAvailableProviders: mocks.available }));
vi.mock('../api/ai', () => ({ getAiConfig: mocks.config, getProviderModels: mocks.models, getChatModelCatalog: mocks.catalog, copilotGetStatus: mocks.copilot }));
vi.mock('../api/request', () => ({ getSessionEpoch: () => mocks.epoch, subscribeSessionEpoch: (listener: () => void) => {
  mocks.listeners.add(listener); return () => mocks.listeners.delete(listener);
} }));
beforeEach(() => {
  mocks.available.mockReset().mockResolvedValue({ code: 200, data: [
    { key: 'openai', configured: true, model: 'configured-private-model' },
    { key: 'anthropic', configured: false, model: 'must-not-appear' },
  ] });
  mocks.config.mockReset().mockResolvedValue({ code: 200, data: { defaultProvider: 'openai', providers: {
    openai: { model: 'configured-private-model', apiKey: '***' },
    anthropic: { model: 'must-not-appear', apiKey: '' },
  } } });
  mocks.models.mockReset().mockResolvedValue({ code: 200, data: [
    { id: 'connected-model', name: 'Connected model' }, { id: 'connected-model', name: 'Connected model' }, { id: '' },
  ] });
  mocks.copilot.mockReset().mockResolvedValue({ code: 200, data: { authenticated: false } });
  mocks.catalog.mockReset().mockResolvedValue({ code: 200, data: { legacyDiscovery: true, groups: [] } });
});
afterEach(cleanup);

describe('workspace model configuration', () => {
  it('groups actual configured and discovered models, excludes unconfigured providers and deduplicates', async () => {
    const { result } = renderHook(useWorkspaceModels);
    expect(result.current.status).toBe('loading');
    await act(async () => {});
    expect(result.current.status).toBe('ready');
    expect(result.current.systemDefault).toEqual({ provider: 'openai', model: 'configured-private-model', automatic: false });
    expect(result.current.groups).toEqual([{ provider: 'openai', models: [
      { provider: 'openai', model: 'configured-private-model', label: 'configured-private-model' },
      { provider: 'openai', model: 'connected-model', label: 'Connected model' },
    ] }]);
    expect(mocks.models).toHaveBeenCalledExactlyOnceWith('openai');
  });

  it('does not substitute a discovered option for an unavailable legacy default', async () => {
    mocks.models.mockResolvedValue({ code: 200, data: [
      { id: 'configured-private-model', capabilities: { chat: false } }, { id: 'another', name: 'Another' },
    ] });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.groups[0].models.map(option => option.model)).toEqual(['another']);
    expect(result.current.systemDefault).toBeUndefined();
  });

  it('adds catalog connections as independent provider groups', async () => {
    mocks.catalog.mockResolvedValue({ code: 200, data: { legacyDiscovery: false,
      systemDefault: { connectionId: 'conn_a', modelId: 'embed-chat' }, automatic: true, groups: [{
      provider: 'conn_a', label: 'Company gateway',
      models: [
        { model: 'model-a', label: 'Model A' },
        { model: 'embed-chat', label: 'embed-chat', capabilities: { maxTools: 0 } },
      ],
    }] } });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.systemDefault).toEqual({ provider: 'conn_a', model: 'embed-chat', automatic: true });
    expect(result.current.groups).toEqual([{
      provider: 'conn_a', label: 'Company gateway', models: [
        { provider: 'conn_a', model: 'model-a', label: 'Model A' },
        { provider: 'conn_a', model: 'embed-chat', label: 'embed-chat', capabilities: { maxTools: 0 } },
      ],
    }]);
    expect(mocks.catalog).toHaveBeenCalledTimes(1);
    expect(mocks.available).not.toHaveBeenCalled();
    expect(mocks.config).not.toHaveBeenCalled();
    expect(mocks.models).not.toHaveBeenCalled();
  });

  it('keeps a managed empty catalog empty even if legacy credentials are available', async () => {
    mocks.catalog.mockResolvedValue({ code: 200, data: { legacyDiscovery: false, groups: [] } });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current).toMatchObject({ status: 'empty', groups: [], configurationUnavailable: false });
    expect(mocks.available).not.toHaveBeenCalled();
    expect(mocks.config).not.toHaveBeenCalled();
    expect(mocks.models).not.toHaveBeenCalled();
  });

  it.each([403, 503, 200])('does not expose legacy options after an unavailable or malformed catalog (%s)', async code => {
    mocks.catalog.mockResolvedValue({ code, data: null });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current).toMatchObject({ status: 'error', groups: [], configurationUnavailable: true });
    expect(mocks.available).not.toHaveBeenCalled();
    expect(mocks.config).not.toHaveBeenCalled();
    expect(mocks.models).not.toHaveBeenCalled();
  });

  it.each(['network', 'business', 'invalid'])('keeps a real configured model with explicit %s discovery failure', async failure => {
    if (failure === 'network') mocks.models.mockRejectedValue(new Error('offline'));
    else mocks.models.mockResolvedValue({ code: failure === 'business' ? 502 : 200, data: null });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.status).toBe('partial');
    expect(result.current.failedProviders).toEqual(['openai']);
    expect(result.current.groups[0].models.map(item => item.model)).toEqual(['configured-private-model']);
  });

  it('hides a non-default configured provider when its model discovery is unusable', async () => {
    mocks.available.mockResolvedValue({ code: 200, data: [
      { key: 'openai', configured: true, model: 'configured-private-model' },
      { key: 'gemini', configured: true, model: 'placeholder-model' },
    ] });
    mocks.config.mockResolvedValue({ code: 200, data: { defaultProvider: 'openai', providers: {
      openai: { model: 'configured-private-model', apiKey: '***' },
      gemini: { model: 'placeholder-model', apiKey: '***' },
    } } });
    mocks.models.mockImplementation((provider: string) => provider === 'openai'
      ? Promise.resolve({ code: 200, data: [{ id: 'connected-model' }] })
      : Promise.reject(new Error('provider unavailable')));
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.groups.map(group => group.provider)).toEqual(['openai']);
    expect(result.current.failedProviders).toEqual([]);
    expect(result.current.status).toBe('ready');
  });

  it('reports empty configuration without inventing models', async () => {
    mocks.available.mockResolvedValue({ code: 200, data: [] });
    mocks.config.mockResolvedValue({ code: 200, data: { providers: {} } });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.status).toBe('empty');
    expect(result.current.groups).toEqual([]);
    expect(mocks.models).not.toHaveBeenCalled();
  });

  it('reports total configuration failure and retries through existing APIs', async () => {
    mocks.available.mockRejectedValueOnce(new Error('offline'));
    mocks.config.mockResolvedValueOnce({ code: 403 });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.status).toBe('error');
    expect(result.current.groups).toEqual([]);
    act(() => result.current.reload());
    expect(result.current.status).toBe('loading');
    await act(async () => {});
    expect(result.current.status).toBe('ready');
  });

  it('uses available-provider evidence when config is denied and marks the omission', async () => {
    mocks.config.mockRejectedValue(new Error('denied'));
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.status).toBe('partial');
    expect(result.current.configurationUnavailable).toBe(true);
    expect(result.current.groups[0].provider).toBe('openai');
  });

  it('includes Copilot only when its existing authentication API confirms configuration', async () => {
    mocks.config.mockResolvedValue({ code: 200, data: { providers: { 'github-copilot': { model: 'copilot-configured' } } } });
    mocks.copilot.mockResolvedValue({ code: 200, data: { authenticated: true } });
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.groups.find(group => group.provider === 'github-copilot')?.models[0].model).toBe('copilot-configured');
    expect(mocks.models).toHaveBeenCalledWith('github-copilot');
  });

  it('reloads when settings announce a provider or default-model change', async () => {
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    expect(result.current.status).toBe('ready');

    mocks.catalog.mockResolvedValue({ code: 200, data: { legacyDiscovery: false, groups: [{
      provider: 'conn_new', label: 'New provider', models: [{ model: 'model-new', label: 'New model' }],
    }] } });
    act(() => { window.dispatchEvent(new Event(AI_READINESS_CHANGED_EVENT)); });
    await act(async () => {});

    expect(result.current.groups).toEqual([{ provider: 'conn_new', label: 'New provider', models: [
      { provider: 'conn_new', model: 'model-new', label: 'New model' },
    ] }]);
  });

  it('clears models on session change and ignores a pending old response', async () => {
    let resolve!: (value: unknown) => void;
    mocks.models.mockReturnValue(new Promise(done => { resolve = done; }));
    const { result } = renderHook(useWorkspaceModels);
    await act(async () => {});
    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    await act(async () => { resolve({ code: 200, data: [{ id: 'old-model' }] }); });
    expect(result.current.status).toBe('error');
    expect(result.current.groups).toEqual([]);
  });
});
