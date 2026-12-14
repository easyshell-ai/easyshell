import { BellOutlined, CheckCircleOutlined, ClockCircleOutlined, CloseCircleOutlined, ExclamationCircleOutlined, LoadingOutlined, MessageOutlined, ReloadOutlined, SafetyOutlined, SecurityScanOutlined, LineChartOutlined } from '@ant-design/icons';
import { Alert, Badge, Button, Empty, Pagination, Segmented, Space, Spin, Tabs, Tag, Tooltip, theme } from 'antd';
import { useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';
import type { Task } from '../../types';
import type { WorkflowRunControlSummary } from '../../pages/workflow/types';
import { taskStatusMap } from '../../utils/status';
import { Link, useLocation } from 'react-router-dom';

import './TaskCenter.css';
import { useChatNotifications } from '../../hooks/useChatNotifications';
import { resolveOpsNotificationPath, resolveSecurityNotificationPath, type ChatNotification } from '../../api/notifications';
import { isGeneratingExperience } from '../../api/memory';
import { KNOWLEDGE_EXPERIENCE_PATH } from '../../router/paths';
import { attemptOperationKey } from '../../pages/host/provisionHistoryPresentation';
import { provisionStatusMap } from '../../utils/status';

type View = 'active' | 'completed' | 'history';
type MainView = 'notifications' | 'tasks';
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
  const [mainView, setMainView] = useState<MainView>('notifications');
  const [view, setView] = useState<View>('active');
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [state, setState] = useState<Snapshot>({ entries: [], approvals: 0, pages: 1, error: false });
  const [hasActive, setHasActive] = useState(false);
  const generation = useRef(0);
  const busy = useRef(false);
  // Closed bell still discovers background work, with bounded activity queries.
  const effectiveView = open && mainView === 'tasks' ? view : 'active';
  const effectivePage = open && mainView === 'tasks' ? page : 0;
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

  const panelRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return undefined;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setOpen(false);
    };
    window.addEventListener('keydown', onKeyDown);
    const timer = window.setTimeout(() => panelRef.current?.focus(), 0);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.clearTimeout(timer);
    };
  }, [open]);

  const notificationsPane = <div className="task-center-notifications">
    <div className="task-center-notifications-head">
      <span>{t('nav.taskCenter.notifications')}{notes.unread > 0 ? ` · ${notes.unread}` : ''}</span>
      <Space size={4}>
        {notes.unread > 0 && <Button type="link" size="small" onClick={() => void notes.markAllRead()}>{t('nav.taskCenter.readAll')}</Button>}
        <Tooltip title={t('common.refresh')}><Button type="text" size="small" icon={<ReloadOutlined />} aria-label={t('common.refresh')} onClick={() => void notes.refresh()} /></Tooltip>
      </Space>
    </div>
    {!notes.items.length && <div className="task-center-notification-empty">{t('nav.taskCenter.noNotifications')}</div>}
    {notes.items.slice(0, 8).map(item => <NotificationRow key={item.id} item={item} onClose={() => setOpen(false)} onRead={() => void notes.markRead([item.id])} />)}
  </div>;

  const tasksPane = <>
    <div className="task-center-tabbar">
      <Segmented size="small" value={view} onChange={next => { generation.current++; setState({ entries: [], approvals: 0, pages: 1, error: false }); setView(next as View); setPage(0); }}
        options={[
          { value: 'active', label: t('nav.taskCenter.active') },
          { value: 'completed', label: t('nav.taskCenter.completed') },
          { value: 'history', label: t('nav.taskCenter.history') },
        ]} />
    </div>
    {state.error && <Alert type="error" showIcon title={t('nav.taskCenter.loadFailed')} action={<Button size="small" onClick={() => void refresh()}>{t('common.refresh')}</Button>} />}
    {!!state.approvals && <div className="task-center-pending">
      <ExclamationCircleOutlined />
      <span>{t('nav.taskCenter.pendingApprovals', { count: state.approvals })}</span>
      <Link to="/approvals" onClick={() => setOpen(false)}>{t('nav.taskCenter.riskReview')}</Link>
    </div>}
    <Spin spinning={loading}>
      <div className="task-center-items">
        {!loading && !state.entries.length && !state.error && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('nav.taskCenter.empty')} />}
        {state.entries.map(entry => <Link className="task-center-item" key={entry.key} to={entry.href} onClick={() => setOpen(false)}>
          {entry.review ? <ExclamationCircleOutlined /> : entry.active ? <LoadingOutlined /> : <CheckCircleOutlined />}
          <span className="task-center-main"><strong>{entry.key.startsWith('task-') ? entry.name : `${t('nav.taskCenter.workflowRun')} ${entry.name}`}</strong><small>{t(entry.statusKey, { defaultValue: t('common.unknown') })} · {dayjs(entry.createdAt).format('MM-DD HH:mm')}</small></span>
          {entry.progress && <Tag>{entry.progress}</Tag>}
          {!entry.progress && entry.active && <ClockCircleOutlined />}
        </Link>)}
      </div>
      {state.pages > 1 && <Pagination size="small" simple current={page + 1} total={state.pages * 5} pageSize={5} onChange={next => { generation.current++; setState({ entries: [], approvals: 0, pages: state.pages, error: false }); setPage(next - 1); }} />}
    </Spin>
  </>;

  const content = <div
    ref={panelRef}
    className="task-center-panel"
    role="dialog"
    aria-modal="false"
    aria-label={t('nav.taskCenter.title')}
    tabIndex={-1}
    style={{ background: token.colorBgElevated, color: token.colorText }}
  >
    <Tabs
      activeKey={mainView}
      onChange={key => setMainView(key as MainView)}
      size="small"
      items={[
        {
          key: 'notifications',
          label: <span>{t('nav.taskCenter.notifications')}{notes.unread > 0 && <Badge count={notes.unread} size="small" style={{ marginInlineStart: 6 }} />}</span>,
          children: notificationsPane,
        },
        { key: 'tasks', label: t('nav.taskCenter.title'), children: tasksPane },
      ]}
    />
    <div className="task-center-footer">
      <Link to="/task" onClick={() => setOpen(false)}>{t('nav.taskCenter.title')}</Link>
    </div>
  </div>;
  return <>
    <Badge
      count={notes.unread > 0 ? notes.unread : 0}
      dot={notes.unread === 0 && (hasActive || notes.hasGeneratingExperience || state.error)}
      size="small"
      offset={[-2, 2]}
    >
      <Button
        className="es-header-control"
        type="text"
        icon={<BellOutlined />}
        aria-label={t('nav.taskCenter.title')}
        aria-expanded={open}
        onClick={() => setOpen(value => !value)}
      />
    </Badge>
    {open && createPortal(
      <div
        className="task-center-overlay"
        onMouseDown={event => {
          if (event.target === event.currentTarget) setOpen(false);
        }}
      >
        {content}
      </div>,
      document.body,
    )}
  </>;
}


