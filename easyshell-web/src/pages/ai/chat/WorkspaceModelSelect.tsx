import React, { useRef, useState } from 'react';
import { Alert, Button, Input, Select, Spin, Tooltip, type RefSelectProps } from 'antd';
import { DownOutlined, ExclamationCircleOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { WorkspaceModelsState } from '../../../hooks/useWorkspaceModels';
import type { ReasoningEffort } from '../../../hooks/useAiChat';
import { ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import './workspace-model-select.css';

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
  agentBinding?: { provider: string; model: string };
  provider: string;
  model: string;
  onChange: (provider: string, model: string) => void;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (effort: ReasoningEffort) => void;
  reload?: () => void;
  disabled?: boolean;
  mobile?: boolean;
  inForm?: boolean;
  id?: string;
}

/** Empty strings deliberately delegate provider/model resolution to the selected agent. */
export default function WorkspaceModelSelect({
  provider, model, onChange, reasoningEffort = '', onReasoningEffortChange, agentBinding, systemDefault,
  groups, status, failedProviders, configurationUnavailable, reload, disabled, mobile = false, inForm = false, id,
}: WorkspaceModelSelectProps) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState('');
  const select = useRef<RefSelectProps>(null);
  const effortButtons = useRef<(HTMLButtonElement | null)[]>([]);
  const inherited = inForm ? undefined : agentBinding ?? systemDefault;
  const following = !provider && !model;
  const inheritedGroup = groups.find(group => group.provider === inherited?.provider);
  const inheritedOption = inheritedGroup?.models.find(item => item.model === inherited?.model);
  const selected = following ? inheritedOption
    : groups.find(group => group.provider === provider)?.models.find(item => item.model === model);
  const value = JSON.stringify(selected ? [selected.provider, selected.model] : [provider, model]);
  const source = agentBinding ? t('workspace.agent')
    : systemDefault?.automatic ? t('workspaceModels.automatic') : t('workspaceModels.inheritance');
  const inheritedLabel = inForm ? t('workspaceModels.formInherit')
    : inherited?.model ? `${source} · ${inheritedOption?.label || inherited.model} · ${inheritedGroup?.label || inherited.provider}`
    : status === 'empty' && !agentBinding ? t('aiConfig.notConfigured') : t('workspaceModels.inherit');
  const title = following && inherited?.model ? inheritedLabel : undefined;
  const options = [
    ...(!following || !inheritedOption ? [{ key: 'inherit', label: t('workspaceModels.inheritance'), options: [
      { value: JSON.stringify(['', '']), label: inheritedLabel,
        search: '', disabled: false },
    ] }] : []),
    ...groups.filter(group => group.models.length).map(group => ({
      key: `provider:${group.provider}`,
      label: group.label || PROVIDER_LABELS[group.provider] || group.provider,
      options: group.models.map(item => ({ value: JSON.stringify([item.provider, item.model]),
        label: item.label, search: `${item.provider} ${item.model} ${item.label}`, disabled: false })),
    })),
  ];
  const known = following || !!selected;
  const limits = selected?.capabilities;
  const unknown = t('common.unknown');
  const support = (flag?: boolean | null) => flag == null ? unknown : t(flag ? 'common.yes' : 'common.no');
  const capabilities = selected && (
    <p className="workspace-model-capabilities">
      {t('workspaceModels.capabilities', {
        chat: support(limits?.chat), tools: limits?.maxTools ?? unknown, window: limits?.contextWindow ?? unknown,
        output: limits?.maxOutputTokens ?? unknown, image: support(limits?.imageInput), pdf: support(limits?.pdfInput),
      })}
    </p>
  );
  // An old session's selection is visible but is never advertised as a discovered model.
  if (!known) options.push({ key: 'unavailable', label: t('workspaceModels.unavailable'), options: [
    { value, label: t('workspaceModels.previousSelection', { provider, model }), search: `${provider} ${model}`, disabled: true },
  ] });
  const hint = status === 'error' ? t('workspaceModels.error')
    : status === 'empty' ? t('workspaceModels.empty')
    : status === 'partial' ? t('workspaceModels.partial', { providers: failedProviders.join(', ') || t('workspaceModels.configuration') })
    : undefined;

  const effortOptions: Array<{ value: ReasoningEffort; label: string; desc: string }> = [
    {
      value: '',
      label: t('workspace.reasoningEffort.default'),
      desc: t('workspace.reasoningEffort.defaultDesc'),
    },
    {
      value: 'low',
      label: t('workspace.reasoningEffort.low'),
      desc: t('workspace.reasoningEffort.lowDesc'),
    },
    {
      value: 'medium',
      label: t('workspace.reasoningEffort.medium'),
      desc: t('workspace.reasoningEffort.mediumDesc'),
    },
    {
      value: 'high',
      label: t('workspace.reasoningEffort.high'),
      desc: t('workspace.reasoningEffort.highDesc'),
    },
  ];
  const activeEffort = effortOptions.find(opt => opt.value === reasoningEffort) ?? effortOptions[0];
  const chooseModel = (next: string) => {
    const [nextProvider, nextModel] = JSON.parse(next) as [string, string];
    onChange(nextProvider, nextModel);
  };
  const matchModel = (input: string, option?: { label?: string; search?: string }) =>
    `${option?.label || ''} ${option?.search || ''}`.toLowerCase().includes(input.trim().toLowerCase());
  const canRetry = (status === 'error' || status === 'partial' || configurationUnavailable) && reload;
  const handleEffortKey = (event: React.KeyboardEvent<HTMLButtonElement>, index: number) => {
    if (event.altKey || event.ctrlKey || event.metaKey || !onReasoningEffortChange) return;
    const count = effortOptions.length;
    let next: number;
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowRight': next = (index + 1) % count; break;
      case 'ArrowUp':
      case 'ArrowLeft': next = (index + count - 1) % count; break;
      case 'Home': next = 0; break;
      case 'End': next = count - 1; break;
      case 'Tab':
      case 'Escape':
      case 'Enter':
        if (mobile) return;
        event.stopPropagation();
        // Resume native forward tab order from the trigger, not the popup portal.
        if (event.key !== 'Tab' || event.shiftKey) event.preventDefault();
        if (event.key === 'Enter' && reasoningEffort !== effortOptions[index].value) {
          onReasoningEffortChange(effortOptions[index].value);
        }
        select.current?.focus();
        if (event.key !== 'Tab' || !event.shiftKey) setOpen(false);
        return;
      default: return;
    }
    event.preventDefault();
    event.stopPropagation();
    effortButtons.current[next]?.focus();
    onReasoningEffortChange(effortOptions[next].value);
  };
  const effortPicker = onReasoningEffortChange && (
    <div
      className="workspace-model-effort-footer"
      role="radiogroup"
      aria-label={t('workspace.reasoningEffort.label')}
      onMouseDown={mobile ? undefined : e => e.preventDefault()}
    >
      <div className="workspace-model-effort-head">
        <span className="workspace-model-effort-title">{t('workspace.reasoningEffort.label')}</span>
        <span className="workspace-model-effort-desc">{activeEffort.desc}</span>
      </div>
      <div className="workspace-model-effort-pills">
        {effortOptions.map((opt, index) => (
          <button
            key={opt.value || 'default'}
            ref={button => { effortButtons.current[index] = button; }}
            type="button"
            role="radio"
            disabled={disabled}
            tabIndex={activeEffort === opt ? 0 : -1}
            aria-checked={opt.value === reasoningEffort}
            className={`workspace-model-effort-pill${opt.value === reasoningEffort ? ' is-selected' : ''}`}
            onKeyDown={event => handleEffortKey(event, index)}
            onClick={() => onReasoningEffortChange(opt.value)}
          >
            <EffortBarsIcon level={opt.value} />
            <span>{opt.label}</span>
          </button>
        ))}
      </div>
    </div>
  );

  if (mobile) {
    const current = options.flatMap(group => group.options).find(option => option.value === value);
    const visibleGroups = options.map(group => ({
      ...group, options: group.options.filter(option => matchModel(search, option)),
    })).filter(group => group.options.length > 0);
    return <>
      <button
        type="button"
        className="workspace-codex-trigger workspace-mobile-model"
        aria-label={t('workspaceModels.label')}
        aria-description={title ?? current?.label}
        aria-haspopup="dialog"
        aria-expanded={open}
        disabled={disabled}
        onClick={() => { setSearch(''); setOpen(true); }}
      >
        <span className="workspace-model-trigger-name">{following && inherited?.model
          ? inheritedOption?.label || inherited.model
          : following && status !== 'empty' ? t('workspaceModels.inheritance') : current?.label}</span>
        {onReasoningEffortChange && reasoningEffort && <EffortBarsIcon level={reasoningEffort} />}
        <DownOutlined className="workspace-codex-chevron" aria-hidden />
      </button>
      <ComposerSheet compact title={t('workspaceModels.label')} open={open} onClose={() => setOpen(false)}>
        <Input
          className="workspace-composer-sheet-search"
          aria-label={t('workspaceModels.label')}
          placeholder={t('workspaceModels.label')}
          prefix={<SearchOutlined aria-hidden />}
          value={search}
          onChange={event => setSearch(event.target.value)}
          allowClear
        />
        {title && <p className="workspace-model-capabilities">{title}</p>}
        {capabilities}
        {effortPicker}
        {hint && <Alert type="warning" showIcon title={hint} />}
        {canRetry && <Button icon={<ReloadOutlined />} onClick={reload}>{t('workspaceModels.retry')}</Button>}
        {status === 'loading' && <Spin />}
        {visibleGroups.map(group => (
          <section className="workspace-composer-sheet-group" key={group.key}>
            {group.key !== 'inherit' && <h3>{group.label}</h3>}
            {group.options.map(option => (
              <ComposerSheetOption key={option.value} selected={option.value === value} disabled={disabled || option.disabled}
                onClick={() => { chooseModel(option.value); setOpen(false); }}>
                {option.label}
              </ComposerSheetOption>
            ))}
          </section>
        ))}
        {!visibleGroups.length && status !== 'loading' && <p className="workspace-composer-sheet-note">{t('common.noData')}</p>}
      </ComposerSheet>
    </>;
  }

  return <div className="workspace-model-wrap">
    <Select
      ref={select}
      id={id}
      aria-label={inForm ? t('workspaceModels.formLabel') : t('workspaceModels.label')}
      value={value}
      options={options}
      loading={status === 'loading'}
      disabled={disabled}
      showSearch
      open={open}
      onOpenChange={setOpen}
      onInputKeyDown={event => {
        if (event.key !== 'Tab' || !open || !onReasoningEffortChange || event.altKey || event.ctrlKey || event.metaKey) return;
        // rc-select otherwise commits the highlighted model on Tab.
        event.stopPropagation();
        if (event.shiftKey) return;
        const current = effortButtons.current[effortOptions.indexOf(activeEffort)];
        if (current) {
          event.preventDefault();
          current.focus();
        }
      }}
      filterOption={matchModel}
      onSelect={chooseModel}
      labelRender={({ label }) => (
        <span className="workspace-model-trigger-label">
          <span className="workspace-model-trigger-name" title={title}>{following && inherited?.model
            ? inheritedOption?.label || inherited.model : label}</span>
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
          {hint && <Alert banner type="warning" showIcon title={hint} className="workspace-model-popover-alert" />}
          {title && <p className="workspace-model-capabilities">{title}</p>}
          {menu}
          {capabilities}
          {effortPicker}
        </div>
      )}
      popupMatchSelectWidth={inForm}
      styles={inForm ? { popup: { root: { maxWidth: 'calc(100vw - 24px)' } } } : undefined}
      className="workspace-model"
      size={inForm ? 'middle' : 'small'}
      variant={inForm ? 'outlined' : 'borderless'}
      style={inForm ? { width: '100%' } : undefined}
    />
    {hint && <Tooltip title={hint}>
      <span role="status" className="workspace-model-warning" tabIndex={0}>
        <ExclamationCircleOutlined />
        <span className="es-sr-only">{hint}</span>
      </span>
    </Tooltip>}
    {canRetry &&
      <Button type="text" size="small" className="workspace-model-retry" icon={<ReloadOutlined />} aria-label={t('workspaceModels.retry')}
        title={t('workspaceModels.retry')} onClick={reload} disabled={disabled} />}
  </div>;
}
