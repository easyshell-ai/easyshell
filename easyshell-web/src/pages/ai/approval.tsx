import { useState, useLayoutEffect, useCallback, useMemo, useRef } from 'react';
import { useListTools } from '../../components/common/useListTools';
import {
  Table,
  Card,
  Tag,
  Button,
  Typography,
  Space,
  Popconfirm,
  message,
  Modal,
  theme,
  Alert,
  Select,
  Input,
} from 'antd';
import {
  ReloadOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  EyeOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getPendingApprovals, approveExecution, rejectExecution, type ApprovalTask } from '../../api/ai';
import { isCollectorApproval } from '../../api/aiOps';
import { collectorReview } from './collectorReview';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { getTaskDetail } from '../../api/task';
import { getSessionEpoch } from '../../api/request';
import { useVerifiedSession, type VerifiedSession } from '../../contexts/verifiedSession';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../hooks/chatRead';
import type { TaskDetail } from '../../types';
import type { ColumnsType } from 'antd/es/table';
import { riskLevelMap, approvalStatusMap } from '../../utils/status';
import { formatTime } from '../../utils/format';
import { useMediaQuery } from '../../hooks/useResponsive';
import '../../styles/ops-table.css';
import './approval.css';

const { Title } = Typography;
function canApprove(row: ApprovalTask, actor: number) {
  if (row.confirmation?.confirmable !== true || row.riskLevel === 'BANNED') return false;
  if (isCollectorApproval(row) || isCollectorApproval(row.confirmation) || row.confirmation.collector != null) {
    return !!collectorReview(row, row.confirmation, actor);
  }
  return true;
}

function sameReview(task: ApprovalTask, latest: ApprovalTask, actor: number) {
  if (!canApprove(task, actor) || !canApprove(latest, actor) || task.source !== latest.source) return false;
  if (!isCollectorApproval(task)) return true;
  const before = collectorReview(task, task.confirmation, actor);
  const after = collectorReview(latest, latest.confirmation, actor);
  return !!before && !!after && before.ruleName === after.ruleName && before.intervalSeconds === after.intervalSeconds
    && before.timeoutSeconds === after.timeoutSeconds && before.scriptPreview === after.scriptPreview
    && before.targets.length === after.targets.length && before.targets.every((target, index) =>
      target.agentId === after.targets[index].agentId && target.generation === after.targets[index].generation);
}

function pendingReview(row: ApprovalTask) {
  return row.approvalStatus === 'pending' && row.confirmation?.status === 'pending'
    && !!row.confirmation.id && !row.confirmation.dispatchedTaskId && row.confirmation.submittedBy != null;
}

async function reviewTask(taskId: string, signal: AbortSignal): Promise<ApprovalTask | null> {
  if (!taskId) return null;
  const { code, data } = await getTaskDetail(taskId, signal);
  if (code !== 200 || data?.task?.id !== taskId) return null;
  const { id, name, createdAt, source, riskLevel, approvalStatus } = data.task;
  const row = { id, name, createdAt, source, riskLevel, approvalStatus, confirmation: data.confirmation,
    scriptContent: data.confirmation?.scriptPreview };
  return pendingReview(row) ? row : null;
}

type TaskScope = { id: string; clear: () => void };

interface ApprovalProps {
  embedded?: boolean;
  active?: boolean;
  scope?: TaskScope;
  onListLoaded?: (allTasks?: ApprovalTask[]) => void;
}

export default function AiApproval(props: ApprovalProps) {
  const session = useVerifiedSession();
  if (!session || props.active === false) return null;
  return <ApprovalInbox key={JSON.stringify([session.epoch, session.userId, props.scope?.id])} {...props} session={session} />;
}

