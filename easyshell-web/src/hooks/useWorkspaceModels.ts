import { useCallback, useEffect, useState } from 'react';
import { getAvailableProviders } from '../api/agent';
import { copilotGetStatus, getAiConfig, getProviderCatalog, getProviderModels } from '../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';
import { isEmbeddingModel } from '../utils/modelKind';

export interface WorkspaceModelOption {
  provider: string;
  model: string;
  label: string;
}

export interface WorkspaceModelGroup {
  provider: string;
  label?: string;
  models: WorkspaceModelOption[];
}

export interface WorkspaceModelsState {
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
      const [availableResult, configResult, catalogResult] = await Promise.allSettled([
        getAvailableProviders(), getAiConfig(), getProviderCatalog(),
      ]);
      if (!current()) return;
      const available = availableResult.status === 'fulfilled' && availableResult.value.code === 200
        && Array.isArray(availableResult.value.data) ? availableResult.value.data : undefined;
      const config = configResult.status === 'fulfilled' && configResult.value.code === 200
        && configResult.value.data?.providers && typeof configResult.value.data.providers === 'object'
        ? configResult.value.data : undefined;
      const catalog = catalogResult.status === 'fulfilled' && catalogResult.value.code === 200
        && Array.isArray(catalogResult.value.data) ? catalogResult.value.data : undefined;
      const connectionGroups: WorkspaceModelGroup[] = (catalog || [])
        .filter(entry => entry.connection?.enabled !== false && !entry.connection?.archived)
        .map(entry => {
          const connection = entry.connection;
          return {
            provider: connection.id,
            label: connection.displayName,
            models: (entry.models || []).filter(model => model.enabled && !model.missing && !isEmbeddingModel(model.modelId))
              .map(model => ({ provider: connection.id, model: model.modelId,
                label: model.displayName || model.modelId })),
          };
        }).filter(group => group.models.length > 0);
      // When the provider registry catalog has active connections, it is the authoritative source
      // of enabled connections and enabled models — do not re-expose raw legacy discovery lists
      // that include models the user explicitly disabled.
      if (catalog && catalog.length > 0) {
        const hasModels = connectionGroups.length > 0;
        setState({
          groups: connectionGroups,
          failedProviders: [],
          configurationUnavailable: false,
          status: hasModels ? 'ready' : 'empty',
        });
        return;
      }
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
      const groups = await Promise.all([...configured].map(async ([provider, defaultModel]) => {
        const models = new Map<string, WorkspaceModelOption>();
        if (defaultModel && !isEmbeddingModel(defaultModel)) {
          models.set(defaultModel, { provider, model: defaultModel, label: defaultModel });
        }
        try {
          const response = await getProviderModels(provider);
          if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('models unavailable');
          for (const item of response.data) {
            if (typeof item?.id !== 'string' || !item.id.trim()) continue;
            const model = item.id.trim();
            if (isEmbeddingModel(model)) continue;
            models.set(model, { provider, model, label: typeof item.name === 'string' && item.name.trim() ? item.name : model });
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
      setState({ groups: visibleGroups, failedProviders: failedProviders.sort(), configurationUnavailable,
        status: configurationUnavailable || failedProviders.length ? 'partial' : hasModels ? 'ready' : 'empty' });
    }
    void load();
    return () => { active = false; unsubscribe(); };
  }, [revision, enabled]);

  return { ...state, reload };
}
