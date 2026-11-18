import { Button, Select } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { WorkspaceModelsState } from '../../../hooks/useWorkspaceModels';

const PROVIDER_LABELS: Record<string, string> = {
  openai: 'OpenAI', anthropic: 'Anthropic', gemini: 'Google Gemini', ollama: 'Ollama', 'github-copilot': 'GitHub Copilot',
};

export interface WorkspaceModelSelectProps extends WorkspaceModelsState {
  provider: string;
  model: string;
  onChange: (provider: string, model: string) => void;
  reload?: () => void;
  disabled?: boolean;
}

/** Empty strings deliberately delegate provider/model resolution to the selected agent. */
export default function WorkspaceModelSelect({ provider, model, onChange, groups, status,
  failedProviders, configurationUnavailable, reload, disabled }: WorkspaceModelSelectProps) {
  const { t } = useTranslation();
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

  return <div style={{ display: 'inline-flex', flexWrap: 'wrap', alignItems: 'center', gap: 4 }}>
    <Select aria-label={t('workspaceModels.label')} value={value} options={options}
      loading={status === 'loading'} disabled={disabled} showSearch
      filterOption={(input, option) => `${option?.label || ''} ${option && 'search' in option ? option.search : ''}`.toLowerCase().includes(input.toLowerCase())}
      onChange={next => { const [nextProvider, nextModel] = JSON.parse(next) as [string, string]; onChange(nextProvider, nextModel); }}
      popupMatchSelectWidth={false} className="workspace-model" size="small" variant="borderless" />
    {hint && <span role="status" className="workspace-model-hint" style={{ fontSize: '0.85em' }}>{hint}</span>}
    {(status === 'error' || status === 'partial' || configurationUnavailable) && reload &&
      <Button type="text" size="small" className="workspace-model-retry" icon={<ReloadOutlined />} aria-label={t('workspaceModels.retry')}
        title={t('workspaceModels.retry')} onClick={reload} disabled={disabled} />}
  </div>;
}
