import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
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
import type { ApprovalStatus, WorkflowApproval } from './types';
import { formatDateTime } from '../../utils/format';
import PageShell from '../../layouts/PageShell';
import './workflow.css';

const { Text } = Typography;
type ApprovalItem = WorkflowApproval & { canApprove?: boolean; canReject?: boolean };
const missingContext = (item: ApprovalItem) => !item.title || !item.nodeType || !item.runId;

/** Workflow approvals: requests awaiting the user, with approve and reject actions, like pages/ai/approval.tsx. */
const WorkflowApprovalsPage: React.FC<{
  embedded?: boolean;
  active?: boolean;
  onListLoaded?: (allItems?: WorkflowApproval[]) => void;
}> = ({ embedded = false, active = true, onListLoaded }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [loading, setLoading] = useState(false);
  const [statusFilter, setStatusFilter] = useState<'all' | 'pending' | 'approved' | 'rejected' | 'timeout' | 'cancelled'>('all');
  const [keyword, setKeyword] = useState('');
  const [approvals, setApprovals] = useState<ApprovalItem[]>([]);
  const [detail, setDetail] = useState<ApprovalItem | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const generation = useRef(0);
  const pendingRef = useRef(new Set<number>());
  const [pendingIds, setPendingIds] = useState<number[]>([]);
  const [staleIds, setStaleIds] = useState<number[]>([]);
  const reason = (item: ApprovalItem, action: 'approve' | 'reject') => t(`workflow.approval.unavailable.${action === 'approve' ? item.approveUnavailableReason : item.rejectUnavailableReason}`, { defaultValue: t('workflow.approval.actionUnavailable') });

  const fetchApprovals = useCallback(() => {
    const current = ++generation.current;
    setLoading(true);
    getWorkflowApprovals(statusFilter)
      .then((res) => {
        if (current !== generation.current) return;
        if (res.code === 200 && res.data) {
          const items = res.data;
          setApprovals(items);
          onListLoaded?.(statusFilter === 'all' ? items : undefined);
          setDetail((previous) => previous ? items.find((item) => item.id === previous.id) ?? null : null);
          setUnavailable(false);
          setStaleIds([]);
        } else {
          setUnavailable(true);
        }
      })
      .catch(() => { if (current === generation.current) setUnavailable(true); })
      .finally(() => { if (current === generation.current) setLoading(false); });
  }, [statusFilter, onListLoaded]);

  useEffect(() => {
    if (!active) return;
    fetchApprovals();
    const timer = window.setInterval(() => {
      if (document.visibilityState !== 'hidden') fetchApprovals();
    }, 15000);
    return () => { generation.current++; window.clearInterval(timer); };
  }, [active, fetchApprovals]);

  const decide = useCallback(
    async (approval: ApprovalItem, decision: 'approved' | 'rejected') => {
      const current = approvals.find(item => item.id === approval.id);
      if (!current || pendingRef.current.has(approval.id) || staleIds.includes(approval.id) || current.status !== 'pending' || (decision === 'approved' ? current.canApprove !== true : current.canReject !== true)) return;
      pendingRef.current.add(approval.id); setPendingIds([...pendingRef.current]);
      try {
      const res = await decideWorkflowApproval(approval.id, { decision });
      if (res.code === 200) {
        setStaleIds(ids => [...ids, approval.id]);
        message.success(decision === 'approved' ? t('workflow.approval.approveSuccess') : t('workflow.approval.rejectSuccess'));
        fetchApprovals();
      } else if (res.code === 409) {
        message.warning(t('workflow.approval.decided'));
        setStaleIds(ids => [...ids, approval.id]); fetchApprovals();
      } else if (res.code === 403) {
        setStaleIds(ids => [...ids, approval.id]); fetchApprovals();
      } else {
        message.error(res.message || t('workflow.approval.decideFailed'));
      }
      } catch {
        message.error(t('workflow.approval.decideFailed'));
        setStaleIds(ids => [...ids, approval.id]); fetchApprovals();
      } finally {
        pendingRef.current.delete(approval.id); setPendingIds([...pendingRef.current]);
      }
    },
    [fetchApprovals, t, approvals, staleIds]
  );

  const visibleApprovals = useMemo(() => {
    const term = keyword.trim().toLowerCase();
    if (!term) return approvals;
    return approvals.filter(item => [item.title, item.workflowName, item.nodeKey, item.runId]
      .some(value => String(value || '').toLowerCase().includes(term)));
  }, [approvals, keyword]);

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
          <Button type="link" size="small" onClick={() => setDetail(record)}>
            {t('common.detail')}
          </Button>
          <Tooltip title={approveReason}>
            <span>
              <Button onClick={() => setDetail(record)} type="primary" size="small" loading={pendingIds.includes(record.id)} disabled={record.canApprove !== true || staleIds.includes(record.id) || record.status !== 'pending'} icon={<CheckCircleOutlined />}>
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
          <Input.Search allowClear value={keyword} onChange={event => setKeyword(event.target.value)}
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
          <Button icon={<ReloadOutlined />} loading={loading} onClick={fetchApprovals}>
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
          columns={columns}
          dataSource={visibleApprovals}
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
        onCancel={() => setDetail(null)}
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