function requestStateKey(state?: string | null): string | null {
  if (!state) return null;
  if (state === 'PENDING' || state === 'pending') return 'nav.taskCenter.requestState.pending';
  if (state === 'EXPIRED' || state === 'expired') return 'nav.taskCenter.requestState.expired';
  if (state === 'ANSWERED' || state === 'SKIPPED' || state === 'REJECTED') return 'nav.taskCenter.requestState.answered';
  if (state === 'approved' || state === 'rejected') return 'nav.taskCenter.requestState.handled';
  return null;
}


type NotificationTranslate = (key: string, options?: Record<string, unknown>) => string;

function hostOperationBody(item: ChatNotification, t: NotificationTranslate): string {
  const match = /^action=([A-Z_]+) target=(.+) status=([A-Z_]+)$/.exec((item.body || '').trim());
  if (!match) return item.body || '';
  const [, operation, target, status] = match;
  const hostActions = { RESTART_AGENT: 'restartAgent', REBOOT_HOST: 'rebootHost', SHUTDOWN_HOST: 'shutdownHost' } as const;
  const action = hostActions[operation as keyof typeof hostActions];
  const operationKey = action ? `hostLifecycle.actions.${action}` : attemptOperationKey(operation === 'DEPLOY' ? 'INSTALL' : operation);
  const actionStatus = ({ DONE: 'host.history.finalized', COMPLETED: 'status.task.success', SENT: 'status.task.running', ACCEPTED: 'status.task.running', UNKNOWN: 'host.history.unknownResult' } as Record<string, string>)[status];
  const statusKey = actionStatus ?? (Object.hasOwn(provisionStatusMap, status) ? provisionStatusMap[status].text : 'host.history.unknownResult');
  return `${t(operationKey)} · ${target} · ${t(statusKey)}`;
}

