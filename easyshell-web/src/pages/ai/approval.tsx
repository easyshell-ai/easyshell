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
import '../../styles/ops-table.css';

const { Title } = Typography;
const submitterId = (detail: TaskDetail | undefined, task: Task | undefined) => detail?.confirmation?.submittedBy ?? (task?.createdBy == null ? undefined : Number(task.createdBy));

const AiApproval: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [statusFilter, setStatusFilter] = useState<'all' | 'pending' | 'approved' | 'rejected' | 'expired'>('all');
  const [keyword, setKeyword] = useState('');
  const [riskFilter, setRiskFilter] = useState<string | undefined>();
  const [tasks, setTasks] = useState<Task[]>([]);
  const [confirmable, setConfirmable] = useState<Record<string, boolean>>({});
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
    getPendingApprovals(statusFilter)
      .then(async (res) => {
        if (current !== generation.current) return;
        if (res.code !== 200 || !res.data) {
          setLoadError(true);
          return;
        }
        setTasks(res.data);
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
        setConfirmable(Object.fromEntries(actionable.map(task => {
          const detail = nextDetails[task.id];
          return [task.id, detail?.task.riskLevel !== 'BANNED' && detail?.confirmation?.confirmable === true];
        })));
      })
      .catch(() => { if (current === generation.current) { setTasks([]); setLoadError(true); message.error(t('approval.fetchError')); } })
      .finally(() => { if (current === generation.current) setLoading(false); });
  }, [statusFilter]);

  useEffect(() => {
    fetchTasks();
    const interval = setInterval(() => {
      if (document.visibilityState !== 'hidden') fetchTasks();
    }, 15000);
    return () => {
      ++generation.current;
      clearInterval(interval);
      detailsRef.current = {};
    };
  }, [fetchTasks]);

  const handleApprove = async (taskId: string) => {
    try {
      const detail = await getTaskDetail(taskId);
      if (detail.code !== 200 || !detail.data?.confirmation?.confirmable || detail.data.task.riskLevel === 'BANNED' || accountId === undefined || accountId !== submitterId(detail.data, detail.data.task)) {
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

  const columns: ColumnsType<Task> = [
    {
      title: t('approval.col.taskName'),
      dataIndex: 'name',
      key: 'name',
      ellipsis: true,
      width: 220,
    },
    {
      title: t('approval.submittedBy'),
      key: 'submittedBy',
      width: 110,
      render: (_: unknown, record: Task) => {
        const confirmation = details[record.id]?.confirmation;
        return confirmation?.submittedBy ? `#${confirmation.submittedBy}` : `#${record.createdBy ?? '—'}`;
      },
    },
    {
      title: t('approval.col.scriptContent'),
      dataIndex: 'scriptContent',
      key: 'scriptContent',
      ellipsis: true,
      width: 260,
      render: (text: string, record: Task) => (
        <Space>
          <code style={{ fontSize: 12 }}>{text?.length > 60 ? text.substring(0, 60) + '...' : text}</code>
          {text && text.length > 0 && (
            <Button
              type="link"
              size="small"
              icon={<EyeOutlined />}
              onClick={() => setScriptModal({ visible: true, content: text, name: record.name, confirmation: details[record.id]?.confirmation })}
            >
              {t('common.view')}
            </Button>
          )}
        </Space>
      ),
    },
    {
      title: t('approval.col.riskLevel'),
      dataIndex: 'riskLevel',
      key: 'riskLevel',
      width: 100,
      render: (level: string) =>
        level ? (
          <Tag className="ops-chip" color={riskLevelMap[level]?.color || 'default'}>
            {t(riskLevelMap[level]?.text || level)}
          </Tag>
        ) : (
          <Tag className="ops-chip">{t('common.unknown')}</Tag>
        ),
    },
    {
      title: t('approval.col.approvalStatus'),
      dataIndex: 'approvalStatus',
      key: 'approvalStatus',
      width: 128,
      render: (status: string) =>
        status ? (
          <Tag className="ops-chip" color={approvalStatusMap[status]?.color || 'default'}>
            {t(approvalStatusMap[status]?.text || status)}
          </Tag>
        ) : (
          <Tag className="ops-chip">-</Tag>
        ),
    },
    {
      title: t('common.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 180,
      render: (text: string) => text ? formatTime(text) : '-',
    },
    {
      title: t('common.actions'),
      key: 'action',
      width: 200,
      render: (_: unknown, record: Task) => {
        if (record.approvalStatus !== 'pending') {
          return <Tag className="ops-chip">{t(approvalStatusMap[record.approvalStatus || '']?.text || 'approval.processed')}</Tag>;
        }
        return (
          <Space>
            <Button type="link" size="small" onClick={() => setScriptModal({ visible: true, content: record.scriptContent || details[record.id]?.confirmation?.scriptPreview || '', name: record.name, confirmation: details[record.id]?.confirmation })}>
              {t('common.detail')}
            </Button>
            <Popconfirm
              title={t(isCollectorApproval(record) ? 'aiOps.planView.approveCollector' : 'approval.confirmApprove')}
              description={t(isCollectorApproval(record) ? 'aiOps.planView.collectorApprovalScope' : 'approval.confirmApproveDesc')}
              onConfirm={() => handleApprove(record.id)}
              okText={t('common.confirm')}
              cancelText={t('common.cancel')}
            >
              <Button type="primary" size="small" disabled={confirmable[record.id] !== true || accountId === undefined || accountId !== submitterId(details[record.id], record)} title={accountId !== submitterId(details[record.id], record) ? t('approval.submitterOnly') : confirmable[record.id] !== true ? t('task.confirmation.unavailable') : undefined} icon={<CheckCircleOutlined />}>
                {t(isCollectorApproval(record) ? 'aiOps.planView.approveCollector' : 'approval.approve')}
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
              <Button danger size="small" disabled={accountId === undefined || accountId !== submitterId(details[record.id], record)} title={t('approval.submitterOnly')} icon={<CloseCircleOutlined />}>
                {t('approval.reject')}
              </Button>
            </Popconfirm>
          </Space>
        );
      },
    },
  ];

  return (
    <div>
      <div className="ops-toolbar" style={embedded ? { justifyContent: 'flex-end' } : undefined}>
        {!embedded && <Title level={4} style={{ margin: 0, color: token.colorText }}>
          {t('approval.title')}
          {!loading && <span className="ops-count" style={{ marginInlineStart: 8 }}>{tasks.length}</span>}
        </Title>}
        <Space className="ops-toolbar-filters" wrap>
          <Input.Search allowClear prefix={<SearchOutlined />} value={keyword} onChange={event => setKeyword(event.target.value)}
            placeholder={t('approval.searchPlaceholder')} aria-label={t('approval.searchPlaceholder')}
            style={{ width: 210 }} />
          <Select size="small" value={statusFilter} style={{ width: 130 }}
            onChange={value => setStatusFilter(value)}
            options={[
              { value: 'all', label: t('approval.filter.all') },
              { value: 'pending', label: t('approval.filter.pending') },
              { value: 'approved', label: t('approval.filter.approved') },
              { value: 'rejected', label: t('approval.filter.rejected') },
              { value: 'expired', label: t('approval.filter.expired') },
            ]} />
          <Select allowClear size="small" value={riskFilter} placeholder={t('approval.riskFilter')} style={{ width: 120 }}
            onChange={setRiskFilter}
            options={['HIGH', 'MEDIUM', 'LOW', 'BANNED'].map(value => ({ value, label: t(`status.risk.${value.toLowerCase()}`) }))} />
          <Button icon={<ReloadOutlined />} onClick={fetchTasks} loading={loading}>
            {t('common.refresh')}
          </Button>
        </Space>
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
          sticky
          scroll={{ x: 1100 }}
          pagination={{
            pageSize: 20,
            showSizeChanger: true,
            showTotal: (total) => t('common.totalItems', { count: total }),
          }}
          locale={{ emptyText: t('approval.noPending') }}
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
