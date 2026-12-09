import { useEffect, useState } from 'react';
import {
  Alert, Button, Descriptions, Drawer, Form, InputNumber, Select, Space, Spin, Tabs, Tooltip, Typography, message,
} from 'antd';
import { ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { AgentConfigState, AgentConfigValues } from '../../../types';
import { getAgentConfig, performHostAction, updateAgentConfig } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import AgentConnectionAddresses from './AgentConnectionAddresses';
import ConnectionMigrationModal from './ConnectionMigrationModal';
import type { LifecycleHost } from './actionAvailability';
import { getActionAvailability } from './actionAvailability';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
}

const LOG_LEVELS = ['debug', 'info', 'warn', 'error'].map(value => ({ value, label: value }));

function formatValue(value: unknown, t: (key: string, options?: Record<string, unknown>) => string): string {
  if (value == null || value === '') return t('hostLifecycle.config.notReported');
  return String(value);
}

function ConnectionSettings({ host, onChanged }: Pick<Props, 'host' | 'onChanged'>) {
  const { t } = useTranslation();
  const [recommendedUrl, setRecommendedUrl] = useState<string>();
  const [loading, setLoading] = useState(true);
  const [migrationOpen, setMigrationOpen] = useState(false);
  const availability = getActionAvailability(host, 'updateServerUrl');

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (active && response.code === 200) setRecommendedUrl(response.data?.effectiveUrl ?? undefined);
    }).catch(() => {}).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, []);

  return <Space vertical size={16} style={{ width: '100%' }}>
    <Typography.Paragraph type="secondary" style={{ margin: 0 }}>
      {t('inventoryBatchExperience.connectionDescription')}
    </Typography.Paragraph>
    <Spin spinning={loading}>
      <AgentConnectionAddresses host={host} recommendedUrl={recommendedUrl} />
    </Spin>
    <Tooltip title={availability.reasonKey && t(availability.reasonKey, availability.reasonOptions)}>
      <span>
        <Button disabled={!availability.enabled} onClick={() => setMigrationOpen(true)}>
          {t('inventoryBatchExperience.migrate')}
        </Button>
      </span>
    </Tooltip>
    {migrationOpen && <ConnectionMigrationModal
      open host={host} onClose={() => setMigrationOpen(false)} onChanged={onChanged}
    />}
  </Space>;
}

