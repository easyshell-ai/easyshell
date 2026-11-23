import { useEffect, useState, useCallback, useRef } from 'react';
import { Table, Tag, Select, Space, Typography, Card, theme, Alert, Button, Input } from 'antd';
import { Link } from 'react-router-dom';
import type { ColumnsType } from 'antd/es/table';
import { AuditOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getAuditLogList } from '../../api/audit';
import type { AuditLog } from '../../types';
import '../../styles/ops-table.css';

const actionColorMap: Record<string, string> = {
  CREATE_CLUSTER: 'green',
  UPDATE_CLUSTER: 'blue',
  DELETE_CLUSTER: 'red',
  ADD_CLUSTER_AGENTS: 'cyan',
  REMOVE_CLUSTER_AGENT: 'orange',
  CREATE_TAG: 'green',
  UPDATE_TAG: 'blue',
  DELETE_TAG: 'red',
  ADD_AGENT_TAG: 'cyan',
  REMOVE_AGENT_TAG: 'orange',
  CREATE_SCRIPT: 'green',
  UPDATE_SCRIPT: 'blue',
  DELETE_SCRIPT: 'red',
  CREATE_TASK: 'green',
  AI_PLATFORM_OPERATION_CONFIRM: 'purple',
  AI_PLATFORM_OPERATION_REJECT: 'orange',
  AI_PLATFORM_CREATE_CLUSTER: 'purple',
  AI_PLATFORM_UPDATE_CLUSTER: 'purple',
  AI_PLATFORM_DELETE_CLUSTER: 'red',
  AI_PLATFORM_ADD_CLUSTER_MEMBERS: 'purple',
  AI_PLATFORM_REMOVE_CLUSTER_MEMBER: 'orange',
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
};

const AuditPage: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [data, setData] = useState<AuditLog[]>([]);
  const [loading, setLoading] = useState(true);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [filterAction, setFilterAction] = useState<string | undefined>(undefined);
  const [filterResourceType, setFilterResourceType] = useState<string | undefined>(undefined);
  const [filterResult, setFilterResult] = useState<string | undefined>(undefined);
  const [keyword, setKeyword] = useState('');
  const [error, setError] = useState(false);
  const generation = useRef(0);

  const fetchData = useCallback(() => {
    const request = ++generation.current;
    setLoading(true);
    setError(false);
    getAuditLogList({
      action: filterAction,
      resourceType: filterResourceType,
      result: filterResult,
      keyword: keyword.trim() || undefined,
      page,
      size: pageSize,
    })
      .then((res) => {
        if (request !== generation.current) return;
        if (res.code === 200 && res.data) {
          setData(res.data.content || []);
          setTotal(res.data.totalElements || 0);
        } else throw new Error('audit');
      })
      .catch(() => { if (request === generation.current) setError(true); })
      .finally(() => { if (request === generation.current) setLoading(false); });
  }, [page, pageSize, filterAction, filterResourceType, filterResult, keyword]);

  useEffect(() => {
    fetchData();
    return () => { ++generation.current; };
  }, [fetchData]);

  const columns: ColumnsType<AuditLog> = [
    {
      title: t('audit.col.username'), dataIndex: 'username', key: 'username', width: 110,
      render: (username: string) => username || '—',
    },
    {
      title: t('audit.col.action'), dataIndex: 'action', key: 'action', width: 170,
      render: (action: string) => (
        <Tag className="ops-chip" color={actionColorMap[action] || 'default'}>
          {actionLabelMap[action] ? t(actionLabelMap[action]) : action.replaceAll('_', ' ').toLowerCase()}
        </Tag>
      ),
    },
    {
      title: t('audit.col.resourceType'), dataIndex: 'resourceType', key: 'resourceType', width: 110,
      render: (type: string) => (
        <Tag className="ops-chip">{resourceTypeLabelMap[type] ? t(resourceTypeLabelMap[type]) : type}</Tag>
      ),
    },
    {
      title: t('audit.col.resourceId'), dataIndex: 'resourceId', key: 'resourceId', width: 140, ellipsis: true,
      render: (id: string, record) => !id ? '—' : record.resourceType === 'task' ? <Link to={`/task?taskId=${encodeURIComponent(id)}`}>{id}</Link> : record.resourceType === 'workflow_run' ? <Link to={`/workflow/run/${encodeURIComponent(id)}`}>{id}</Link> : id,
    },
    {
      title: t('audit.col.detail'), dataIndex: 'detail', key: 'detail', ellipsis: true,
    },
    {
      title: t('audit.col.ip'), dataIndex: 'ip', key: 'ip', width: 130,
      render: (ip: string) => ip || '—',
    },
    {
      title: t('audit.col.result'), dataIndex: 'result', key: 'result', width: 90,
      render: (result: string) => (
        <Tag className="ops-chip" color={result === 'success' ? 'success' : result === 'failed' ? 'error' : 'default'}>
          {result === 'success' ? t('audit.result.success') : result === 'failed' ? t('audit.result.failed') : result || '—'}
        </Tag>
      ),
    },
    {
      title: t('audit.col.time'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
  ];

  const showTable = !error || data.length > 0;

  return (
    <>
      <div className="ops-toolbar">
        <Typography.Title level={4} style={{ margin: 0, color: token.colorText }}>
          <AuditOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('audit.title')}
          <span className="ops-count" style={{ marginInlineStart: 8 }}>{total}</span>
        </Typography.Title>
        <Space className="ops-toolbar-filters" wrap>
          <Input.Search allowClear style={{ width: 240 }} placeholder={t('audit.searchPlaceholder')}
            onSearch={value => { setKeyword(value); setPage(0); }} />
          <Select
            placeholder={t('audit.filterAction')}
            allowClear
            style={{ width: 180 }}
            value={filterAction}
            onChange={(val) => { setFilterAction(val); setPage(0); }}
            options={Object.entries(actionLabelMap).map(([value, label]) => ({ value, label: t(label) }))}
          />
          <Select
            placeholder={t('audit.filterResourceType')}
            allowClear
            style={{ width: 150 }}
            value={filterResourceType}
            onChange={(val) => { setFilterResourceType(val); setPage(0); }}
            options={Object.entries(resourceTypeLabelMap).map(([value, label]) => ({ value, label: t(label) }))}
          />
          <Select
            placeholder={t('audit.filterResult')}
            allowClear style={{ width: 110 }} value={filterResult}
            onChange={(val) => { setFilterResult(val); setPage(0); }}
            options={[
              { value: 'success', label: t('audit.result.success') },
              { value: 'failed', label: t('audit.result.failed') },
            ]}
          />
          <Button onClick={() => { setKeyword(''); setFilterAction(undefined); setFilterResourceType(undefined); setFilterResult(undefined); setPage(0); }}>
            {t('common.reset')}
          </Button>
        </Space>
      </div>

      {error && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={t('audit.fetchFailed')}
          action={<Button size="small" onClick={fetchData}>{t('common.retry')}</Button>}
        />
      )}
      {showTable && (
        <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
          <Table<AuditLog>
            className="ops-table"
            columns={columns}
            dataSource={data}
            rowKey="id"
            size="small"
            loading={loading}
            sticky
            scroll={{ x: 1100 }}
            locale={{ emptyText: t('common.noData') }}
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
      )}
    </>
  );
};

export default AuditPage;
