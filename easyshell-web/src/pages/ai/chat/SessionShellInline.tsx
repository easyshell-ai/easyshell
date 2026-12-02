import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Tabs, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatTrace, getChildChatSessions } from '../../../api/ai';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { getTaskDetail } from '../../../api/task';
import { getSessionEpoch } from '../../../api/request';
import type { SessionApproval } from '../../../api/ai';
import type { ChatTraceEntry, TaskDetail } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { riskLevelMap } from '../../../utils/status';
import { ApprovalScriptDetails } from './components';

interface ShellRow { id: number; command: string; status: string; taskId?: string; source?: string; }
interface ChildRow { id: string; title: string; agentName?: string; }
interface ParsedToolResult { status: string; taskId?: string; confirmationTaskId?: string; }
interface CachedShellSession { rows: ShellRow[]; history: ApprovalHistoryItem[]; childRows: ChildRow[]; }

const SHELL_TOOL_NAMES = new Set(['executeScript', 'createTask']);
const TASK_ID_RE = /task_[a-f0-9]{16}/;
const shellTaskDetailCache = new Map<string, TaskDetail>();
const SHELL_TASK_CACHE_MAX = 150;
const sessionShellCache = new Map<string, CachedShellSession>();
const SESSION_SHELL_CACHE_MAX = 30;
const IN_FLIGHT_SHELL_STATUSES = new Set(['PENDING', 'RUNNING', 'DISPATCHED', 'PENDING_CONFIRMATION', 'NOT_EXECUTED']);

function taskStatusLabel(status?: number | null): string {
  switch (status) {
    case 0: return 'PENDING';
    case 1: return 'RUNNING';
    case 2: return 'SUCCESS';
    case 3: return 'PARTIAL';
    case 4: return 'FAILED';
    case 5: return 'CANCELLED';
    case 6: return 'PENDING_CONFIRMATION';
    case 7: return 'UNKNOWN';
    default: return 'RECORDED';
  }
}

function isTerminalTaskDetail(detail?: TaskDetail | null): boolean {
  const status = detail?.task?.status;
  if (status == null) return false;
  if (status === 6) {
    const cStatus = (detail?.confirmation?.status || detail?.task?.approvalStatus || '').toLowerCase();
    return cStatus === 'rejected' || cStatus === 'expired';
  }
  return status >= 2;
}

async function fetchTaskDetailCached(taskId: string): Promise<TaskDetail | null> {
  const cached = shellTaskDetailCache.get(taskId);
  if (isTerminalTaskDetail(cached)) {
    return cached!;
  }
  try {
    const res = await getTaskDetail(taskId);
    if (res.code === 200 && res.data) {
      if (shellTaskDetailCache.size >= SHELL_TASK_CACHE_MAX) {
        const first = shellTaskDetailCache.keys().next().value;
        if (first) shellTaskDetailCache.delete(first);
      }
      shellTaskDetailCache.set(taskId, res.data);
      return res.data;
    }
  } catch { /* best-effort hydration for task statuses */ }
  return cached ?? null;
}

async function resolveLiveTask(taskId: string): Promise<{ status: string; detail: TaskDetail | null; resolvedTaskId: string }> {
  const detail = await fetchTaskDetailCached(taskId);
  if (!detail) return { status: 'RECORDED', detail: null, resolvedTaskId: taskId };
  const dispatchedId = detail.confirmation?.dispatchedTaskId;
  if (dispatchedId && dispatchedId !== taskId) {
    const dispatched = await fetchTaskDetailCached(dispatchedId);
    if (dispatched?.task?.status != null) {
      return { status: taskStatusLabel(dispatched.task.status), detail: dispatched, resolvedTaskId: dispatchedId };
    }
    return { status: 'RUNNING', detail, resolvedTaskId: dispatchedId };
  }
  const confirmStatus = (detail.confirmation?.status || detail.task?.approvalStatus || '').toLowerCase();
  if (detail.task?.status === 6) {
    if (confirmStatus === 'rejected') return { status: 'REJECTED', detail, resolvedTaskId: taskId };
    if (confirmStatus === 'expired') return { status: 'EXPIRED', detail, resolvedTaskId: taskId };
    return { status: 'PENDING_CONFIRMATION', detail, resolvedTaskId: taskId };
  }
  return {
    status: detail.task?.status != null ? taskStatusLabel(detail.task.status) : 'RECORDED',
    detail,
    resolvedTaskId: taskId,
  };
}