function ApprovalInbox({ embedded = false, scope, onListLoaded, session }: ApprovalProps & { session: VerifiedSession }) {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const compact = useMediaQuery('(max-width: 1279px)');
  const scopedTaskId = scope?.id;
  const [loading, setLoading] = useState(scopedTaskId !== undefined);
  const [loadError, setLoadError] = useState(false);
  const [statusFilter, setStatusFilter] = useState<'all' | 'pending' | 'approved' | 'rejected' | 'expired'>('all');
  const [keyword, setKeyword] = useState('');
  const [riskFilter, setRiskFilter] = useState<string | undefined>();
  const [tasks, setTasks] = useState<ApprovalTask[]>([]);
  const { epoch, userId: accountId } = session;
  const view = useMemo(() => ({ epoch, statusFilter, scopedTaskId }), [epoch, statusFilter, scopedTaskId]);
  const read = useChatRead(view);
  const owner = useRef<AbortController | null>(null);
  const decisions = useRef(new Set<string>());
  useLayoutEffect(() => {
    const request = new AbortController();
    owner.current = request;
    return () => {
      request.abort();
      owner.current = null;
    };
  }, [view]);
  const [scriptModal, setScriptModal] = useState<{ visible: boolean; content: string; name: string;
    intervalSeconds?: number; confirmation?: TaskDetail['confirmation'] }>({
    visible: false,
    content: '',
    name: '',
  });

  const fetchTasks = useCallback((reason: ChatReadReason) => read(async current => {
    const signal = owner.current?.signal;
    if (!signal || signal.aborted) return;
    setLoading(true);
    setLoadError(false);
    try {
      if (scopedTaskId !== undefined) {
        const row = await reviewTask(scopedTaskId, signal);
        if (current()) setTasks(row ? [row] : []);
        return;
      }
      const res = await getPendingApprovals(statusFilter, signal);
      if (!current()) return;
      if (res.code !== 200 || !Array.isArray(res.data)) {
        setTasks([]);
        setLoadError(true);
        return;
      }
      setTasks(res.data);
      onListLoaded?.(statusFilter === 'all' ? res.data : undefined);
    } catch {
      if (current()) { setTasks([]); setLoadError(true); }
    } finally {
      if (current()) setLoading(false);
    }
  }, reason), [read, scopedTaskId, statusFilter, onListLoaded]);
  useVisibleChatPoll(fetchTasks, 15000);
  const refresh = () => fetchTasks('invalidate');

  const decide = async (task: ApprovalTask, approve: boolean) => {
    const { id: taskId, confirmation: expected } = task;
    const signal = owner.current?.signal;
    if (!signal || !pendingReview(task) || expected?.submittedBy !== accountId || decisions.current.has(taskId)) return;
    const current = () => !signal.aborted && getSessionEpoch() === epoch;
    if (!current() || document.hidden) return;
    decisions.current.add(taskId);
    const failure = approve ? 'approval.approveError' : 'approval.rejectError';
    try {
      const latest = await reviewTask(taskId, signal);
      if (!current() || document.hidden) return;
      if (!latest || latest.confirmation?.id !== expected.id || latest.confirmation.submittedBy !== accountId
        || (approve && !sameReview(task, latest, accountId))) {
        message.warning(t('task.confirmation.unavailable'));
        return;
      }
      const res = await (approve ? approveExecution(taskId) : rejectExecution(taskId));
      if (!current()) return;
      if (res.code === 200) {
        message.success(t(!approve ? 'approval.rejectSuccess'
          : isCollectorApproval(latest) ? 'approval.filter.approved' : 'approval.approveSuccess'));
      } else {
        message.error(t(failure));
      }
    } catch {
      if (current()) message.error(t(failure));
    } finally {
      if (current()) await refresh();
      decisions.current.delete(taskId);
    }
  };

  const visibleTasks = useMemo(() => {
    const term = keyword.trim().toLowerCase();
    return tasks.filter(task => {
      if (riskFilter && task.riskLevel !== riskFilter) return false;
      if (!term) return true;
      return [task.id, task.name, task.scriptContent].some(value => value?.toLowerCase().includes(term));
    });
  }, [keyword, riskFilter, tasks]);

  const riskTag = (level?: string | null) => (
    <Tag className="ops-chip" color={level ? riskLevelMap[level]?.color : undefined}>
      {level ? t(riskLevelMap[level]?.text || level) : t('common.unknown')}
    </Tag>
  );
  const statusTag = (status?: string | null) => (
    <Tag className="ops-chip" color={status ? approvalStatusMap[status]?.color : undefined}>
      {status ? t(approvalStatusMap[status]?.text || status) : '—'}
    </Tag>
  );
  const submittedBy = (record: ApprovalTask) => `#${record.confirmation?.submittedBy ?? record.createdBy ?? '—'}`;
  const reviewName = (record: ApprovalTask) => {
    if (record.approvalStatus !== 'pending' || !isCollectorApproval(record)) return record.name;
    const review = collectorReview(record, record.confirmation, accountId);
    return review ? maskChatSecrets(review.ruleName) : t('task.confirmation.unavailable');
  };
  const preview = (record: ApprovalTask) => setScriptModal({
    visible: true, name: reviewName(record), confirmation: record.confirmation,
    intervalSeconds: collectorReview(record, record.confirmation, accountId)?.intervalSeconds,
    content: record.confirmation?.scriptPreview ?? record.scriptContent ?? '',
  });
  const actions = (record: ApprovalTask) => {
    if (record.approvalStatus !== 'pending') {
      return record.scriptContent ? (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => preview(record)}>
          {t('common.view')}
        </Button>
      ) : null;
    }
    const confirmable = canApprove(record, accountId);
    const isSubmitter = pendingReview(record) && record.confirmation?.submittedBy === accountId;
    const collector = isCollectorApproval(record);
    const review = collector ? collectorReview(record, record.confirmation, accountId) : null;
    return (
      <Space wrap className="approval-actions">
        <Button type="link" size="small" onClick={() => preview(record)}>{t('common.detail')}</Button>
        <Popconfirm
          classNames={{ root: 'approval-confirm' }}
          title={t(collector ? 'aiOps.planView.approveCollector' : 'approval.confirmApprove')}
          description={review ? <Space direction="vertical">
            <strong>{maskChatSecrets(review.ruleName)}</strong>
            <span>{t('aiOps.planView.frequency', { seconds: review.intervalSeconds })}</span>
            <span style={{ overflowWrap: 'anywhere', maxHeight: 140, overflowY: 'auto', display: 'block' }}>
              {review.targets.map(target => `${maskChatSecrets(target.agentId)} ${t('approval.targetGeneration', { generation: target.generation })}`).join(', ')}
            </span>
            <span>{t('aiOps.planView.collectorApprovalScope')}</span>
          </Space> : t(collector ? 'task.confirmation.unavailable' : 'approval.confirmApproveDesc')}
          disabled={!confirmable || !isSubmitter}
          onConfirm={() => decide(record, true)}
          okText={t('common.confirm')}
          cancelText={t('common.cancel')}
        >
          <Button type="primary" size="small" disabled={!confirmable || !isSubmitter} title={!isSubmitter ? t('approval.submitterOnly') : !confirmable ? t('task.confirmation.unavailable') : undefined} icon={<CheckCircleOutlined />}>
            {t(collector ? 'aiOps.planView.approveCollector' : 'approval.approve')}
          </Button>
        </Popconfirm>
        <Popconfirm
          classNames={{ root: 'approval-confirm' }}
          title={t('approval.confirmReject')}
          description={t('approval.confirmRejectDesc')}
          onConfirm={() => decide(record, false)}
          okText={t('common.confirm')}
          cancelText={t('common.cancel')}
          okButtonProps={{ danger: true }}
        >
          <Button danger size="small" disabled={!isSubmitter} title={!isSubmitter ? t('approval.submitterOnly') : undefined} icon={<CloseCircleOutlined />}>
            {t('approval.reject')}
          </Button>
        </Popconfirm>
      </Space>
    );
  };

  const tools = useListTools(visibleTasks, [
    { key: 'name', label: t('approval.col.taskName'), value: reviewName },
    { key: 'submittedBy', label: t('approval.submittedBy'), value: submittedBy },
    { key: 'scriptContent', label: t('approval.col.scriptContent'), value: row => row.scriptContent },
    { key: 'riskLevel', label: t('approval.col.riskLevel'), value: row => row.riskLevel && t(riskLevelMap[row.riskLevel]?.text ?? 'common.unknown') },
    { key: 'approvalStatus', label: t('approval.col.approvalStatus'), value: row => row.approvalStatus && t(approvalStatusMap[row.approvalStatus]?.text ?? 'common.unknown') },
    { key: 'createdAt', label: t('common.createdAt'), value: row => row.createdAt, date: true },
  ]);
  const columns: ColumnsType<ApprovalTask> = compact ? [{
    key: 'summary',
    render: (_, record) => (
      <article className="approval-summary">
        <strong>{reviewName(record)}</strong>
        <Space wrap>{statusTag(record.approvalStatus)}{riskTag(record.riskLevel)}</Space>
        <div className="approval-meta">
          <span>{t('approval.submittedBy')}: {submittedBy(record)}</span>
          {record.createdAt && <span>{formatTime(record.createdAt)}</span>}
        </div>
        {record.scriptContent && <code>{record.scriptContent}</code>}
        {actions(record)}
      </article>
    ),
  }] : [
    {
      title: t('approval.col.taskName'),
      dataIndex: 'name',
      key: 'name',
      render: (_, record) => reviewName(record),
      ellipsis: true,
      width: '15%',
    },
    {
      title: t('approval.submittedBy'),
      key: 'submittedBy',
      width: 128,
      render: (_, record) => submittedBy(record),
    },
    {
      title: t('approval.col.scriptContent'),
      dataIndex: 'scriptContent',
      key: 'scriptContent',
      ellipsis: true,
      width: '16%',
      render: (text: string) => <code>{text || '—'}</code>,
    },
    {
      title: t('approval.col.riskLevel'),
      dataIndex: 'riskLevel',
      key: 'riskLevel',
      width: 116,
      render: riskTag,
    },
    {
      title: t('approval.col.approvalStatus'),
      dataIndex: 'approvalStatus',
      key: 'approvalStatus',
      width: 116,
      render: statusTag,
    },
    {
      title: t('common.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 156,
      render: (text: string) => text ? formatTime(text) : '-',
    },
    {
      title: t('common.actions'),
      key: 'action',
      render: (_, record) => actions(record),
    },
  ];

  return (
    <div className="approval-tasks">
      <div className="ops-toolbar" style={embedded ? { justifyContent: 'flex-end' } : undefined}>
        {!embedded && <Title level={4} style={{ margin: 0, color: token.colorText }}>
          {t('approval.title')}
          {!loading && <span className="ops-count" style={{ marginInlineStart: 8 }}>{tasks.length}</span>}
        </Title>}
        <div className="ops-toolbar-filters approval-filters">
          {scope ? <>
            <Tag className="ops-chip">{t('hostDetail.taskId')}: {scope.id || '—'}</Tag>
            <Button onClick={scope.clear}>{t('common.reset')}</Button>
          </> : <>
            {tools.button}
            <Input.Search allowClear prefix={<SearchOutlined />} value={keyword} onChange={event => setKeyword(event.target.value)}
              placeholder={t('approval.searchPlaceholder')} aria-label={t('approval.searchPlaceholder')}
              className="approval-search" />
            <Select value={statusFilter} aria-label={t('approval.col.approvalStatus')}
              onChange={value => setStatusFilter(value)}
              options={[
                { value: 'all', label: t('approval.filter.all') },
                { value: 'pending', label: t('approval.filter.pending') },
                { value: 'approved', label: t('approval.filter.approved') },
                { value: 'rejected', label: t('approval.filter.rejected') },
                { value: 'expired', label: t('approval.filter.expired') },
              ]} />
            <Select allowClear value={riskFilter} aria-label={t('approval.riskFilter')} placeholder={t('approval.riskFilter')}
              onChange={setRiskFilter}
              options={['HIGH', 'MEDIUM', 'LOW', 'BANNED'].map(value => ({ value, label: t(`status.risk.${value.toLowerCase()}`) }))} />
          </>}
          <Button icon={<ReloadOutlined />} onClick={refresh} loading={loading}>
            {t('common.refresh')}
          </Button>
        </div>
      </div>

      {loadError && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={t('approval.fetchError')}
          action={<Button size="small" onClick={refresh}>{t('common.retry')}</Button>}
        />
      )}

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table
          className="ops-table"
          dataSource={scope ? visibleTasks : tools.rows}
          columns={scope ? columns : columns.map(column => ({ ...column, ...tools.column(String(column.key)) }))}
          rowKey="id"
          size="small"
          loading={loading && tasks.length === 0}
          tableLayout="fixed"
          showHeader={!compact}
          sticky={!compact}
          pagination={{
            pageSize: 20,
            simple: compact,
            showSizeChanger: !compact,
            showTotal: (total) => t('common.totalItems', { count: total }),
          }}
          locale={{ emptyText: scope && !loading && !loadError ? t('task.confirmation.unavailable') : t('approval.noPending') }}
        />
      </Card>

      <Modal
        title={`${t('approval.col.scriptContent')} - ${scriptModal.name}`}
        open={scriptModal.visible}
        onCancel={() => setScriptModal({ visible: false, content: '', name: '' })}
        footer={null}
        width={700}
      >
        {scriptModal.confirmation && <Space direction="vertical" style={{ marginBottom: 12 }}>
          {scriptModal.intervalSeconds != null &&
            <span>{t('aiOps.planView.frequency', { seconds: scriptModal.intervalSeconds })}</span>}
          <span>{t('approval.submittedBy')}: #{scriptModal.confirmation.submittedBy ?? '—'}</span>
          <span>{t('approval.expiresAt')}: {scriptModal.confirmation.expiresAt ? formatTime(scriptModal.confirmation.expiresAt) : '—'} · {t('approval.timeout')}: {scriptModal.confirmation.timeoutSeconds ?? '—'}s</span>
          <span>{scriptModal.confirmation.targets?.map(target => `${target.agentId} ${t('approval.targetGeneration', { generation: target.generation })}`).join(', ') || '—'}</span>
        </Space>}
        <pre
          style={{
            background: token.colorBgLayout,
            padding: 16,
            borderRadius: 8,
            maxHeight: 400,
            overflow: 'auto',
            fontFamily: 'monospace',
            fontSize: 13,
            whiteSpace: 'pre-wrap',
            wordBreak: 'break-all',
          }}
        >
          {scriptModal.content}
        </pre>
      </Modal>
    </div>
  );
}
