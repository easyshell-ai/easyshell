import { useEffect, useEffectEvent, useLayoutEffect, useState, useMemo, useRef } from 'react';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import { useListTools, usePagedList } from '../../components/common/useListTools';
import { useTranslation } from 'react-i18next';
import {
  Table, Button, Tag, Space, Card, Tabs, Input, Select, DatePicker,
  message, Modal, Alert, Empty, Spin, Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlayCircleOutlined, EyeOutlined, ReloadOutlined, SearchOutlined, PartitionOutlined, RightOutlined } from '@ant-design/icons';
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
import { useMediaQuery } from '../../hooks/useResponsive';
import { buildTaskLogWsUrl } from '../../utils/ws';
import { formatTaskLogLines } from '../../utils/taskLog';
import type { ApiResponse, Task, TaskDetail, Job, PageResponse } from '../../types';
import { taskStatusEntry, taskStatusMap, jobStatusMap } from '../../utils/status';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import DetailDrawer from '../../components/common/DetailDrawer';
import TaskComposer from './TaskComposer';
import '../../styles/ops-table.css';
import './task.css';

/**
 * Cap on the real-time log buffer: a long-running task can stream tens of thousands
 * of lines, and an unbounded array grows browser memory until the tab dies. Only the
 * tail is kept, which is also the only part the log pane ever shows.
 */
const MAX_TASK_LOG_LINES = 5000;
const TASK_PAGE_SIZE = 20;
const RUN_PAGE_SIZE = 20;
const { RangePicker } = DatePicker;
const taskTime = (value?: string | null) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '—';

const emptyPage = <T,>(size: number, page: number): PageResponse<T> => ({
  content: [], totalElements: 0, totalPages: 0, size, number: page,
});

function useHistoryPage<T, Q extends { page: number; size: number }>(query: Q, revision: number,
  read: (query: Q) => Promise<ApiResponse<PageResponse<T>>>, enabled = true) {
  const current = useSessionOwner();
  const [result, setResult] = useState<{ query: Q; revision: number; page: PageResponse<T> | null }>();
  useEffect(() => {
    if (!enabled) return;
    let active = true;
    read(query).then(response => {
      if (!active || !current()) return;
      const page = response.code === 200 ? response.data ?? emptyPage<T>(query.size, query.page) : null;
      setResult({ query, revision, page });
    }).catch(() => {
      if (active && current()) setResult({ query, revision, page: null });
    });
    return () => { active = false; };
  }, [current, enabled, query, read, revision]);
  const loading = !result || query !== result.query || revision !== result.revision;
  const page = result?.page;
  return { page: loading && page ? { ...page, content: [] } : page, loading, error: !loading && !page };
}

function JobDetails({ job }: { job: Job }) {
  const { t } = useTranslation();
  return <div className="task-job-detail">
    <dl className="es-detail-facts">
      <div><dt>{t('task.job.startedAt')}</dt><dd>{taskTime(job.startedAt)}</dd></div>
      <div><dt>{t('task.job.finishedAt')}</dt><dd>{taskTime(job.finishedAt)}</dd></div>
    </dl>
    <pre className="es-detail-code"><code>{job.output || t('task.noOutput')}</code></pre>
  </div>;
}

