import { useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useListTools } from '../../components/common/useListTools';
import {
  Alert,
  Button,
  Input,
  Card,
  Descriptions,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
  message,
  theme,
} from 'antd';
import { CheckCircleOutlined, CloseCircleOutlined, ReloadOutlined, SafetyOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ColumnsType } from 'antd/es/table';
import { decideWorkflowApproval, getWorkflowApprovals } from './api';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../hooks/chatRead';
import { useWorkflowOwner } from './useWorkflowOwner';
import type { ApprovalStatus, WorkflowApproval } from './types';
import { formatDateTime } from '../../utils/format';
import PageShell from '../../layouts/PageShell';
import './workflow.css';

const { Text } = Typography;
type ApprovalItem = WorkflowApproval;
const missingContext = (item: ApprovalItem) => !item.title || !item.nodeType || !item.runId;

/** Workflow approvals: requests awaiting the user, with approve and reject actions, like pages/ai/approval.tsx. */
interface ApprovalProps {
  embedded?: boolean;
  active?: boolean;
  onListLoaded?: (allItems?: WorkflowApproval[]) => void;
}

const WorkflowApprovalsPage: React.FC<ApprovalProps> = (props) => {
  const session = useVerifiedSession();
  return session && <Inbox key={`${session.epoch}:${session.userId}`} {...props} epoch={session.epoch} />;
};

