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
import { usePoller } from '../../../hooks/usePolling';
import { useHostKey, useHostOwner } from '../useHostOwner';
import CommandResult from './CommandResult';
import { copyText } from './clipboard';
import LifecycleStatusTag from './LifecycleStatusTag';
import { useListTools } from '../../../components/common/useListTools';

interface Props {
  open: boolean;
  onClose: () => void;
  onRefreshHosts?: () => void;
}

function matchesInstall(session: HostBootstrapSession | undefined, mode: AgentAuthMode, hostname?: string) {
  return session?.operation === 'INSTALL' && session.mode === mode && session.status === 'WAITING'
    && (session.hostname ?? '') === (hostname ?? '')
    && typeof session.id === 'string' && session.id.trim().length > 0
    && typeof session.agentId === 'string' && session.agentId.trim().length > 0;
}

function sameSession(left: HostBootstrapSession, right: HostBootstrapSession) {
  return left.id === right.id && left.agentId === right.agentId && left.mode === right.mode
    && left.operation === right.operation && (left.generation ?? null) === (right.generation ?? null)
    && (left.hostname ?? '') === (right.hostname ?? '');
}

function cancelled(session: HostBootstrapSession): HostBootstrapSession {
  return { ...session, status: 'CANCELLED', command: null };
}

function reconcileCommand(previous: HostBootstrapSession | null, rows: HostBootstrapSession[]) {
  if (previous?.status !== 'WAITING') return previous;
  const matches = rows.filter(row => row.id === previous.id);
  if (!matches.length) return previous;
  const next = matches[0];
  if (matches.length !== 1 || !sameSession(previous, next)) return { ...previous, command: null };
  return { ...previous, ...next, command: next.status === 'WAITING' ? previous.command : null };
}

export default function ManualInstallModal(props: Props) {
  const key = useHostKey();
  return props.open ? <ManualInstall key={key} {...props} /> : null;
}

