import { useEffect, useState, useCallback, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import {
  Table, Button, Tag, Space, Drawer, Card, Tabs, Input, Select, DatePicker,
  message, Divider, Descriptions, theme, Modal, Alert, Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlayCircleOutlined, EyeOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  getWorkflowPage, getWorkflowDetail, getWorkflowVersion, triggerWorkflowRun, getWorkflowRuns,
} from '../workflow/api';
import { runStatusMap } from '../workflow/status';
import { TriggerModal } from '../workflow/editor/modals';
import type { WorkflowDefinition, WorkflowSummary, WorkflowRunControlSummary } from '../workflow/types';
import { getTaskPage, getTaskDetail, getTaskStats, type TaskStats } from '../../api/task';
import { useReconnectingWebSocket } from '../../hooks/useReconnectingWebSocket';
import { usePoller } from '../../hooks/usePolling';
import { buildTaskLogWsUrl } from '../../utils/ws';
import { formatTaskLogLines } from '../../utils/taskLog';
import type { Task, TaskDetail, Job, PageResponse } from '../../types';
import { taskStatusMap, jobStatusMap } from '../../utils/status';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import TaskComposer from './TaskComposer';
import '../../styles/ops-table.css';

/**
 * Cap on the real-time log buffer: a long-running task can stream tens of thousands
 * of lines, and an unbounded array grows browser memory until the tab dies. Only the
 * tail is kept, which is also the only part the log pane ever shows.
 */
const MAX_TASK_LOG_LINES = 5000;
const TASK_PAGE_SIZE = 20;
const RUN_PAGE_SIZE = 20;
const { RangePicker } = DatePicker;

const emptyPage = <T,>(size: number, page: number): PageResponse<T> => ({
  content: [], totalElements: 0, totalPages: 0, size, number: page,
});

const TaskPage: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const taskIdFromUrl = searchParams.get('taskId');
  const [composerOpen, setComposerOpen] = useState(!taskIdFromUrl && searchParams.get('compose') === '1');
  const composeFromUrl = searchParams.get('compose') === '1';
  useEffect(() => {
    if (taskIdFromUrl) setComposerOpen(false);
    else if (composeFromUrl) setComposerOpen(true);
  }, [taskIdFromUrl, composeFromUrl]);
  const closeComposer = () => {
    setComposerOpen(false);
    setSearchParams(previous => { const next = new URLSearchParams(previous); next.delete('compose'); next.delete('scriptId'); return next; }, { replace: true });
  };
  const [workflowPickerOpen, setWorkflowPickerOpen] = useState(false);
  const [workflowLoading, setWorkflowLoading] = useState(false);
  const [workflowPage, setWorkflowPage] = useState({ content: [] as WorkflowSummary[], number: 0, totalElements: 0, size: 20 });
  const [triggerTarget, setTriggerTarget] = useState<{ id: number; name: string; versionId: number; version: number; definition: WorkflowDefinition } | null>(null);
  const [triggerLoading, setTriggerLoading] = useState(false);
  const workflowRequestRef = useRef(0);
  const detailRequestRef = useRef(0);
  const taskListRequestRef = useRef(0);
  const runListRequestRef = useRef(0);

  const [historyTab, setHistoryTab] = useState<'tasks' | 'runs'>('tasks');
  const [taskPage, setTaskPage] = useState<PageResponse<Task> | null>(null);
  const [taskPageIndex, setTaskPageIndex] = useState(0);
  const [taskReloadToken, setTaskReloadToken] = useState(0);
  const [taskLoading, setTaskLoading] = useState(true);
  const [taskListError, setTaskListError] = useState<'identity' | 'fetch' | null>(null);
  const [taskStats, setTaskStats] = useState<TaskStats | null>(null);
  const [keywordInput, setKeywordInput] = useState('');
  const [keyword, setKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<number | undefined>();
  const [sourceFilter, setSourceFilter] = useState<string | undefined>();
  const [riskFilter, setRiskFilter] = useState<string | undefined>();
  const [dateRange, setDateRange] = useState<[dayjs.Dayjs, dayjs.Dayjs] | null>(null);

  const [runPage, setRunPage] = useState<PageResponse<WorkflowRunControlSummary> | null>(null);
  const [runPageIndex, setRunPageIndex] = useState(0);
  const [runLoading, setRunLoading] = useState(true);
  const [runError, setRunError] = useState(false);

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [taskDetail, setTaskDetail] = useState<TaskDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [logs, setLogs] = useState<string[]>([]);
  const [wsTaskId, setWsTaskId] = useState<string | null>(null);
  const [hasRealLogs, setHasRealLogs] = useState(false);
  const logContainerRef = useRef<HTMLDivElement>(null);
  const wsStatus = useReconnectingWebSocket(
    (ticket) => buildTaskLogWsUrl(wsTaskId || '', ticket, window.location),
    {
      enabled: drawerOpen && !!wsTaskId,
      connectKey: wsTaskId,
      onMessage: (event) => {
        try {
          const data = JSON.parse(event.data);
          const lines = formatTaskLogLines(data.jobId, data.log);
          setHasRealLogs(true);
          setLogs((prev) => [...prev, ...lines].slice(-MAX_TASK_LOG_LINES));
        } catch {
          setHasRealLogs(true);
          setLogs((prev) => [...prev, event.data].slice(-MAX_TASK_LOG_LINES));
        }
      },
    },
  ).status;
  // 'reconnecting' is shown as disconnected until the next socket opens.
  const wsDisplayStatus = wsStatus === 'connected' ? 'connected' : wsStatus === 'idle' ? 'idle' : 'disconnected';

  const refreshTaskDetail = useCallback((taskId: string) => {
    const request = detailRequestRef.current;
    getTaskDetail(taskId).then((res) => {
      if (request !== detailRequestRef.current) return;
      if (res.code === 200 && res.data?.task?.id === taskId) {
        setTaskDetail(res.data);
      }
    }).catch(() => {});
  }, []);

  // A terminal task no longer changes; UNKNOWN (7) stays polled because it can still be
  // reconciled by the server. Logs keep streaming over the WebSocket in the meantime.
  const taskTerminal = !!taskDetail && taskDetail.task.status >= 2 && taskDetail.task.status !== 7;
  usePoller(() => {
    if (wsTaskId) refreshTaskDetail(wsTaskId);
  }, {
    interval: 5000,
    enabled: drawerOpen && !!wsTaskId && !taskTerminal,
  });

  const loadTaskPage = useCallback((page: number) => {
    const requestId = ++taskListRequestRef.current;
    setTaskLoading(true);
    setTaskListError(null);
    getTaskPage({
      page, size: TASK_PAGE_SIZE, status: statusFilter, q: keyword.trim() || undefined,
      source: sourceFilter, riskLevel: riskFilter,
      from: dateRange?.[0]?.format('YYYY-MM-DDTHH:mm:ss'),
      to: dateRange?.[1]?.add(1, 'second').format('YYYY-MM-DDTHH:mm:ss'),
    })
      .then((res) => {
        if (requestId !== taskListRequestRef.current) return;
        if (res.code === 200) setTaskPage(res.data ?? emptyPage<Task>(TASK_PAGE_SIZE, page));
        else setTaskListError(res.code === 503 ? 'identity' : 'fetch');
      })
      .catch((error: unknown) => {
        if (requestId !== taskListRequestRef.current) return;
        const code = (error as { response?: { data?: { code?: number } } })?.response?.data?.code;
        setTaskListError(code === 503 ? 'identity' : 'fetch');
      })
      .finally(() => { if (requestId === taskListRequestRef.current) setTaskLoading(false); });
  }, [dateRange, keyword, riskFilter, sourceFilter, statusFilter]);

  const loadTaskStats = useCallback(() => {
    getTaskStats()
      .then(res => { if (res.code === 200 && res.data) setTaskStats(res.data); })
      .catch(() => { /* stats are non-blocking */ });
  }, []);

  useEffect(() => { loadTaskStats(); }, [loadTaskStats, taskReloadToken]);

  const loadRunPage = useCallback((page: number) => {
    const requestId = ++runListRequestRef.current;
    setRunLoading(true);
    setRunError(false);
    getWorkflowRuns({ page, size: RUN_PAGE_SIZE })
      .then((res) => {
        if (requestId !== runListRequestRef.current) return;
        if (res.code === 200) setRunPage(res.data ?? emptyPage<WorkflowRunControlSummary>(RUN_PAGE_SIZE, page));
        else setRunError(true);
      })
      .catch(() => { if (requestId === runListRequestRef.current) setRunError(true); })
      .finally(() => { if (requestId === runListRequestRef.current) setRunLoading(false); });
  }, []);

  useEffect(() => { loadTaskPage(taskPageIndex); }, [loadTaskPage, taskPageIndex, taskReloadToken]);

  // Workflow history is loaded the first time its tab is opened, so mounting the
  // task centre never pays for two full list requests.
  useEffect(() => {
    if (historyTab === 'runs') loadRunPage(runPageIndex);
  }, [historyTab, loadRunPage, runPageIndex]);

  useEffect(() => {
    if (logContainerRef.current) {
      logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
    }
  }, [logs]);

  useEffect(() => {
    return () => {
      ++detailRequestRef.current;
      ++workflowRequestRef.current;
      ++taskListRequestRef.current;
      ++runListRequestRef.current;
    };
  }, []);

  const handleViewDetail = useCallback((taskId: string) => {
    const requestId = ++detailRequestRef.current;
    setDrawerOpen(true);
    setDetailLoading(true);
    setTaskDetail(null);
    setWsTaskId(null);
    setLogs([]);
    setHasRealLogs(false);
    getTaskDetail(taskId)
      .then((res) => {
        if (requestId !== detailRequestRef.current) return;
        if (res.code === 200 && res.data?.task?.id === taskId) {
          setTaskDetail(res.data);
          setWsTaskId(taskId);
        } else {
          message.error(res.code === 403 ? t('workflow.error.403') : t('task.detailLoadFailed'));
        }
      })
      .catch(() => { if (requestId === detailRequestRef.current) message.error(t('task.detailLoadFailed')); })
      .finally(() => { if (requestId === detailRequestRef.current) setDetailLoading(false); });
  }, [t]);

  useEffect(() => {
    if (taskIdFromUrl) handleViewDetail(taskIdFromUrl);
  }, [taskIdFromUrl, handleViewDetail]);

  const handleCloseDrawer = () => {
    ++detailRequestRef.current;
    setDrawerOpen(false);
    if (taskIdFromUrl) setSearchParams(previous => { const next = new URLSearchParams(previous); next.delete('taskId'); next.delete('compose'); next.delete('scriptId'); return next; }, { replace: true });
    setTaskDetail(null);
    setLogs([]);
    setHasRealLogs(false);
    setWsTaskId(null);
  };

  const loadWorkflows = async (page: number) => {
    const requestId = ++workflowRequestRef.current;
    setWorkflowLoading(true);
    setWorkflowPage((prev) => ({ ...prev, content: [] }));
    try {
      const res = await getWorkflowPage({ page, size: 20, status: 'published' });
      if (res.code !== 200 || !res.data) {
        if (requestId === workflowRequestRef.current) message.error(res.code === 403 ? t('workflow.error.403') : t('workflow.list.fetchFailed'));
        return;
      }
      if (requestId === workflowRequestRef.current) setWorkflowPage(res.data);
    } catch {
      if (requestId === workflowRequestRef.current) message.error(t('workflow.list.fetchFailed'));
    } finally {
      if (requestId === workflowRequestRef.current) setWorkflowLoading(false);
    }
  };

  const selectWorkflow = async (workflow: WorkflowSummary) => {
    const requestId = ++workflowRequestRef.current;
    setWorkflowLoading(true);
    try {
      const detail = await getWorkflowDetail(workflow.id);
      if (detail.code !== 200 || !detail.data?.workflow) {
        message.error(detail.code === 403 ? t('workflow.error.403') : t('workflow.list.fetchFailed'));
        return;
      }
      const versionId = detail.data.workflow.currentVersionId;
      if (detail.data.workflow.status !== 'published' || !versionId) {
        message.warning(t('workflow.trigger.notPublished'));
        return;
      }
      const version = await getWorkflowVersion(workflow.id, versionId);
      if (version.code !== 200 || version.data?.id !== versionId || !version.data.definition) {
        message.error(version.code === 403 ? t('workflow.error.403') : t('workflow.list.fetchFailed'));
        return;
      }
      if (requestId !== workflowRequestRef.current) return;
      setWorkflowPickerOpen(false);
      setTriggerTarget({ id: workflow.id, name: detail.data.workflow.name, versionId, version: version.data.version, definition: version.data.definition });
    } catch {
      if (requestId === workflowRequestRef.current) message.error(t('workflow.list.fetchFailed'));
    } finally {
      if (requestId === workflowRequestRef.current) setWorkflowLoading(false);
    }
  };

  const handleTriggerWorkflow = async (inputs: Record<string, unknown>, idempotencyKey: string) => {
    if (!triggerTarget || triggerLoading) return;
    setTriggerLoading(true);
    try {
      const res = await triggerWorkflowRun(triggerTarget.id, { input: inputs, idempotencyKey, versionId: triggerTarget.versionId });
      if (res.code === 200 && res.data?.id) {
        setTriggerTarget(null);
        message.success(t('workflow.trigger.success'));
        navigate(`/workflow/run/${res.data.id}`);
      } else if (res.code === 403) message.error(t('workflow.error.403'));
      else if (res.code === 409) message.warning(t('workflow.trigger.notPublished'));
      else if (res.code === 429) message.warning(t('workflow.trigger.concurrency'));
      else message.error(res.message || t('workflow.trigger.failed'));
    } catch { message.error(t('workflow.trigger.failed')); }
    finally { setTriggerLoading(false); }
  };

  const taskColumns: ColumnsType<Task> = [
    {
      title: t('task.col.name'), dataIndex: 'name', key: 'name', ellipsis: true,
      render: (name: string, record) => {
        const preview = (record.scriptPreview || (record.scriptContent || '').split('\n')[0] || '').slice(0, 80);
        return (
          <div className="ops-cell-primary">
            <span className="ops-cell-name" title={name}>{name}</span>
            <span className="ops-cell-sub" title={preview}>{preview || '—'}</span>
          </div>
        );
      },
    },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 110,
      render: (status: number) => {
        const s = taskStatusMap[status] || { color: 'warning', text: 'common.unknown' };
        return <Tag className="ops-chip" color={s.color}>{t(s.text)}</Tag>;
      },
    },
    {
      title: t('task.col.progress'), key: 'progress', width: 120,
      render: (_, record) => (
        <span className="ops-progress" title={t('task.successFailedTotal', { success: record.successCount, failed: record.failedCount, total: record.totalCount })}>
          <span className="ops-progress-ok">{record.successCount}</span>
          {record.failedCount > 0 && <span className="ops-progress-fail">/ {record.failedCount}</span>}
          <span className="ops-progress-total">/ {record.totalCount}</span>
        </span>
      ),
    },
    { title: t('task.col.createdBy'), dataIndex: 'createdBy', key: 'createdBy', width: 110, ellipsis: true, render: (value: string) => value || '—' },
    {
      title: t('task.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('task.col.actions'), key: 'action', width: 96, fixed: 'right',
      render: (_, record) => (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => handleViewDetail(record.id)}>
          {t('task.detail')}
        </Button>
      ),
    },
  ];

  const runColumns: ColumnsType<WorkflowRunControlSummary> = [
    {
      title: t('taskCenter.runId'), dataIndex: 'id', key: 'id', width: 190,
      render: (id: string, run) => (
        <div className="ops-cell-primary">
          <span className="ops-cell-name"><code>{id.slice(0, 8)}</code></span>
          <span className="ops-cell-sub">#{run.workflowId}</span>
        </div>
      ),
    },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 120,
      render: (status: string) => {
        const s = runStatusMap[status] || { color: 'default', text: 'workflow.nodeStatus.pending' };
        return <Tag className="ops-chip" color={s.color}>{t(s.text, { defaultValue: t('common.unknown') })}</Tag>;
      },
    },
    {
      title: t('workflow.list.col.version'), dataIndex: 'versionNo', key: 'versionNo', width: 90,
      render: (version: number | null) => version != null ? `v${version}` : '—',
    },
    {
      title: t('task.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('task.col.actions'), key: 'action', width: 96, fixed: 'right',
      render: (_, run) => (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => navigate(`/workflow/run/${run.id}`)}>
          {t('common.view')}
        </Button>
      ),
    },
  ];

  const jobColumns: ColumnsType<Job> = [
    { title: t('task.job.agentId'), dataIndex: 'agentId', key: 'agentId', width: 200, ellipsis: true },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 100,
      render: (status: number) => {
        const s = jobStatusMap[status] || { color: 'warning', text: 'common.unknown' };
        return <Tag className="ops-chip" color={s.color}>{t(s.text)}</Tag>;
      },
    },
    {
      title: t('task.job.exitCode'), dataIndex: 'exitCode', key: 'exitCode', width: 80,
      render: (val: number) => (val !== null && val !== undefined ? val : '-'),
    },
    {
      title: t('task.job.startedAt'), dataIndex: 'startedAt', key: 'startedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('task.job.finishedAt'), dataIndex: 'finishedAt', key: 'finishedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('taskCenter.shellPreview'), dataIndex: 'output', key: 'output',
      render: (value: string) => value ? <Typography.Text ellipsis style={{ maxWidth: 260, display: 'inline-block' }}>{value.split('\n').slice(0, 2).join(' · ')}</Typography.Text> : '—',
    },
  ];

  const resetTaskFilters = () => {
    setKeyword('');
    setStatusFilter(undefined);
    setSourceFilter(undefined);
    setRiskFilter(undefined);
    setDateRange(null);
    setTaskPageIndex(0);
    setTaskReloadToken(token => token + 1);
  };

  const refreshActive = () => {
    if (historyTab === 'tasks') loadTaskPage(taskPageIndex);
    else loadRunPage(runPageIndex);
  };

  return (
    <PageShell
      title={t('nav.task_center')}
      icon={<PlayCircleOutlined />}
      extra={<Space wrap>
        <Button type="primary" icon={<PlayCircleOutlined />} onClick={() => setComposerOpen(true)}>{t('task.composer.newTask')}</Button>
        <Button icon={<PlayCircleOutlined />} onClick={() => { setWorkflowPickerOpen(true); void loadWorkflows(0); }}>{t('task.runWorkflow')}</Button>
      </Space>}
    >
      <PageStats items={[
        { key: 'total', label: t('taskCenter.stats.total'), value: taskStats?.total ?? '—', icon: <PlayCircleOutlined />, hint: t('taskCenter.stats.totalHint') },
        { key: 'running', label: t('taskCenter.stats.running'), value: taskStats?.running ?? '—', tone: 'info', hint: t('taskCenter.stats.runningHint') },
        { key: 'success', label: t('taskCenter.stats.success'), value: taskStats?.success ?? '—', tone: 'success', hint: t('taskCenter.stats.successHint') },
        { key: 'failed', label: t('taskCenter.stats.failed'), value: taskStats?.failed ?? '—', tone: 'error', hint: t('taskCenter.stats.failedHint') },
        { key: 'approval', label: t('taskCenter.stats.pendingApproval'), value: taskStats?.pendingApproval ?? '—', tone: 'warning', hint: t('taskCenter.stats.pendingApprovalHint') },
      ]} />
      {composerOpen && !taskIdFromUrl && <TaskComposer scriptId={searchParams.get('scriptId')} onClose={closeComposer} onCreated={id => {
        closeComposer();
        setHistoryTab('tasks');
        setTaskPageIndex(0);
        setTaskReloadToken(token => token + 1);
        if (id) handleViewDetail(id);
      }} />}

      <Card
        className="ops-table-shell"
        size="small"
        title={<span>{t('taskCenter.allHistory')}</span>}
        extra={(
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={historyTab === 'tasks' ? taskLoading : runLoading}
            onClick={refreshActive}
          >
            {t('common.refreshList')}
          </Button>
        )}
      >
        <Tabs
          activeKey={historyTab}
          onChange={key => setHistoryTab(key as 'tasks' | 'runs')}
          items={[
            {
              key: 'tasks',
              label: <span>{t('taskCenter.tasks')}{taskPage && <span className="ops-count">{taskPage.totalElements}</span>}</span>,
              children: historyTab !== 'tasks' ? null : <>
                <div className="ops-toolbar task-filter-bar" role="search">
                  <div className="ops-toolbar-filters">
                    <Input.Search allowClear prefix={<SearchOutlined />} value={keywordInput}
                      placeholder={t('taskCenter.filters.keywordPlaceholder')}
                      aria-label={t('taskCenter.filters.keyword')}
                      style={{ width: 240 }}
                      onChange={event => { setKeywordInput(event.target.value); if (!event.target.value) { setKeyword(''); setTaskPageIndex(0); } }}
                      onSearch={value => { setKeyword(value.trim()); setTaskPageIndex(0); }} />
                    <Select allowClear value={statusFilter} placeholder={t('task.col.status')} style={{ width: 132 }}
                      aria-label={t('task.col.status')}
                      options={Object.keys(taskStatusMap).map(Number).map(status => ({ value: status, label: t(taskStatusMap[status].text) }))}
                      onChange={value => { setStatusFilter(value); setTaskPageIndex(0); }} />
                    <Select allowClear value={sourceFilter} placeholder={t('taskCenter.filters.source')} style={{ width: 132 }}
                      aria-label={t('taskCenter.filters.source')}
                      options={['ai', 'monitor', 'workflow', 'user'].map(value => ({ value, label: t(`taskCenter.source.${value}`) }))}
                      onChange={value => { setSourceFilter(value); setTaskPageIndex(0); }} />
                    <Select allowClear value={riskFilter} placeholder={t('taskCenter.filters.risk')} style={{ width: 122 }}
                      aria-label={t('taskCenter.filters.risk')}
                      options={['HIGH', 'MEDIUM', 'LOW', 'BANNED'].map(value => ({ value, label: t(`status.risk.${value.toLowerCase()}`) }))}
                      onChange={value => { setRiskFilter(value); setTaskPageIndex(0); }} />
                    <RangePicker showTime value={dateRange}
                      aria-label={t('taskCenter.filters.dateRange')}
                      onChange={value => { setDateRange(value as [dayjs.Dayjs, dayjs.Dayjs] | null); setTaskPageIndex(0); }} />
                    <Button onClick={resetTaskFilters}>{t('taskCenter.filters.reset')}</Button>
                  </div>
                </div>
                {taskListError ? (
                  <div style={{ padding: 16 }}>
                    <Alert
                      type="error"
                      showIcon
                      message={t('task.composer.listFailed')}
                      action={<Button size="small" onClick={() => loadTaskPage(taskPageIndex)}>{t('common.refresh')}</Button>}
                    />
                  </div>
                ) : (
                  <Table<Task>
                    className="ops-table"
                    columns={taskColumns}
                    dataSource={taskPage?.content ?? []}
                    rowKey="id"
                    size="small"
                    loading={taskLoading}
                    sticky
                    scroll={{ x: 820 }}
                    locale={{ emptyText: t('taskCenter.empty') }}
                    pagination={{
                      current: taskPageIndex + 1,
                      pageSize: TASK_PAGE_SIZE,
                      total: taskPage?.totalElements ?? 0,
                      showSizeChanger: false,
                      showTotal: total => t('common.totalItems', { count: total }),
                      onChange: page => setTaskPageIndex(page - 1),
                    }}
                  />
                )}
              </>,
            },
            {
              key: 'runs',
              label: <span>{t('taskCenter.workflowRuns')}{runPage && <span className="ops-count">{runPage.totalElements}</span>}</span>,
              children: historyTab !== 'runs' ? null : runError ? (
                <div style={{ padding: 16 }}>
                  <Alert
                    type="error"
                    showIcon
                    message={t('workflow.list.fetchFailed')}
                    action={<Button size="small" onClick={() => loadRunPage(runPageIndex)}>{t('common.refresh')}</Button>}
                  />
                </div>
              ) : (
                <Table<WorkflowRunControlSummary>
                  className="ops-table"
                  columns={runColumns}
                  dataSource={runPage?.content ?? []}
                  rowKey="id"
                  size="small"
                  loading={runLoading}
                  sticky
                  scroll={{ x: 700 }}
                  locale={{ emptyText: t('taskCenter.noRuns') }}
                  pagination={{
                    current: runPageIndex + 1,
                    pageSize: RUN_PAGE_SIZE,
                    total: runPage?.totalElements ?? 0,
                    showSizeChanger: false,
                    showTotal: total => t('common.totalItems', { count: total }),
                    onChange: page => setRunPageIndex(page - 1),
                  }}
                />
              ),
            },
          ]}
        />
      </Card>

      <Modal title={t('task.runWorkflow')} open={workflowPickerOpen} footer={null} onCancel={() => { ++workflowRequestRef.current; setWorkflowPickerOpen(false); setWorkflowLoading(false); }}>
        <Table<WorkflowSummary> rowKey="id" loading={workflowLoading} dataSource={workflowPage.content}
          columns={[
            { title: t('workflow.list.col.name'), dataIndex: 'name' },
            { title: t('workflow.list.col.version'), dataIndex: 'currentVersion', render: (version: number | null) => version != null ? `v${version}` : '-' },
            { title: t('common.actions'), render: (_, workflow) => <Button disabled={workflowLoading} onClick={() => void selectWorkflow(workflow)}>{t('workflow.trigger.action')}</Button> },
          ]}
          pagination={{ current: workflowPage.number + 1, pageSize: workflowPage.size, total: workflowPage.totalElements, showSizeChanger: false, onChange: (page) => void loadWorkflows(page - 1) }} />
      </Modal>
      {triggerTarget && <TriggerModal open definition={triggerTarget.definition} workflowName={triggerTarget.name} version={triggerTarget.version} loading={triggerLoading} onCancel={() => setTriggerTarget(null)} onSubmit={(inputs, key) => void handleTriggerWorkflow(inputs, key)} />}

      <Drawer
        title={
          <Space>
            <span>{t('task.taskDetail')}</span>
            {taskDetail && (
              <Button type="link" size="small" icon={<ReloadOutlined />}
                onClick={() => refreshTaskDetail(taskDetail.task.id)}>
                {t('task.refresh')}
              </Button>
            )}
          </Space>
        }
        placement="right"
        width={800}
        open={drawerOpen}
        onClose={handleCloseDrawer}
        destroyOnClose
      >
        {taskDetail && (
          <>
            <Descriptions bordered size="small" column={2}>
              <Descriptions.Item label={t('task.col.name')}>{taskDetail.task.name}</Descriptions.Item>
              <Descriptions.Item label={t('task.col.status')}>
                <Tag className="ops-chip" color={taskStatusMap[taskDetail.task.status]?.color}>
                  {t(taskStatusMap[taskDetail.task.status]?.text || 'common.unknown')}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('task.successFailedTotal')}>
                {t('task.successFailedTotal', { success: taskDetail.task.successCount, failed: taskDetail.task.failedCount, total: taskDetail.task.totalCount })}
              </Descriptions.Item>
              <Descriptions.Item label={t('task.col.createdAt')}>
                {taskDetail.task.createdAt ? dayjs(taskDetail.task.createdAt).format('YYYY-MM-DD HH:mm:ss') : '-'}
              </Descriptions.Item>
            </Descriptions>
            {taskDetail.task.status === 7 && <Alert type="warning" showIcon title={t('status.task.unknown')} description={t('task.unknownHint')} />}

            {taskDetail.confirmation && <Alert style={{ marginTop: 16 }} showIcon
              type={taskDetail.confirmation.dispatchedTaskId ? 'success' : taskDetail.confirmation.confirmable ? 'warning' : 'info'}
              title={t('task.confirmation.status', { status: t(`task.confirmation.${taskDetail.confirmation.status}`, { defaultValue: t('common.unknown') }) })}
              description={<Space direction="vertical">
                <span>{t('task.confirmation.expiresAt')}: {dayjs(taskDetail.confirmation.expiresAt).format('YYYY-MM-DD HH:mm:ss Z')}</span>
                {taskDetail.confirmation.dispatchedTaskId ? <Button onClick={() => handleViewDetail(taskDetail.confirmation!.dispatchedTaskId!)}>{t('task.confirmation.openDispatched')}</Button>
                  : taskDetail.confirmation.confirmable ? <Button onClick={() => navigate('/ai/approval')}>{t('task.confirmation.review')}</Button>
                    : <span>{t('task.confirmation.unavailable')}</span>}
              </Space>} />}

            {taskDetail.task.scriptContent && (
              <>
                <Divider style={{ marginTop: 16 }}>{t('task.scriptContent')}</Divider>
                <pre style={{
                  background: token.colorFillAlter,
                  padding: 12,
                  borderRadius: 6,
                  maxHeight: 300,
                  overflow: 'auto',
                  fontSize: 12,
                  margin: 0,
                  whiteSpace: 'pre-wrap',
                  wordBreak: 'break-all',
                  color: token.colorText,
                  fontFamily: "'Cascadia Code', 'Fira Code', 'Consolas', monospace",
                }}>
                  {taskDetail.task.scriptContent}
                </pre>
              </>
            )}

            <Divider style={{ marginTop: 16 }}>{t('task.executionNodes')}</Divider>
            <Table<Job>
              className="ops-table"
              columns={jobColumns}
              dataSource={taskDetail.jobs || []}
              rowKey="id"
              size="small"
              pagination={false}
              loading={detailLoading}
              expandable={{
                expandedRowRender: (record) => (
                  <pre style={{
                    background: token.colorFillAlter, padding: 12, borderRadius: 6,
                    maxHeight: 200, overflow: 'auto', fontSize: 12, margin: 0,
                    whiteSpace: 'pre-wrap', wordBreak: 'break-all', color: token.colorText,
                  }}>
                    {record.output || t('task.noOutput')}
                  </pre>
                ),
              }}
            />

            <Divider style={{ marginTop: 16 }}>{t('task.realTimeLogs')}</Divider>
            <div
              ref={logContainerRef}
              style={{
                background: token.colorFillAlter,
                color: token.colorText,
                fontFamily: "'Cascadia Code', 'Fira Code', 'Consolas', monospace",
                fontSize: 13,
                lineHeight: '1.6',
                padding: 16,
                borderRadius: 8,
                height: 360,
                overflowY: 'auto',
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-all',
              }}
            >
              {(() => {
                const jobOutputs = (taskDetail.jobs || [])
                  .filter((j) => j.output)
                  .map((j) => `[${j.agentId?.slice(0, 12) || 'agent'}] ${j.output}`);

                // Show real-time WS logs if we received actual log data
                // Otherwise fall back to job outputs from the API
                const displayLogs: string[] = [];

                if (wsDisplayStatus === 'connected') {
                  displayLogs.push(`[${t('task.system')}] ${t('task.logConnected')}`);
                }

                if (hasRealLogs && logs.length > 0) {
                  displayLogs.push(...logs);
                } else if (jobOutputs.length > 0) {
                  displayLogs.push(...jobOutputs);
                }

                if (wsDisplayStatus === 'disconnected') {
                  displayLogs.push(`[${t('task.system')}] ${t('task.logDisconnected')}`);
                }

                if (displayLogs.length === 0) {
                  return <span style={{ color: token.colorTextTertiary }}>{t('task.waitingLogs')}</span>;
                }
                return displayLogs.map((line, i) => <div key={i}>{line}</div>);
              })()}
            </div>
          </>
        )}
        {!taskDetail && detailLoading && (
          <div style={{ textAlign: 'center', padding: 16, color: token.colorTextTertiary }}>{t('common.loading')}</div>
        )}
      </Drawer>
    </PageShell>
  );
};

export default TaskPage;