function sameJson<T>(previous: T, next: T): boolean {
  if (Object.is(previous, next)) return true;
  try {
    return JSON.stringify(previous) === JSON.stringify(next);
  } catch {
    return false;
  }
}

function parseCommand(value?: string): string {
  if (!value) return '';
  try {
    const parsed = JSON.parse(value);
    const command = parsed?.scriptContent ?? parsed?.command ?? parsed?.cmd;
    return typeof command === 'string' ? command : '';
  } catch { return ''; }
}

function parseStatus(value?: string): ParsedToolResult {
  if (!value) return { status: 'PENDING' };
  try {
    const parsed = JSON.parse(value);
    const taskId = typeof parsed?.taskId === 'string' ? parsed.taskId : undefined;
    const confirmationTaskId = typeof parsed?.confirmationTaskId === 'string' ? parsed.confirmationTaskId : undefined;
    if (typeof parsed?.status === 'string') {
      const status = /^[A-Z][A-Z0-9_]*$/.test(parsed.status) ? parsed.status : 'RECORDED';
      return { status, taskId, confirmationTaskId };
    }
    if (typeof parsed?.status === 'number') {
      return { status: taskStatusLabel(parsed.status), taskId, confirmationTaskId };
    }
    return { status: 'RECORDED', taskId, confirmationTaskId };
  } catch {
    // Plain-text tool output has no stable status contract. The task id remains a stable
    // reference, and live task detail hydration below is the only status source.
    const match = value.match(TASK_ID_RE);
    return { status: 'RECORDED', taskId: match ? match[0] : undefined };
  }
}

function resultPriority(result: ParsedToolResult): number {
  if (result.taskId) return 4;
  if (result.confirmationTaskId) return 3;
  if (result.status !== 'NOT_EXECUTED' && result.status !== 'WAITING_CONFIRMATION' && result.status !== 'PENDING') return 2;
  return 1;
}

function pickBetterResult(existing: ParsedToolResult | undefined, incoming: ParsedToolResult): ParsedToolResult {
  if (!existing) return incoming;
  return resultPriority(incoming) >= resultPriority(existing) ? incoming : existing;
}

function statusDotState(status: string): 'done' | 'failed' | 'pending' {
  if (status === 'SUCCESS' || status === 'COMPLETED' || status === 'RECORDED') return 'done';
  if (status === 'FAILED' || status === 'CANCELLED' || status === 'REJECTED' || status === 'EXPIRED') return 'failed';
  return 'pending';
}

const SHELL_STATUS_KEYS: Record<string, string> = {
  PENDING: 'workspace.shellStatus.pending',
  RUNNING: 'workspace.shellStatus.running',
  DISPATCHED: 'workspace.shellStatus.running',
  SUCCESS: 'workspace.shellStatus.success',
  COMPLETED: 'workspace.shellStatus.success',
  PARTIAL: 'workspace.shellStatus.partial',
  FAILED: 'workspace.shellStatus.failed',
  CANCELLED: 'workspace.shellStatus.cancelled',
  REJECTED: 'workspace.shellStatus.rejected',
  EXPIRED: 'workspace.shellStatus.expired',
  PENDING_CONFIRMATION: 'workspace.shellStatus.awaitingApproval',
  WAITING_CONFIRMATION: 'workspace.shellStatus.awaitingApproval',
  NOT_EXECUTED: 'workspace.shellStatus.awaitingApproval',
  UNKNOWN: 'workspace.shellStatus.unknown',
  RECORDED: 'workspace.shellStatus.recorded',
};