function ManualInstall({ open, onClose, onRefreshHosts }: Props) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const [mode, setMode] = useState<AgentAuthMode>('legacy');
  const [hostname, setHostname] = useState('');
  const [serverInfo, setServerInfo] = useState<ServerInfo | null>(null);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [created, setCreated] = useState<HostBootstrapSession | null>(null);
  const [sessions, setSessions] = useState<HostBootstrapSession[]>([]);
  const [sessionsLoading, setSessionsLoading] = useState(true);
  const [sessionsError, setSessionsError] = useState(false);
  const [canceling, setCanceling] = useState<string | null>(null);
  const writing = useRef(false);
  const pendingRead = useRef<symbol | null>(null);
  const cancelledIds = useRef(new Set<string>());

  const loadSessions = useCallback(async () => {
    if (!current()) return false;
    const request = Symbol();
    pendingRead.current = request;
    const live = () => current() && pendingRead.current === request;
    try {
      const response = await listInstallSessions();
      if (!live()) return false;
      if (response.code === 200 && Array.isArray(response.data)) {
        const rows = response.data.map(row => cancelledIds.current.has(row.id) ? cancelled(row) : row);
        setSessions(rows);
        setCreated(previous => reconcileCommand(previous, rows));
        setSessionsError(false);
      } else setSessionsError(true);
    } catch {
      if (!live()) return false;
      setSessionsError(true);
    } finally {
      if (live()) {
        pendingRead.current = null;
        setSessionsLoading(false);
      }
    }
    return true;
  }, [current]);

  const refresh = () => {
    if (!current()) return;
    setSessionsLoading(true);
    void loadSessions();
  };

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (active && current() && response.code === 200) setServerInfo(response.data ?? null);
    }).catch(() => {});
    void loadSessions();
    return () => {
      active = false;
      pendingRead.current = null;
    };
  }, [current, loadSessions]);

  const hasWaiting = created?.status === 'WAITING' || sessions.some(session => session.status === 'WAITING');
  usePoller(async () => {
    if (pendingRead.current || writing.current || !current()) return;
    if (await loadSessions() && current() && !document.hidden) await onRefreshHosts?.();
  }, { interval: 10000, enabled: hasWaiting });

  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const missingUrl = Boolean(serverInfo && !serverInfo.effectiveUrl);
  const localOnly = Boolean(serverInfo?.localOnly);
  const commandUnavailable = missingUrl || localOnly;
  const insecure = serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : !pageSecure;
  const httpBound = mode === 'bound' && insecure;

  const create = async () => {
    if (!current() || writing.current || created || commandUnavailable) return;
    writing.current = true;
    setCreating(true);
    setError(null);
    const requestedHostname = hostname.trim() || undefined;
    try {
      const response = await createInstallSession({
        mode,
        hostname: requestedHostname,
        operation: 'INSTALL',
      });
      if (!current()) return;
      if (response.code === 200 && matchesInstall(response.data, mode, requestedHostname)
          && !cancelledIds.current.has(response.data.id)) {
        setCreated(response.data);
        message.success(t('hostLifecycle.manualInstall.created'));
        void loadSessions();
        onRefreshHosts?.();
      } else {
        setError(response.code !== 200 && response.message || t('hostLifecycle.manualInstall.failed'));
      }
    } catch {
      if (current()) setError(t('hostLifecycle.manualInstall.failed'));
    } finally {
      writing.current = false;
      if (current()) setCreating(false);
    }
  };

  const cancel = async (id: string) => {
    if (!current() || writing.current || cancelledIds.current.has(id)) return;
    writing.current = true;
    setCanceling(id);
    try {
      const response = await cancelInstallSession(id);
      if (!current()) return;
      if (response.code === 200) {
        pendingRead.current = null;
        setSessionsLoading(false);
        cancelledIds.current.add(id);
        message.success(t('hostLifecycle.manualInstall.cancelled'));
        setSessions(rows => rows.map(row => row.id === id ? cancelled(row) : row));
        setCreated(previous => previous?.id === id ? cancelled(previous) : previous);
        onRefreshHosts?.();
      } else {
        message.error(response.message || t('hostLifecycle.manualInstall.cancelFailed'));
      }
    } catch {
      if (current()) message.error(t('hostLifecycle.manualInstall.cancelFailed'));
    } finally {
      writing.current = false;
      if (current()) setCanceling(null);
    }
  };

  const copySessionCommand = async (command: string) => {
    if (!current()) return;
    try {
      await copyText(command);
      if (current()) message.success(t('hostLifecycle.common.copied'));
    } catch {
      if (current()) message.error(t('hostLifecycle.common.copyFailed'));
    }
  };

  const tools = useListTools(sessions, [
    { key: 'status', label: t('hostLifecycle.common.status'), value: row => t(`hostLifecycle.status.${row.status}`) },
    { key: 'mode', label: t('hostLifecycle.common.mode'), value: row => t(`hostLifecycle.modes.${row.mode}`) },
    { key: 'operation', label: t('hostLifecycle.common.operation'), value: row => t(`hostLifecycle.operations.${row.operation}`) },
    { key: 'hostname', label: t('hostLifecycle.common.hostname'), value: row => `${row.hostname ?? ''} ${row.agentId}` },
    { key: 'expiresAt', label: t('hostLifecycle.common.expiresAt'), value: row => row.expiresAt, date: true },
  ]);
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
      render: (_value, record) => {
        if (record.status !== 'WAITING') return null;
        const selected = created?.id === record.id ? created : null;
        if (selected && (selected.status !== 'WAITING' || !sameSession(selected, record))) return null;
        const command = selected && record.command !== selected.command ? null : record.command;
        return <Space size={4}>
          {command && <Button type="link" size="small" icon={<CopyOutlined />} onClick={() => void copySessionCommand(command)}>{t('hostLifecycle.common.copy')}</Button>}
          <Popconfirm
            key={JSON.stringify([record.agentId, record.generation, record.operation, record.mode, record.hostname])}
            title={t('hostLifecycle.manualInstall.cancelConfirm')}
            okText={t('hostLifecycle.common.confirm')}
            cancelText={t('hostLifecycle.common.cancel')}
            onConfirm={() => void cancel(record.id)}
          >
            <Button type="link" size="small" danger disabled={creating || !!canceling} loading={canceling === record.id}>{t('hostLifecycle.manualInstall.cancel')}</Button>
          </Popconfirm>
        </Space>;
      },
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
            disabled={creating}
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
            disabled={creating}
            onChange={event => setHostname(event.target.value)}
            placeholder={t('hostLifecycle.manualInstall.hostnamePlaceholder')}
            autoComplete="off"
            style={{ maxWidth: 420 }}
          />
        </div>
        <Button type="primary" loading={creating} disabled={commandUnavailable || !!canceling} onClick={() => void create()}>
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
          onRefresh={refresh}
          refreshing={sessionsLoading}
        />
        {created.status === 'WAITING' && <Typography.Text type="secondary">{t('hostLifecycle.manualInstall.waitingHint')}</Typography.Text>}
      </Space>}

      <div>
        <Space wrap style={{ marginBottom: 8 }}>
          <Typography.Text strong>{t('hostLifecycle.manualInstall.pendingTitle')}</Typography.Text>
          <Button size="small" icon={<ReloadOutlined />} loading={sessionsLoading} onClick={refresh}>{t('hostLifecycle.manualInstall.refresh')}</Button>
        </Space>
        {sessionsError && <Alert type="warning" showIcon title={t('hostLifecycle.manualInstall.loadSessionsFailed')} action={<Button size="small" onClick={refresh}>{t('hostLifecycle.common.retry')}</Button>} style={{ marginBottom: 8 }} />}
        {sessions.length > 0 && tools.toolbar}
        <Table<HostBootstrapSession>
          rowKey="id"
          size="small"
          loading={sessionsLoading}
          dataSource={tools.rows}
          columns={columns.map(item => ({ ...item, ...tools.column(String(item.key)) }))}
          pagination={false}
          scroll={{ x: 680 }}
          locale={{ emptyText: t('hostLifecycle.manualInstall.pendingEmpty') }}
        />
      </div>
    </Space>
  </Modal>;
}
