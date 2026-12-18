import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Tabs, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatTrace, getChildChatSessions, type SessionApproval } from '../../../api/ai';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { getShellInvocations, type ShellInvocation } from '../../../api/shellInvocations';
import { subscribeSessionEpoch } from '../../../api/request';
import { useChatRead, useChatSessionScope, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';
import type { AiChatMessage, AiChatSession, AiToolCall, ChatTraceEntry } from '../../../types';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';
import { knownChildren } from '../../../components/conversation/childSessions';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { riskLevelMap } from '../../../utils/status';
import { ApprovalScriptDetails } from './components';
import { isCollectorApproval, isOpsApproval } from '../../../api/aiOps';
import OpsApprovalExtras from './OpsApprovalExtras';
import { sessionShellRows } from './sessionShellRows';
import { formatShellStatus } from './shellStatus';
import { EMPTY_SHELL_INVOCATIONS, mergeShellInvocations, shellApprovalStatus } from './shellInvocations';
import CollectorApprovalReview from './CollectorApprovalReview';

interface ShellSource {
  id: string;
  title: string;
  agentName?: string | null;
  trace: ChatTraceEntry[];
  invocations: ShellInvocation[];
}
interface ShellPanelState { sources: ShellSource[]; failed: boolean; }

const EMPTY_SOURCES: ShellSource[] = [];
const EMPTY_HISTORY: ApprovalHistoryItem[] = [];
const IN_FLIGHT_SHELL_STATUSES = new Set(['PENDING', 'RUNNING', 'DISPATCHED', 'PENDING_CONFIRMATION', 'WAITING_CONFIRMATION']);
const sessionShellCache = new Map<string, ShellPanelState>();
subscribeSessionEpoch(() => sessionShellCache.clear());

function statusDotState(status: string): 'done' | 'failed' | 'pending' {
  if (status === 'SUCCESS' || status === 'COMPLETED' || status === 'RECORDED') return 'done';
  if (status === 'FAILED' || status === 'CANCELLED' || status === 'REJECTED' || status === 'EXPIRED') return 'failed';
  return 'pending';
}

function stateTone(state?: string | null) {
  if (state === 'SUCCESS' || state === 'approved' || state === 'COMPLETED') return 'green';
  if (state === 'FAILED' || state === 'rejected' || state === 'REJECTED') return 'red';
  if (state === 'PENDING_CONFIRMATION' || state === 'pending' || state === 'expired' || state === 'EXPIRED' || state === 'PARTIAL') return 'orange';
  return 'default';
}

const SessionShellInline = React.memo(function SessionShellInline({
  sessionId: selected, isStreaming = false, approvals, approvalHistory = EMPTY_HISTORY, invocations = EMPTY_SHELL_INVOCATIONS,
  messages, completeMessages, liveCalls, approvalLoading, decidingTaskIds, onApprove, onAlwaysApprove, onReject, sessions, workspaceStatus,
}: {
  sessionId: string | null;
  sessions?: AiChatSession[];
  workspaceStatus?: WorkspaceStatusSnapshot;
  isStreaming?: boolean;
  approvals: SessionApproval[];
  approvalHistory?: ApprovalHistoryItem[];
  invocations?: ShellInvocation[];
  messages?: AiChatMessage[];
  completeMessages?: boolean;
  liveCalls?: AiToolCall[];
  approvalLoading: boolean;
  decidingTaskIds?: ReadonlySet<string>;
  onApprove: (taskId: string) => void;
  onAlwaysApprove?: (taskId: string) => void;
  onReject: (taskId: string) => void;
}) {
  const { t } = useTranslation();
  const view = useChatSessionScope(selected);
  const { sessionId, epoch } = view;
  const inventory = useRef({ sessions, workspaceStatus });
  useLayoutEffect(() => { inventory.current = { sessions, workspaceStatus }; }, [sessions, workspaceStatus]);
  const scope = sessionId ? `${epoch}:${sessionId}` : null;
  const [loaded, setLoaded] = useState<{ scope: string; state: ShellPanelState } | null>(null);
  const visible = scope && (loaded?.scope === scope ? loaded.state : sessionShellCache.get(scope));
  const sources = (visible && visible.sources) || EMPTY_SOURCES;
  const read = useChatRead(view);
  const load = useCallback((reason: ChatReadReason) => {
    return read(async current => {
      if (!sessionId || !scope) return;
      const { sessions, workspaceStatus } = inventory.current;
      const known = sessions && knownChildren(sessionId, sessions, workspaceStatus);
      const [children, trace] = await Promise.all([
        known ? { code: 200, data: known } : getChildChatSessions(sessionId).catch(() => null),
        getChatTrace(sessionId).catch(() => null),
      ]);
      if (!current()) return;
      const previous = sessionShellCache.get(scope)?.sources ?? EMPTY_SOURCES;
      const previousById = new Map(previous.map(source => [source.id, source]));
      const root: ShellSource = { id: sessionId, title: '', invocations: EMPTY_SHELL_INVOCATIONS,
        trace: trace?.code === 200 ? trace.data || [] : previousById.get(sessionId)?.trace || [] };
      const childSessions = children?.code === 200 ? children.data || [] : previous.filter(source => source.id !== sessionId);
      const childSources = await Promise.all(childSessions.map(async child => {
        const [childTrace, childInvocations] = await Promise.all([
          getChatTrace(child.id).catch(() => null),
          getShellInvocations(child.id).catch(() => null),
        ]);
        const prior = previousById.get(child.id);
        const source: ShellSource = {
          id: child.id, title: child.title || child.id, agentName: child.agentName,
          trace: childTrace?.code === 200 ? childTrace.data || [] : prior?.trace || [],
          invocations: childInvocations?.code === 200 && Array.isArray(childInvocations.data)
            ? mergeShellInvocations(prior?.invocations || EMPTY_SHELL_INVOCATIONS, childInvocations.data)
            : prior?.invocations || EMPTY_SHELL_INVOCATIONS,
        };
        return { source, failed: childTrace?.code !== 200 && childInvocations?.code !== 200 };
      }));
      if (!current()) return;
      const state = {
        sources: [root, ...childSources.map(child => child.source)],
        failed: children?.code !== 200 || trace?.code !== 200 || childSources.some(child => child.failed),
      };
      sessionShellCache.delete(scope);
      sessionShellCache.set(scope, state);
      if (sessionShellCache.size > 30) sessionShellCache.delete(sessionShellCache.keys().next().value!);
      setLoaded({ scope, state });
    }, reason);
  }, [read, scope, sessionId]);

  const childRows = useMemo(() => sources.filter(source => source.id !== sessionId), [sources, sessionId]);
  const rows = useMemo(() => {
    if (!sessionId) return [];
    const root = sessionShellRows({
      sessionId, label: '', invocations, history: approvalHistory, messages, completeMessages,
      trace: sources.find(source => source.id === sessionId)?.trace || [],
      liveCalls: isStreaming ? liveCalls : undefined,
    });
    const children = childRows.flatMap(child => sessionShellRows({
      sessionId: child.id, label: child.agentName || child.title, trace: child.trace, invocations: child.invocations,
    }));
    return [...root, ...children].sort((a, b) => a.at - b.at).slice(-100).reverse();
  }, [sessionId, sources, childRows, invocations, approvalHistory, messages, completeMessages, isStreaming, liveCalls]);
  const hasInFlightRows = rows.some(row => IN_FLIGHT_SHELL_STATUSES.has(row.status));

  useVisibleChatPoll(load, sessionId ? (isStreaming || hasInFlightRows ? 5000 : 15000) : null);

  const pendingApprovals = useMemo(() => {
    const terminalIds = new Set<string>();
    for (const item of approvalHistory) {
      const status = shellApprovalStatus(item.approvalStatus);
      if (status && status !== 'pending') terminalIds.add(item.taskId);
    }
    for (const source of sources) {
      for (const item of source.invocations) {
        const status = shellApprovalStatus(item.approvalStatus);
        if (item.approvalTaskId && status && status !== 'pending') terminalIds.add(item.approvalTaskId);
      }
    }
    const byId = new Map<string, SessionApproval>();
    for (const approval of approvals) {
      const status = shellApprovalStatus(approval.approvalStatus);
      const confirmation = (approval.confirmationStatus || '').toLowerCase();
      if (terminalIds.has(approval.id) || (approval.approvalStatus && status !== 'pending')) continue;
      if (confirmation && !['pending', 'pending_confirmation'].includes(confirmation)) continue;
      byId.set(approval.id, approval);
    }
    return [...byId.values()];
  }, [approvalHistory, approvals, sources]);

  const approvalSignature = pendingApprovals.map(item => `${item.id}:${item.approvalStatus || ''}:${item.confirmationStatus || ''}:${item.dispatchedTaskId || ''}`).join('|');
  const previous = useRef({ view, approvalSignature, isStreaming, hasInFlightRows });
  useEffect(() => {
    const prior = previous.current;
    previous.current = { view, approvalSignature, isStreaming, hasInFlightRows };
    // A change of polling cadence already schedules a fresh read.
    if (prior.view === view && (prior.isStreaming || prior.hasInFlightRows) === (isStreaming || hasInFlightRows)
      && (prior.approvalSignature !== approvalSignature || (prior.isStreaming && !isStreaming))) void load('hint');
  }, [approvalSignature, hasInFlightRows, isStreaming, load, view]);

  const approved = useMemo(() => approvalHistory.filter(item => {
    const status = (item.approvalStatus || '').toLowerCase();
    if (status) return status !== 'pending';
    return !['PENDING', 'PENDING_CONFIRMATION', 'UNKNOWN'].includes(item.state);
  }), [approvalHistory]);

  const tabItems = useMemo(() => {
    const commands = <div className="workspace-shell-tab-body">
      {!rows.length ? <Typography.Text type="secondary">{t('workspace.noShellHistory')}</Typography.Text>
        : <div className="workspace-shell-list">{rows.map(row => <div className="workspace-shell-item" key={row.id} data-shell-receipt-available={row.receiptAvailable}>
          <div className="workspace-shell-meta">
            <span className="workspace-shell-status" data-state={statusDotState(row.status)} />
            <span>{formatShellStatus(row.status, t)}</span>
            {row.taskId && <a href={`/task?taskId=${encodeURIComponent(row.taskId)}`}><code>{row.taskId}</code></a>}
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
        : <div className="workspace-approval-list">{pendingApprovals.map(approval => {
          const collectorApproval = isCollectorApproval(approval);
          const opsApproval = isOpsApproval(approval);
          const deciding = decidingTaskIds ? decidingTaskIds.has(approval.id) : approvalLoading;
          return <div key={approval.id} className="workspace-approval-card">
            {!collectorApproval && <div style={{ fontWeight: 600, overflowWrap: 'anywhere' }}>{maskChatSecrets(approval.name)}</div>}
            <div className="workspace-shell-meta" style={{ marginTop: 4 }}>
              {approval.riskLevel && <Tag color={riskLevelMap[approval.riskLevel]?.color || 'warning'}>{t(riskLevelMap[approval.riskLevel]?.text || approval.riskLevel)}</Tag>}
              <span className="workspace-shell-status" data-state="pending" />
            </div>
            {collectorApproval
              ? <CollectorApprovalReview compact taskId={approval.id} sessionId={sessionId}
                confirmationId={approval.confirmationId} canConfirm={approval.canConfirm} expiresAt={approval.expiresAt}
                loading={deciding} onApprove={onApprove} onReject={onReject} />
              : <>
                <div style={{ marginTop: 4 }}>
                  <ApprovalScriptDetails taskId={approval.id} />
                </div>
                <div className={opsApproval ? 'ops-chat-actions' : undefined}
                  style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 8 }}>
                  <Button size="small" type="primary"
                    loading={deciding}
                    disabled={approval.canConfirm !== true}
                    title={approval.canConfirm !== true ? t('task.confirmation.unavailable') : undefined}
                    onClick={() => onApprove(approval.id)}>
                    {t(opsApproval ? 'aiOps.allowOnce' : 'workspace.approveAndContinue')}
                  </Button>
                  {opsApproval && <OpsApprovalExtras taskId={approval.id}
                    inquirySession={approval.opsSession === 'INCIDENT' ? approval.sessionId : null}
                    reviewScript={onReady => <ApprovalScriptDetails taskId={approval.id} initiallyOpen onReady={onReady} />}
                    loading={deciding}
                    onAlwaysApprove={approval.eligible === true && approval.canConfirm === true && onAlwaysApprove
                      ? () => onAlwaysApprove(approval.id) : undefined} />}
                  <Button size="small" danger
                    loading={deciding}
                    onClick={() => onReject(approval.id)}>
                    {t('workspace.reject')}
                  </Button>
                </div>
              </>}
          </div>;
        })}</div>}
      <div className="workspace-shell-subhead" style={{ marginTop: 12 }}>
        <span>{t('workspace.approved')}</span>
        <Tag>{approved.length}</Tag>
      </div>
      {!approved.length ? <Typography.Text type="secondary">{t('workspace.noApproved')}</Typography.Text>
        : <div className="workspace-approval-list">{approved.map(item => <div key={item.taskId} className="workspace-shell-item">
          <div className="workspace-shell-meta">
            <Tag color={stateTone(item.approvalStatus || item.state)}>{item.approvalStatus || item.state}</Tag>
            {item.riskLevel && <Tag color={riskLevelMap[item.riskLevel]?.color || 'default'}>{t(riskLevelMap[item.riskLevel]?.text || item.riskLevel)}</Tag>}
            {item.dispatchedTaskId && <>
              <span>{formatShellStatus(item.state, t)}</span>
              <a href={`/task?taskId=${encodeURIComponent(item.dispatchedTaskId)}`}><code>{item.dispatchedTaskId}</code></a>
            </>}
          </div>
          <div style={{ marginTop: 3, overflowWrap: 'anywhere' }}>{maskChatSecrets(item.name || item.taskId)}</div>
        </div>)}</div>}
    </div>;

    const childrenPane = <div className="workspace-shell-tab-body">
      {!childRows.length ? <Typography.Text type="secondary">{t('workspace.noChildAgents')}</Typography.Text>
        : <div className="workspace-shell-tool-list">{childRows.map(row => <div className="workspace-shell-tool" key={row.id}>
          <span className="workspace-shell-status" data-state="done" />
          <span>{maskChatSecrets(row.title)}</span>
          {row.agentName && <span className="workspace-shell-source">{maskChatSecrets(row.agentName)}</span>}
        </div>)}</div>}
    </div>;

    return [
      { key: 'commands', label: `${t('workspace.commandsTab')} ${rows.length}`, children: commands },
      { key: 'approvals', label: `${t('workspace.approvalsTab')} ${pendingApprovals.length + approved.length}`, children: approvalsPane },
      { key: 'children', label: `${t('workspace.childAgents')} ${childRows.length}`, children: childrenPane },
    ];
  }, [rows, pendingApprovals, approved, childRows, approvalLoading, decidingTaskIds, onApprove, onAlwaysApprove, onReject, sessionId, t]);

  return <aside className="workspace-info-panel workspace-shell-column" aria-label={t('workspace.shellExecution')}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.shellExecution')}</Typography.Text>
      <Tag>{rows.length + pendingApprovals.length}</Tag>
    </div>
    {visible && visible.failed && <Alert type="warning" showIcon title={t('workspace.shellHistoryFailed')} />}
    <Tabs size="small" className="workspace-shell-tabs" defaultActiveKey="commands" items={tabItems} />
  </aside>;
});

export default SessionShellInline;