function formatShellStatus(status: string, t: (key: string) => string): string {
  const key = SHELL_STATUS_KEYS[status];
  return key ? t(key) : status;
}

function stateTone(state?: string | null) {
  if (state === 'SUCCESS' || state === 'approved' || state === 'COMPLETED') return 'green';
  if (state === 'FAILED' || state === 'rejected' || state === 'REJECTED') return 'red';
  if (state === 'PENDING_CONFIRMATION' || state === 'pending' || state === 'expired' || state === 'EXPIRED' || state === 'PARTIAL') return 'orange';
  return 'default';
}

const SessionShellInline = React.memo(function SessionShellInline({
  sessionId, isStreaming = false, approvals, approvalLoading, decidingTaskIds, onApprove, onReject,
}: {
  sessionId: string | null;
  isStreaming?: boolean;
  approvals: SessionApproval[];
  approvalLoading: boolean;
  decidingTaskIds?: ReadonlySet<string>;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
}) {
  const { t } = useTranslation();
  const cachedInitial = sessionId ? sessionShellCache.get(sessionId) : undefined;
  const [rows, setRows] = useState<ShellRow[]>(() => cachedInitial?.rows ?? []);
  const [history, setHistory] = useState<ApprovalHistoryItem[]>(() => cachedInitial?.history ?? []);
  const [childRows, setChildRows] = useState<ChildRow[]>(() => cachedInitial?.childRows ?? []);
  const [failed, setFailed] = useState(false);
  const inFlightRef = useRef(false);
  const sessionRef = useRef(sessionId);
  useLayoutEffect(() => { sessionRef.current = sessionId; }, [sessionId]);

  const load = useCallback(async () => {
    if (!sessionId) { setRows([]); setHistory([]); setChildRows([]); return; }
    if (inFlightRef.current) return;
    inFlightRef.current = true;
    const epoch = getSessionEpoch();
    try {
      const [children, approvalHistory] = await Promise.all([
        getChildChatSessions(sessionId), getSessionApprovalHistory(sessionId),
      ]);
      if (epoch !== getSessionEpoch() || sessionRef.current !== sessionId) return;
      const childSessions = children.code === 200 ? (children.data || []) : [];
      const traces = await Promise.all([
        { sessionId, label: '' },
        ...childSessions.map(child => ({ sessionId: child.id, label: child.agentName || child.title || child.id })),
      ].map(async source => ({ ...source, response: await getChatTrace(source.sessionId) })));
      if (epoch !== getSessionEpoch() || sessionRef.current !== sessionId) return;
      const allRows: ShellRow[] = [];
      const orphanResults: Array<{ id: number; taskId: string; status: string; source: string }> = [];
      for (const trace of traces) {
        const entries: ChatTraceEntry[] = trace.response.code === 200 ? (trace.response.data || []) : [];
        const resultsByKey = new Map<string, ParsedToolResult>();
        const callKeys = new Set<string>();
        for (const entry of entries) {
          if (entry.role === 'tool_result' && entry.toolResult && entry.iteration != null && entry.toolName) {
            const key = `${entry.iteration}:${entry.toolName}`;
            const parsed = parseStatus(entry.toolResult);
            resultsByKey.set(key, pickBetterResult(resultsByKey.get(key), parsed));
          }
          if (entry.role === 'tool_call' && entry.iteration != null && entry.toolName) {
            callKeys.add(`${entry.iteration}:${entry.toolName}`);
          }
        }
        const rawSource = trace.label || entries.find(entry => entry.agentName)?.agentName || '';
        const source = rawSource ? maskChatSecrets(rawSource) : '';
        for (const entry of entries) {
          if (entry.role === 'tool_call' && entry.toolName && SHELL_TOOL_NAMES.has(entry.toolName)) {
            const command = parseCommand(entry.toolArgs);
            if (!command) continue;
            const parsed = resultsByKey.get(`${entry.iteration}:${entry.toolName}`) ?? { status: 'PENDING' };
            allRows.push({
              id: entry.id,
              command: maskChatSecrets(command),
              status: parsed.status,
              taskId: parsed.taskId ?? parsed.confirmationTaskId,
              source,
            });
          } else if (entry.role === 'tool_result' && entry.toolName && SHELL_TOOL_NAMES.has(entry.toolName)
            && !callKeys.has(`${entry.iteration}:${entry.toolName}`)) {
            const parsed = parseStatus(entry.toolResult);
            const lookupTaskId = parsed.taskId ?? parsed.confirmationTaskId;
            if (lookupTaskId) {
              orphanResults.push({ id: entry.id, taskId: lookupTaskId, status: parsed.status, source });
            }
          }
        }
      }

      // Hydrate live task statuses for all recent rows that carry a taskId (and orphan historical results).
      const uniqueTaskIds = new Set<string>();
      for (const row of allRows.slice(-40)) {
        if (row.taskId) uniqueTaskIds.add(row.taskId);
      }
      for (const orphan of orphanResults.slice(-20)) {
        uniqueTaskIds.add(orphan.taskId);
      }
      const liveByTaskId = new Map<string, { status: string; detail: TaskDetail | null; resolvedTaskId: string }>();
      if (uniqueTaskIds.size > 0) {
        const entries = await Promise.all(Array.from(uniqueTaskIds).map(async taskId => [
          taskId,
          await resolveLiveTask(taskId),
        ] as const));
        if (epoch !== getSessionEpoch() || sessionRef.current !== sessionId) return;
        for (const [taskId, resolved] of entries) {
          liveByTaskId.set(taskId, resolved);
        }
      }

      for (const row of allRows) {
        if (!row.taskId) continue;
        const resolved = liveByTaskId.get(row.taskId);
        if (resolved?.detail) {
          row.status = resolved.status;
          row.taskId = resolved.resolvedTaskId;
        }
      }
      for (const orphan of orphanResults.slice(-20)) {
        const resolved = liveByTaskId.get(orphan.taskId);
        const detail = resolved?.detail;
        const script = detail?.confirmation?.scriptPreview || detail?.task?.scriptContent || detail?.task?.name || '';
        if (!script) continue;
        allRows.push({
          id: orphan.id,
          command: maskChatSecrets(script),
          status: resolved?.status ?? orphan.status,
          taskId: resolved?.resolvedTaskId ?? orphan.taskId,
          source: orphan.source,
        });
      }

      const nextRows = allRows.sort((a, b) => a.id - b.id).slice(-100).reverse();
      const nextChildren = childSessions.map(child => ({
        id: child.id,
        title: maskChatSecrets(child.title || child.id),
        agentName: child.agentName ? maskChatSecrets(child.agentName) : undefined,
      }));
      const nextHistory = approvalHistory.code === 200 ? (approvalHistory.data || []) : [];
      const nextFailed = children.code !== 200 || approvalHistory.code !== 200 || traces.some(trace => trace.response.code !== 200);

      if (sessionShellCache.size >= SESSION_SHELL_CACHE_MAX && !sessionShellCache.has(sessionId)) {
        const first = sessionShellCache.keys().next().value;
        if (first) sessionShellCache.delete(first);
      }
      sessionShellCache.set(sessionId, { rows: nextRows, history: nextHistory, childRows: nextChildren });

      setRows(previous => sameJson(previous, nextRows) ? previous : nextRows);
      setChildRows(previous => sameJson(previous, nextChildren) ? previous : nextChildren);
      setHistory(previous => sameJson(previous, nextHistory) ? previous : nextHistory);
      setFailed(previous => previous === nextFailed ? previous : nextFailed);
    } catch {
      if (epoch === getSessionEpoch() && sessionRef.current === sessionId) setFailed(true);
    } finally {
      inFlightRef.current = false;
    }
  }, [sessionId]);

  useEffect(() => {
    const cached = sessionId ? sessionShellCache.get(sessionId) : undefined;
    setRows(cached?.rows ?? []);
    setHistory(cached?.history ?? []);
    setChildRows(cached?.childRows ?? []);
    setFailed(false);
    void load();
  }, [sessionId, load]);

  const hasInFlightRows = useMemo(
    () => rows.some(row => IN_FLIGHT_SHELL_STATUSES.has(row.status)),
    [rows],
  );

  useEffect(() => {
    if (!sessionId) return;
    const poll = () => { if (!document.hidden) void load(); };
    const timer = window.setInterval(poll, isStreaming || hasInFlightRows ? 5000 : 15000);
    const onVisibility = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [sessionId, isStreaming, hasInFlightRows, load]);

  const uniqueApprovals = useMemo(() => {
    const byId = new Map<string, SessionApproval>();
    for (const item of approvals) byId.set(item.id, item);
    return [...byId.values()];
  }, [approvals]);

  // Reuse the same pending-authority rule as the main timeline: a terminal approval is
  // history, not a card in the pending dock. Some older snapshots returned both.
  const pendingApprovals = useMemo(() => uniqueApprovals.filter(item => {
    const approval = (item.approvalStatus || '').toLowerCase();
    const confirmation = (item.confirmationStatus || '').toLowerCase();
    if (approval && approval !== 'pending') return false;
    if (confirmation && confirmation !== 'pending' && confirmation !== 'pending_confirmation') return false;
    return true;
  }), [uniqueApprovals]);

  const approvalSignature = useMemo(
    () => pendingApprovals.map(item => `${item.id}:${item.approvalStatus || ''}:${item.confirmationStatus || ''}:${item.dispatchedTaskId || ''}`).join('|'),
    [pendingApprovals],
  );
  const prevApprovalSignatureRef = useRef(approvalSignature);
  useEffect(() => {
    if (prevApprovalSignatureRef.current !== approvalSignature) {
      prevApprovalSignatureRef.current = approvalSignature;
      if (sessionId) void load();
    }
  }, [approvalSignature, sessionId, load]);

  const wasStreamingRef = useRef(isStreaming);
  useEffect(() => {
    const ended = wasStreamingRef.current && !isStreaming;
    wasStreamingRef.current = isStreaming;
    if (ended && sessionId) void load();
  }, [isStreaming, sessionId, load]);

  const approved = useMemo(() => history.filter(item => {
    const status = (item.approvalStatus || '').toLowerCase();
    if (status) return status !== 'pending';
    return !['PENDING', 'PENDING_CONFIRMATION', 'UNKNOWN'].includes(item.state);
  }), [history]);

  const tabItems = useMemo(() => {
    const commands = <div className="workspace-shell-tab-body">
      {!rows.length ? <Typography.Text type="secondary">{t('workspace.noShellHistory')}</Typography.Text>
        : <div className="workspace-shell-list">{rows.map(row => <div className="workspace-shell-item" key={`${row.id}-${row.taskId || ''}`}>
          <div className="workspace-shell-meta">
            <span className="workspace-shell-status" data-state={statusDotState(row.status)} />
            <span>{formatShellStatus(row.status, t)}</span>
            {row.source && <span className="workspace-shell-source">{row.source}</span>}
          </div>
          <pre className="workspace-shell-command">{row.command}</pre>
        </div>)}</div>}
    </div>;

    const approvalsPane = <div className="workspace-shell-tab-body">
      <div className="workspace-shell-subhead">
        <span>{t('workspace.pendingApprovalsTitle')}</span>
        <Tag>{pendingApprovals.length}</Tag>
      </div>
      {!pendingApprovals.length ? <Typography.Text type="secondary">{t('workspace.noPendingApprovals')}</Typography.Text>
        : <div className="workspace-approval-list">{pendingApprovals.map(approval => <div key={approval.id} className="workspace-approval-card">
          <div style={{ fontWeight: 600, overflowWrap: 'anywhere' }}>{maskChatSecrets(approval.name)}</div>
          <div className="workspace-shell-meta" style={{ marginTop: 4 }}>
            {approval.riskLevel && <Tag color={riskLevelMap[approval.riskLevel]?.color || 'warning'}>{t(riskLevelMap[approval.riskLevel]?.text || approval.riskLevel)}</Tag>}
            <span className="workspace-shell-status" data-state="pending" />
          </div>
          <div style={{ marginTop: 4 }}>
            <ApprovalScriptDetails taskId={approval.id} />
          </div>
          <div style={{ display: 'flex', gap: 6, marginTop: 6 }}>
            <Button size="small" type="primary"
              loading={decidingTaskIds ? decidingTaskIds.has(approval.id) : approvalLoading}
              disabled={approval.canConfirm !== true}
              title={approval.canConfirm !== true ? t('task.confirmation.unavailable') : undefined}
              onClick={() => onApprove(approval.id)}>
              {t('workspace.approveAndContinue')}
            </Button>
            <Button size="small" danger
              loading={decidingTaskIds ? decidingTaskIds.has(approval.id) : approvalLoading}
              onClick={() => onReject(approval.id)}>
              {t('workspace.reject')}
            </Button>
          </div>
        </div>)}</div>}
      <div className="workspace-shell-subhead" style={{ marginTop: 12 }}>
        <span>{t('workspace.approved')}</span>
        <Tag>{approved.length}</Tag>
      </div>
      {!approved.length ? <Typography.Text type="secondary">{t('workspace.noApproved')}</Typography.Text>
        : <div className="workspace-approval-list">{approved.map(item => <div key={item.taskId} className="workspace-shell-item">
          <div className="workspace-shell-meta">
            <Tag color={stateTone(item.approvalStatus || item.state)}>{item.approvalStatus || item.state}</Tag>
            {item.riskLevel && <Tag color={riskLevelMap[item.riskLevel]?.color || 'default'}>{t(riskLevelMap[item.riskLevel]?.text || item.riskLevel)}</Tag>}
          </div>
          <div style={{ marginTop: 3, overflowWrap: 'anywhere' }}>{maskChatSecrets(item.name || item.taskId)}</div>
        </div>)}</div>}
    </div>;

    const childrenPane = <div className="workspace-shell-tab-body">
      {!childRows.length ? <Typography.Text type="secondary">{t('workspace.noChildAgents')}</Typography.Text>
        : <div className="workspace-shell-tool-list">{childRows.map(row => <div className="workspace-shell-tool" key={row.id}>
          <span className="workspace-shell-status" data-state="done" />
          <span>{row.title}</span>
          {row.agentName && <span className="workspace-shell-source">{row.agentName}</span>}
        </div>)}</div>}
    </div>;

    return [
      { key: 'commands', label: `${t('workspace.commandsTab')} ${rows.length}`, children: commands },
      { key: 'approvals', label: `${t('workspace.approvalsTab')} ${pendingApprovals.length + approved.length}`, children: approvalsPane },
      { key: 'children', label: `${t('workspace.childAgents')} ${childRows.length}`, children: childrenPane },
    ];
  }, [rows, pendingApprovals, approved, childRows, approvalLoading, decidingTaskIds, onApprove, onReject, t]);

  return <aside className="workspace-info-panel workspace-shell-column" aria-label={t('workspace.shellExecution')}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.shellExecution')}</Typography.Text>
      <Tag>{rows.length + pendingApprovals.length}</Tag>
    </div>
    {failed && <Alert type="warning" showIcon title={t('workspace.shellHistoryFailed')} />}
    <Tabs size="small" className="workspace-shell-tabs" defaultActiveKey="commands" items={tabItems} />
  </aside>;
});

export default SessionShellInline;
