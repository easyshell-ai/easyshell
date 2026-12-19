import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert, Avatar, Button, Card, DatePicker, Descriptions, Empty, Input, Select, Space, Table, Tag,
  Typography, theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AuditOutlined, CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, CodeOutlined,
  ReloadOutlined, TeamOutlined, ThunderboltOutlined,
} from '@ant-design/icons';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs, { type Dayjs } from 'dayjs';
import { getAuditLogList, getAuditStats } from '../../api/audit';
import { usePagedList } from '../../components/common/useListTools';
import type { AuditLog, AuditLogStats } from '../../types';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import HelpTip from '../../components/common/HelpTip';
import './audit.css';
import '../../styles/ops-table.css';

const { RangePicker } = DatePicker;

const actionColorMap: Record<string, string> = {
  CREATE_CLUSTER: 'green',
  UPDATE_CLUSTER: 'blue',
  DELETE_CLUSTER: 'red',
  ADD_CLUSTER_AGENTS: 'cyan',
  REMOVE_CLUSTER_AGENT: 'orange',
  CREATE_TAG: 'green',
  UPDATE_TAG: 'blue',
  DELETE_TAG: 'red',
  CREATE_SCRIPT: 'green',
  UPDATE_SCRIPT: 'blue',
  DELETE_SCRIPT: 'red',
  CREATE_TASK: 'green',
  UPDATE_AI_CONFIG: 'purple',
  UPDATE_RISK_RULES: 'purple',
  AI_SCRIPT_ASSESS: 'purple',
  AI_AUTO_EXECUTE: 'purple',
  SCRIPT_DISPATCH: 'blue',
  UPDATE_CONFIG: 'purple',
  DELETE_CONFIG: 'red',
  DISPATCH_CONFIRMATION_SUBMIT: 'gold',
  DISPATCH_CONFIRMATION_APPROVE: 'green',
  DISPATCH_CONFIRMATION_REJECT: 'red',
  DISPATCH_CONFIRMATION_EXPIRE: 'default',
  UPDATE_AGENT_CONFIG: 'purple',
  DELETE_HOST: 'red',
  HOST_CREDENTIAL_SAVED: 'cyan',
  TERMINAL_OPEN: 'green',
  TERMINAL_CLOSE: 'default',
  TERMINAL_COMMAND: 'blue',
};

const actionLabelMap: Record<string, string> = {
  CREATE_CLUSTER: 'audit.action.createCluster',
  UPDATE_CLUSTER: 'audit.action.updateCluster',
  DELETE_CLUSTER: 'audit.action.deleteCluster',
  ADD_CLUSTER_AGENTS: 'audit.action.addClusterAgents',
  REMOVE_CLUSTER_AGENT: 'audit.action.removeClusterAgent',
  CREATE_TAG: 'audit.action.createTag',
  UPDATE_TAG: 'audit.action.updateTag',
  DELETE_TAG: 'audit.action.deleteTag',
  ADD_AGENT_TAG: 'audit.action.addAgentTag',
  REMOVE_AGENT_TAG: 'audit.action.removeAgentTag',
  CREATE_SCRIPT: 'audit.action.createScript',
  UPDATE_SCRIPT: 'audit.action.updateScript',
  DELETE_SCRIPT: 'audit.action.deleteScript',
  CREATE_TASK: 'audit.action.createTask',
  UPDATE_AI_CONFIG: 'audit.action.updateAiConfig',
  UPDATE_RISK_RULES: 'audit.action.updateRiskRules',
  AI_SCRIPT_ASSESS: 'audit.action.aiScriptAssess',
  AI_AUTO_EXECUTE: 'audit.action.aiAutoExecute',
  SCRIPT_DISPATCH: 'audit.action.scriptDispatch',
  UPDATE_CONFIG: 'audit.action.updateConfig',
  DELETE_CONFIG: 'audit.action.deleteConfig',
  DISPATCH_CONFIRMATION_SUBMIT: 'audit.action.confirmationSubmit',
  DISPATCH_CONFIRMATION_APPROVE: 'audit.action.confirmationApprove',
  DISPATCH_CONFIRMATION_REJECT: 'audit.action.confirmationReject',
  DISPATCH_CONFIRMATION_EXPIRE: 'audit.action.confirmationExpire',
  UPDATE_AGENT_CONFIG: 'audit.action.updateAgentConfig',
  DELETE_HOST: 'audit.action.deleteHost',
  HOST_CREDENTIAL_SAVED: 'audit.action.hostCredentialSaved',
  TERMINAL_OPEN: 'audit.action.terminalOpen',
  TERMINAL_CLOSE: 'audit.action.terminalClose',
  TERMINAL_COMMAND: 'audit.action.terminalCommand',
  AI_PLATFORM_OPERATION_CONFIRM: 'audit.action.aiPlatformConfirm',
  AI_PLATFORM_OPERATION_REJECT: 'audit.action.aiPlatformReject',
  AI_PLATFORM_CREATE_CLUSTER: 'audit.action.aiPlatformCreateCluster',
  AI_PLATFORM_UPDATE_CLUSTER: 'audit.action.aiPlatformUpdateCluster',
  AI_PLATFORM_DELETE_CLUSTER: 'audit.action.aiPlatformDeleteCluster',
  AI_PLATFORM_ADD_CLUSTER_MEMBERS: 'audit.action.aiPlatformAddClusterMembers',
  AI_PLATFORM_REMOVE_CLUSTER_MEMBER: 'audit.action.aiPlatformRemoveClusterMember',
};