function localizedNotification(item: ChatNotification, t: NotificationTranslate): { title: string; body: string | null } {
  if (item.kind === 'EXPERIENCE_GENERATION') {
    const match = /^(\d+),(\d+),(\d+),(\d+)$/.exec(item.body ?? '');
    const [, total, saved, skipped, failed] = match ?? [];
    return {
      title: t(`knowledge.generation.${item.title}`, { defaultValue: t('knowledge.generateSummaries') }),
      body: match ? t('knowledge.generation.counts', { total, saved, skipped, failed }) : null,
    };
  }
  if (item.kind === 'RUN_COMPLETED') {
    return { title: t('notifications.runCompleted.title'), body: t('notifications.runCompleted.body') };
  }
  if (item.kind === 'RUN_FAILED') {
    return { title: t('notifications.runFailed.title'), body: t('notifications.runFailed.body') };
  }
  if (item.kind === 'QUESTION_PENDING') {
    return { title: t('notifications.questionPending.title'), body: item.body || null };
  }
  if (item.kind === 'APPROVAL_PENDING') {
    return { title: t('notifications.approvalPending.title'), body: t('notifications.approvalPending.body') };
  }
  if (item.kind === 'AI_OPS') {
    return { title: item.title || t('aiOps.incidents'), body: item.body || null };
  }
  if (item.kind === 'HOST_DEPLOY') {
    return { title: t('notifications.hostDeploy.title'), body: hostOperationBody(item, t) };
  }
  if (item.kind === 'HOST_ACTION') {
    return { title: t('notifications.hostAction.title'), body: hostOperationBody(item, t) };
  }
  if (item.kind === 'HOST_UNINSTALL') {
    return { title: t('notifications.hostUninstall.title'), body: hostOperationBody(item, t) };
  }
  if (item.kind === 'SECURITY_ALERT') {
    const requestId = item.requestId || '';
    const scan = /^security-scan:(\d+)$/.exec(requestId);
    const finding = /^security-finding:(\d+)$/.exec(requestId);
    return {
      title: t('notifications.security.title'),
      body: scan ? t('notifications.security.scanBody', { id: scan[1] })
        : finding ? t('notifications.security.findingBody')
          : t('notifications.security.body'),
    };
  }
  if (item.kind === 'MONITOR_ALERT') {
    const parsed = /^(.+?)\s+(GT|GTE|LT|LTE|EQ)\s+([\d.]+)[，,]\s*(?:当前\s*)?([\d.]+)$/.exec((item.body || '').trim());
    return {
      title: t('notifications.monitor.title'),
      body: parsed
        ? t('notifications.monitor.body', { metric: parsed[1], comparator: parsed[2], threshold: parsed[3], current: parsed[4] })
        : t('notifications.monitor.bodyGeneric'),
    };
  }
  return { title: item.title, body: item.body || null };
}

function NotificationRow({ item, onClose, onRead }: { item: ChatNotification; onClose: () => void; onRead: () => void }) {
  const { t } = useTranslation();
  const unread = item.state === 'UNREAD';
  const relatedHref = resolveOpsNotificationPath(item) ?? resolveSecurityNotificationPath(item);
  const href = item.kind === 'EXPERIENCE_GENERATION' ? KNOWLEDGE_EXPERIENCE_PATH : relatedHref
    ?? (item.sessionId ? `/ai/chat?session=${encodeURIComponent(item.sessionId)}` : '/ai/approval');
  const requestState = requestStateKey(item.requestState);
  const state = requestState ? t(requestState) : null;
  const copy = localizedNotification(item, t);
  const icon = item.kind === 'EXPERIENCE_GENERATION'
    ? isGeneratingExperience(item.title) ? <LoadingOutlined /> : item.title === 'COMPLETED' ? <CheckCircleOutlined /> : <ExclamationCircleOutlined />
    : item.kind === 'MONITOR_ALERT' || item.kind === 'AI_OPS' ? <LineChartOutlined />
    : item.kind === 'SECURITY_ALERT' ? <SecurityScanOutlined />
    : item.kind === 'RUN_FAILED' ? <CloseCircleOutlined />
      : item.kind === 'QUESTION_PENDING' ? <MessageOutlined />
        : item.kind === 'APPROVAL_PENDING' ? <SafetyOutlined /> : <CheckCircleOutlined />;
  return <Link className={`task-center-notification${unread ? ' is-unread' : ''}`} to={href}
    onClick={() => { onRead(); onClose(); }}>
    {icon}
    <span className="task-center-main">
      <strong>{copy.title}{state ? ` · ${state}` : ''}</strong>
      <small className="notification-detail">{copy.body || ''}</small>
      <small className="notification-time">{dayjs(item.createdAtEpochMs ?? item.createdAt).format('MM-DD HH:mm')}</small>
    </span>
    {unread && <span className="task-center-unread-dot" aria-hidden="true" />}
  </Link>;
}
