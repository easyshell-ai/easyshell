import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Spin, Tabs, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatTrace, getChildChatSessions } from '../../../api/ai';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { getSessionEpoch } from '../../../api/request';
import type { SessionApproval } from '../../../api/ai';
import type { ChatTraceEntry } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ApprovalScriptDetails } from './components';

interface ShellRow { id: number; command: string; status: string; taskId?: string; source?: string; }
interface ChildRow { id: string; title: string; agentName?: string; }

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

function parseStatus(value?: string): { status: string; taskId?: string } {
  if (!value) return { status: 'unknown' };
  try {
    const parsed = JSON.parse(value);
    const taskId = typeof parsed?.taskId === 'string' ? parsed.taskId : undefined;
    if (typeof parsed?.status === 'string') return { status: parsed.status, taskId };
    if (typeof parsed?.status === 'number') {
      return { status: parsed.status === 2 ? 'SUCCESS' : [3, 4].includes(parsed.status) ? 'FAILED' : 'RUNNING', taskId };
    }
    return { status: 'RECORDED', taskId };
  } catch { return { status: 'RECORDED' }; }
}

function stateTone(state?: string | null) {
  if (state === 'SUCCESS' || state === 'approved' || state === 'COMPLETED') return 'green';
  if (state === 'FAILED' || state === 'rejected') return 'red';
  if (state === 'PENDING_CONFIRMATION' || state === 'pending' || state === 'expired' || state === 'PARTIAL') return 'orange';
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
  const [rows, setRows] = useState<ShellRow[]>([]);
  const [history, setHistory] = useState<ApprovalHistoryItem[]>([]);
  const [childRows, setChildRows] = useState<ChildRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const inFlightRef = useRef(false);
  const sessionRef = useRef(sessionId);
  useLayoutEffect(() => { sessionRef.current = sessionId; }, [sessionId]);

  const load = useCallback(async () => {
    if (!sessionId) { setRows([]); setHistory([]); setChildRows([]); setLoading(false); return; }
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
      for (const trace of traces) {
        const entries: ChatTraceEntry[] = trace.response.code === 200 ? (trace.response.data || []) : [];
        const results = new Map<string, string>();
        for (const entry of entries) {
          if (entry.toolResult && entry.iteration != null) results.set(`${entry.iteration}:${entry.toolName}`, entry.toolResult);
        }
        const rawSource = trace.label || entries.find(entry => entry.agentName)?.agentName || '';
        const source = rawSource ? maskChatSecrets(rawSource) : '';
        allRows.push(...entries.flatMap(entry => {
          if (entry.role !== 'tool_call' || entry.toolName !== 'executeScript') return [];
          const command = parseCommand(entry.toolArgs);
          if (!command) return [];
          const parsed = parseStatus(results.get(`${entry.iteration}:${entry.toolName}`));
          return [{ id: entry.id, command: maskChatSecrets(command), status: parsed.status, taskId: parsed.taskId, source }];
        }));
      }
      const nextRows = allRows.sort((a, b) => a.id - b.id).slice(-100).reverse();
      const nextChildren = childSessions.map(child => ({
        id: child.id,
        title: maskChatSecrets(child.title || child.id),
        agentName: child.agentName ? maskChatSecrets(child.agentName) : undefined,
      }));
      const nextHistory = approvalHistory.code === 200 ? (approvalHistory.data || []) : [];
      const nextFailed = children.code !== 200 || approvalHistory.code !== 200 || traces.some(trace => trace.response.code !== 200);
      setRows(previous => sameJson(previous, nextRows) ? previous : nextRows);
      setChildRows(previous => sameJson(previous, nextChildren) ? previous : nextChildren);
      setHistory(previous => sameJson(previous, nextHistory) ? previous : nextHistory);
      setFailed(previous => previous === nextFailed ? previous : nextFailed);
    } catch {
      if (epoch === getSessionEpoch() && sessionRef.current === sessionId) setFailed(true);
    } finally {
      inFlightRef.current = false;
      if (epoch === getSessionEpoch() && sessionRef.current === sessionId) setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => {
    setLoading(true);
    setRows([]);
    setHistory([]);
    setChildRows([]);
    setFailed(false);
    void load();
  }, [sessionId, load]);

  useEffect(() => {
    if (!sessionId) return;
    const poll = () => { if (!document.hidden) void load(); };
    const timer = window.setInterval(poll, isStreaming ? 6000 : 15000);
    const onVisibility = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [sessionId, isStreaming, load]);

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
            <span className="workspace-shell-status" data-state={row.status === 'SUCCESS' ? 'done' : row.status === 'FAILED' ? 'failed' : 'pending'} />
            <span>{row.status}</span>
            {row.source && <span className="workspace-shell-source">{row.source}</span>}
          </div>
          <pre className="workspace-shell-command">{row.command}</pre>
        </div>)}</div>}
    </div>;

    const approvalsPane = <div className="workspace-shell-tab-body">
      <div className="workspace-shell-subhead">
        <span>{t('workspace.pendingApprovalsTitle')}</span>
        <Tag>{approvals.length}</Tag>
      </div>
      {!approvals.length ? <Typography.Text type="secondary">{t('workspace.noPendingApprovals')}</Typography.Text>
        : <div className="workspace-approval-list">{approvals.map(approval => <div key={approval.id} className="workspace-approval-card">
          <div style={{ fontWeight: 600, overflowWrap: 'anywhere' }}>{maskChatSecrets(approval.name)}</div>
          <div className="workspace-shell-meta" style={{ marginTop: 4 }}>
            {approval.riskLevel && <Tag color={approval.riskLevel === 'HIGH' ? 'error' : 'warning'}>{approval.riskLevel}</Tag>}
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
            {item.riskLevel && <Tag>{item.riskLevel}</Tag>}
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
      { key: 'approvals', label: `${t('workspace.approvalsTab')} ${approvals.length + approved.length}`, children: approvalsPane },
      { key: 'children', label: `${t('workspace.childAgents')} ${childRows.length}`, children: childrenPane },
    ];
  }, [rows, approvals, approved, childRows, approvalLoading, decidingTaskIds, onApprove, onReject, t]);

  return <aside className="workspace-info-panel workspace-shell-column" aria-label={t('workspace.shellExecution')}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.shellExecution')}</Typography.Text>
      <Tag>{rows.length + approvals.length}</Tag>
    </div>
    <Spin spinning={loading}>
      {failed && <Alert type="warning" showIcon title={t('workspace.shellHistoryFailed')} />}
      <Tabs size="small" className="workspace-shell-tabs" defaultActiveKey="commands" items={tabItems} />
    </Spin>
  </aside>;
});

export default SessionShellInline;
