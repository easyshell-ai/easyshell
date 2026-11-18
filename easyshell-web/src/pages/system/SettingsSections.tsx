import { useEffect } from 'react';
import { Button, Card, Empty, Input, InputNumber, Select, Switch, Typography } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';
import './SettingsSections.css';

const copies = {
  en: {
    title: 'Advanced settings', systemTitle: 'System & account',
    intro: 'Settings are grouped by purpose. Changes take effect only after saving the changed group.',
    general: 'General & hosts', connections: 'Models & connections', runtime: 'Execution & tools', memory: 'Memory & knowledge', channels: 'Messaging channels', other: 'Other settings',
    technical: 'Technical details', readOnly: 'Read only — unavailable on this page or for the current model.',
    dedicated: 'Open dedicated settings', secret: 'Credentials are managed on their dedicated page.',
    timing: 'When changes apply', restart: 'Server restart required', next: 'Next use', heartbeat: 'After the next agent configuration poll (up to 10 seconds)',
    retired: 'Legacy limits are being removed and are hidden here.', save: 'Save', retry: 'Retry',
    invalid: 'Enter a value within the supported constraints.', saved: 'Saved', saveError: 'Could not save. Your draft is retained.',
    catalogFailed: 'Could not load the settings catalog. Editing is disabled.',
    externalUrl: 'Public server URL', heartbeatLabel: 'Host heartbeat interval', aiEnabled: 'Enable AI', defaultProvider: 'Default model provider',
    empty: 'No settings available', diagnostics: 'Diagnostic and retired entries', diagnosticsHint: 'Read-only evidence for settings without an active editor. Do not treat these as supported controls.',
    defaultValue: 'Using catalog default', configured: 'Saved value',
    sections: {
      deployment: 'Deployment', hosts: 'Hosts & agents', runtime: 'Runtime', memory: 'Memory', sop: 'SOP',
      embedding: 'Embedding', context: 'Context budget', tools: 'Tool output', orchestration: 'Planning & orchestration',
      adaptive: 'Adaptive behaviour', 'agents-runtime': 'Agent runtime', misc: 'Other',
    },
  },
  zh: {
    title: '高级设置', systemTitle: '系统与账号',
    intro: '按用途分组管理。修改后保存该组配置才会生效。',
    general: '通用与主机', connections: '模型与连接', runtime: '执行与工具', memory: '记忆与知识', channels: '消息渠道', other: '其他设置',
    technical: '技术详情', readOnly: '只读：此页面或当前模型不支持修改。',
    dedicated: '打开专用设置', secret: '凭据仅在专用页面管理。',
    timing: '生效时间', restart: '需要重启服务端', next: '下次使用时', heartbeat: '下次主机配置轮询后（最多 10 秒）',
    retired: '旧版限制正在移除，此处已隐藏。', save: '保存', retry: '重试',
    invalid: '请输入符合约束范围的值。', saved: '已保存', saveError: '保存失败，已保留草稿。',
    catalogFailed: '设置目录加载失败，已禁止修改。',
    externalUrl: '服务器公开访问地址', heartbeatLabel: '主机心跳间隔', aiEnabled: '启用 AI', defaultProvider: '默认模型供应商',
    empty: '暂无可用设置', diagnostics: '诊断与已退役项', diagnosticsHint: '没有有效编辑入口的只读证据；不要把这里当作受支持的开关。',
    defaultValue: '使用目录默认值', configured: '已保存值',
    sections: {
      deployment: '部署', hosts: '主机与 Agent', runtime: '运行参数', memory: '记忆', sop: 'SOP',
      embedding: 'Embedding', context: '上下文预算', tools: '工具输出', orchestration: '计划与编排',
      adaptive: '自适应行为', 'agents-runtime': 'Agent 运行时', misc: '其他',
    },
  },
};

// Keep page-specific copy and visibility policy with this bounded settings component.
// eslint-disable-next-line react-refresh/only-export-components
export const settingsCopy = (language?: string) => copies[language?.startsWith('zh') ? 'zh' : 'en'];

interface Props {
  configs: SystemConfigVO[];
  catalog: SettingDefinitionVO[];
  drafts: Record<string, string>;
  writable: (key: string) => boolean;
  savingKey: string | null;
  highlightKey?: string;
  onChange: (key: string, value: string) => void;
  onSave: (config: SystemConfigVO) => void;
}

