import { BellOutlined, CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, ExclamationCircleOutlined, LoadingOutlined, MessageOutlined, SafetyOutlined } from '@ant-design/icons';
import { Alert, Badge, Button, Empty, Pagination, Space, Spin, Tabs, Tag, theme } from 'antd';
import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';
import type { Task } from '../../types';
import type { WorkflowRunControlSummary } from '../../pages/workflow/types';
import { taskStatusMap } from '../../utils/status';
import { Link, useLocation } from 'react-router-dom';
import { Dropdown } from 'antd';
import './TaskCenter.css';
import { useChatNotifications } from '../../hooks/useChatNotifications';
import type { ChatNotification } from '../../api/notifications';

type View = 'active' | 'completed' | 'history';
type Entry = { key: string; name: string; status: string; statusKey: string; href: string; createdAt: string; active: boolean; progress?: string; review: boolean };
type Snapshot = { entries: Entry[]; approvals: number; pages: number; error: boolean };
const RUN_ACTIVE = ['pending', 'queued', 'running', 'waiting'];
const RUN_FINISHED = ['succeeded', 'failed', 'cancelled', 'timeout', 'interrupted'];

function scriptEntry(task: Task): Entry {
  return {
    key: `task-${task.id}`, name: task.name, status: String(task.status), statusKey: taskStatusMap[task.status]?.text || 'common.unknown',
    href: `/task?taskId=${encodeURIComponent(task.id)}`, createdAt: task.createdAt, active: task.status === 0 || task.status === 1,
    progress: task.totalCount > 0 ? `${task.successCount + task.failedCount}/${task.totalCount}` : undefined,
    review: task.status === 6 || task.approvalStatus === 'pending',
  };
}
function workflowEntry(run: WorkflowRunControlSummary): Entry {
  return {
    key: `run-${run.id}`, name: `#${run.workflowId} · ${run.id.slice(0, 8)}`, status: run.status, statusKey: `workflow.nodeStatus.${run.status}`,
    href: `/workflow/run/${encodeURIComponent(run.id)}`, createdAt: run.createdAt, active: RUN_ACTIVE.includes(run.status), review: run.status === 'waiting',
  };
}

/** Server lists discover work from every entry point. Each status/source has a bounded page. */
async function loadCenter(view: View, page: number): Promise<Snapshot> {
  const taskStatuses = view === 'active' ? [0, 1, 6] : view === 'completed' ? [2, 3, 4, 5] : [undefined];
  const runStatuses = view === 'active' ? RUN_ACTIVE : view === 'completed' ? RUN_FINISHED : [undefined];
  const [taskResults, runResults, approvalResult] = await Promise.all([
    Promise.all(taskStatuses.map(status => getTaskPage({ page, size: 5, status }))),
    Promise.all(runStatuses.map(status => getWorkflowRuns({ page, size: 5, status }))),
    getPendingWorkflowApprovals(),
  ]);
  if ([...taskResults, ...runResults, approvalResult].some(response => response.code !== 200 || !response.data)) throw new Error('Task center unavailable');
  const entries = [...taskResults.flatMap(response => response.data.content.map(scriptEntry)), ...runResults.flatMap(response => response.data.content.map(workflowEntry))];
  return {
    entries: [...new Map(entries.map(entry => [entry.key, entry])).values()].sort((a, b) => b.createdAt.localeCompare(a.createdAt)),
    approvals: approvalResult.data.length,
    pages: Math.max(1, ...[...taskResults, ...runResults].map(response => response.data.totalPages)), error: false,
  };
}

