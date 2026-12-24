import { useEffect, useId } from 'react';
import { Button, Empty, Input, InputNumber, Select, Switch, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';
import HelpTip from '../../components/common/HelpTip';
import { requestSettings } from '../../utils/settingsNavigation';
import './SettingsSections.css';

const SETTINGS_GROUP_KEYS = {
  deployment: 'config.sections.groups.deployment',
  hosts: 'config.sections.groups.hosts',
  runtime: 'config.sections.groups.runtime',
  memory: 'config.sections.groups.memory',
  sop: 'config.sections.groups.sop',
  embedding: 'config.sections.groups.embedding',
  context: 'config.sections.groups.context',
  compaction: 'config.sections.groups.compaction',
  tools: 'config.sections.groups.tools',
  orchestration: 'config.sections.groups.orchestration',
  adaptive: 'config.sections.groups.adaptive',
  'agents-runtime': 'config.sections.groups.agentsRuntime',
  misc: 'config.sections.groups.misc',
} as const;

interface Props {
  configs: SystemConfigVO[];
  catalog: SettingDefinitionVO[];
  drafts: Record<string, string>;
  writable: (key: string) => boolean;
  matchesCatalog: (definition: SettingDefinitionVO, value: string) => boolean;
  savingKey: string | null;
  highlightKey?: string;
  onChange: (key: string, value: string) => void;
  onSave: (config: SystemConfigVO) => void;
}

export default function SettingsSections({ configs, catalog, drafts, writable, matchesCatalog, savingKey, highlightKey, onChange, onSave }: Props) {
  const { t, i18n } = useTranslation();
  const id = useId();
  const text = (key: string, options?: Record<string, unknown>) => t(`config.sections.${key}`, options);
  const labels: Record<string, string> = { 'server.external-url': 'externalUrl', 'agent.heartbeat.interval': 'heartbeatLabel', 'ai.enabled': 'aiEnabled', 'ai.default.provider': 'defaultProvider' };

  const active = configs.filter(config => {
    const definition = catalog.find(item => item.key === config.configKey);
    return definition && definition.supportStatus === 'SUPPORTED' && definition.visibility !== 'diagnostic';
  });
  const visibleHighlightKey = active.some(config => config.configKey === highlightKey) ? highlightKey : undefined;

  useEffect(() => {
    if (!visibleHighlightKey) return;
    const selector = `[data-setting-key="${visibleHighlightKey.replace(/["\\]/g, '')}"]`;
    const node = document.querySelector<HTMLElement>(selector);
    if (!node) return;
    node.scrollIntoView({ block: 'center', behavior: 'smooth' });
    node.classList.add('settings-row-focus');
    const timer = window.setTimeout(() => node.classList.remove('settings-row-focus'), 2400);
    return () => { window.clearTimeout(timer); node.classList.remove('settings-row-focus'); };
  }, [visibleHighlightKey]);

  const renderRow = (config: SystemConfigVO) => {
    const key = config.configKey;
    const definition = catalog.find(item => item.key === key);
    const editable = writable(key);
    const secret = definition?.secret || definition?.type === 'secret';
    const value = drafts[key] ?? config.configValue;
    const translatedDescription = config.description
      ? (t(config.description, { defaultValue: config.description })) : '';
    const translatedLabel = definition?.labelKey && i18n.exists(definition.labelKey)
      ? t(definition.labelKey) : '';
    const label = labels[key] ? text(labels[key])
      : translatedLabel || (translatedDescription && !translatedDescription.startsWith('config.desc.')
        ? translatedDescription
        : key.split('.').slice(-2).join(' · ').replace(/-/g, ' '));
    const disabled = !editable || !!savingKey;
    const timing = definition?.applicationTiming;
    const usingDefault = config.id === 0 && !Object.hasOwn(drafts, key);
    const dirty = Object.hasOwn(drafts, key) && value !== config.configValue;
    const invalid = dirty && definition && !matchesCatalog(definition, value);
    const errorId = invalid ? `${id}-${key}-error` : undefined;
    const controlProps = { 'aria-label': label, disabled, 'aria-invalid': invalid, 'aria-describedby': errorId };
    return <div className="settings-row" key={key} data-setting-key={key}>
      <div className="settings-row-description">
        <Typography.Text strong>{label}</Typography.Text>
        <HelpTip interactive ariaLabel={`${label} · ${t('header.help')}`}
          title={<>
            {translatedLabel && translatedDescription && translatedLabel !== translatedDescription && <div>{translatedDescription}</div>}
            {secret && <div>{text('secret')}</div>}
            {!secret && !editable && <div>{text('readOnly')}</div>}
            {usingDefault && <div>{text('defaultValue')}</div>}
            {timing && timing !== 'NOT_APPLIED' && <div>{text('timing')}: {timing === 'SERVER_RESTART' ? text('restart') : timing === 'AGENT_POLL_10_SECONDS' ? text('heartbeat') : text('next')}</div>}
            <div style={{ marginTop: 6 }}><Typography.Text code>{key}</Typography.Text></div>
          </>}
        />
      </div>
      <div className="settings-row-control">
        {!definition ? <Typography.Text type="secondary">—</Typography.Text> : secret ? <Button type="link" size="small" style={{ padding: 0 }}
          onClick={() => requestSettings(key.startsWith('ai.channel.') ? 'channels' : key.startsWith('ai.memory.embedding-') ? 'advanced' : 'ai')}>{text('dedicated')}</Button>
          : <>
            {definition?.type === 'boolean' ? <Switch {...controlProps} checked={value === 'true'} onChange={checked => onChange(key, String(checked))} />
              : definition?.type === 'enum' ? <Select {...controlProps} value={value} options={(definition.allowedValues ?? []).map(item => {
                const enumKey = `config.enum.${key.toLowerCase().replace(/[.-]/g, '_')}.${item}`;
                return { label: i18n.exists(enumKey) ? t(enumKey) : item, value: item };
              })} onChange={next => onChange(key, next)} />
                : ['integer', 'number'].includes(definition?.type ?? '') ? <InputNumber {...controlProps} value={value === '' ? null : Number(value)} min={definition?.minimum ?? undefined} max={definition?.maximum ?? undefined} step={definition?.type === 'integer' ? 1 : 0.1} onChange={next => onChange(key, next == null ? '' : String(next))} />
                  : <Input {...controlProps} value={value} onChange={event => onChange(key, event.target.value)} />}
            {dirty && <div className="settings-row-actions">
              <Button size="small" disabled={disabled} onClick={() => onChange(key, config.configValue)}>{t('common.reset')}</Button>
              <Button type="primary" size="small" loading={savingKey === key} disabled={disabled || invalid}
                onClick={() => onSave(config)} aria-label={`${text('save')} ${label}`}>{text('save')}</Button>
            </div>}
            {invalid && <Typography.Text type="danger" role="alert" id={errorId} style={{ width: '100%' }}>
              <span>{t('config.constraintFailed')}</span>
              {definition.minimum != null && definition.maximum != null && ` (${definition.minimum} – ${definition.maximum})`}
            </Typography.Text>}
          </>}
      </div>
    </div>;
  };

  const sections = Array.from(new Set(active.map(config => catalog.find(item => item.key === config.configKey)?.section || 'misc')));
  return <div className="settings-sections">
    {sections.map(section => {
      const rows = active.filter(config => (catalog.find(item => item.key === config.configKey)?.section || 'misc') === section);
      if (!rows.length) return null;
      return <section className="settings-section-block" key={section}>
        <h3 className="settings-section-title">{SETTINGS_GROUP_KEYS[section as keyof typeof SETTINGS_GROUP_KEYS] ? t(SETTINGS_GROUP_KEYS[section as keyof typeof SETTINGS_GROUP_KEYS]) : section}</h3>
        {rows.map(config => renderRow(config))}
      </section>;
    })}
    {!active.length && <Empty description={text('empty')} />}
  </div>;
}
