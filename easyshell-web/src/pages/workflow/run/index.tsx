import React, { useEffect, useEffectEvent, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { Button, Card, Popconfirm, Select, Space, Table, Tag, Typography, message } from 'antd';
import { ArrowLeftOutlined, EyeOutlined, FieldTimeOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ColumnsType } from 'antd/es/table';
import { cancelWorkflowRun, getWorkflowRuns } from '../api';
import { useVerifiedSession } from '../../../contexts/verifiedSession';
import { useWorkflowOwner } from '../useWorkflowOwner';
import type { PageResponse, RunStatus, WorkflowRunControlSummary } from '../types';
import { formatDateTime } from '../../../utils/format';
import { runStatusMap } from '../status';
import PageShell from '../../../layouts/PageShell';
import { usePagedList } from '../../../components/common/useListTools';
import '../workflow.css';

/** Run list from GET /v1/workflow/runs (§6.1). The original design scoped non-admin users to their own runs; current visibility follows the server's Lite access contract. */
const WorkflowRunListPage: React.FC = () => {
  const session = useVerifiedSession();
  return session && <RunList key={`${session.epoch}:${session.userId}`} />;
};

const RunList: React.FC = () => {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const workflowId = searchParams.get('workflowId');
  const { grid, column, toolbar, setFilter } = usePagedList<WorkflowRunControlSummary>([
    { key: 'id', label: t('workflow.run.col.id') }, { key: 'workflowId', label: t('workflow.run.col.workflow') },
    { key: 'versionNo', label: t('workflow.run.col.version') }, { key: 'createdAt', label: t('common.createdAt'), date: true },
    { key: 'status', label: t('common.status'), options: Object.entries(runStatusMap).map(([value, entry]) => ({ value, label: t(entry.text) })) },
    { key: 'triggerType', label: t('workflow.run.col.trigger'), options: ['manual', 'scheduled', 'replay'].map(value => ({ value, label: t(`workflow.run.trigger.${value}`) })) },
  ]);
  const scope = useMemo(() => ({ workflowId, grid }), [workflowId, grid]);
  const [requested, setRequested] = useState({ scope, number: 0 });
  const query = useMemo(() => requested.scope === scope ? requested : { scope, number: 0 }, [requested, scope]);
  const [result, setResult] = useState<{ query: typeof query; page?: PageResponse<WorkflowRunControlSummary> }>();
  const page = result && result.query.scope === scope && result.page ? result.page : {
    content: [], totalElements: 0, totalPages: 0, size: 20, number: 0,
  };
  const loading = result?.query !== query;
  const ownsPage = useWorkflowOwner(query);
  const ownsAccount = useWorkflowOwner();
  const cancelling = useRef(new Set<string>());
  const [pending, setPending] = useState<string[]>([]);
  const [cancelled, setCancelled] = useState<string[]>([]);
  const failed = useEffectEvent((reason?: string) => message.error(reason || t('workflow.run.fetchFailed')));
  useEffect(() => {
    const request = new AbortController();
    const current = () => !request.signal.aborted && ownsPage();
    const fetchRuns = async () => {
      try {
        const res = await getWorkflowRuns({ ...query.scope.grid, page: query.number, size: 20, workflowId: workflowId ? Number(workflowId) : undefined,
          status: query.scope.grid['grid.status'] }, request.signal);
        if (!current()) return;
        if (res.code === 200 && res.data) setResult({ query, page: res.data });
        else { setResult({ query }); failed(res.message); }
      } catch {
        if (current()) { setResult({ query }); failed(); }
      }
    };
    void fetchRuns();
    return () => request.abort();
  }, [query, workflowId, ownsPage]);

  const columns: ColumnsType<WorkflowRunControlSummary> = useMemo(
    () => [
      {
        title: t('workflow.run.col.id'),
        dataIndex: 'id',
        key: 'id',
        width: 220,
        ellipsis: true,
        render: (id: string) => <Typography.Text code style={{ fontSize: 12 }}>{id}</Typography.Text>,
      },
      { title: t('workflow.run.col.workflow'), dataIndex: 'workflowId', key: 'workflowId', width: 110 },
      {
        title: t('workflow.run.col.version'),
        key: 'versionNo',
        width: 90,
        render: (_, record) => `v${record.versionNo}`,
      },
      {
        title: t('common.status'),
        dataIndex: 'status',
        key: 'status',
        width: 120,
        render: (status: RunStatus) => {
          const mapped = runStatusMap[status] || runStatusMap.pending;
          return <Tag color={mapped.color}>{t(mapped.text)}</Tag>;
        },
      },
      {
        title: t('workflow.run.col.trigger'),
        dataIndex: 'triggerType',
        key: 'triggerType',
        width: 100,
        render: (type: string) => t(`workflow.run.trigger.${type}`),
      },
      {
        title: t('common.createdAt'),
        dataIndex: 'createdAt',
        key: 'createdAt',
        width: 170,
        render: (value: string) => (value ? formatDateTime(value) : '-'),
      },
      {
        title: t('common.actions'),
        key: 'action',
        width: 220,
        fixed: 'right',
        render: (_, record) => {
          const terminal = ['succeeded', 'failed', 'cancelled', 'timeout', 'interrupted'].includes(record.status);
          const requested = record.cancelRequested || cancelled.includes(record.id);
          const disabled = loading || requested || pending.includes(record.id);
          return <Space wrap>
            <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => navigate(`/workflow/run/${record.id}`)}>
              {t('workflow.run.monitor')}
            </Button>
            {!terminal && <Popconfirm title={t('workflow.run.cancelConfirm')} description={t('workflow.run.cancelHint')}
              disabled={disabled}
              onConfirm={async () => {
                if (!ownsPage() || disabled || cancelling.current.has(record.id)) return;
                cancelling.current.add(record.id);
                setPending([...cancelling.current]);
                try {
                  const res = await cancelWorkflowRun(record.id);
                  if (!ownsAccount()) return;
                  if (res.code === 200 && res.data?.id === record.id) {
                    const summary = res.data;
                    if (summary.cancelRequested) setCancelled(ids => [...ids, record.id]);
                    if (!ownsPage()) return;
                    setResult(previous => previous?.page && previous.query === query ? { query, page: {
                      ...previous.page, content: previous.page.content.map(item => item.id === record.id ? summary : item),
                    } } : previous);
                    message.success(t('workflow.run.cancelRequested'));
                  } else if (ownsPage()) message.error(res.message || t('workflow.run.cancelFailed'));
                } catch {
                  if (ownsPage()) message.error(t('workflow.run.cancelFailed'));
                } finally {
                  cancelling.current.delete(record.id);
                  if (ownsAccount()) setPending([...cancelling.current]);
                }
              }}>
              <Button danger size="small" disabled={disabled}>{t('workflow.run.cancel')}</Button>
            </Popconfirm>}
            {requested && <Tag>{t('workflow.run.cancelRequested')}</Tag>}
          </Space>;
        },
      },
    ],
    [t, navigate, loading, cancelled, pending, ownsAccount, ownsPage, query]
  );

  return (
    <PageShell
      title={t('workflow.run.title')}
      icon={<FieldTimeOutlined />}
      extra={
        <Space wrap>
          <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/workflow')} aria-label={t('common.back')}>
            {t('common.back')}
          </Button>
          <Select value={grid['grid.status'] ?? 'all'} onChange={value => setFilter('status', value === 'all' ? undefined : value)} style={{ minWidth: 140, width: 'auto', maxWidth: '100%' }} popupMatchSelectWidth={false}
            aria-label={t('common.status')}
            options={[
              { value: 'all', label: t('host.filterAll') },
              ...['pending', 'running', 'waiting', 'succeeded', 'failed', 'cancelled', 'timeout', 'interrupted'].map(status => ({ value: status, label: t(`workflow.nodeStatus.${status}`) })),
            ]} />
          {workflowId && <Tag color="blue" closable onClose={() => setSearchParams({}, { replace: true })}>{t('workflow.run.filtered', { id: workflowId })}</Tag>}
          <Button icon={<ReloadOutlined />} loading={loading} onClick={() => setRequested({ scope, number: page.number })}>
            {t('common.refresh')}
          </Button>
        </Space>
      }
    >
      {toolbar}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<WorkflowRunControlSummary>
          className="ops-table"
          columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))}
          dataSource={page.content}
          rowKey="id"
          loading={loading}
          scroll={{ x: 1100 }}
          pagination={{
            current: page.number + 1,
            pageSize: page.size,
            total: page.totalElements,
            showTotal: (total) => t('common.totalItems', { count: total }),
            onChange: (current) => setRequested({ scope, number: current - 1 }),
          }}
          locale={{ emptyText: t('workflow.run.empty') }}
        />
      </Card>
    </PageShell>
  );
};

export default WorkflowRunListPage;
