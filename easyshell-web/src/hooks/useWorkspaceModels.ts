import { useCallback, useEffect, useState } from 'react';
import { getAvailableProviders } from '../api/agent';
import { copilotGetStatus, getAiConfig, getProviderModels } from '../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

export interface WorkspaceModelOption {
  provider: string;
  model: string;
  label: string;
}

export interface WorkspaceModelGroup {
  provider: string;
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
export function useWorkspaceModels() {
  const [state, setState] = useState<WorkspaceModelsState>(initialState);
  const [revision, setRevision] = useState(0);
  const reload = useCallback(() => {
    setState(initialState);
    setRevision(value => value + 1);
  }, []);

  useEffect(() => {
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
      for (const item of available || []) {
        if (item.configured === true && typeof item.key === 'string' && item.key.trim()) {
          configured.set(item.key, typeof item.model === 'string' ? item.model.trim() : '');
        }
      }
      for (const [provider, settings] of Object.entries(config?.providers || {})) {
        if (!settings || provider === 'github-copilot') continue;
        // Credentials are masked by the existing config API; never retain them in hook state.
        const known = available?.find(item => item.key === provider);
        if (known ? known.configured : !!settings.apiKey?.trim() || (provider === 'ollama' && !!settings.baseUrl?.trim())) {
          configured.set(provider, settings.model?.trim() || configured.get(provider) || '');
        }
      }
      const failedProviders: string[] = [];
      if (config?.providers['github-copilot']) {
        try {
          const status = await copilotGetStatus();
          if (status.code !== 200 || typeof status.data?.authenticated !== 'boolean') throw new Error('status unavailable');
          if (status.data.authenticated) configured.set('github-copilot', config.providers['github-copilot'].model?.trim() || '');
        } catch {
          failedProviders.push('github-copilot');
        }
      }
      const groups = await Promise.all([...configured].map(async ([provider, defaultModel]) => {
        const models = new Map<string, WorkspaceModelOption>();
        if (defaultModel) models.set(defaultModel, { provider, model: defaultModel, label: defaultModel });
        try {
          const response = await getProviderModels(provider);
          if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('models unavailable');
          for (const item of response.data) {
            if (typeof item?.id !== 'string' || !item.id.trim()) continue;
            const model = item.id.trim();
            models.set(model, { provider, model, label: typeof item.name === 'string' && item.name.trim() ? item.name : model });
          }
        } catch {
          failedProviders.push(provider);
        }
        return { provider, models: [...models.values()] };
      }));
      if (!current()) return;
      const hasModels = groups.some(group => group.models.length > 0);
      setState({ groups, failedProviders: failedProviders.sort(), configurationUnavailable,
        status: configurationUnavailable || failedProviders.length ? 'partial' : hasModels ? 'ready' : 'empty' });
    }
    void load();
    return () => { active = false; unsubscribe(); };
  }, [revision]);

  return { ...state, reload };
}