const TaskPage: React.FC = () => {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const taskIdFromUrl = searchParams.get('taskId');
  const composeFromUrl = !taskIdFromUrl && searchParams.get('compose') === '1';
  const [composerOpen, setComposerOpen] = useState(false);
  const [localTask, setLocalTask] = useState<string>();
  const handoff = JSON.stringify([taskIdFromUrl, composeFromUrl, searchParams.get('scriptId')]);
  const [lastHandoff, setLastHandoff] = useState(handoff);
  const selectedTask = localTask || taskIdFromUrl;
  const closePanel = (createdId?: string) => {
    setComposerOpen(false);
    setLocalTask(createdId);
    if (!taskIdFromUrl && !composeFromUrl && !searchParams.has('scriptId')) return;
    setSearchParams(previous => {
      const next = new URLSearchParams(previous);
      next.delete('compose');
      next.delete('taskId');
      next.delete('scriptId');
      if (createdId) next.set('taskId', createdId);
      return next;
    }, { replace: true });
  };
  const [workflowPickerOpen, setWorkflowPickerOpen] = useState(false);
  const [workflowLoading, setWorkflowLoading] = useState(false);
  const [triggerTarget, setTriggerTarget] = useState<{ id: number; name: string; versionId: number; version: number; definition: WorkflowDefinition; selection: number } | null>(null);
  const [triggerLoading, setTriggerLoading] = useState(false);
  const workflowRequestRef = useRef(0);
  const triggerOwner = useRef<symbol | null>(null);
  if (lastHandoff !== handoff) {
    setLastHandoff(handoff);
    setComposerOpen(false);
    setLocalTask(undefined);
    setWorkflowPickerOpen(false);
    setWorkflowLoading(false);
    setTriggerTarget(null);
    setTriggerLoading(false);
  }
  useLayoutEffect(() => {
    ++workflowRequestRef.current;
    triggerOwner.current = null;
  }, [handoff]);

  const [historyTab, setHistoryTab] = useState<'tasks' | 'runs'>('tasks');
  const compactHistory = useMediaQuery('(max-width: 1199px)');
  const [taskPageIndex, setTaskPageIndex] = useState(0);
  const [statsRevision, setStatsRevision] = useState(0);
  const [taskRefresh, setTaskRefresh] = useState(0);
  const [taskStats, setTaskStats] = useState<TaskStats | null>(null);
  const [keywordInput, setKeywordInput] = useState('');
  const [keyword, setKeyword] = useState('');
  const [sourceFilter, setSourceFilter] = useState<string | undefined>();
  const [riskFilter, setRiskFilter] = useState<string | undefined>();
  const [dateRange, setDateRange] = useState<[dayjs.Dayjs, dayjs.Dayjs] | null>(null);

  const [runPageIndex, setRunPageIndex] = useState(0);
  const [runRefresh, setRunRefresh] = useState(0);
  const { grid, column, button, reset, setFilter } = usePagedList<Task>([
    { key: 'name', label: t('task.col.name') },
    { key: 'status', label: t('task.col.status'), options: Object.entries(taskStatusMap).map(([value, entry]) => ({ value, label: t(entry.text) })) },
    { key: 'progress', label: t('task.col.progress') }, { key: 'createdBy', label: t('task.col.createdBy') },
    { key: 'createdAt', label: t('task.col.createdAt'), date: true },
  ], () => setTaskPageIndex(0));
  const statusFilter = grid['grid.status'] ? Number(grid['grid.status']) : undefined;
  const taskQuery = useMemo(() => ({
      ...grid,
      page: taskPageIndex, size: TASK_PAGE_SIZE, status: statusFilter, q: keyword.trim() || undefined,
      source: sourceFilter, riskLevel: riskFilter,
      from: dateRange?.[0]?.startOf('second').toISOString(),
      to: dateRange?.[1]?.startOf('second').add(1, 'second').toISOString(),
  }), [taskPageIndex, dateRange, keyword, riskFilter, sourceFilter, statusFilter, grid]);
  const runs = usePagedList<WorkflowRunControlSummary>([
    { key: 'id', label: t('taskCenter.runId') }, { key: 'versionNo', label: t('workflow.list.col.version') },
    { key: 'status', label: t('task.col.status'), options: Object.entries(runStatusMap).map(([value, entry]) => ({ value, label: t(entry.text) })) },
    { key: 'createdAt', label: t('task.col.createdAt'), date: true },
  ], () => setRunPageIndex(0));
  const runQuery = useMemo(() => ({ ...runs.grid, page: runPageIndex, size: RUN_PAGE_SIZE }), [runPageIndex, runs.grid]);
  const { page: taskPage, loading: taskLoading, error: taskListError } = useHistoryPage<Task, typeof taskQuery>(
    taskQuery, taskRefresh, getTaskPage);
  const { page: runPage, loading: runLoading, error: runError } = useHistoryPage<WorkflowRunControlSummary, typeof runQuery>(
    runQuery, runRefresh, getWorkflowRuns, historyTab === 'runs');

  useEffect(() => {
    let active = true;
    getTaskStats()
      .then(res => { if (active && current() && res.code === 200 && res.data) setTaskStats(res.data); })
      .catch(() => { /* stats are non-blocking */ });
    return () => { active = false; };
  }, [current, statsRevision]);

  const [pickerPage, setPickerPage] = useState(0);
  const changePickerPage = (page: number) => {
    ++workflowRequestRef.current;
    setWorkflowLoading(false);
    setPickerPage(page);
  };
  const picker = usePagedList<WorkflowSummary>([
    { key: 'name', label: t('workflow.list.col.name') },
    { key: 'currentVersion', label: t('workflow.list.col.version') },
  ], () => changePickerPage(0));
  const pickerQuery = useMemo(() => ({ ...picker.grid, page: pickerPage, size: 20, status: 'published' }), [pickerPage, picker.grid]);
  const pickerResult = useHistoryPage<WorkflowSummary, typeof pickerQuery>(pickerQuery, 0, getWorkflowPage, workflowPickerOpen);
  const workflowPage = pickerResult.page ?? emptyPage<WorkflowSummary>(20, pickerPage);

  const selectWorkflow = async (workflow: WorkflowSummary) => {
    const requestId = ++workflowRequestRef.current;
    const valid = () => current() && requestId === workflowRequestRef.current;
    setWorkflowLoading(true);
    try {
      const detail = await getWorkflowDetail(workflow.id);
      if (!valid()) return;
      if (detail.code !== 200 || detail.data?.workflow?.id !== workflow.id) {
        message.error(detail.code === 403 ? t('workflow.error.403') : t('workflow.list.fetchFailed'));
        return;
      }
      const versionId = detail.data.workflow.currentVersionId;
      if (detail.data.workflow.status !== 'published' || !versionId) {
        message.warning(t('workflow.trigger.notPublished'));
        return;
      }
      const version = await getWorkflowVersion(workflow.id, versionId);
      if (!valid()) return;
      if (version.code !== 200 || version.data?.id !== versionId || !version.data.definition) {
        message.error(version.code === 403 ? t('workflow.error.403') : t('workflow.list.fetchFailed'));
        return;
      }
      setWorkflowPickerOpen(false);
      setTriggerTarget({ id: workflow.id, name: detail.data.workflow.name, versionId, version: version.data.version,
        definition: version.data.definition, selection: requestId });
    } catch {
      if (valid()) message.error(t('workflow.list.fetchFailed'));
    } finally {
      if (valid()) setWorkflowLoading(false);
    }
  };

  const handleTriggerWorkflow = async (inputs: Record<string, unknown>, idempotencyKey: string) => {
    if (!current() || !triggerTarget || triggerTarget.selection !== workflowRequestRef.current || triggerOwner.current) return;
    const operation = Symbol();
    triggerOwner.current = operation;
    const owns = () => current() && triggerOwner.current === operation;
    setTriggerLoading(true);
    try {
      const res = await triggerWorkflowRun(triggerTarget.id, { input: inputs, idempotencyKey, versionId: triggerTarget.versionId });
      if (!owns()) return;
      if (res.code === 200 && res.data?.id) {
        ++workflowRequestRef.current;
        setTriggerTarget(null);
        message.success(t('workflow.trigger.success'));
        navigate(`/workflow/run/${encodeURIComponent(res.data.id)}`);
      } else if (res.code === 403) message.error(t('workflow.error.403'));
      else if (res.code === 409) message.warning(t('workflow.trigger.notPublished'));
      else if (res.code === 429) message.warning(t('workflow.trigger.concurrency'));
      else message.error(res.message || t('workflow.trigger.failed'));
    } catch { if (owns()) message.error(t('workflow.trigger.failed')); }
    finally { if (owns()) { triggerOwner.current = null; setTriggerLoading(false); } }
  };

  const taskStatus = (record: Task) => {
    const s = taskStatusEntry(record);
    return <Tag className="ops-chip" color={s.color}>{t(s.text)}</Tag>;
  };
  const taskProgress = (record: Task) => (
    <span className="ops-progress" title={t('task.successFailedTotal', { success: record.successCount, failed: record.failedCount, total: record.totalCount })}>
      <span className="ops-progress-ok">{record.successCount}</span>
      {record.failedCount > 0 && <span className="ops-progress-fail">/ {record.failedCount}</span>}
      <span className="ops-progress-total">/ {record.totalCount}</span>
    </span>
  );
  const taskAction = (record: Task) => (
    <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => setLocalTask(record.id)}>
      {t('task.detail')}
    </Button>
  );
  const taskName = (record: Task) => {
    const preview = (record.scriptPreview || (record.scriptContent || '').split('\n')[0] || '').slice(0, 80);
    return (
      <div className="ops-cell-primary">
        <span className="ops-cell-name" title={record.name}>{record.name}</span>
        <span className="ops-cell-sub" title={preview}>{preview || '—'}</span>
      </div>
    );
  };
  const taskColumns: ColumnsType<Task> = compactHistory ? [{
    key: 'summary',
    render: (_, record) => (
      <article className="task-history-summary">
        {taskName(record)}
        <div>{taskStatus(record)}<span>{t('task.col.progress')}: {taskProgress(record)}</span>{taskAction(record)}</div>
        <footer><time>{taskTime(record.createdAt)}</time><span>{t('task.col.createdBy')}: {record.createdBy || '—'}</span></footer>
      </article>
    ),
  }] : [
    {
      title: t('task.col.name'), dataIndex: 'name', key: 'name', ellipsis: true,
      render: (_, record) => taskName(record),
    },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 110,
      render: (_, record) => taskStatus(record),
    },
    {
      title: t('task.col.progress'), key: 'progress', width: 120,
      render: (_, record) => taskProgress(record),
    },
    { title: t('task.col.createdBy'), dataIndex: 'createdBy', key: 'createdBy', width: 110, ellipsis: true, render: (value: string) => value || '—' },
    {
      title: t('task.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: taskTime,
    },
    {
      title: t('task.col.actions'), key: 'action', width: 126, fixed: 'right',
      render: (_, record) => taskAction(record),
    },
  ];

  const runStatus = (status: string) => {
    const s = runStatusMap[status] || { color: 'default', text: 'workflow.nodeStatus.pending' };
    return <Tag className="ops-chip" color={s.color}>{t(s.text, { defaultValue: t('common.unknown') })}</Tag>;
  };
  const runAction = (run: WorkflowRunControlSummary) => (
    <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => navigate(`/workflow/run/${run.id}`)}>
      {t('common.view')}
    </Button>
  );
  const runColumns: ColumnsType<WorkflowRunControlSummary> = compactHistory ? [{
    key: 'summary',
    render: (_, run) => (
      <article className="task-history-summary">
        <div><code>{run.id.slice(0, 8)}</code>{runStatus(run.status)}{runAction(run)}</div>
        <footer>
          <time>{taskTime(run.createdAt)}</time>
          <span>#{run.workflowId}{run.versionNo != null && ` · v${run.versionNo}`}</span>
        </footer>
      </article>
    ),
  }] : [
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
      render: runStatus,
    },
    {
      title: t('workflow.list.col.version'), dataIndex: 'versionNo', key: 'versionNo', width: 90,
      render: (version: number | null) => version != null ? `v${version}` : '—',
    },
    {
      title: t('task.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: taskTime,
    },
    {
      title: t('task.col.actions'), key: 'action', width: 126, fixed: 'right',
      render: (_, run) => runAction(run),
    },
  ];

  const resetTaskFilters = () => {
    reset();
    setKeywordInput('');
    setKeyword('');
    setSourceFilter(undefined);
    setRiskFilter(undefined);
    setDateRange(null);
    setTaskPageIndex(0);
    setTaskRefresh(token => token + 1);
  };

  const refreshActive = () => {
    if (historyTab === 'tasks') setTaskRefresh(value => value + 1);
    else setRunRefresh(value => value + 1);
  };

  return (
    <PageShell
      title={t('nav.task_center')}
      icon={<PlayCircleOutlined />}
      extra={<Space wrap>
        <Button type="primary" icon={<PlayCircleOutlined />} onClick={() => setComposerOpen(true)}>{t('task.composer.newTask')}</Button>
        <Button icon={<PartitionOutlined />} onClick={() => { picker.reset(); setWorkflowPickerOpen(true); }}>{t('task.runWorkflow')}</Button>
      </Space>}
    >
      <PageStats items={[
        { key: 'total', label: t('taskCenter.stats.total'), value: taskStats?.total ?? '—', icon: <PlayCircleOutlined />, hint: t('taskCenter.stats.totalHint') },
        { key: 'running', label: t('taskCenter.stats.running'), value: taskStats?.running ?? '—', tone: 'info', hint: t('taskCenter.stats.runningHint') },
        { key: 'success', label: t('taskCenter.stats.success'), value: taskStats?.success ?? '—', tone: 'success', hint: t('taskCenter.stats.successHint') },
        { key: 'failed', label: t('taskCenter.stats.failed'), value: taskStats?.failed ?? '—', tone: 'error', hint: t('taskCenter.stats.failedHint') },
        { key: 'approval', label: t('taskCenter.stats.pendingApproval'), value: taskStats?.pendingApproval ?? '—', tone: 'warning', hint: t('taskCenter.stats.pendingApprovalHint') },
      ]} />
      {(composerOpen || composeFromUrl) && !selectedTask && <TaskComposer scriptId={searchParams.get('scriptId')} onClose={() => closePanel()} onCreated={id => {
        closePanel(id);
        setHistoryTab('tasks');
        setTaskPageIndex(0);
        setTaskRefresh(value => value + 1);
        setStatsRevision(value => value + 1);
      }} />}

      <Card
        className="ops-table-shell task-history"
        size="small"
      >
        <Tabs
          activeKey={historyTab}
          onChange={key => setHistoryTab(key as 'tasks' | 'runs')}
          tabBarExtraContent={<Button
            size="small"
            aria-label={t('common.refreshList')}
            className="task-history-refresh"
            icon={<ReloadOutlined />}
            loading={historyTab === 'tasks' ? taskLoading : runLoading}
            onClick={refreshActive}
          >
            <span>{t('common.refreshList')}</span>
          </Button>}
          items={[
            {
              key: 'tasks',
              label: t('taskCenter.history'),
              children: historyTab !== 'tasks' ? null : <>
                <div className="ops-toolbar task-filter-bar" role="search">
                  <div className="ops-toolbar-filters">
                    {button}
                    <Input.Search allowClear prefix={<SearchOutlined />} value={keywordInput}
                      placeholder={t('taskCenter.filters.keywordPlaceholder')}
                      aria-label={t('taskCenter.filters.keyword')}
                      style={{ width: 240 }}
                      onChange={event => { setKeywordInput(event.target.value); if (!event.target.value) { setKeyword(''); setTaskPageIndex(0); } }}
                      onSearch={value => { setKeyword(value.trim()); setTaskPageIndex(0); }} />
                    <Select allowClear value={statusFilter} placeholder={t('task.col.status')} style={{ width: 132 }}
                      aria-label={t('task.col.status')}
                      options={Object.keys(taskStatusMap).map(Number).map(status => ({ value: status, label: t(taskStatusMap[status].text) }))}
                      onChange={value => setFilter('status', value == null ? undefined : String(value))} />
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
                      action={<Button size="small" onClick={refreshActive}>{t('common.refresh')}</Button>}
                    />
                  </div>
                ) : (
                  <Table<Task>
                    className="ops-table"
                    columns={compactHistory ? taskColumns : taskColumns.map(item => ({ ...item, ...column(String(item.key)) }))}
                    dataSource={taskPage?.content ?? []}
                    rowKey="id"
                    size="small"
                    loading={taskLoading}
                    sticky={!compactHistory}
                    showHeader={!compactHistory}
                    tableLayout="fixed"
                    scroll={compactHistory ? undefined : { x: 820 }}
                    locale={{ emptyText: t('taskCenter.empty') }}
                    pagination={{
                      current: taskPageIndex + 1,
                      pageSize: TASK_PAGE_SIZE,
                      simple: compactHistory,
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
                    action={<Button size="small" onClick={refreshActive}>{t('common.refresh')}</Button>}
                  />
                </div>
              ) : (
                <>{runs.toolbar}<Table<WorkflowRunControlSummary>
                  className="ops-table"
                  columns={compactHistory ? runColumns : runColumns.map(item => ({ ...item, ...runs.column(String(item.key)) }))}
                  dataSource={runPage?.content ?? []}
                  rowKey="id"
                  size="small"
                  loading={runLoading}
                  sticky={!compactHistory}
                  showHeader={!compactHistory}
                  tableLayout="fixed"
                  scroll={compactHistory ? undefined : { x: 700 }}
                  locale={{ emptyText: t('taskCenter.noRuns') }}
                  pagination={{
                    current: runPageIndex + 1,
                    pageSize: RUN_PAGE_SIZE,
                    simple: compactHistory,
                    total: runPage?.totalElements ?? 0,
                    showSizeChanger: false,
                    showTotal: total => t('common.totalItems', { count: total }),
                    onChange: page => setRunPageIndex(page - 1),
                  }}
                /></>
              ),
            },
          ]}
        />
      </Card>

      <Modal title={t('task.runWorkflow')} open={workflowPickerOpen} footer={null} onCancel={() => { ++workflowRequestRef.current; setWorkflowPickerOpen(false); setWorkflowLoading(false); }}>
        {picker.toolbar}
        {pickerResult.error && <Alert type="error" title={t('workflow.list.fetchFailed')} />}
        <Table<WorkflowSummary> rowKey="id" loading={workflowLoading || pickerResult.loading} dataSource={workflowPage.content}
          columns={[
            { ...picker.column('name'), dataIndex: 'name' },
            { ...picker.column('currentVersion'), dataIndex: 'currentVersion', render: (version: number | null) => version != null ? `v${version}` : '-' },
            { title: t('common.actions'), render: (_, workflow) => <Button disabled={workflowLoading} onClick={() => void selectWorkflow(workflow)}>{t('workflow.trigger.action')}</Button> },
          ]}
          pagination={{ current: workflowPage.number + 1, pageSize: workflowPage.size, total: workflowPage.totalElements, showSizeChanger: false, onChange: page => changePickerPage(page - 1) }} />
      </Modal>
      {triggerTarget && <TriggerModal open definition={triggerTarget.definition} workflowName={triggerTarget.name} version={triggerTarget.version} loading={triggerLoading} onCancel={() => {
        ++workflowRequestRef.current;
        triggerOwner.current = null;
        setTriggerLoading(false);
        setTriggerTarget(null);
      }} onSubmit={handleTriggerWorkflow} />}
      {selectedTask && <TaskDrawer key={selectedTask} taskId={selectedTask}
        onClose={() => closePanel()} onSelect={setLocalTask} />}
    </PageShell>
  );
};

