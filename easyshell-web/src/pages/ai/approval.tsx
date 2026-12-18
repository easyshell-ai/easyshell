import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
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
import { getPendingApprovals, approveExecution, rejectExecution } from '../../api/ai';
import { isCollectorApproval } from '../../api/aiOps';
import { getTaskDetail } from '../../api/task';
import { getMe } from '../../api/auth';
import type { Task, TaskDetail } from '../../types';
import type { ColumnsType } from 'antd/es/table';
import { riskLevelMap, approvalStatusMap } from '../../utils/status';
import { formatTime } from '../../utils/format';
import { useMediaQuery } from '../../hooks/useResponsive';
import '../../styles/ops-table.css';
import './approval.css';

const { Title } = Typography;
const submitterId = (detail: TaskDetail | undefined, task: Task | undefined) => detail?.confirmation?.submittedBy ?? (task?.createdBy == null ? undefined : Number(task.createdBy));
const canApprove = (detail: TaskDetail | undefined) => detail?.confirmation?.confirmable === true && detail.task.riskLevel !== 'BANNED';

function matchesPendingTask(detail: TaskDetail | undefined, taskId: string) {
  return detail?.task?.id === taskId && detail.task.approvalStatus === 'pending'
    && detail.confirmation?.status === 'pending' && !detail.confirmation.dispatchedTaskId
    && detail.confirmation.submittedBy != null;
}

type TaskScope = { id: string; clear: () => void };

interface ApprovalProps {
  embedded?: boolean;
  active?: boolean;
  scope?: TaskScope;
  onListLoaded?: (allTasks?: Task[]) => void;
}

