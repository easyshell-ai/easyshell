import React from 'react';
import { Button, Select } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { WorkspaceModelsState } from '../../../hooks/useWorkspaceModels';
import type { ReasoningEffort } from '../../../hooks/useAiChat';

const PROVIDER_LABELS: Record<string, string> = {
  openai: 'OpenAI', anthropic: 'Anthropic', gemini: 'Google Gemini', ollama: 'Ollama', 'github-copilot': 'GitHub Copilot',
};

const EffortBarsIcon: React.FC<{ level: ReasoningEffort }> = ({ level }) => {
  const activeCount = level === 'high' ? 3 : level === 'medium' ? 2 : level === 'low' ? 1 : 0;
  return (
    <svg className="workspace-effort-bars" width="12" height="11" viewBox="0 0 13 12" aria-hidden="true">
      <rect x="1" y="7" width="2.4" height="4" rx="1" fill="currentColor" opacity={activeCount === 0 ? 0.45 : activeCount >= 1 ? 1 : 0.22} />
      <rect x="5.3" y="4.5" width="2.4" height="6.5" rx="1" fill="currentColor" opacity={activeCount === 0 ? 0.45 : activeCount >= 2 ? 1 : 0.22} />
      <rect x="9.6" y="1.5" width="2.4" height="9.5" rx="1" fill="currentColor" opacity={activeCount === 0 ? 0.45 : activeCount >= 3 ? 1 : 0.22} />
    </svg>
  );
};

export interface WorkspaceModelSelectProps extends WorkspaceModelsState {
  provider: string;
  model: string;
  onChange: (provider: string, model: string) => void;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (effort: ReasoningEffort) => void;
  reload?: () => void;
  disabled?: boolean;
}

/** Empty strings deliberately delegate provider/model resolution to the selected agent. */
export default function WorkspaceModelSelect({
  provider, model, onChange, reasoningEffort = '', onReasoningEffortChange,
  groups, status, failedProviders, configurationUnavailable, reload, disabled,
}: WorkspaceModelSelectProps) {
  const { t, i18n } = useTranslation();
  const isZh = (i18n?.language || 'zh-CN').toLowerCase().startsWith('zh');
  const value = JSON.stringify([provider, model]);
  const options = [
    { label: t('workspaceModels.inheritance'), options: [
      { value: JSON.stringify(['', '']), label: t('workspaceModels.inherit'), search: '', disabled: false },
    ] },
    ...groups.filter(group => group.models.length).map(group => ({
      label: group.label || PROVIDER_LABELS[group.provider] || group.provider,
      options: group.models.map(item => ({ value: JSON.stringify([item.provider, item.model]),
        label: item.label, search: `${item.provider} ${item.model} ${item.label}`, disabled: false })),
    })),
  ];
  const known = (!provider && !model) || groups.some(group => group.models.some(item => item.provider === provider && item.model === model));
  // An old session's selection is visible but is never advertised as a discovered model.
  if (!known) options.push({ label: t('workspaceModels.unavailable'), options: [
    { value, label: t('workspaceModels.previousSelection', { provider, model }), search: `${provider} ${model}`, disabled: true },
  ] });
  const hint = status === 'error' ? t('workspaceModels.error')
    : status === 'empty' ? t('workspaceModels.empty')
    : status === 'partial' ? t('workspaceModels.partial', { providers: failedProviders.join(', ') || t('workspaceModels.configuration') })
    : undefined;

  const effortOptions: Array<{ value: ReasoningEffort; label: string; desc: string }> = [
    {
      value: '',
      label: t('workspace.reasoningEffort.default', { defaultValue: isZh ? '默认' : 'Default' }),
      desc: isZh ? '跟随模型默认推理策略' : 'Follow model default reasoning',
    },
    {
      value: 'low',
      label: t('workspace.reasoningEffort.low', { defaultValue: isZh ? '低' : 'Low' }),
      desc: isZh ? '更快响应，适合常规查询' : 'Faster responses for routine checks',
    },
    {
      value: 'medium',
      label: t('workspace.reasoningEffort.medium', { defaultValue: isZh ? '中' : 'Medium' }),
      desc: isZh ? '速度与推理深度均衡' : 'Balanced speed and depth',
    },
    {
      value: 'high',
      label: t('workspace.reasoningEffort.high', { defaultValue: isZh ? '高' : 'High' }),
      desc: isZh ? '深度推理，适合复杂排障' : 'Deeper analysis for complex tasks',
    },
  ];
  const activeEffort = effortOptions.find(opt => opt.value === reasoningEffort) ?? effortOptions[0];

  return <div className="workspace-model-wrap">
    <Select
      aria-label={t('workspaceModels.label')}
      value={value}
      options={options}
      loading={status === 'loading'}
      disabled={disabled}
      showSearch
      filterOption={(input, option) => `${option?.label || ''} ${option && 'search' in option ? option.search : ''}`.toLowerCase().includes(input.toLowerCase())}
      onChange={next => { const [nextProvider, nextModel] = JSON.parse(next) as [string, string]; onChange(nextProvider, nextModel); }}
      labelRender={({ label }) => (
        <span className="workspace-model-trigger-label">
          <span className="workspace-model-trigger-name">{label}</span>
          {onReasoningEffortChange && (
            <span className="workspace-model-trigger-effort" data-effort={reasoningEffort || 'default'}>
              <EffortBarsIcon level={reasoningEffort} />
              {reasoningEffort && <span>{activeEffort.label}</span>}
            </span>
          )}
        </span>
      )}
      popupRender={menu => (
        <div className="workspace-model-popover">
          {menu}
          {onReasoningEffortChange && (
            <div
              className="workspace-model-effort-footer"
              role="radiogroup"
              aria-label={t('workspace.reasoningEffort.label', { defaultValue: isZh ? '推理强度' : 'Reasoning effort' })}
              onMouseDown={e => e.preventDefault()}
            >
              <div className="workspace-model-effort-head">
                <span className="workspace-model-effort-title">
                  {t('workspace.reasoningEffort.label', { defaultValue: isZh ? '推理强度' : 'Reasoning effort' })}
                </span>
                <span className="workspace-model-effort-desc">{activeEffort.desc}</span>
              </div>
              <div className="workspace-model-effort-pills">
                {effortOptions.map(opt => {
                  const selected = opt.value === reasoningEffort;
                  return (
                    <button
                      key={opt.value || 'default'}
                      type="button"
                      role="radio"
                      aria-checked={selected}
                      className={`workspace-model-effort-pill${selected ? ' is-selected' : ''}`}
                      onClick={() => onReasoningEffortChange(opt.value)}
                    >
                      <EffortBarsIcon level={opt.value} />
                      <span>{opt.label}</span>
                    </button>
                  );
                })}
              </div>
            </div>
          )}
        </div>
      )}
      popupMatchSelectWidth={false}
      className="workspace-model"
      size="small"
      variant="borderless"
    />
    {hint && <span role="status" className="workspace-model-hint" style={{ fontSize: '0.85em' }}>{hint}</span>}
    {(status === 'error' || status === 'partial' || configurationUnavailable) && reload &&
      <Button type="text" size="small" className="workspace-model-retry" icon={<ReloadOutlined />} aria-label={t('workspaceModels.retry')}
        title={t('workspaceModels.retry')} onClick={reload} disabled={disabled} />}
  </div>;
}