export default function SettingsSections({ configs, catalog, drafts, writable, savingKey, highlightKey, onChange, onSave }: Props) {
  const { t, i18n } = useTranslation();
  const copy = settingsCopy(i18n?.language);
  const text = (key: keyof typeof copy) => t(`config.sections.${key}`, { defaultValue: copy[key] as string });
  const labels: Record<string, string> = { 'server.external-url': 'externalUrl', 'agent.heartbeat.interval': 'heartbeatLabel', 'ai.enabled': 'aiEnabled', 'ai.default.provider': 'defaultProvider' };

  useEffect(() => {
    if (!highlightKey) return;
    const selector = `[data-setting-key="${highlightKey.replace(/["\\]/g, '')}"]`;
    const node = document.querySelector<HTMLElement>(selector);
    if (!node) return;
    node.scrollIntoView({ block: 'center', behavior: 'smooth' });
    node.classList.add('settings-row-focus');
    const timer = window.setTimeout(() => node.classList.remove('settings-row-focus'), 2400);
    return () => { window.clearTimeout(timer); node.classList.remove('settings-row-focus'); };
  }, [highlightKey]);

  const active = configs.filter(config => {
    const definition = catalog.find(item => item.key === config.configKey);
    return definition && definition.supportStatus === 'SUPPORTED' && definition.visibility !== 'diagnostic' && !definition.secret;
  });
  const diagnostics = configs.filter(config => {
    const definition = catalog.find(item => item.key === config.configKey);
    return definition && (definition.supportStatus !== 'SUPPORTED' || definition.visibility === 'diagnostic' || definition.secret);
  });

  const renderRow = (config: SystemConfigVO, diagnostic = false) => {
    const key = config.configKey;
    const definition = catalog.find(item => item.key === key);
    const editable = writable(key);
    const secret = definition?.secret || definition?.type === 'secret';
    const value = drafts[key] ?? config.configValue;
    const translatedDescription = config.description
      ? t(config.description, { defaultValue: config.description }) : '';
    const label = labels[key] ? text(labels[key] as keyof typeof copy)
      : translatedDescription && !translatedDescription.startsWith('config.desc.')
        ? translatedDescription
        : key.split('.').slice(-2).join(' · ').replace(/-/g, ' ');
    const disabled = !editable || !!savingKey;
    const controlProps = { 'aria-label': label, disabled };
    const timing = definition?.applicationTiming;
    const usingDefault = config.id === 0 && !Object.hasOwn(drafts, key);
    return <div className={`settings-row${diagnostic ? ' settings-row-diagnostic' : ''}`} key={key} data-setting-key={key}>
      <div className="settings-row-description">
        <Typography.Text strong>{label}</Typography.Text>
        {secret ? <div><Typography.Text type="secondary">{text('secret')}</Typography.Text></div>
          : !editable && <div><Typography.Text type="secondary">{text('readOnly')}</Typography.Text></div>}
        {usingDefault && <div><Typography.Text type="secondary">{text('defaultValue')}</Typography.Text></div>}
        {timing && timing !== 'NOT_APPLIED' && <div><Typography.Text type="secondary">
          {text('timing')}: {timing === 'SERVER_RESTART' ? text('restart') : timing === 'AGENT_POLL_10_SECONDS' ? text('heartbeat') : text('next')}
        </Typography.Text></div>}
        <details className="settings-technical"><summary>{text('technical')}</summary>
          <Typography.Text code>{key}</Typography.Text>
          {definition && <div>{definition.supportStatus} · {definition.consumer} · {timing}
            {definition.minimum != null && ` · min ${definition.minimum}`}{definition.maximum != null && ` · max ${definition.maximum}`}
            {definition.applicability && <div>{definition.applicability.modelKey} · {definition.applicability.whenExcluded}</div>}
          </div>}
        </details>
      </div>
      <div className="settings-row-control">
        {!definition ? <Typography.Text type="secondary">—</Typography.Text> : secret ? <Link to={key.startsWith('ai.channel.') ? '/system/bot' : key.startsWith('ai.memory.embedding-') ? '/system/config' : '/system/ai'}>{text('dedicated')}</Link>
          : <>
            {definition?.type === 'boolean' ? <Switch {...controlProps} checked={value === 'true'} onChange={checked => onChange(key, String(checked))} />
              : definition?.type === 'enum' ? <Select {...controlProps} value={value} options={(definition.allowedValues ?? []).map(item => ({ label: item, value: item }))} onChange={next => onChange(key, next)} />
                : ['integer', 'number'].includes(definition?.type ?? '') ? <InputNumber {...controlProps} value={value === '' ? null : Number(value)} min={definition?.minimum ?? undefined} max={definition?.maximum ?? undefined} step={definition?.type === 'integer' ? 1 : 0.1} onChange={next => onChange(key, next == null ? '' : String(next))} />
                  : <Input {...controlProps} value={value} onChange={event => onChange(key, event.target.value)} />}
            <Button loading={savingKey === key} disabled={disabled || diagnostic || !Object.hasOwn(drafts, key) || value === config.configValue}
              onClick={() => onSave(config)} aria-label={`${text('save')} ${label}`}>{text('save')}</Button>
          </>}
      </div>
    </div>;
  };

  const sections = Array.from(new Set(active.map(config => catalog.find(item => item.key === config.configKey)?.section || 'misc')));
  return <div className="settings-sections">
    {sections.map(section => {
      const rows = active.filter(config => (catalog.find(item => item.key === config.configKey)?.section || 'misc') === section);
      if (!rows.length) return null;
      return <Card key={section} title={(copy.sections as Record<string, string>)[section] || section} size="small">
        {rows.map(config => renderRow(config))}
      </Card>;
    })}
    {!active.length && !diagnostics.length && <Empty description={text('empty')} />}
    {!!diagnostics.length && <Card key="diagnostics" title={text('diagnostics')} size="small">
      <Typography.Paragraph type="secondary" style={{ marginTop: 0 }}>{text('diagnosticsHint')}</Typography.Paragraph>
      {diagnostics.map(config => renderRow(config, true))}
    </Card>}
  </div>;
}