function TaskDrawer({ taskId, onClose, onSelect }: { taskId: string; onClose: () => void; onSelect: (id: string) => void }) {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const compactDetail = useMediaQuery('(max-width: 767px)');
  const navigate = useNavigate();
  const [taskDetail, setTaskDetail] = useState<TaskDetail | null>();
  const detailLoading = taskDetail === undefined;
  const pending = useRef<AbortController | null>(null);
  const showError = useEffectEvent((code?: number) => {
    message.error(t(code === 403 ? 'workflow.error.403' : 'task.detailLoadFailed'));
  });
  useEffect(() => {
    const request = new AbortController();
    getTaskDetail(taskId, request.signal).then(response => {
      if (request.signal.aborted || !current()) return;
      if (response.code === 200 && response.data?.task?.id === taskId) setTaskDetail(response.data);
      else { setTaskDetail(null); showError(response.code); }
    }).catch(() => {
      if (!request.signal.aborted && current()) { setTaskDetail(null); showError(); }
    });
    return () => { request.abort(); pending.current?.abort(); };
  }, [current, taskId]);

  const refreshTaskDetail = async () => {
    if (!current() || pending.current || !taskDetail) return;
    const request = new AbortController();
    pending.current = request;
    try {
      const response = await getTaskDetail(taskId, request.signal);
      if (request.signal.aborted || !current()) return;
      if (response.code === 200 && response.data?.task?.id === taskId) setTaskDetail(response.data);
      else if ([401, 403, 404].includes(response.code)) setTaskDetail(null);
    } catch (error) {
      // Keep the last confirmed snapshot on transient errors.
      const status = (error as { response?: { status?: number } })?.response?.status;
      if (current() && status && [401, 403, 404].includes(status)) setTaskDetail(null);
    } finally { if (pending.current === request) pending.current = null; }
  };
  // UNKNOWN remains eligible for a late result.
  usePoller(refreshTaskDetail, { interval: 5000, enabled: !!taskDetail && [0, 1, 7].includes(taskDetail.task.status) });

  const [logs, setLogs] = useState<string[]>([]);
  const logContainerRef = useRef<HTMLDivElement>(null);
  const wsStatus = useReconnectingWebSocket(ticket => buildTaskLogWsUrl(taskId, ticket, window.location), {
    enabled: !!taskDetail, connectKey: taskId,
    onMessage: event => {
      if (!current()) return;
      try {
        const data = JSON.parse(event.data);
        const lines = formatTaskLogLines(data.jobId, data.log);
        setLogs(prev => [...prev, ...lines].slice(-MAX_TASK_LOG_LINES));
      } catch {
        setLogs(prev => [...prev, event.data].slice(-MAX_TASK_LOG_LINES));
      }
    },
  }).status;
  useEffect(() => {
    const container = logContainerRef.current;
    if (container) container.scrollTop = container.scrollHeight;
  }, [logs]);
  const displayLogs: string[] = [];
  if (taskDetail) {
    if (wsStatus === 'connected') displayLogs.push(`[${t('task.system')}] ${t('task.logConnected')}`);
    if (logs.length > 0) displayLogs.push(...logs);
    else for (const job of taskDetail.jobs ?? []) {
      if (job.output) displayLogs.push(`[${job.agentId?.slice(0, 12) || 'agent'}] ${job.output}`);
    }
    if (wsStatus !== 'connected' && wsStatus !== 'idle') displayLogs.push(`[${t('task.system')}] ${t('task.logDisconnected')}`);
  }
  const jobStatus = (status: number) => {
    const entry = jobStatusMap[status] || { color: 'warning', text: 'common.unknown' };
    return <Tag className="ops-chip" color={entry.color}>{t(entry.text)}</Tag>;
  };
  const jobs = useListTools<Job>(taskDetail?.jobs ?? [], [
    { key: 'agentId', label: t('task.job.agentId'), value: job => job.agentId },
    { key: 'status', label: t('task.col.status'), value: job => job.status,
      options: Object.entries(jobStatusMap).map(([value, entry]) => ({ value, label: t(entry.text) })) },
    { key: 'exitCode', label: t('task.job.exitCode'), value: job => job.exitCode },
  ]);
  const jobColumns: ColumnsType<Job> = [
    { title: t('task.job.agentId'), dataIndex: 'agentId', key: 'agentId', render: value => value || '—' },
    { title: t('task.col.status'), dataIndex: 'status', key: 'status', width: '24%', render: jobStatus },
    { title: t('task.job.exitCode'), dataIndex: 'exitCode', key: 'exitCode', width: '20%', render: (value: number | null) => value ?? '—' },
  ];

  return (
      <DetailDrawer title={t('task.taskDetail')} open onClose={onClose}>
        {taskDetail && (
          <>
            <div className="es-detail-panel">
              <h3 className="es-detail-heading">{taskDetail.task.name}</h3>
              <div className="es-detail-meta">
                <Tag className="ops-chip" color={taskStatusEntry(taskDetail.task).color}>
                  {t(taskStatusEntry(taskDetail.task).text)}
                </Tag>
                <span>{t('task.successFailedTotal', { success: taskDetail.task.successCount, failed: taskDetail.task.failedCount, total: taskDetail.task.totalCount })}</span>
                {taskDetail.task.createdAt && <time dateTime={taskDetail.task.createdAt}>
                  {taskTime(taskDetail.task.createdAt)}
                </time>}
              </div>
              {taskDetail.task.status === 7 && <Alert type="warning" showIcon title={t('status.task.unknown')} description={t('task.unknownHint')} />}
              <div className="es-detail-actions">
                <Button icon={<ReloadOutlined />} onClick={() => void refreshTaskDetail()}>
                  {t('task.refresh')}
                </Button>
              </div>
            </div>

            {taskDetail.confirmation && <Alert showIcon
              type={taskDetail.confirmation.dispatchedTaskId ? 'success' : taskDetail.confirmation.confirmable ? 'warning' : 'info'}
              title={t('task.confirmation.status', { status: t(`task.confirmation.${taskDetail.confirmation.status}`, { defaultValue: t('common.unknown') }) })}
              description={<Space orientation="vertical">
                <span>{t('task.confirmation.expiresAt')}: {dayjs(taskDetail.confirmation.expiresAt).format('YYYY-MM-DD HH:mm:ss Z')}</span>
                {taskDetail.confirmation.dispatchedTaskId ? <Button onClick={() => onSelect(taskDetail.confirmation!.dispatchedTaskId!)}>{t('task.confirmation.openDispatched')}</Button>
                  : taskDetail.confirmation.confirmable ? <Button onClick={() => navigate(`/approvals?kind=task&taskId=${encodeURIComponent(taskDetail.task.id)}`)}>{t('task.confirmation.review')}</Button>
                    : <span>{t('task.confirmation.unavailable')}</span>}
              </Space>} />}

            {taskDetail.task.scriptContent && (
              <section className="es-detail-section">
                <h4 className="es-detail-section-title">{t('task.scriptContent')}</h4>
                <pre className="es-detail-code">{taskDetail.task.scriptContent}</pre>
              </section>
            )}

            <section className="es-detail-section task-execution-nodes">
              <h4 className="es-detail-section-title">{t('task.executionNodes')}</h4>
              {jobs.toolbar}
              {compactDetail ? <Spin spinning={detailLoading}>
                {jobs.rows.length ? <div className="es-detail-entries">
                  {jobs.rows.map(job => <details className="es-detail-entry" key={job.id}>
                    <summary>
                      <span className="es-detail-entry-label">
                        <span className="es-detail-meta">{jobStatus(job.status)}</span>
                        <span>{job.agentId || '—'}</span>
                      </span>
                      <RightOutlined className="es-detail-entry-arrow" aria-hidden="true" />
                    </summary>
                    <div className="es-detail-entry-body">
                      <div className="es-detail-meta">{t('task.job.exitCode')}: {job.exitCode ?? '—'}</div>
                      <JobDetails job={job} />
                    </div>
                  </details>)}
                </div> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} />}
              </Spin> : <Table<Job>
                className="ops-table"
                columns={jobColumns.map(item => ({ ...item, ...jobs.column(String(item.key)) }))}
                dataSource={jobs.rows}
                rowKey="id"
                size="small"
                tableLayout="fixed"
                pagination={false}
                loading={detailLoading}
                expandable={{
                  expandedRowRender: record => <JobDetails job={record} />,
                }}
              />}
            </section>

            <section className="es-detail-section">
              <h4 className="es-detail-section-title">{t('task.realTimeLogs')}</h4>
              <div ref={logContainerRef} className="es-detail-code" tabIndex={0}>
                {displayLogs.length
                  ? displayLogs.map((line, index) => <div key={index}>{line}</div>)
                  : <span className="es-detail-code-muted">{t('task.waitingLogs')}</span>}
              </div>
            </section>
          </>
        )}
        {!taskDetail && detailLoading && (
          <Typography.Text type="secondary" role="status">{t('common.loading')}</Typography.Text>
        )}
      </DetailDrawer>
  );
}

export default function TaskRoute() {
  return <TaskPage key={useSessionEpoch()} />;
}