const resourceTypeLabelMap: Record<string, string> = {
  cluster: 'audit.resource.cluster',
  tag: 'audit.resource.tag',
  script: 'audit.resource.script',
  task: 'audit.resource.task',
  workflow: 'audit.resource.workflow',
  workflow_run: 'audit.resource.workflowRun',
  host: 'audit.resource.host',
  agent: 'audit.resource.agent',
  system_config: 'audit.resource.systemConfig',
  ai_config: 'audit.resource.aiConfig',
  ai_chat_session: 'audit.resource.aiChatSession',
  host_security_scan: 'audit.resource.securityScan',
  host_security_finding: 'audit.resource.securityFinding',
};

const emptyStats: AuditLogStats = {
  total: 0, success: 0, failed: 0, today: 0, uniqueUsers: 0, topActions: [], topResources: [],
};

const AuditPage: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [refresh, setRefresh] = useState(0);
  const [aggregate, setAggregate] = useState({ refresh: -1, stats: emptyStats });
  const stats = aggregate.stats;
  const statsLoading = aggregate.refresh !== refresh;
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [filterAction, setFilterAction] = useState<string | undefined>(undefined);
  const [filterResourceType, setFilterResourceType] = useState<string | undefined>(undefined);
  const [keyword, setKeyword] = useState('');
  const [draft, setDraft] = useState('');
  const { grid, button, column, reset, setFilter } = usePagedList<AuditLog>([
    { key: 'username', label: t('audit.col.user') }, { key: 'action', label: t('audit.col.action') },
    { key: 'resource', label: t('audit.col.resource') }, { key: 'detail', label: t('audit.col.detail') },
    { key: 'ip', label: t('audit.col.ip') }, { key: 'createdAt', label: t('audit.col.time'), date: true },
    { key: 'result', label: t('audit.col.result'), options: ['success', 'failed'].map(value => ({ value, label: t(`audit.result.${value}`) })) },
  ], () => setPage(0));
  const [range, setRange] = useState<[Dayjs | null, Dayjs | null] | null>(null);
  const params = useMemo(() => ({
      ...grid,
      action: filterAction,
      resourceType: filterResourceType,
      result: grid['grid.result'],
      keyword: keyword.trim() || undefined,
      from: range?.[0]?.startOf('day').toISOString(),
      to: range?.[1]?.add(1, 'day').startOf('day').toISOString(),
      page,
      size: pageSize,
  }), [page, pageSize, filterAction, filterResourceType, keyword, range, grid]);
  const [result, setResult] = useState<{
    params: typeof params; refresh: number; data: AuditLog[]; total: number; error: boolean;
  }>();
  const loading = result?.params !== params || result.refresh !== refresh;
  const error = !loading && result.error;
  const data = result?.params === params ? result.data : [];
  const total = result?.total ?? 0;
  const retry = () => setRefresh(value => value + 1);

  useEffect(() => {
    const request = new AbortController();
    getAuditStats(request.signal).then(res => res.code === 200 ? res.data : null).catch(() => null).then(next => {
      if (!request.signal.aborted) setAggregate(previous => ({ refresh, stats: next ?? previous.stats }));
    });
    return () => request.abort();
  }, [refresh]);

  useEffect(() => {
    const request = new AbortController();
    getAuditLogList(params, request.signal).then(res => res.code === 200 ? res.data : null).catch(() => null).then(next => {
      if (!request.signal.aborted) setResult({ params, refresh, data: next?.content ?? [],
        total: next?.totalElements ?? 0, error: !next });
    });
    return () => request.abort();
  }, [params, refresh]);

  const actionOptions = useMemo(() => {
    const keys = new Set<string>([...Object.keys(actionLabelMap), ...stats.topActions.map(item => item.key)]);
    return [...keys].map(value => ({
      value,
      label: actionLabelMap[value] ? t(actionLabelMap[value]) : value.replaceAll('_', ' ').toLowerCase(),
    }));
  }, [stats.topActions, t]);

  const resourceOptions = useMemo(() => {
    const keys = new Set<string>([...Object.keys(resourceTypeLabelMap), ...stats.topResources.map(item => item.key)]);
    return [...keys].map(value => ({
      value,
      label: resourceTypeLabelMap[value] ? t(resourceTypeLabelMap[value]) : value,
    }));
  }, [stats.topResources, t]);

  const actionLabel = useCallback((action: string) =>
    actionLabelMap[action] ? t(actionLabelMap[action]) : action.replaceAll('_', ' ').toLowerCase(), [t]);

  const columns: ColumnsType<AuditLog> = [
    {
      title: t('audit.col.user'),
      dataIndex: 'username',
      key: 'username',
      width: 170,
      ellipsis: true,
      render: (username: string, record) => (
        <Space size={8} style={{ maxWidth: '100%' }}>
          <Avatar size={24} style={{ flexShrink: 0, background: token.colorFillSecondary, color: token.colorTextSecondary }}>
            {(username || '?').slice(0, 1).toUpperCase()}
          </Avatar>
          <span style={{ minWidth: 0, overflow: 'hidden' }}>
            <Typography.Text ellipsis={{ tooltip: username || undefined }} style={{ display: 'block' }}>{username || '—'}</Typography.Text>
            {record.userId != null && <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12 }}>
              ID {record.userId}
            </Typography.Text>}
          </span>
        </Space>
      ),
    },
    {
      title: t('audit.col.action'),
      dataIndex: 'action',
      key: 'action',
      width: 190,
      ellipsis: true,
      render: (action: string) => {
        const label = actionLabel(action);
        return (
          <Tag className="ops-chip" color={actionColorMap[action] || 'default'} title={label}>
            {label}
          </Tag>
        );
      },
    },
    {
      title: t('audit.col.resource'),
      key: 'resource',
      width: 210,
      ellipsis: true,
      render: (_, record) => {
        const type = record.resourceType
          ? (resourceTypeLabelMap[record.resourceType] ? t(resourceTypeLabelMap[record.resourceType]) : record.resourceType)
          : '—';
        return <Space direction="vertical" size={2} style={{ maxWidth: '100%' }}>
          <Tag className="ops-chip" title={type}>{type}</Tag>
          {record.resourceId && (record.resourceType === 'task'
            ? <Link className="es-table-anchor-link" title={record.resourceId} to={`/task?taskId=${encodeURIComponent(record.resourceId)}`}><span>{record.resourceId}</span></Link>
            : record.resourceType === 'workflow_run'
              ? <Link className="es-table-anchor-link" title={record.resourceId} to={`/workflow/run/${encodeURIComponent(record.resourceId)}`}><span>{record.resourceId}</span></Link>
              : record.resourceType === 'host_security_scan'
                ? <Link className="es-table-anchor-link" title={record.resourceId} to={`/security/scans/${encodeURIComponent(record.resourceId)}`}><span>{record.resourceId}</span></Link>
                : record.resourceType === 'agent'
                  ? <Link className="es-table-anchor-link" title={record.resourceId} to={`/host/${encodeURIComponent(record.resourceId)}`}><span>{record.resourceId}</span></Link>
                  : <Typography.Text type="secondary" ellipsis={{ tooltip: record.resourceId }} style={{ maxWidth: '100%' }}>{record.resourceId}</Typography.Text>)}
        </Space>;
      },
    },
    {
      title: t('audit.col.detail'),
      dataIndex: 'detail',
      key: 'detail',
      ellipsis: true,
      render: (detail: string) => detail
        ? <Typography.Text ellipsis={{ tooltip: detail }} style={{ maxWidth: '100%', display: 'block' }}>{detail}</Typography.Text>
        : <Typography.Text type="secondary">—</Typography.Text>,
    },
    {
      title: t('audit.col.ip'),
      dataIndex: 'ip',
      key: 'ip',
      width: 140,
      render: (ip: string) => ip ? <Typography.Text code>{ip}</Typography.Text> : '—',
    },
    {
      title: t('audit.col.result'),
      dataIndex: 'result',
      key: 'result',
      width: 100,
      filters: [
        { text: t('audit.result.success'), value: 'success' },
        { text: t('audit.result.failed'), value: 'failed' },
      ],
      onFilter: (value, record) => record.result === value,
      render: (result: string) => (
        <Tag className="ops-chip" color={result === 'success' ? 'success' : result === 'failed' ? 'error' : 'default'}>
          {result === 'success' ? t('audit.result.success')
            : result === 'failed' ? t('audit.result.failed') : result || '—'}
        </Tag>
      ),
    },
    {
      title: t('audit.col.time'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 180,
      sorter: (a, b) => String(a.createdAt).localeCompare(String(b.createdAt)),
      render: (value: string) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '—',
    },
  ];

  return (
    <PageShell
      title={<><AuditOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('audit.title')}</>}
      extra={
        <Space>
          <HelpTip title={t('audit.stats.hint')} ariaLabel={t('audit.stats.hintAria')} />
          <Button icon={<ReloadOutlined />} loading={loading || statsLoading}
            onClick={retry}>
            {t('common.refresh')}
          </Button>
        </Space>
      }
    >
      <PageStats items={[
        { key: 'total', label: t('audit.stats.total'), value: stats.total, icon: <AuditOutlined />,
          hint: t('audit.stats.totalHint') },
        { key: 'success', label: t('audit.stats.success'), value: stats.success, tone: 'success',
          icon: <CheckCircleOutlined />, hint: t('audit.stats.successHint') },
        { key: 'failed', label: t('audit.stats.failed'), value: stats.failed, tone: 'error',
          icon: <CloseCircleOutlined />, hint: t('audit.stats.failedHint') },
        { key: 'today', label: t('audit.stats.today'), value: stats.today, tone: 'info',
          icon: <ClockCircleOutlined />, hint: t('audit.stats.todayHint') },
        { key: 'users', label: t('audit.stats.users'), value: stats.uniqueUsers,
          icon: <TeamOutlined />, hint: t('audit.stats.usersHint') },
      ]} />

      <Card size="small" className="es-page-filter" styles={{ body: { padding: 12 } }}>
        <Space wrap size={[8, 8]} className="ops-toolbar-filters">
          {button}
          <Input.Search allowClear style={{ width: 250 }} placeholder={t('audit.searchPlaceholder')} value={draft} onChange={event => setDraft(event.target.value)}
            onSearch={value => { setKeyword(value); setPage(0); }} />
          <RangePicker
            value={range as never}
            onChange={values => {
              setRange(values ? [values[0], values[1]] : null);
              setPage(0);
            }}
          />
          <Select
            placeholder={t('audit.filterAction')}
            allowClear
            showSearch
            style={{ width: 190 }}
            value={filterAction}
            onChange={(val) => { setFilterAction(val); setPage(0); }}
            options={actionOptions}
          />
          <Select
            placeholder={t('audit.filterResourceType')}
            allowClear
            showSearch
            style={{ width: 170 }}
            value={filterResourceType}
            onChange={(val) => { setFilterResourceType(val); setPage(0); }}
            options={resourceOptions}
          />
          <Select
            placeholder={t('audit.filterResult')}
            allowClear style={{ width: 120 }} value={grid['grid.result']}
            onChange={val => setFilter('result', val)}
            options={[
              { value: 'success', label: t('audit.result.success') },
              { value: 'failed', label: t('audit.result.failed') },
            ]}
          />
          <Button onClick={() => {
            reset(); setDraft(''); setKeyword(''); setFilterAction(undefined); setFilterResourceType(undefined);
            setRange(null); setPage(0);
          }}>
            {t('common.reset')}
          </Button>
          <Tag
            color={filterAction === 'TERMINAL_COMMAND' ? 'blue' : undefined}
            style={{ cursor: 'pointer', marginInlineEnd: 0 }}
            onClick={() => {
              setFilterAction(filterAction === 'TERMINAL_COMMAND' ? undefined : 'TERMINAL_COMMAND');
              setPage(0);
            }}
          >
            <CodeOutlined /> {t('audit.terminalCommands')}
          </Tag>
          {stats.topActions.length > 0 && (
            <div className="audit-quick-inline">
              <Typography.Text type="secondary"><ThunderboltOutlined /> {t('audit.stats.topActions')}</Typography.Text>
              {stats.topActions.map(item => (
                <Tag
                  key={item.key}
                  color={filterAction === item.key ? 'blue' : undefined}
                  style={{ cursor: 'pointer' }}
                  onClick={() => { setFilterAction(filterAction === item.key ? undefined : item.key); setPage(0); }}
                >
                  {actionLabel(item.key)} · {item.count}
                </Tag>
              ))}
            </div>
          )}
        </Space>
      </Card>

      {error && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={t('audit.fetchFailed')}
          action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>}
        />
      )}

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AuditLog>
          className="ops-table"
          columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))}
          dataSource={data}
          rowKey="id"
          size="middle"
          loading={loading}
          sticky
          scroll={{ x: 1280 }}
          locale={{ emptyText: <Empty description={t('common.noData')} /> }}
          expandable={{
            expandedRowRender: record => (
              <Descriptions size="small" column={{ xs: 1, sm: 2, lg: 3 }} bordered
                items={[
                  { key: 'id', label: 'ID', children: record.id },
                  { key: 'user', label: t('audit.col.user'), children: `${record.username || '—'} (${record.userId ?? '—'})` },
                  { key: 'resource', label: t('audit.col.resource'), children: `${record.resourceType || '—'} / ${record.resourceId || '—'}` },
                  { key: 'result', label: t('audit.col.result'), children: record.result || '—' },
                  { key: 'ip', label: t('audit.col.ip'), children: record.ip || '—' },
                  { key: 'time', label: t('audit.col.time'), children: record.createdAt ? dayjs(record.createdAt).format('YYYY-MM-DD HH:mm:ss') : '—' },
                  { key: 'detail', label: t('audit.col.detail'), span: 3, children:
                    record.detail ? <Typography.Paragraph copyable style={{ margin: 0, whiteSpace: 'pre-wrap' }}>{record.detail}</Typography.Paragraph> : '—' },
                ]}
              />
            ),
            rowExpandable: record => Boolean(record.detail),
          }}
          pagination={{
            current: page + 1,
            pageSize,
            total,
            showSizeChanger: true,
            showTotal: (value) => t('common.total', { count: value }),
            onChange: (p, s) => { setPage(p - 1); setPageSize(s); },
          }}
        />
      </Card>
    </PageShell>
  );
};

export default AuditPage;
