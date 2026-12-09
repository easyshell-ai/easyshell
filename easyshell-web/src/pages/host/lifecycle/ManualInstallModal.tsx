import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert, Button, Flex, Input, Modal, Popconfirm, Radio, Space, Table, Tag, Typography, message,
} from 'antd';
import { CopyOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { ColumnsType } from 'antd/es/table';
import type { AgentAuthMode, HostBootstrapSession } from '../../../types';
import {
  cancelInstallSession, createInstallSession, listInstallSessions,
} from '../../../api/agentLifecycle';
import { getServerInfo, type ServerInfo } from '../../../api/system';
import CommandResult from './CommandResult';
import { copyText } from './clipboard';
import LifecycleStatusTag from './LifecycleStatusTag';

interface Props {
  open: boolean;
  onClose: () => void;
  onRefreshHosts?: () => void;
}

export default function ManualInstallModal({ open, onClose, onRefreshHosts }: Props) {
  const { t } = useTranslation();
  const [mode, setMode] = useState<AgentAuthMode>('legacy');
  const [hostname, setHostname] = useState('');
  const [serverInfo, setServerInfo] = useState<ServerInfo | null>(null);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [created, setCreated] = useState<HostBootstrapSession | null>(null);
  const [sessions, setSessions] = useState<HostBootstrapSession[]>([]);
  const [sessionsLoading, setSessionsLoading] = useState(false);
  const [sessionsError, setSessionsError] = useState(false);
  const [canceling, setCanceling] = useState<string | null>(null);
  const alive = useRef(true);

  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; };
  }, []);

  const loadSessions = useCallback(async (silent = false) => {
    if (!silent) setSessionsLoading(true);
    try {
      const response = await listInstallSessions();
      if (!alive.current) return undefined;
      if (response.code === 200) {
        setSessions(response.data || []);
        setSessionsError(false);
        return response.data || [];
      }
      setSessionsError(true);
    } catch {
      if (alive.current) setSessionsError(true);
    } finally {
      if (alive.current && !silent) setSessionsLoading(false);
    }
    return undefined;
  }, []);

  useEffect(() => {
    if (!open) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setCreated(null);
    setError(null);
    setHostname('');
    setMode('legacy');
    getServerInfo().then(response => {
      if (alive.current && response.code === 200) setServerInfo(response.data ?? null);
    }).catch(() => {});
    void loadSessions();
  }, [open, loadSessions]);

  const hasWaiting = sessions.some(session => session.status === 'WAITING');
  useEffect(() => {
    if (!open || !hasWaiting) return undefined;
    const timer = window.setInterval(() => {
      void loadSessions(true);
      onRefreshHosts?.();
    }, 10000);
    return () => window.clearInterval(timer);
  }, [open, hasWaiting, loadSessions, onRefreshHosts]);

  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const missingUrl = Boolean(serverInfo && !serverInfo.effectiveUrl);
  const localOnly = Boolean(serverInfo?.localOnly);
  const commandUnavailable = missingUrl || localOnly;
  const insecure = serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : !pageSecure;
  const httpBound = mode === 'bound' && insecure;

  const create = async () => {
    if (creating || commandUnavailable) return;
    setCreating(true);
    setError(null);
    try {
      const response = await createInstallSession({
        mode,
        hostname: hostname.trim() || undefined,
        operation: 'INSTALL',
      });
      if (response.code === 200 && response.data) {
        setCreated(response.data);
        message.success(t('hostLifecycle.manualInstall.created'));
        onRefreshHosts?.();
        const listed = await loadSessions(true);
        const authoritative = listed?.find(session => session.id === response.data.id);
        if (authoritative) {
          setCreated({ ...response.data, ...authoritative, command: response.data.command || authoritative.command });
        }
      } else {
        setError(response.message || t('hostLifecycle.manualInstall.failed'));
      }
    } catch {
      setError(t('hostLifecycle.manualInstall.failed'));
    } finally {
      setCreating(false);
    }
  };

  const cancel = async (id: string) => {
    if (canceling) return;
    setCanceling(id);
    try {
      const response = await cancelInstallSession(id);
      if (response.code === 200) {
        message.success(t('hostLifecycle.manualInstall.cancelled'));
        setSessions(current => current.map(session => session.id === id ? { ...session, status: 'CANCELLED' } : session));
        if (created?.id === id) setCreated(current => current ? { ...current, status: 'CANCELLED' } : current);
        onRefreshHosts?.();
      } else {
        message.error(response.message || t('hostLifecycle.manualInstall.cancelFailed'));
      }
    } catch {
      message.error(t('hostLifecycle.manualInstall.cancelFailed'));
    } finally {
      setCanceling(null);
    }
  };

  const copySessionCommand = async (command: string) => {
    try {
      await copyText(command);
      message.success(t('hostLifecycle.common.copied'));
    } catch {
      message.error(t('hostLifecycle.common.copyFailed'));
    }
  };

  const columns: ColumnsType<HostBootstrapSession> = [
    { title: t('hostLifecycle.common.status'), dataIndex: 'status', key: 'status', render: (value: string) => <LifecycleStatusTag status={value} /> },
    { title: t('hostLifecycle.common.mode'), dataIndex: 'mode', key: 'mode', render: (value: AgentAuthMode) => <Tag color={value === 'bound' ? 'green' : 'default'}>{t(`hostLifecycle.modes.${value}`)}</Tag> },
    { title: t('hostLifecycle.common.operation'), key: 'operation', render: (_value, record) => t(`hostLifecycle.operations.${record.operation}`) },
    {
      title: t('hostLifecycle.common.hostname'), dataIndex: 'hostname', key: 'hostname', ellipsis: true,
      render: (value: string | null | undefined, record) => value ? <Flex vertical gap={2}>
        <Typography.Text ellipsis={{ tooltip: value }}>{value}</Typography.Text>
        <Typography.Text type="secondary" title={record.agentId}>
          {record.agentId.length > 12 ? `…${record.agentId.slice(-8)}` : record.agentId}
        </Typography.Text>
      </Flex> : record.agentId,
    },
    { title: t('hostLifecycle.common.expiresAt'), dataIndex: 'expiresAt', key: 'expiresAt', render: (value: string) => value ? dayjs(value).format('MM-DD HH:mm:ss') : '-' },
    {
      title: t('hostLifecycle.common.actions'),
      key: 'actions',
      render: (_value, record) => <Space size={4}>
        {record.command && record.status === 'WAITING' && <Button type="link" size="small" icon={<CopyOutlined />} onClick={() => void copySessionCommand(record.command!)}>{t('hostLifecycle.common.copy')}</Button>}
        {record.status === 'WAITING' && <Popconfirm
          title={t('hostLifecycle.manualInstall.cancelConfirm')}
          okText={t('hostLifecycle.common.confirm')}
          cancelText={t('hostLifecycle.common.cancel')}
          onConfirm={() => void cancel(record.id)}
        >
          <Button type="link" size="small" danger loading={canceling === record.id}>{t('hostLifecycle.manualInstall.cancel')}</Button>
        </Popconfirm>}
      </Space>,
    },
  ];

  return <Modal
    open={open}
    title={t('hostLifecycle.manualInstall.title')}
    onCancel={onClose}
    width="min(840px, calc(100vw - 24px))"
    mask={{ closable: !creating }}
    closable={!creating}
    footer={[<Button key="close" type="primary" onClick={onClose} disabled={creating}>{t('hostLifecycle.common.close')}</Button>]}
  >
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Typography.Paragraph type="secondary" style={{ margin: 0 }}>
        {t('hostLifecycle.manualInstall.description')}
      </Typography.Paragraph>

      {missingUrl
        ? <Alert type="warning" showIcon title={t('hostLifecycle.manualInstall.noServerUrl')} />
        : localOnly
          ? <Alert type="warning" showIcon title={t('hostLifecycle.manualInstall.localOnly')} />
          : httpBound
            ? <Alert type="error" showIcon title={t('hostLifecycle.manualInstall.httpBoundTitle')} description={t('hostLifecycle.manualInstall.httpBoundDescription')} />
            : insecure && <Alert type="warning" showIcon title={t('hostLifecycle.manualInstall.insecureTitle')} description={t('hostLifecycle.manualInstall.insecureDescription')} />}

      {!created && <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <div>
          <Typography.Text strong>{t('hostLifecycle.manualInstall.mode')}</Typography.Text>
          <Radio.Group
            value={mode}
            onChange={event => setMode(event.target.value as AgentAuthMode)}
            style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 8 }}
            options={[
              { value: 'legacy', label: t('hostLifecycle.manualInstall.modeLegacy') },
              { value: 'bound', label: t('hostLifecycle.manualInstall.modeBound') },
            ]}
          />
          <Typography.Paragraph type="secondary" style={{ margin: '6px 0 0' }}>
            {mode === 'bound' ? t('hostLifecycle.manualInstall.modeBoundHint') : t('hostLifecycle.manualInstall.modeLegacyHint')}
          </Typography.Paragraph>
        </div>
        <div>
          <label htmlFor="manual-install-hostname" style={{ display: 'block', marginBottom: 6 }}>{t('hostLifecycle.manualInstall.hostname')}</label>
          <Input
            id="manual-install-hostname"
            value={hostname}
            onChange={event => setHostname(event.target.value)}
            placeholder={t('hostLifecycle.manualInstall.hostnamePlaceholder')}
            autoComplete="off"
            style={{ maxWidth: 420 }}
          />
        </div>
        <Button type="primary" loading={creating} disabled={commandUnavailable} onClick={() => void create()}>
          {creating ? t('hostLifecycle.manualInstall.creating') : t('hostLifecycle.manualInstall.create')}
        </Button>
        {error && <Alert type="error" showIcon title={error} />}
      </Space>}

      {created && <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <Alert type="success" showIcon title={t('hostLifecycle.manualInstall.created')} />
        <CommandResult
          session={created}
          commandTitleKey="hostLifecycle.manualInstall.commandTitle"
          commandHintKey="hostLifecycle.manualInstall.commandHint"
          showWarnings={false}
          onRefresh={() => void loadSessions()}
          refreshing={sessionsLoading}
        />
        {created.status === 'WAITING' && <Typography.Text type="secondary">{t('hostLifecycle.manualInstall.waitingHint')}</Typography.Text>}
      </Space>}

      <div>
        <Space wrap style={{ marginBottom: 8 }}>
          <Typography.Text strong>{t('hostLifecycle.manualInstall.pendingTitle')}</Typography.Text>
          <Button size="small" icon={<ReloadOutlined />} loading={sessionsLoading} onClick={() => void loadSessions()}>{t('hostLifecycle.manualInstall.refresh')}</Button>
        </Space>
        {sessionsError && <Alert type="warning" showIcon title={t('hostLifecycle.manualInstall.loadSessionsFailed')} action={<Button size="small" onClick={() => void loadSessions()}>{t('hostLifecycle.common.retry')}</Button>} style={{ marginBottom: 8 }} />}
        <Table<HostBootstrapSession>
          rowKey="id"
          size="small"
          loading={sessionsLoading}
          dataSource={sessions}
          columns={columns}
          pagination={false}
          scroll={{ x: 680 }}
          locale={{ emptyText: t('hostLifecycle.manualInstall.pendingEmpty') }}
        />
      </div>
    </Space>
  </Modal>;
}
