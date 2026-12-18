import { useId } from 'react';
import { Segmented } from 'antd';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { useWorkspaceModels } from '../../hooks/useWorkspaceModels';
import type { AiModelSettings } from '../../types';
import WorkspaceModelSelect from './chat/WorkspaceModelSelect';
import './model-settings.css';

interface Props {
  value?: AiModelSettings;
  onChange?: (settings: AiModelSettings) => void;
  disabled?: boolean;
}

const efforts = ['', 'low', 'medium', 'high'] as const;

export default function ModelSettingsField(props: Props) {
  const catalog = useWorkspaceModels();
  return <ModelSettingsControls {...props} catalog={catalog} />;
}

export function ModelSettingsControls({ value = {}, onChange, disabled, catalog }: Props & {
  catalog: ReturnType<typeof useWorkspaceModels>;
}) {
  const { t } = useTranslation();
  const id = useId();
  const options = efforts.map(level => ({
    value: level,
    label: t(`workspace.reasoningEffort.${level || 'default'}`),
  }));
  const effortLabel = t('workspace.reasoningEffort.label');
  return <div className="ai-model-settings">
    <div>
      <label className="ai-model-label" htmlFor={id}>{t('workspaceModels.formLabel')}</label>
      <WorkspaceModelSelect {...catalog} id={id} inForm disabled={disabled}
        provider={value.provider ?? ''} model={value.model ?? ''}
        onChange={(provider, model) => onChange?.({ ...value, provider, model })} />
    </div>
    <div>
      <div className="ai-model-label">
        {effortLabel}
        <HelpTip interactive ariaLabel={t('aiOps.fieldHelp', { field: effortLabel })}
          title={<div className="ai-effort-guide">{options.map(option => <div key={option.value}>
            <strong>{option.label}</strong> · {t(`workspace.reasoningEffort.${option.value || 'default'}Desc`)}
          </div>)}</div>} />
      </div>
      <Segmented block aria-label={effortLabel} disabled={disabled} options={options}
        value={value.reasoningEffort ?? ''}
        onChange={reasoningEffort => onChange?.({ ...value, reasoningEffort })} />
    </div>
  </div>;
}
