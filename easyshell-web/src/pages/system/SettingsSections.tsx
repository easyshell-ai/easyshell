import { Button, Card, Empty, Input, InputNumber, Select, Switch, Typography } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import type { SettingDefinitionVO, SystemConfigVO } from '../../types';
import './SettingsSections.css';

const copies = {
  en: {
    title: 'Settings', intro: 'Settings are grouped by purpose. Changes take effect only after saving each row.',
    general: 'General & hosts', connections: 'Models & connections', runtime: 'Execution & tools', memory: 'Memory & knowledge', channels: 'Messaging channels', other: 'Other settings',
    technical: 'Technical details', readOnly: 'Read only — unavailable on this page or for the current model.',
    dedicated: 'Open dedicated settings', secret: 'Credentials are managed on their dedicated page.',
    timing: 'When changes apply', restart: 'Server restart required', next: 'Next use', heartbeat: 'After the next agent configuration poll (up to 10 seconds)',
    retired: 'Legacy limits are being removed and are hidden here.', save: 'Save', retry: 'Retry',
    invalid: 'Enter a value within the supported constraints.', saved: 'Saved', saveError: 'Could not save. Your draft is retained.',
    catalogFailed: 'Could not load the settings catalog. Editing is disabled.',
    externalUrl: 'Public server URL', heartbeatLabel: 'Host heartbeat interval', aiEnabled: 'Enable AI', defaultProvider: 'Default model provider',
    empty: 'No settings available',
  },
  zh: {
    title: '设置', intro: '按用途管理设置。修改后点击每行的保存按钮生效。',
    general: '通用与主机', connections: '模型与连接', runtime: '执行与工具', memory: '记忆与知识', channels: '消息渠道', other: '其他设置',
    technical: '技术详情', readOnly: '只读：此页面或当前模型不支持修改。',
    dedicated: '打开专用设置', secret: '凭据仅在专用页面管理。',
    timing: '生效时间', restart: '需要重启服务端', next: '下次使用时', heartbeat: '下次主机配置轮询后（最多 10 秒）',
    retired: '旧版限制正在移除，此处已隐藏。', save: '保存', retry: '重试',
    invalid: '请输入符合约束范围的值。', saved: '已保存', saveError: '保存失败，已保留草稿。',
    catalogFailed: '设置目录加载失败，已禁止修改。',
    externalUrl: '服务器公开访问地址', heartbeatLabel: '主机心跳间隔', aiEnabled: '启用 AI', defaultProvider: '默认模型供应商',
    empty: '暂无可用设置',
  },
};

// Keep page-specific copy and visibility policy with this bounded settings component.
// eslint-disable-next-line react-refresh/only-export-components
export const settingsCopy = (language?: string) => copies[language?.startsWith('zh') ? 'zh' : 'en'];
// eslint-disable-next-line react-refresh/only-export-components
export const retiredSetting = (key: string) => /budget|max[-_.]?iterations|quota|token-budget/i.test(key);

const sectionFor = (key: string) => {
  if (/^(server|agent|system|task)\./.test(key)) return 'general';
  if (key.startsWith('ai.channel.')) return 'channels';
  if (/^ai\.(memory|sop)\./.test(key)) return 'memory';
  if (/^ai\.(enabled|default\.|openai\.|anthropic\.|ollama\.|gemini\.|github-copilot\.)/.test(key)) return 'connections';
  if (key.startsWith('ai.')) return 'runtime';
  return 'other';
};

interface Props {
  configs: SystemConfigVO[];
  catalog: SettingDefinitionVO[];
  drafts: Record<string, string>;
  writable: (key: string) => boolean;
  savingKey: string | null;
  onChange: (key: string, value: string) => void;
  onSave: (config: SystemConfigVO) => void;
}

export default function SettingsSections({ configs, catalog, drafts, writable, savingKey, onChange, onSave }: Props) {
  const { t, i18n } = useTranslation();
  const copy = settingsCopy(i18n?.language);
  const text = (key: keyof typeof copy) => t(`config.sections.${key}`, { defaultValue: copy[key] });
  const labels: Record<string, string> = { 'server.external-url': 'externalUrl', 'agent.heartbeat.interval': 'heartbeatLabel', 'ai.enabled': 'aiEnabled', 'ai.default.provider': 'defaultProvider' };
  const visible = configs.filter(config => !retiredSetting(config.configKey));
  return <div className="settings-sections">
    {(['general', 'connections', 'runtime', 'memory', 'channels', 'other'] as const).map(section => {
      const rows = visible.filter(config => sectionFor(config.configKey) === section);
      if (!rows.length) return null;
      return <Card key={section} title={text(section)} size="small">
        {rows.map(config => {
          const key = config.configKey;
          const definition = catalog.find(item => item.key === key);
          const editable = writable(key);
          const secret = definition?.secret || definition?.type === 'secret';
          const value = drafts[key] ?? config.configValue;
          const label = labels[key] ? text(labels[key] as keyof typeof copy)
            : config.description ? t(config.description, { defaultValue: config.description })
              : key.split('.').slice(-2).join(' · ').replace(/-/g, ' ');
          const disabled = !editable || !!savingKey;
          const controlProps = { 'aria-label': label, disabled };
          const timing = definition?.applicationTiming;
          return <div className="settings-row" key={key}>
            <div className="settings-row-description">
              <Typography.Text strong>{label}</Typography.Text>
              {secret ? <div><Typography.Text type="secondary">{text('secret')}</Typography.Text></div>
                : !editable && <div><Typography.Text type="secondary">{text('readOnly')}</Typography.Text></div>}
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
              {!definition ? <Typography.Text type="secondary">—</Typography.Text> : secret ? <Link to={key.startsWith('ai.channel.') ? '/system/bot' : '/system/ai'}>{text('dedicated')}</Link>
                : <>
                  {definition?.type === 'boolean' ? <Switch {...controlProps} checked={value === 'true'} onChange={checked => onChange(key, String(checked))} />
                    : definition?.type === 'enum' ? <Select {...controlProps} value={value} options={(definition.allowedValues ?? []).map(item => ({ label: item, value: item }))} onChange={next => onChange(key, next)} />
                      : ['integer', 'number'].includes(definition?.type ?? '') ? <InputNumber {...controlProps} value={value === '' ? null : Number(value)} min={definition?.minimum ?? undefined} max={definition?.maximum ?? undefined} step={definition?.type === 'integer' ? 1 : 0.1} onChange={next => onChange(key, next == null ? '' : String(next))} />
                        : <Input {...controlProps} value={value} onChange={event => onChange(key, event.target.value)} />}
                  <Button loading={savingKey === key} disabled={disabled || !Object.hasOwn(drafts, key) || value === config.configValue}
                    onClick={() => onSave(config)} aria-label={`${text('save')} ${label}`}>{text('save')}</Button>
                </>}
            </div>
          </div>;
        })}
      </Card>;
    })}
    {!visible.length && <Empty description={text('empty')} />}
    {configs.some(config => retiredSetting(config.configKey)) && <Typography.Text type="secondary">{text('retired')}</Typography.Text>}
  </div>;
}