export default function TaskCenter() {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const location = useLocation();
  const currentSessionId = new URLSearchParams(location.search).get('session');
  const notes = useChatNotifications(currentSessionId);
  const [open, setOpen] = useState(false);
  const [view, setView] = useState<View>('active');
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [state, setState] = useState<Snapshot>({ entries: [], approvals: 0, pages: 1, error: false });
  const [hasActive, setHasActive] = useState(false);
  const generation = useRef(0);
  const busy = useRef(false);
  // Closed bell still discovers background work, with bounded activity queries.
  const effectiveView = open ? view : 'active';
  const effectivePage = open ? page : 0;
  const refresh = useCallback(async () => {
    if (document.visibilityState === 'hidden' || busy.current) return;
    const current = generation.current;
    busy.current = true;
    setLoading(true);
    try {
      const next = await loadCenter(effectiveView, effectivePage);
      if (current !== generation.current) return;
      setState(next);
      if (effectiveView === 'active') setHasActive(next.entries.length > 0 || next.approvals > 0);
    } catch {
      if (current === generation.current) setState(previous => ({ ...previous, error: true }));
    } finally {
      if (current === generation.current) { busy.current = false; setLoading(false); }
    }
  }, [effectiveView, effectivePage]);

  useEffect(() => {
    if (open) void notes.refresh();
  }, [open, notes.refresh]);

  useEffect(() => {
    busy.current = false;
    void refresh();
    const timer = window.setInterval(() => void refresh(), 30000);
    const onVisibility = () => { if (document.visibilityState === 'visible') void refresh(); };
    document.addEventListener('visibilitychange', onVisibility);
    return () => { generation.current++; window.clearInterval(timer); document.removeEventListener('visibilitychange', onVisibility); };
  }, [refresh]);

  const content = <div className="task-center-panel" style={{ background: token.colorBgElevated, color: token.colorText }}>
    <div className="task-center-header"><strong>{t('nav.taskCenter.title', { defaultValue: '任务中心' })}</strong><Link onClick={() => setOpen(false)} to="/task">{t('nav.taskCenter.viewAll', { defaultValue: '查看全部' })}</Link></div>
    <div className="task-center-notifications">
      <div className="task-center-notifications-head">
        <span>{t('nav.taskCenter.notifications', { defaultValue: '通知' })}{notes.unread > 0 ? ` · ${notes.unread}` : ''}</span>
        {notes.unread > 0 && <Button type="link" size="small" onClick={() => void notes.markAllRead()}>{t('nav.taskCenter.readAll', { defaultValue: '全部已读' })}</Button>}
      </div>
      {!notes.items.length && <div className="task-center-notification-empty">{t('nav.taskCenter.noNotifications', { defaultValue: '暂无新通知' })}</div>}
      {notes.items.slice(0, 6).map(item => <NotificationRow key={item.id} item={item} onClose={() => setOpen(false)} onRead={() => void notes.markRead([item.id])} />)}
    </div>
    <Tabs activeKey={view} onChange={key => { generation.current++; setState({ entries: [], approvals: 0, pages: 1, error: false }); setView(key as View); setPage(0); }} items={[
       { key: 'active', label: t('nav.taskCenter.active', { defaultValue: '进行中' }) },
       { key: 'completed', label: t('nav.taskCenter.completed', { defaultValue: '已完成' }) },
       { key: 'history', label: t('nav.taskCenter.history', { defaultValue: '历史' }) },
    ]} />
    {state.error && <Alert type="error" showIcon title={t('nav.taskCenter.loadFailed', { defaultValue: '任务数据暂时不可用，请重试' })} action={<Button size="small" onClick={() => void refresh()}>{t('common.refresh')}</Button>} />}
    <Spin spinning={loading}>
       {!!state.approvals && <Link className="task-center-approval" to="/approvals" onClick={() => setOpen(false)}><ExclamationCircleOutlined /><span>{t('nav.taskCenter.pendingApprovals', { defaultValue: '待确认/业务审批：{{count}} 项', count: state.approvals })}</span><span>›</span></Link>}
      <div className="task-center-items">
         {!loading && !state.entries.length && !state.error && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('nav.taskCenter.empty', { defaultValue: '暂无任务' })} />}
        {state.entries.map(entry => <Link className="task-center-item" key={entry.key} to={entry.href} onClick={() => setOpen(false)}>
          {entry.review ? <ExclamationCircleOutlined /> : entry.active ? <LoadingOutlined /> : <CheckCircleOutlined />}
           <span className="task-center-main"><strong>{entry.key.startsWith('task-') ? entry.name : `${t('nav.taskCenter.workflowRun', { defaultValue: '工作流运行' })} ${entry.name}`}</strong><small>{t(entry.statusKey, { defaultValue: entry.status })} · {dayjs(entry.createdAt).format('MM-DD HH:mm')}</small></span>
          {entry.progress && <Tag>{entry.progress}</Tag>}
          {!entry.progress && entry.active && <ClockCircleOutlined />}
        </Link>)}
      </div>
      {state.pages > 1 && <Pagination size="small" simple current={page + 1} total={state.pages * 5} pageSize={5} onChange={next => { generation.current++; setState({ entries: [], approvals: 0, pages: state.pages, error: false }); setPage(next - 1); }} />}
    </Spin>
     <Space style={{ marginTop: 16 }}><Link to="/task" onClick={() => setOpen(false)}>{t('nav.taskCenter.allHistory', { defaultValue: '打开全局任务历史' })}</Link><Link to="/approvals" onClick={() => setOpen(false)}>{t('nav.taskCenter.riskReview', { defaultValue: '风险确认' })}</Link></Space>
  </div>;
  return <Dropdown trigger={['click']} open={open} onOpenChange={setOpen} popupRender={() => content} placement="bottomRight">
     <Badge count={notes.unread} size="small" offset={[-2, 2]}><Badge dot={hasActive || state.error}><Button className="es-header-control" icon={<BellOutlined />} aria-label={t('nav.taskCenter.title', { defaultValue: '任务中心' })} /></Badge></Badge>
  </Dropdown>;
}


function requestStateLabel(state?: string | null): string | null {
  if (!state) return null;
  if (state === 'PENDING' || state === 'pending') return '待处理';
  if (state === 'EXPIRED' || state === 'expired') return '已过期';
  if (state === 'ANSWERED' || state === 'SKIPPED' || state === 'REJECTED') return '已回答';
  if (state === 'approved' || state === 'rejected') return '已处理';
  return state;
}

function NotificationRow({ item, onClose, onRead }: { item: ChatNotification; onClose: () => void; onRead: () => void }) {
  const unread = item.state === 'UNREAD';
  const href = item.sessionId ? `/ai/chat?session=${encodeURIComponent(item.sessionId)}` : '/ai/approval';
  const state = requestStateLabel(item.requestState);
  const icon = item.kind === 'RUN_FAILED' ? <CloseCircleOutlined />
    : item.kind === 'QUESTION_PENDING' ? <MessageOutlined />
      : item.kind === 'APPROVAL_PENDING' ? <SafetyOutlined /> : <CheckCircleOutlined />;
  return <Link className={`task-center-notification${unread ? ' is-unread' : ''}`} to={href}
    onClick={() => { onRead(); onClose(); }}>
    {icon}
    <span className="task-center-main">
      <strong>{item.title}{state ? ` · ${state}` : ''}</strong>
      <small>{item.body || ''}</small>
      <small>{dayjs(item.createdAtEpochMs ?? item.createdAt).format('MM-DD HH:mm')}</small>
    </span>
    {unread && <span className="task-center-unread-dot" aria-hidden="true" />}
  </Link>;
}
