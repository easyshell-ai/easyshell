import { useEffect, useState, useCallback, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import {
  Table, Button, Tag, Space, Drawer, Card,
  message, Divider, Descriptions, theme, Modal, Alert, Spin, Tooltip, Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlayCircleOutlined, EyeOutlined, ReloadOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { getWorkflowPage, getWorkflowDetail, getWorkflowVersion, triggerWorkflowRun } from '../workflow/api';
import { getRecentWorkflowRuns } from '../../api/taskHistory';
import { TriggerModal } from '../workflow/editor/modals';
import type { WorkflowDefinition, WorkflowSummary, WorkflowRunControlSummary } from '../workflow/types';
import { getTaskList, getTaskDetail } from '../../api/task';
import { getToken } from '../../api/request';
import { buildTaskLogWsUrl } from '../../utils/ws';
import { formatTaskLogLines } from '../../utils/taskLog';
import type { Task, TaskDetail, Job } from '../../types';
import { taskStatusMap, jobStatusMap } from '../../utils/status';
import TaskComposer from './TaskComposer';

/**
 * Cap on the real-time log buffer: a long-running task can stream tens of thousands
 * of lines, and an unbounded array grows browser memory until the tab dies. Only the
 * tail is kept, which is also the only part the log pane ever shows.
 */
const MAX_TASK_LOG_LINES = 5000;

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
  const [tasks, setTasks] = useState<Task[]>([]);
  const [workflowRuns, setWorkflowRuns] = useState<WorkflowRunControlSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [taskListError, setTaskListError] = useState<'identity' | 'fetch' | null>(null);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [taskDetail, setTaskDetail] = useState<TaskDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [logs, setLogs] = useState<string[]>([]);
  const [wsStatus, setWsStatus] = useState<'idle' | 'connected' | 'disconnected'>('idle');
  const [hasRealLogs, setHasRealLogs] = useState(false);
  const wsRef = useRef<WebSocket | null>(null);
  const logContainerRef = useRef<HTMLDivElement>(null);
  const detailTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);

  const refreshTaskDetail = useCallback((taskId: string) => {
    const request = detailRequestRef.current;
    getTaskDetail(taskId).then((res) => {
      if (request !== detailRequestRef.current) return;
      if (res.code === 200 && res.data?.task?.id === taskId) {
        setTaskDetail(res.data);
        const status = res.data?.task?.status;
        if (status !== undefined && status !== 0 && status !== 1 && status !== 6 && status !== 7) {
          if (detailTimerRef.current) {
            clearInterval(detailTimerRef.current);
            detailTimerRef.current = null;
          }
        }
      }
    }).catch(() => {});
  }, []);

  const fetchTasks = useCallback(() => {
    const requestId = ++taskListRequestRef.current;
    setLoading(true);
    setTaskListError(null);
    getTaskList()
      .then((res) => {
        if (requestId !== taskListRequestRef.current) return;
        if (res.code === 200) setTasks(res.data || []);
        else setTaskListError(res.code === 503 ? 'identity' : 'fetch');
      })
      .catch((error: unknown) => {
        if (requestId !== taskListRequestRef.current) return;
        const code = (error as { response?: { data?: { code?: number } } })?.response?.data?.code;
        setTaskListError(code === 503 ? 'identity' : 'fetch');
      })
      .finally(() => { if (requestId === taskListRequestRef.current) setLoading(false); });
    getRecentWorkflowRuns()
      .then((res) => { if (requestId === taskListRequestRef.current && res.code === 200) setWorkflowRuns(res.data?.content || []); })
      .catch(() => { /* Workflow history remains independently unavailable; script history is still truthful. */ });
  }, []);

  useEffect(() => { fetchTasks(); }, [fetchTasks]);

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
      if (wsRef.current) {
        wsRef.current.close();
        wsRef.current = null;
      }
      if (detailTimerRef.current) {
        clearInterval(detailTimerRef.current);
        detailTimerRef.current = null;
      }
    };
  }, []);

  const connectWebSocket = (taskId: string) => {
    if (wsRef.current) wsRef.current.close();
    setLogs([]);
    setHasRealLogs(false);
    setWsStatus('idle');

    // Browsers cannot set headers on the WebSocket API, so the access token travels in the
    // query string; the server validates it during the handshake (see utils/ws.ts).
    const wsUrl = buildTaskLogWsUrl(taskId, getToken(), window.location);
    const ws = new WebSocket(wsUrl);

    ws.onopen = () => { if (wsRef.current === ws) setWsStatus('connected'); };
    ws.onmessage = (event) => {
      if (wsRef.current !== ws) return;
      try {
        const data = JSON.parse(event.data);
        const lines = formatTaskLogLines(data.jobId, data.log);
        setHasRealLogs(true);
        setLogs((prev) => [...prev, ...lines].slice(-MAX_TASK_LOG_LINES));
      } catch {
        setHasRealLogs(true);
        setLogs((prev) => [...prev, event.data].slice(-MAX_TASK_LOG_LINES));
      }
    };
    ws.onclose = () => { if (wsRef.current === ws) setWsStatus('disconnected'); };
    ws.onerror = () => { if (wsRef.current === ws) setWsStatus('disconnected'); };

    wsRef.current = ws;
  };

  const handleViewDetail = useCallback((taskId: string) => {
    const requestId = ++detailRequestRef.current;
    setDrawerOpen(true);
    setDetailLoading(true);
    setTaskDetail(null);
    if (wsRef.current) { wsRef.current.close(); wsRef.current = null; }
    if (detailTimerRef.current) { clearInterval(detailTimerRef.current); detailTimerRef.current = null; }
    setLogs([]);
    setHasRealLogs(false);
    setWsStatus('idle');
    getTaskDetail(taskId)
      .then((res) => {
        if (requestId !== detailRequestRef.current) return;
        if (res.code === 200 && res.data?.task?.id === taskId) {
          setTaskDetail(res.data);
          connectWebSocket(taskId);
          detailTimerRef.current = setInterval(() => refreshTaskDetail(taskId), 2000);
        } else {
          message.error(res.code === 403 ? t('workflow.error.403') : t('task.detailLoadFailed'));
        }
      })
      .catch(() => { if (requestId === detailRequestRef.current) message.error(t('task.detailLoadFailed')); })
      .finally(() => { if (requestId === detailRequestRef.current) setDetailLoading(false); });
  // connectWebSocket uses stable setters and refs only.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [refreshTaskDetail, t]);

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
    setWsStatus('idle');
    if (wsRef.current) {
      wsRef.current.close();
      wsRef.current = null;
    }
    if (detailTimerRef.current) {
      clearInterval(detailTimerRef.current);
      detailTimerRef.current = null;
    }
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

  /* Kept as a reference for the task detail contract; the unified history table below is the list view. */
  const taskColumns: ColumnsType<Task> = [
    { title: t('task.col.name'), dataIndex: 'name', key: 'name', width: 200 },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 100,
      render: (status: number) => {
        const s = taskStatusMap[status] || { color: 'warning', text: 'common.unknown' };
        return <Tag color={s.color}>{t(s.text)}</Tag>;
      },
    },
    {
      title: t('task.col.progress'), key: 'progress', width: 140,
      render: (_, record) => (
        <span>
          <Tag color="green">{record.successCount}</Tag>
          {record.failedCount > 0 && <Tag color="red">{record.failedCount}</Tag>}
          <span style={{ color: token.colorTextTertiary }}>/ {record.totalCount}</span>
        </span>
      ),
    },
    { title: t('task.col.timeout'), dataIndex: 'timeoutSeconds', key: 'timeoutSeconds', width: 100 },
    { title: t('task.col.createdBy'), dataIndex: 'createdBy', key: 'createdBy', width: 100 },
    {
      title: t('task.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('task.col.actions'), key: 'action', width: 100, fixed: 'right',
      render: (_, record) => (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => handleViewDetail(record.id)}>
          {t('task.detail')}
        </Button>
      ),
    },
  ];
  void taskColumns;

  const jobColumns: ColumnsType<Job> = [
    { title: t('task.job.agentId'), dataIndex: 'agentId', key: 'agentId', width: 200, ellipsis: true },
    {
      title: t('task.col.status'), dataIndex: 'status', key: 'status', width: 100,
      render: (status: number) => {
        const s = jobStatusMap[status] || { color: 'warning', text: 'common.unknown' };
        return <Tag color={s.color}>{t(s.text)}</Tag>;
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
      title: t('taskCenter.shellPreview', { defaultValue: 'Shell 输出预览' }), dataIndex: 'output', key: 'output',
      render: (value: string) => value ? <Typography.Text ellipsis style={{ maxWidth: 260, display: 'inline-block' }}>{value.split('\n').slice(0, 2).join(' · ')}</Typography.Text> : '—',
    },
  ];

  const historyRows = [
    ...tasks.map(task => ({ kind: 'task' as const, createdAt: task.createdAt || '', id: task.id, name: task.name, status: task.status, task })),
    ...workflowRuns.map(run => ({ kind: 'workflow' as const, createdAt: run.createdAt || '', id: run.id, name: `#${run.workflowId} · ${run.id.slice(0, 8)}`, status: run.status, run })),
  ].sort((a, b) => b.createdAt.localeCompare(a.createdAt));

  return (
    <>
      <Space wrap style={{ marginBottom: 20 }}>
        <Button type="primary" icon={<PlayCircleOutlined />} onClick={() => setComposerOpen(true)}>{t('task.composer.newTask')}</Button>
        <Button icon={<PlayCircleOutlined />} onClick={() => { setWorkflowPickerOpen(true); void loadWorkflows(0); }}>{t('task.runWorkflow')}</Button>
      </Space>
      {composerOpen && !taskIdFromUrl && <TaskComposer scriptId={searchParams.get('scriptId')} onClose={closeComposer} onCreated={id => { closeComposer(); fetchTasks(); if (id) handleViewDetail(id); }} />}
       <Card title={<span style={{ color: token.colorText }}>{t('taskCenter.allHistory', { defaultValue: '全局执行历史' })}</span>} size="small">
        {loading ? <Spin /> : taskListError ? (
          <Alert type="error" showIcon message={t('task.composer.listFailed')}
          action={<Button onClick={fetchTasks}>{t('common.refresh')}</Button>} />
        ) : <>
        <Table
           columns={[
             { title: t('task.col.name'), key: 'name', render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task' ? row.name : <><Tag color="blue">{t('taskCenter.workflowRun', { defaultValue: '工作流运行' })}</Tag> {row.name}</> },
             { title: t('taskCenter.scriptOrWorkflow', { defaultValue: '脚本 / 工作流' }), key: 'script',
               render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task'
                 ? <Tooltip title={row.task.scriptPreview || row.task.scriptContent}><code style={{ fontSize: 12 }}>{(row.task.scriptPreview || (row.task.scriptContent || '').split('\n')[0]).slice(0, 48) || '—'}</code></Tooltip>
                 : <span>{t('taskCenter.workflowRun', { defaultValue: '工作流运行' })} · #{row.run.workflowId}</span> },
             { title: t('taskCenter.executionNodes', { defaultValue: '执行节点' }), key: 'nodes',
               render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task'
                 ? `${row.task.totalCount} ${t('taskCenter.nodes', { defaultValue: '个节点' })}`
                 : (row.run.versionNo ? `v${row.run.versionNo}` : '—') },
             { title: t('task.col.status'), key: 'status', render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task' ? <Tag color={taskStatusMap[row.status]?.color ?? 'warning'}>{t(taskStatusMap[row.status]?.text ?? 'common.unknown')}</Tag> : <Tag>{t(`workflow.nodeStatus.${row.status}`, { defaultValue: row.status })}</Tag> },
             { title: t('task.col.progress'), key: 'progress', render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task' ? <span><Tag color="green">{row.task.successCount}</Tag>{row.task.failedCount > 0 && <Tag color="red">{row.task.failedCount}</Tag>}<span style={{ color: token.colorTextTertiary }}>/ {row.task.totalCount}</span></span> : <span style={{ color: token.colorTextTertiary }}>—</span> },
             { title: t('task.col.createdAt'), key: 'createdAt', render: (_: unknown, row: typeof historyRows[number]) => row.createdAt ? dayjs(row.createdAt).format('YYYY-MM-DD HH:mm:ss') : '-' },
             { title: t('task.col.actions'), key: 'action', render: (_: unknown, row: typeof historyRows[number]) => row.kind === 'task' ? <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => handleViewDetail(row.id)}>{t('task.detail')}</Button> : <Button type="link" size="small" onClick={() => navigate(`/workflow/run/${row.id}`)}>{t('common.view')}</Button> },
           ]}
           dataSource={historyRows}
           rowKey={row => `${row.kind}-${row.id}`}
          loading={loading}
          scroll={{ x: 1000 }}
          pagination={{ pageSize: 15 }}
        />
        </>}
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
                <Tag color={taskStatusMap[taskDetail.task.status]?.color}>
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
              title={t('task.confirmation.status', { status: t(`task.confirmation.${taskDetail.confirmation.status}`, { defaultValue: taskDetail.confirmation.status }) })}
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

                if (wsStatus === 'connected') {
                  displayLogs.push(`[${t('task.system')}] ${t('task.logConnected')}`);
                }

                if (hasRealLogs && logs.length > 0) {
                  displayLogs.push(...logs);
                } else if (jobOutputs.length > 0) {
                  displayLogs.push(...jobOutputs);
                }

                if (wsStatus === 'disconnected') {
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
    </>
  );
};

export default TaskPage;
