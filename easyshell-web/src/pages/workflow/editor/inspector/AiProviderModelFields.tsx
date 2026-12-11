import React, { useEffect, useState } from 'react';
import { AutoComplete, Form, Input, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { getAiConfig, getConnectionModels, getProviderCatalog, getProviderModels } from '../../../../api/ai';

/**
 * Shared provider and model selection for LLM and classifier nodes.
 *
 * Provider options are the keys from getAiConfig().providers. An empty selection
 * uses the default provider. getProviderModels(provider) supplies model suggestions,
 * and AutoComplete still accepts custom values. If configuration APIs fail, use
 * plain inputs so offline or restricted users can continue editing.
 */
export interface AiProviderModelFieldsProps {
  providerName: string;
  modelName: string;
}

interface ProviderState {
  providers: Array<{ value: string; label: string }>;
  failed: boolean;
  loaded: boolean;
}

export const AiProviderModelFields: React.FC<AiProviderModelFieldsProps> = ({ providerName, modelName }) => {
  const { t } = useTranslation();
  const [state, setState] = useState<ProviderState>({ providers: [], failed: false, loaded: false });

  useEffect(() => {
    let cancelled = false;
    Promise.allSettled([getAiConfig(), getProviderCatalog()]).then(([configResult, catalogResult]) => {
      if (cancelled) return;
      const providers: Array<{ value: string; label: string }> = [];
      if (configResult.status === 'fulfilled' && configResult.value.code === 200 && configResult.value.data?.providers) {
        Object.keys(configResult.value.data.providers).forEach(value => providers.push({ value, label: value }));
      }
      if (catalogResult.status === 'fulfilled' && catalogResult.value.code === 200 && Array.isArray(catalogResult.value.data)) {
        catalogResult.value.data.forEach(entry => providers.push({
          value: entry.connection.id, label: entry.connection.displayName,
        }));
      }
      const fallback = providers.length === 0
        ? ['openai', 'anthropic', 'gemini', 'ollama', 'github-copilot'].map(value => ({ value, label: value }))
        : providers;
      setState({ providers: fallback, failed: providers.length === 0, loaded: true });
    }).catch(() => {
      if (!cancelled) setState({ providers: [], failed: true, loaded: true });
    });
    return () => {
      cancelled = true;
    };
  }, []);

  return (
    <div data-testid="ai-provider-model-fields">
      <Form.Item name={providerName} label={t('workflow.ai.provider')} tooltip={t('workflow.ai.providerHint')}>
        {state.loaded && !state.failed && state.providers.length > 0 ? (
          <Select
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder={t('workflow.ai.defaultProvider')}
            options={state.providers}
          />
        ) : (
          <Input allowClear placeholder={t('workflow.ai.defaultProvider')} />
        )}
      </Form.Item>
      <Form.Item noStyle shouldUpdate={(prev, next) => prev[providerName] !== next[providerName]}>
        {({ getFieldValue }) => (
          <ModelField
            provider={typeof getFieldValue(providerName) === 'string' ? getFieldValue(providerName) : ''}
            modelName={modelName}
          />
        )}
      </Form.Item>
    </div>
  );
};

const ModelField: React.FC<{ provider: string; modelName: string }> = ({ provider, modelName }) => {
  const { t } = useTranslation();
  const [state, setState] = useState<{
    provider: string;
    models: Array<{ value: string; label: string }>;
    failed: boolean;
  }>({ provider: '', models: [], failed: false });

  useEffect(() => {
    let cancelled = false;
    if (!provider) return () => { cancelled = true; };
    const load = provider.startsWith('conn_') ? getConnectionModels(provider, false) : getProviderModels(provider);
    load
      .then((res) => {
        if (cancelled) return;
        if (res.code === 200 && Array.isArray(res.data)) {
          setState({
            provider,
            models: (res.data as Array<{ id?: string | number; modelId?: string; name?: string; displayName?: string }>)
              .map((model) => {
                const value = String(model.modelId ?? model.id ?? '');
                return { value, label: model.displayName || model.name || value };
              }).filter(model => model.value),
            failed: false,
          });
        } else {
          setState({ provider, models: [], failed: true });
        }
      })
      .catch(() => {
        if (!cancelled) setState({ provider, models: [], failed: true });
      });
    return () => {
      cancelled = true;
    };
  }, [provider]);

  // Provider changes invalidate the old model list immediately, without clearing state in an effect.
  const options = state.provider === provider ? state.models : [];
  const failed = state.provider === provider ? state.failed : false;
  return (
    <Form.Item name={modelName} label={t('workflow.ai.model')} tooltip={t('workflow.ai.modelHint')}>
      {failed ? (
        <Input allowClear placeholder={t('workflow.ai.defaultModel')} />
      ) : (
        <AutoComplete
          allowClear
          options={options}
          placeholder={t('workflow.ai.defaultModel')}
          filterOption={(input, option) =>
            `${option?.value ?? ''} ${option?.label ?? ''}`.toLowerCase().includes(input.toLowerCase())
          }
        />
      )}
    </Form.Item>
  );
};

export default AiProviderModelFields;