const AiApproval: React.FC<ApprovalProps> = ({ embedded = false, active = true, scope, onListLoaded }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const compact = useMediaQuery('(max-width: 1199px)');
  const scopedTaskId = scope?.id;
  const [loading, setLoading] = useState(scopedTaskId !== undefined);
  const [loadError, setLoadError] = useState(false);
  const [statusFilter, setStatusFilter] = useState<'all' | 'pending' | 'approved' | 'rejected' | 'expired'>('all');
  const [keyword, setKeyword] = useState('');
  const [riskFilter, setRiskFilter] = useState<string | undefined>();
  const [tasks, setTasks] = useState<Task[]>([]);
  const [details, setDetails] = useState<Record<string, TaskDetail>>({});
  const detailsRef = useRef<Record<string, TaskDetail>>({});
  const [accountId, setAccountId] = useState<number>();
  useEffect(() => { let active = true; getMe().then((res) => { if (active && res.code === 200) setAccountId(res.data.id); }).catch(() => {}); return () => { active = false; }; }, []);
  const generation = useRef(0);
  const [scriptModal, setScriptModal] = useState<{ visible: boolean; content: string; name: string; confirmation?: TaskDetail['confirmation'] }>({
    visible: false,
    content: '',
    name: '',
  });

  const fetchTasks = useCallback(() => {
    const current = ++generation.current;
    setLoading(true);
    setLoadError(false);
    // History is capped at 100 rows. The pending list includes older outstanding requests.
    getPendingApprovals(scopedTaskId === undefined ? statusFilter : 'pending')
      .then(async (res) => {
        if (current !== generation.current) return;
        if (res.code !== 200 || !Array.isArray(res.data)) {
          if (scopedTaskId !== undefined) setTasks([]);
          setLoadError(true);
          return;
        }
        if (scopedTaskId !== undefined) {
          const match = scopedTaskId && res.data.find(task => task.id === scopedTaskId && task.approvalStatus === 'pending');
          const detail = match ? await getTaskDetail(match.id) : undefined;
          if (current !== generation.current) return;
          if (detail?.code !== 200 || !matchesPendingTask(detail.data, scopedTaskId)) {
            setTasks([]);
            setDetails({});
            return;
          }
          setDetails({ [scopedTaskId]: detail.data });
          setTasks([detail.data.task]);
          return;
        }
        setTasks(res.data);
        onListLoaded?.(statusFilter === 'all' ? res.data : undefined);
        // Only actionable rows need the expensive per-task detail. History rows are
        // intentionally rendered from the list projection (the N+1 detail fan-out
        // was the main cause of the slow confirmations page).
        const actionable = res.data.filter(task => task.approvalStatus === 'pending');
        const missing = actionable.filter(task => !detailsRef.current[task.id]);
        const fetched = await Promise.all(missing.map(async (task) => {
          try {
            const detail = await getTaskDetail(task.id);
            return [task.id, detail.code === 200 ? detail.data : null] as const;
          } catch {
            return [task.id, null] as const;
          }
        }));
        if (current !== generation.current) return;
        const nextDetails = { ...detailsRef.current };
        for (const [id, detail] of fetched) {
          if (detail) nextDetails[id] = detail;
          else delete nextDetails[id];
        }
        for (const id of Object.keys(nextDetails)) {
          if (!actionable.some(task => task.id === id)) delete nextDetails[id];
        }
        detailsRef.current = nextDetails;
        setDetails(nextDetails);
      })
      .catch(() => { if (current === generation.current) { setTasks([]); setLoadError(true); message.error(t('approval.fetchError')); } })
      .finally(() => { if (current === generation.current) setLoading(false); });
  }, [scopedTaskId, statusFilter, onListLoaded]);

  useEffect(() => {
    if (!active) return;
    fetchTasks();
    const interval = setInterval(() => {
      if (document.visibilityState !== 'hidden') fetchTasks();
    }, 15000);
    return () => {
      ++generation.current;
      clearInterval(interval);
      detailsRef.current = {};
    };
  }, [active, fetchTasks]);

  const handleApprove = async (taskId: string) => {
    try {
      const detail = await getTaskDetail(taskId);
      if (detail.code !== 200 || !canApprove(detail.data)
        || (scopedTaskId !== undefined && !matchesPendingTask(detail.data, scopedTaskId))
        || accountId === undefined || accountId !== submitterId(detail.data, detail.data.task)) {
        message.warning(t('task.confirmation.unavailable'));
        fetchTasks();
        return;
      }
      const res = await approveExecution(taskId);
      if (res.code === 200) {
        message.success(t(isCollectorApproval(detail.data.task) ? 'approval.filter.approved' : 'approval.approveSuccess'));
        fetchTasks();
      } else {
        message.error(res.message || t('approval.approveError'));
      }
    } catch {
      message.error(t('approval.approveError'));
    }
  };

  const handleReject = async (taskId: string) => {
    if (accountId === undefined || accountId !== submitterId(details[taskId], tasks.find((task) => task.id === taskId))) return;
    try {
      const res = await rejectExecution(taskId);
      if (res.code === 200) {
        message.success(t('approval.rejectSuccess'));
        fetchTasks();
      } else {
        message.error(res.message || t('approval.rejectError'));
      }
    } catch {
      message.error(t('approval.rejectError'));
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
  const submittedBy = (record: Task) => `#${details[record.id]?.confirmation?.submittedBy ?? record.createdBy ?? '—'}`;
  const preview = (record: Task) => setScriptModal({
    visible: true, name: record.name, confirmation: details[record.id]?.confirmation,
    content: record.scriptContent || details[record.id]?.confirmation?.scriptPreview || '',
  });
  const actions = (record: Task) => {
    if (record.approvalStatus !== 'pending') {
      return record.scriptContent ? (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => preview(record)}>
          {t('common.view')}
        </Button>
      ) : null;
    }
    const confirmable = canApprove(details[record.id]);
    const isSubmitter = accountId !== undefined && accountId === submitterId(details[record.id], record);
    const collector = isCollectorApproval(record);
    return (
      <Space wrap className="approval-actions">
        <Button type="link" size="small" onClick={() => preview(record)}>{t('common.detail')}</Button>
        <Popconfirm
          title={t(collector ? 'aiOps.planView.approveCollector' : 'approval.confirmApprove')}
          description={t(collector ? 'aiOps.planView.collectorApprovalScope' : 'approval.confirmApproveDesc')}
          onConfirm={() => handleApprove(record.id)}
          okText={t('common.confirm')}
          cancelText={t('common.cancel')}
        >
          <Button type="primary" size="small" disabled={!confirmable || !isSubmitter} title={!isSubmitter ? t('approval.submitterOnly') : !confirmable ? t('task.confirmation.unavailable') : undefined} icon={<CheckCircleOutlined />}>
            {t(collector ? 'aiOps.planView.approveCollector' : 'approval.approve')}
          </Button>
        </Popconfirm>
        <Popconfirm
          title={t('approval.confirmReject')}
          description={t('approval.confirmRejectDesc')}
          onConfirm={() => handleReject(record.id)}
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

  const columns: ColumnsType<Task> = compact ? [{
    key: 'summary',
    render: (_, record) => (
      <article className="approval-summary">
        <strong>{record.name}</strong>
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
      ellipsis: true,
      width: '18%',
    },
    {
      title: t('approval.submittedBy'),
      key: 'submittedBy',
      width: '9%',
      render: (_, record) => submittedBy(record),
    },
    {
      title: t('approval.col.scriptContent'),
      dataIndex: 'scriptContent',
      key: 'scriptContent',
      ellipsis: true,
      width: '18%',
      render: (text: string) => <code>{text || '—'}</code>,
    },
    {
      title: t('approval.col.riskLevel'),
      dataIndex: 'riskLevel',
      key: 'riskLevel',
      width: '9%',
      render: riskTag,
    },
    {
      title: t('approval.col.approvalStatus'),
      dataIndex: 'approvalStatus',
      key: 'approvalStatus',
      width: '11%',
      render: statusTag,
    },
    {
      title: t('common.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: '14%',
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
          <Button icon={<ReloadOutlined />} onClick={fetchTasks} loading={loading}>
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
          action={<Button size="small" onClick={fetchTasks}>{t('common.retry')}</Button>}
        />
      )}

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table
          className="ops-table"
          dataSource={visibleTasks}
          columns={columns}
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
};

export default AiApproval;
