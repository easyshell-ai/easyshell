import {
  ArrowRightOutlined, BellOutlined, CheckCircleOutlined, CheckOutlined, ClockCircleOutlined,
  CloseCircleOutlined, CloseOutlined, ExclamationCircleOutlined, LineChartOutlined, LoadingOutlined,
  MessageOutlined, RadarChartOutlined, ReloadOutlined, SafetyOutlined, SecurityScanOutlined,
} from '@ant-design/icons';
import { Alert, Badge, Button, Empty, Pagination, Segmented, Spin, Tabs, Tag, Tooltip } from 'antd';
import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';
import type { Task } from '../../types';
import type { WorkflowRunControlSummary } from '../../pages/workflow/types';
import { provisionStatusMap, taskStatusMap } from '../../utils/status';
import { Link, useLocation } from 'react-router-dom';

import './TaskCenter.css';
import { useChatNotifications } from '../../hooks/useChatNotifications';
import {
  resolveApprovalNotificationPath, resolveInspectionNotificationPath, resolveOpsNotificationPath, resolveSecurityNotificationPath,
  type ChatNotification, type NotificationView,
} from '../../api/notifications';
import { isGeneratingExperience } from '../../api/memory';
import { KNOWLEDGE_EXPERIENCE_PATH } from '../../router/paths';
import { attemptOperationKey } from '../../pages/host/provisionHistoryPresentation';
import { localizeMonitorNotice, localizeOperationsNotice } from './operationsNotifications';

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

function TasksPane({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  const [view, setView] = useState<View>('active');
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [state, setState] = useState<Snapshot>({ entries: [], approvals: 0, pages: 1, error: false });
  const [epoch] = useState(getSessionEpoch);
  const retry = useRef<(() => void) | null>(null);

  useEffect(() => {
    let active = true;
    let busy = false;
    const current = () => active && epoch === getSessionEpoch();
    const refresh = async () => {
      if (!current() || document.visibilityState === 'hidden' || busy) return;
      busy = true;
      try {
        const next = await loadCenter(view, page);
        if (current()) setState(next);
      } catch {
        if (current()) setState(previous => ({ ...previous, error: true }));
      } finally {
        busy = false;
        if (current()) setLoading(false);
      }
    };
    retry.current = () => {
      if (!busy && current() && document.visibilityState !== 'hidden') {
        setLoading(true);
        void refresh();
      }
    };
    void refresh();
    const timer = window.setInterval(() => void refresh(), 30000);
    const onVisibility = () => { if (document.visibilityState === 'visible') void refresh(); };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      active = false;
      retry.current = null;
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [epoch, view, page]);

  return <div className="task-center-tasks-pane">
    <div className="task-center-tabbar">
      <Segmented size="small" value={view} onChange={next => { setLoading(true); setState({ entries: [], approvals: 0, pages: 1, error: false }); setView(next as View); setPage(0); }}
        options={[
          { value: 'active', label: t('nav.taskCenter.active') },
          { value: 'completed', label: t('nav.taskCenter.completed') },
          { value: 'history', label: t('nav.taskCenter.history') },
        ]} />
    </div>
    {state.error && <Alert type="error" showIcon title={t('nav.taskCenter.loadFailed')} action={<Button size="small" onClick={() => retry.current?.()}>{t('common.refresh')}</Button>} />}
    {!!state.approvals && <div className="task-center-pending">
      <ExclamationCircleOutlined />
      <span>{t('nav.taskCenter.pendingApprovals', { count: state.approvals })}</span>
      <Link to="/approvals" onClick={onClose}>{t('nav.taskCenter.riskReview')}</Link>
    </div>}
    <Spin spinning={loading}>
      <div className="task-center-items">
        {!loading && !state.entries.length && !state.error && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('nav.taskCenter.empty')} />}
        {state.entries.map(entry => <Link className="task-center-item" key={entry.key} to={entry.href} onClick={onClose}>
          {entry.review ? <ExclamationCircleOutlined /> : entry.active ? <LoadingOutlined /> : <CheckCircleOutlined />}
          <span className="task-center-main"><strong>{entry.key.startsWith('task-') ? entry.name : `${t('nav.taskCenter.workflowRun')} ${entry.name}`}</strong><small>{t(entry.statusKey, { defaultValue: t('common.unknown') })} · {dayjs(entry.createdAt).format('MM-DD HH:mm')}</small></span>
          {entry.progress && <Tag>{entry.progress}</Tag>}
          {!entry.progress && entry.active && <ClockCircleOutlined />}
        </Link>)}
      </div>
      {state.pages > 1 && <Pagination size="small" simple current={page + 1} total={state.pages * 5} pageSize={5} onChange={next => {
        if (next === page + 1) return;
        setLoading(true);
        setState({ entries: [], approvals: 0, pages: state.pages, error: false });
        setPage(next - 1);
      }} />}
    </Spin>
  </div>;
}

export default function TaskCenter() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  return <CenterPanel key={epoch} />;
}

