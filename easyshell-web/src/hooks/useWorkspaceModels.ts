import { useCallback, useEffect, useState } from 'react';
import { getAvailableProviders } from '../api/agent';
import { copilotGetStatus, getAiConfig, getChatModelCatalog, getProviderModels, type ModelCapabilities } from '../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';

export interface WorkspaceModelOption {
  provider: string;
  model: string;
  label: string;
  capabilities?: ModelCapabilities;
}

export interface WorkspaceModelGroup {
  provider: string;
  label?: string;
  models: WorkspaceModelOption[];
}

export interface WorkspaceModelsState {
  systemDefault?: { provider: string; model: string; automatic: boolean };
  status: 'loading' | 'ready' | 'empty' | 'partial' | 'error';
  groups: WorkspaceModelGroup[];
  failedProviders: string[];
  configurationUnavailable: boolean;
}

const initialState: WorkspaceModelsState = {
  status: 'loading', groups: [], failedProviders: [], configurationUnavailable: false,
};

/** Only server configuration and connection discovery can contribute model options. */
export function useWorkspaceModels(enabled = true) {
  const [state, setState] = useState<WorkspaceModelsState>(initialState);
  const [revision, setRevision] = useState(0);
  const reload = useCallback(() => {
    setState(initialState);
    setRevision(value => value + 1);
  }, []);

  useEffect(() => {
    if (!enabled) return;
    const onReadinessChanged = () => reload();
    window.addEventListener(AI_READINESS_CHANGED_EVENT, onReadinessChanged);
    return () => window.removeEventListener(AI_READINESS_CHANGED_EVENT, onReadinessChanged);
  }, [enabled, reload]);

  useEffect(() => {
    if (!enabled) return;
    let active = true;
    const epoch = getSessionEpoch();
    const current = () => active && epoch === getSessionEpoch();
    const unsubscribe = subscribeSessionEpoch(() => {
      if (epoch !== getSessionEpoch()) {
        active = false;
        setState({ ...initialState, status: 'error', configurationUnavailable: true });
      }
    });
    async function load() {
      const response = await getChatModelCatalog().catch(() => null);
      if (!current()) return;
      if (response?.code !== 200 || !Array.isArray(response.data?.groups)
          || typeof response.data.legacyDiscovery !== 'boolean') {
        setState({ ...initialState, status: 'error', configurationUnavailable: true });
        return;
      }
      if (!response.data.legacyDiscovery || response.data.groups.length) {
        const groups = response.data.groups.map(({ provider, label, models }) => ({
          provider, label, models: models.map(model => ({ ...model, provider })),
        }));
        const ref = response.data.systemDefault;
        const systemDefault = ref && groups.some(group => group.provider === ref.connectionId
          && group.models.some(item => item.model === ref.modelId))
          ? { provider: ref.connectionId, model: ref.modelId, automatic: response.data.automatic === true } : undefined;
        setState({ ...initialState, groups, systemDefault, status: groups.length ? 'ready' : 'empty' });
        return;
      }
      const [availableResult, configResult] = await Promise.allSettled([getAvailableProviders(), getAiConfig()]);
      if (!current()) return;
      const available = availableResult.status === 'fulfilled' && availableResult.value.code === 200
        && Array.isArray(availableResult.value.data) ? availableResult.value.data : undefined;
      const config = configResult.status === 'fulfilled' && configResult.value.code === 200
        && configResult.value.data?.providers && typeof configResult.value.data.providers === 'object'
        ? configResult.value.data : undefined;
      const configurationUnavailable = !available || !config;
      if (!available && !config) {
        setState({ ...initialState, status: 'error', configurationUnavailable: true });
        return;
      }
      const configured = new Map<string, string>();
      const hasAuthoritativeProviders = Array.isArray(available);
      if (hasAuthoritativeProviders) {
        // The server computes this flag from the real stored credential. Never infer a
        // configured provider from the masked value returned by the config endpoint.
        for (const item of available) {
          if (item.configured === true && typeof item.key === 'string' && item.key.trim()) {
            configured.set(item.key, typeof item.model === 'string' ? item.model.trim() : '');
          }
        }
      } else {
        // Configuration endpoint fallback for older servers; reject masked placeholders.
        for (const [provider, settings] of Object.entries(config?.providers || {})) {
          if (!settings || provider === 'github-copilot') continue;
          const key = typeof settings.apiKey === 'string' ? settings.apiKey.trim() : '';
          const realKey = !!key && !/^[*•\s]+$/.test(key);
          if (realKey || (provider === 'ollama' && !!settings.baseUrl?.trim())) {
            configured.set(provider, settings.model?.trim() || '');
          }
        }
      }
      const failedProviders: string[] = [];
      const defaultProvider = config?.defaultProvider;
      if (config?.providers['github-copilot']) {
        try {
          const status = await copilotGetStatus();
          if (status.code === 200 && status.data?.authenticated === true) {
            configured.set('github-copilot', config.providers['github-copilot'].model?.trim() || '');
          }
        } catch {
          // Copilot auth is a separate OAuth state; it is not a configured provider failure.
        }
      }
      if (!current()) return;
      const groups = await Promise.all([...configured].map(async ([provider, defaultModel]) => {
        const models = new Map<string, WorkspaceModelOption>();
        if (defaultModel) {
          models.set(defaultModel, { provider, model: defaultModel, label: defaultModel });
        }
        try {
          const response = await getProviderModels(provider);
          if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('models unavailable');
          for (const item of response.data) {
            if (typeof item?.id !== 'string' || !item.id.trim()) continue;
            const model = item.id.trim();
            if (item.capabilities?.chat === false) {
              models.delete(model);
              continue;
            }
            models.set(model, { provider, model, capabilities: item.capabilities,
              label: typeof item.name === 'string' && item.name.trim() ? item.name : model });
          }
        } catch {
          // A non-default provider with a broken/unusable credential must not appear in the
          // picker as a selectable model. Keep only the configured default provider's model.
          if (provider !== defaultProvider) return { provider, models: [] };
          failedProviders.push(provider);
        }
        return { provider, models: [...models.values()] };
      }));
      if (!current()) return;
      const visibleGroups = groups.filter(group => group.models.length > 0);
      const hasModels = visibleGroups.length > 0;
      const defaultModel = defaultProvider && configured.get(defaultProvider);
      const systemDefault = defaultProvider && defaultModel && visibleGroups.some(group =>
        group.provider === defaultProvider && group.models.some(item => item.model === defaultModel))
        ? { provider: defaultProvider, model: defaultModel, automatic: false } : undefined;
      setState({ groups: visibleGroups, systemDefault, failedProviders: failedProviders.sort(), configurationUnavailable,
        status: configurationUnavailable || failedProviders.length ? 'partial' : hasModels ? 'ready' : 'empty' });
    }
    void load();
    return () => { active = false; unsubscribe(); };
  }, [revision, enabled]);

  return { ...state, reload };
}