export default function AgentConfigDrawer({ open, host, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const [form] = Form.useForm<AgentConfigValues>();
  const [config, setConfig] = useState<AgentConfigState | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [restarting, setRestarting] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [section, setSection] = useState('runtime');
  const runtime = host.runtime;
  const restartAvailability = getActionAvailability(host, 'restartAgent');
  const restartReason = restartAvailability.enabled
    ? undefined
    : t(restartAvailability.reasonKey || 'hostLifecycle.config.restartUnavailable', restartAvailability.reasonOptions);

  const load = async () => {
    setLoading(true);
    setLoadError(false);
    try {
      const response = await getAgentConfig(host.agentId);
      if (response.code === 200 && response.data) {
        setConfig(response.data);
        form.setFieldsValue({
          heartbeatInterval: response.data.desired?.heartbeatInterval ?? 30,
          logLevel: response.data.desired?.logLevel ?? 'info',
        });
      } else {
        setLoadError(true);
      }
    } catch {
      setLoadError(true);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect
    if (open) void load();
    // Loading is intentionally scoped to the drawer open/host identity.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, host.agentId]);

  const save = async () => {
    if (saving || !config) return;
    let values: AgentConfigValues;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const payload: AgentConfigValues = {};
    if (config.editable.includes('heartbeatInterval')) payload.heartbeatInterval = values.heartbeatInterval;
    if (config.editable.includes('logLevel')) payload.logLevel = values.logLevel;
    setSaving(true);
    setSaveError(null);
    try {
      const response = await updateAgentConfig(host.agentId, payload);
      if (response.code === 200) {
        if (response.data) setConfig(response.data);
        else setConfig(current => current ? {
          ...current,
          desired: { ...current.desired, ...payload },
          pending: true,
        } : current);
        message.success(t('hostLifecycle.config.saved'));
        onChanged?.();
      } else {
        setSaveError(response.message || t('hostLifecycle.config.saveFailed'));
      }
    } catch {
      setSaveError(t('hostLifecycle.config.saveFailed'));
    } finally {
      setSaving(false);
    }
  };

  const restart = async () => {
    if (restarting) return;
    setRestarting(true);
    try {
      const response = await performHostAction(host.agentId, { action: 'RESTART_AGENT', confirm: true });
      if (response.code === 200) {
        message.success(t('hostLifecycle.config.restartSent'));
        onChanged?.();
      } else {
        message.error(response.message || t('hostLifecycle.config.restartFailed'));
      }
    } catch {
      message.error(t('hostLifecycle.config.restartFailed'));
    } finally {
      setRestarting(false);
    }
  };

  const editableHeartbeat = config?.editable.includes('heartbeatInterval') ?? false;
  const editableLogLevel = config?.editable.includes('logLevel') ?? false;
  const canEdit = Boolean(config) && (editableHeartbeat || editableLogLevel);

  const runtimePane = <Spin spinning={loading}>
      {loadError ? <Alert
        type="error"
        showIcon
        title={t('hostLifecycle.config.loadFailed')}
        action={<Button size="small" onClick={() => void load()}>{t('hostLifecycle.common.retry')}</Button>}
      /> : config ? <Space vertical size={16} style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ margin: 0 }}>
          {t('hostLifecycle.config.description')}
        </Typography.Paragraph>

        {!runtime && <Alert type="warning" showIcon title={t('hostLifecycle.config.upgrade')} />}
        {config.pending && <Alert
          type="warning"
          showIcon
          title={t('hostLifecycle.config.pending')}
          description={t('hostLifecycle.config.pendingDescription')}
        />}
        {!config.pending && config.appliedHash && <Alert type="success" showIcon title={t('hostLifecycle.config.inSync')} />}
        {!config.pending && !config.appliedHash && <Alert
          type="info"
          showIcon
          title={t('hostLifecycle.config.notApplied')}
          description={t('hostLifecycle.config.notAppliedDescription')}
        />}
        {config.restartRequired && <Alert
          type="warning"
          showIcon
          title={t('hostLifecycle.config.restartRequiredTitle')}
          description={t('hostLifecycle.config.restartRequiredDescription')}
          action={<Tooltip title={restartReason}>
            <span>
              <Button
                danger
                size="small"
                loading={restarting}
                disabled={!restartAvailability.enabled}
                onClick={() => void restart()}
              >
                {t('hostLifecycle.config.restartAgent')}
              </Button>
            </span>
          </Tooltip>}
        />}

        <Descriptions
          size="small"
          bordered
          column={{ xs: 1, sm: 2 }}
          title={t('hostLifecycle.config.desiredTitle')}
          items={[
            { key: 'heartbeat', label: t('hostLifecycle.config.heartbeat'), children: formatValue(config.desired?.heartbeatInterval, t) },
            { key: 'logLevel', label: t('hostLifecycle.config.logLevel'), children: formatValue(config.desired?.logLevel, t) },
            { key: 'desiredHash', label: t('hostLifecycle.config.desiredHash'), children: <Typography.Text code>{config.desiredHash || '-'}</Typography.Text> },
            { key: 'updatedAt', label: t('hostLifecycle.common.updatedAt'), children: config.updatedAt ? dayjs(config.updatedAt).format('YYYY-MM-DD HH:mm:ss') : '-' },
          ]}
        />
        <Descriptions
          size="small"
          bordered
          column={{ xs: 1, sm: 2 }}
          title={t('hostLifecycle.config.appliedTitle')}
          items={[
            { key: 'heartbeatApplied', label: t('hostLifecycle.config.heartbeat'), children: config.applied ? formatValue(config.applied.heartbeatInterval, t) : t('hostLifecycle.config.notReported') },
            { key: 'logLevelApplied', label: t('hostLifecycle.config.logLevel'), children: config.applied ? formatValue(config.applied.logLevel, t) : t('hostLifecycle.config.notReported') },
            { key: 'appliedHash', label: t('hostLifecycle.config.appliedHash'), children: <Typography.Text code>{config.appliedHash || '-'}</Typography.Text> },
            { key: 'appliedAt', label: t('hostLifecycle.common.appliedAt'), children: config.appliedAt ? dayjs(config.appliedAt).format('YYYY-MM-DD HH:mm:ss') : '-' },
          ]}
        />

        <Form form={form} layout="vertical" disabled={saving || !canEdit}>
          <Form.Item
            name="heartbeatInterval"
            label={t('hostLifecycle.config.heartbeat')}
            extra={t('hostLifecycle.config.heartbeatHint')}
            rules={[{ type: 'number', min: 5, max: 3600, message: t('hostLifecycle.config.heartbeatHint') }]}
          >
            <InputNumber min={5} max={3600} style={{ width: '100%' }} disabled={!editableHeartbeat} />
          </Form.Item>
          <Form.Item
            name="logLevel"
            label={t('hostLifecycle.config.logLevel')}
            extra={t('hostLifecycle.config.logLevelHint')}
          >
            <Select options={LOG_LEVELS} disabled={!editableLogLevel} />
          </Form.Item>
          <Space wrap>
            <Button type="primary" icon={<SaveOutlined />} loading={saving} disabled={!canEdit} onClick={() => void save()}>
              {saving ? t('hostLifecycle.config.saving') : t('hostLifecycle.config.save')}
            </Button>
            {!canEdit && <Typography.Text type="secondary">{t('hostLifecycle.config.upgrade')}</Typography.Text>}
          </Space>
          {saveError && <Alert type="error" showIcon title={saveError} style={{ marginTop: 12 }} />}
        </Form>

        <Descriptions
          size="small"
          bordered
          column={{ xs: 1, sm: 2 }}
          title={t('hostLifecycle.config.readOnlyTitle')}
          items={[
            { key: 'mode', label: t('hostLifecycle.common.mode'), children: t(`hostLifecycle.modes.${host.mode}`) },
            { key: 'generation', label: t('hostLifecycle.config.generation'), children: host.generation ?? '-' },
            { key: 'metricsInterval', label: t('hostLifecycle.config.metricsInterval'), children: runtime?.metricsInterval != null ? t('hostLifecycle.common.seconds', { value: runtime.metricsInterval }) : t('hostLifecycle.config.notReported') },
            { key: 'fileRoot', label: t('hostLifecycle.config.fileRoot'), children: <Typography.Text code>{runtime?.fileRoot || t('hostLifecycle.config.notReported')}</Typography.Text> },
            { key: 'fileReadOnly', label: t('hostLifecycle.config.fileReadOnly'), children: runtime?.fileReadOnly == null ? t('hostLifecycle.config.notReported') : (runtime.fileReadOnly ? t('hostLifecycle.config.yes') : t('hostLifecycle.config.no')) },
            { key: 'fileLimits', label: t('hostLifecycle.config.fileLimits'), children: runtime && (runtime.fileMaxSizeMb != null || runtime.fileMaxListEntries != null) ? `${runtime.fileMaxSizeMb ?? '-'} MB / ${runtime.fileMaxListEntries ?? '-'}` : t('hostLifecycle.config.notReported') },
            { key: 'allowSystemRoot', label: t('hostLifecycle.config.allowSystemRoot'), children: runtime?.allowSystemRoot == null ? t('hostLifecycle.config.notReported') : (runtime.allowSystemRoot ? t('hostLifecycle.config.yes') : t('hostLifecycle.config.no')) },
            { key: 'uptime', label: t('hostLifecycle.config.uptime'), children: runtime?.uptimeSeconds != null ? t('hostLifecycle.common.hours', { value: Math.floor(runtime.uptimeSeconds / 3600) }) : t('hostLifecycle.config.notReported') },
          ]}
        />
        {!runtime && <Typography.Text type="secondary">{t('hostLifecycle.config.runtimeMissing')}</Typography.Text>}
      </Space> : null}
  </Spin>;

  return <Drawer
    title={t('inventoryBatchExperience.configure')}
    open={open}
    onClose={onClose}
    size="min(760px, 100vw)"
    extra={section === 'runtime' && <Button
      icon={<ReloadOutlined />}
      onClick={() => void load()}
      loading={loading}
      aria-label={t('hostLifecycle.common.refresh')}
    />}
  >
    <Tabs activeKey={section} onChange={setSection} items={[
      { key: 'runtime', label: t('inventoryBatchExperience.runtimeSettings'), children: runtimePane },
      {
        key: 'connection',
        label: t('inventoryBatchExperience.connectionSettings'),
        children: <ConnectionSettings key={host.agentId} host={host} onChanged={onChanged} />,
      },
    ]} />
  </Drawer>;
}