function CenterPanel() {
  const { t } = useTranslation();
  const location = useLocation();
  const session = new URLSearchParams(location.search).get('session');
  const [open, setOpen] = useState(false);
  const [mainView, setMainView] = useState<MainView>('notifications');
  const [filter, setFilter] = useState<NotificationView>('unread');
  const notes = useChatNotifications(session, open && mainView === 'notifications' ? filter : null);
  const panelRef = useRef<HTMLDivElement>(null);
  const bellRef = useRef<HTMLButtonElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const close = () => setOpen(false);
  const dismiss = useCallback(() => {
    setOpen(false);
    bellRef.current?.focus();
  }, []);

  useEffect(() => {
    if (!open) return;
    panelRef.current?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') dismiss();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, dismiss]);

  const refresh = () => {
    if (listRef.current) listRef.current.scrollTop = 0;
    void notes.refresh();
  };
  const notificationsPane = open && mainView === 'notifications' && <div className="task-center-notifications">
    <div className="task-center-notifications-head">
      <Segmented value={filter} onChange={setFilter} aria-label={t('nav.taskCenter.notifications')}
        options={[
          { value: 'unread', label: t('nav.taskCenter.unread') },
          { value: 'all', label: t('nav.taskCenter.all') },
        ]} />
      {notes.unread > 0 && <Tooltip title={t('nav.taskCenter.readAll')}>
        <Button className="task-center-read-all" type="text" icon={<CheckOutlined />} loading={notes.saving}
          aria-label={t('nav.taskCenter.readAll')} onClick={() => void notes.markAllRead()}>
          <span className="task-center-read-label">{t('nav.taskCenter.readAll')}</span>
        </Button>
      </Tooltip>}
      <Tooltip title={t('common.refresh')}>
        <Button type="text" icon={<ReloadOutlined spin={notes.loading && !notes.appending} />}
          aria-label={t('common.refresh')} disabled={notes.saving} onClick={refresh} />
      </Tooltip>
    </div>
    {notes.readError && <Alert type="error" showIcon title={t('nav.taskCenter.readFailed')} />}
    <div className="task-center-items" ref={listRef} key={filter} aria-busy={notes.loading}>
      {notes.loadError === 'first' && <Alert type="error" showIcon title={t('nav.taskCenter.notificationsFailed')}
        action={<Button size="small" onClick={refresh}>{t('common.retry')}</Button>} />}
      {!notes.loaded && !notes.loadError && <div className="task-center-placeholder"><Spin /></div>}
      {notes.loaded && !notes.items.length && !notes.loadError && <div className="task-center-placeholder" role="status">
        {filter === 'unread' ? <CheckCircleOutlined /> : <BellOutlined />}
        <span>{t(filter === 'unread' ? 'nav.taskCenter.noUnread' : 'nav.taskCenter.noNotifications')}</span>
        {filter === 'unread' && <Button type="link" onClick={() => setFilter('all')}>{t('nav.taskCenter.viewAll')}</Button>}
      </div>}
      {notes.items.map(item => <NotificationRow key={item.id} item={item} onClose={close} onRead={() => void notes.markRead(item.id)} />)}
      {notes.loadError === 'more' && <div role="alert" className="task-center-load-error">{t('nav.taskCenter.notificationsFailed')}</div>}
      {notes.hasMore && <Button type="text" block className="task-center-load-more" loading={notes.appending}
        disabled={notes.saving} onClick={() => void notes.loadMore()}>
        {t(notes.loadError === 'more' ? 'common.retry' : 'nav.taskCenter.loadMore')}
      </Button>}
    </div>
  </div>;

  const content = open && <div
    ref={panelRef}
    className="task-center-panel"
    role="dialog"
    aria-modal="false"
    aria-label={t('nav.taskCenter.notifications')}
    tabIndex={-1}
  >
    <Tabs
      className="task-center-tabs"
      classNames={{ body: 'task-center-tabs-body', content: 'task-center-tabs-content' }}
      activeKey={mainView}
      onChange={key => setMainView(key as MainView)}
      size="small"
      tabBarExtraContent={<Button type="text" aria-label={t('common.close')} icon={<CloseOutlined />} onClick={dismiss} />}
      items={[
        {
          key: 'notifications',
          label: <span>{t('nav.taskCenter.notifications')}{notes.unread > 0 && <span className="task-center-count">{notes.unread}</span>}</span>,
          children: notificationsPane,
        },
        { key: 'tasks', label: t('taskCenter.tasks'), children: mainView === 'tasks' && <TasksPane onClose={close} /> },
      ]}
    />
    <div className="task-center-footer">
      <Link to="/task" onClick={close}>{t('nav.taskCenter.title')} <ArrowRightOutlined aria-hidden /></Link>
    </div>
  </div>;
  return <>
    <Badge
      count={notes.unread}
      size="small"
      offset={[-2, 2]}
    >
      <Button
        ref={bellRef}
        className="es-header-control"
        type="text"
        icon={<BellOutlined />}
        aria-label={t('nav.taskCenter.notifications')}
        aria-description={t('nav.taskCenter.unreadCount', { count: notes.unread })}
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          setMainView('notifications');
          setFilter('unread');
          setOpen(value => !value);
        }}
      />
    </Badge>
    {open && createPortal(
      <div
        className="task-center-overlay"
        onMouseDown={event => {
          if (event.target === event.currentTarget) dismiss();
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
  if (item.kind === 'INSPECTION_DECISION_UNKNOWN') {
    return { title: t('notifications.inspectionDecisionUnknown.title'), body: t('reports.postprocessStates.decision_unknown') };
  }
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
    return localizeOperationsNotice(item, t);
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
    return localizeMonitorNotice(item, t);
  }
  return { title: item.title, body: item.body || null };
}

function NotificationRow({ item, onClose, onRead }: { item: ChatNotification; onClose: () => void; onRead: () => void }) {
  const { t } = useTranslation();
  const unread = item.state === 'UNREAD';
  const relatedHref = resolveInspectionNotificationPath(item) ?? resolveApprovalNotificationPath(item)
    ?? resolveOpsNotificationPath(item) ?? resolveSecurityNotificationPath(item);
  const href = item.kind === 'EXPERIENCE_GENERATION' ? KNOWLEDGE_EXPERIENCE_PATH : relatedHref
    ?? (item.sessionId ? `/ai/chat?session=${encodeURIComponent(item.sessionId)}` : '/ai/approval');
  const requestState = requestStateKey(item.requestState);
  const state = requestState ? t(requestState) : null;
  const copy = localizedNotification(item, t);
  const icon = item.kind === 'EXPERIENCE_GENERATION'
    ? isGeneratingExperience(item.title) ? <LoadingOutlined /> : item.title === 'COMPLETED' ? <CheckCircleOutlined /> : <ExclamationCircleOutlined />
    : item.kind === 'AI_OPS' ? <RadarChartOutlined />
    : item.kind === 'INSPECTION_DECISION_UNKNOWN' ? <ExclamationCircleOutlined />
    : item.kind === 'MONITOR_ALERT' ? <LineChartOutlined />
    : item.kind === 'SECURITY_ALERT' ? <SecurityScanOutlined />
    : item.kind === 'RUN_FAILED' ? <CloseCircleOutlined />
      : item.kind === 'QUESTION_PENDING' ? <MessageOutlined />
        : item.kind === 'APPROVAL_PENDING' ? <SafetyOutlined /> : <CheckCircleOutlined />;
  return <Link className={`task-center-notification${unread ? ' is-unread' : ''}`} to={href}
    onClick={() => { if (unread) onRead(); onClose(); }}>
    <span className="task-center-notice-icon" aria-hidden="true">{icon}</span>
    <span className="task-center-main">
      <strong>{copy.title}</strong>
      {copy.body && <small className="notification-detail">{copy.body}</small>}
      <small className="notification-time">
        {state && <span>{state} · </span>}
        <time dateTime={item.createdAt}>{dayjs(item.createdAtEpochMs ?? item.createdAt).format('MM-DD HH:mm')}</time>
      </small>
    </span>
    {unread && <span className="task-center-unread-dot"><span className="es-sr-only">{t('nav.taskCenter.unread')}</span></span>}
  </Link>;
}