const Inbox: React.FC<ApprovalProps & { epoch: number }> = ({ embedded = false, active = true, onListLoaded, epoch }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [loading, setLoading] = useState(false);
  const [statusFilter, setStatusFilter] = useState<ApprovalStatus | 'all'>('all');
  const view = useMemo(() => ({ active, statusFilter, epoch }), [active, statusFilter, epoch]);
  const read = useChatRead(view);
  const ownsAccount = useWorkflowOwner();
  const ownsView = useWorkflowOwner(view);
  const [snapshot, setSnapshot] = useState<{ view: typeof view; items: ApprovalItem[] }>();
  const approvals = useMemo(() => snapshot?.view === view ? snapshot.items : [], [snapshot, view]);
  const [selection, setSelection] = useState<{ view: typeof view; id: number } | null>(null);
  const detail = selection?.view === view ? approvals.find(item => item.id === selection.id) : undefined;
  const setDetailId = (id: number | null) => setSelection(id === null ? null : { view, id });
  const [unavailable, setUnavailable] = useState(false);
  const currentRead = useRef<AbortController | null>(null);
  const pendingRef = useRef(new Set<number>());
  const latest = useRef<ApprovalItem[]>([]);
  const notify = useRef(onListLoaded);
  useLayoutEffect(() => { notify.current = onListLoaded; }, [onListLoaded]);
  const [pendingIds, setPendingIds] = useState<number[]>([]);
  const [staleIds, setStaleIds] = useState<number[]>([]);
  const reason = (item: ApprovalItem, action: 'approve' | 'reject') => t(`workflow.approval.unavailable.${action === 'approve' ? item.approveUnavailableReason : item.rejectUnavailableReason}`, { defaultValue: t('workflow.approval.actionUnavailable') });

  const fetchApprovals = useCallback((reason: ChatReadReason) => read(async current => {
    if (!active) return;
    const request = new AbortController();
    currentRead.current = request;
    setLoading(true);
    try {
      const res = await getWorkflowApprovals(statusFilter, request.signal);
      if (!current()) return;
      if (res.code !== 200 || !Array.isArray(res.data)) {
        setUnavailable(true);
        return;
      }
      const items = res.data;
      latest.current = items;
      setSnapshot({ view, items });
      notify.current?.(statusFilter === 'all' ? items : undefined);
      setSelection(selected => selected?.view === view && items.some(item => item.id === selected.id) ? selected : null);
      setUnavailable(false);
      setStaleIds([]);
    } catch {
      if (current()) setUnavailable(true);
    } finally {
      if (current()) setLoading(false);
    }
  }, reason), [read, active, statusFilter, view]);
  useVisibleChatPoll(fetchApprovals, active ? 15000 : null);
  const refresh = useRef<(() => void) | null>(null);
  useLayoutEffect(() => {
    refresh.current = active ? () => { void fetchApprovals('invalidate'); } : null;
    return () => { currentRead.current?.abort(); refresh.current = null; };
  }, [active, fetchApprovals]);

  const decide = useCallback(
    async (approval: ApprovalItem, decision: 'approved' | 'rejected') => {
      if (!active || !ownsView() || document.hidden || !latest.current.includes(approval)) return;
      if (pendingRef.current.has(approval.id) || staleIds.includes(approval.id) || approval.status !== 'pending') return;
      if (decision === 'approved' ? approval.canApprove !== true : approval.canReject !== true) return;
      pendingRef.current.add(approval.id); setPendingIds([...pendingRef.current]);
      try {
        const res = await decideWorkflowApproval(approval.id, { decision });
        if (!ownsView()) return;
        if (res.code === 200) {
          message.success(decision === 'approved' ? t('workflow.approval.approveSuccess') : t('workflow.approval.rejectSuccess'));
        } else if (res.code === 409) {
          message.warning(t('workflow.approval.decided'));
        } else if (res.code !== 403) {
          message.error(res.message || t('workflow.approval.decideFailed'));
        }
      } catch {
        if (ownsView()) message.error(t('workflow.approval.decideFailed'));
      } finally {
        if (ownsAccount()) {
          pendingRef.current.delete(approval.id);
          setPendingIds([...pendingRef.current]);
          setStaleIds(ids => [...ids, approval.id]);
          refresh.current?.();
        }
      }
    },
    [active, ownsView, ownsAccount, t, staleIds]
  );

  const tools = useListTools(approvals, [
    { key: 'title', label: t('workflow.approval.col.title'), value: item => [item.title, item.workflowName, item.nodeKey, item.runId].join(' ') },
    { key: 'nodeType', label: t('workflow.approval.col.nodeType'), value: item => item.nodeType && t(`workflow.node.type.${item.nodeType}`, item.nodeType) },
    { key: 'riskLevel', label: t('workflow.approval.col.risk'), value: item => item.riskLevel },
    { key: 'status', label: t('common.status'), value: item => t(`workflow.approval.status.${item.status}`) },
    { key: 'expiresAt', label: t('workflow.approval.col.expiresAt'), value: item => item.expiresAt, date: true },
    { key: 'createdAt', label: t('common.createdAt'), value: item => item.createdAt, date: true },
  ]);

  if (!active) return null;

  const columns: ColumnsType<ApprovalItem> = [
    {
      title: t('workflow.approval.col.title'),
      dataIndex: 'title',
      key: 'title',
      ellipsis: true,
      render: (title: string, record) => (
        <Space direction="vertical" size={0}>
          {missingContext(record) ? <Text>{t('workflow.approval.missingContext')}</Text> : <>
          <Text strong style={{ color: token.colorText }}>{title}</Text>
          <Text type="secondary" style={{ fontSize: 12 }}>
            {record.workflowName || `#${record.workflowId ?? '-'}`} · {record.nodeKey}
          </Text>
          </>}
        </Space>
      ),
    },
    {
      title: t('workflow.approval.col.nodeType'),
      dataIndex: 'nodeType',
      key: 'nodeType',
      width: 110,
      render: (type: string) => type ? t(`workflow.node.type.${type}`, type) : '—',
    },
    {
      title: t('workflow.approval.col.risk'),
      dataIndex: 'riskLevel',
      key: 'riskLevel',
      width: 110,
      render: (level: string | null) =>
        level ? (
          <Tag color={level === 'BANNED' ? 'purple' : level === 'HIGH' ? 'red' : level === 'MEDIUM' ? 'orange' : 'green'}>
            {level}
          </Tag>
        ) : (
          '-'
        ),
    },
    {
      title: t('common.status'),
      dataIndex: 'status',
      key: 'status',
      width: 110,
      render: (status: ApprovalStatus) => <Tag color={status === 'pending' ? 'orange' : 'default'}>{t(`workflow.approval.status.${status}`)}</Tag>,
    },
    {
      title: t('workflow.approval.col.expiresAt'),
      dataIndex: 'expiresAt',
      key: 'expiresAt',
      width: 170,
      render: (value: string | null) => (value ? formatDateTime(value) : '-'),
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
      width: 240,
      render: (_, record) => {
        const approveReason = record.canApprove !== true ? reason(record, 'approve') : undefined;
        const rejectReason = record.canReject !== true ? reason(record, 'reject') : undefined;
        return <Space size={6} wrap={false}>
          <Button type="link" size="small" onClick={() => setDetailId(record.id)}>
            {t('common.detail')}
          </Button>
          <Tooltip title={approveReason}>
            <span>
              <Button onClick={() => setDetailId(record.id)} type="primary" size="small" loading={pendingIds.includes(record.id)} disabled={record.canApprove !== true || staleIds.includes(record.id) || record.status !== 'pending'} icon={<CheckCircleOutlined />}>
                {t('workflow.approval.approve')}
              </Button>
            </span>
          </Tooltip>
          <Tooltip title={rejectReason}>
            <span>
              <Popconfirm
                disabled={record.canReject !== true || pendingIds.includes(record.id) || staleIds.includes(record.id)}
                title={t('workflow.approval.confirmReject')}
                description={t('workflow.approval.confirmRejectDesc')}
                okText={t('common.confirm')}
                cancelText={t('common.cancel')}
                okButtonProps={{ danger: true }}
                onConfirm={() => void decide(record, 'rejected')}
              >
                <Button danger size="small" disabled={record.canReject !== true || pendingIds.includes(record.id) || staleIds.includes(record.id) || record.status !== 'pending'} icon={<CloseCircleOutlined />}>
                  {t('workflow.approval.reject')}
                </Button>
              </Popconfirm>
            </span>
          </Tooltip>
        </Space>;
      },
    },
  ];

  const toolbar = (
        <Space className="ops-toolbar-filters" wrap>
          {tools.button}
          <Input.Search allowClear value={tools.query} onChange={event => tools.search(event.target.value)}
            placeholder={t('approval.searchWorkflowPlaceholder')}
            aria-label={t('approval.searchWorkflowPlaceholder')}
            style={{ width: 220 }} />
          <Select size="small" value={statusFilter} style={{ minWidth: 140, width: 'auto', maxWidth: '100%' }} popupMatchSelectWidth={false} onChange={setStatusFilter}
            options={[
              { value: 'all', label: t('approval.filter.all') },
              { value: 'pending', label: t('approval.filter.pending') },
              { value: 'approved', label: t('approval.filter.approved') },
              { value: 'rejected', label: t('approval.filter.rejected') },
              { value: 'timeout', label: t('approval.filter.timeout') },
              { value: 'cancelled', label: t('approval.filter.cancelled') },
            ]} />
          <Button icon={<ReloadOutlined />} loading={loading} onClick={() => refresh.current?.()}>
            {t('common.refresh')}
          </Button>
        </Space>
  );

  const content = (
    <>
      {unavailable && <Alert type="warning" showIcon message={t('workflow.approval.dataUnavailable')} />}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<ApprovalItem>
          className="ops-table"
          columns={columns.map(column => ({ ...column, ...tools.column(String(column.key)) }))}
          dataSource={tools.rows}
          rowKey="id"
          loading={loading && approvals.length === 0}
          scroll={{ x: 1060 }}
          pagination={{ pageSize: 20, showTotal: (total) => t('common.totalItems', { count: total }) }}
          locale={{ emptyText: t('workflow.approval.empty') }}
        />
      </Card>

      <Modal
        title={t('workflow.approval.detailTitle')}
        open={!!detail}
        onCancel={() => setDetailId(null)}
        footer={null}
        width="min(640px, calc(100vw - 24px))"
      >
        {detail && (
          <Descriptions size="small" column={1}>
            <Descriptions.Item label={t('workflow.approval.col.title')}>{detail.title}</Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.col.nodeKey')}>{detail.nodeKey}</Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.col.id')}>{detail.runId}</Descriptions.Item>
            <Descriptions.Item label={t('workflow.approval.col.risk')}>
              {detail.riskLevel || '-'}
              {detail.riskMatches ? ` · ${detail.riskMatches}` : ''}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.approval.detail')}>
              {detail.detail ? (
                <pre className="wf-inline-json">{detail.detail.format === 'text' && typeof detail.detail.text === 'string' ? detail.detail.text : JSON.stringify(Object.fromEntries(Object.entries(detail.detail).filter(([key]) => key !== 'detailHmac')), null, 2)}</pre>
              ) : (
                t('workflow.approval.dataUnavailable')
              )}
            </Descriptions.Item>
            {detail.nodeType === 'script-exec' && <>
              <Descriptions.Item label={t('workflow.approval.frozenScript')}><pre className="wf-inline-json">{typeof detail.detail?.scriptPreview === 'string' ? detail.detail.scriptPreview : t('workflow.approval.missingContext')}</pre></Descriptions.Item>
              <Descriptions.Item label={t('workflow.approval.frozenTargets')}><pre className="wf-inline-json">{Array.isArray(detail.detail?.targets) ? JSON.stringify(detail.detail.targets, null, 2) : t('workflow.approval.missingContext')}</pre></Descriptions.Item>
              <Descriptions.Item label={t('workflow.approval.interpreter')}>{typeof detail.detail?.scriptType === 'string' ? detail.detail.scriptType : '—'}</Descriptions.Item>
              <Descriptions.Item label={t('workflow.approval.timeout')}>{typeof detail.detail?.timeoutSeconds === 'number' ? detail.detail.timeoutSeconds : '—'}</Descriptions.Item>
            </>}
            {detail.status === 'pending' && (
              <Descriptions.Item label={t('common.actions')}>
                <Alert
                  type="info"
                  showIcon
                  message={t('workflow.approval.auditHint')}
                  style={{ marginBottom: 12 }}
                />
                <Space>
                  <Button type="primary" disabled={detail.canApprove !== true || pendingIds.includes(detail.id) || staleIds.includes(detail.id)} onClick={() => { void decide(detail, 'approved'); }}>
                    {t('workflow.approval.approve')}
                  </Button>
                  <Button danger disabled={detail.canReject !== true || pendingIds.includes(detail.id) || staleIds.includes(detail.id)} onClick={() => { void decide(detail, 'rejected'); }}>
                    {t('workflow.approval.reject')}
                  </Button>
                </Space>
                {detail.canApprove !== true && <Alert type="info" title={reason(detail, 'approve')} />}
                {detail.canReject !== true && <Alert type="info" title={reason(detail, 'reject')} />}
              </Descriptions.Item>
            )}
          </Descriptions>
        )}
      </Modal>
    </>
  );

  if (embedded) {
    return (
      <div>
        <div className="ops-toolbar" style={{ justifyContent: 'flex-end' }}>
          {toolbar}
        </div>
        {content}
      </div>
    );
  }

  return (
    <PageShell
      title={t('workflow.approval.title')}
      icon={<SafetyOutlined />}
      extra={toolbar}
    >
      {content}
    </PageShell>
  );
};

export default WorkflowApprovalsPage;
