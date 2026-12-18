import { useCallback, useState } from 'react';
import { Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { TeamOutlined } from '@ant-design/icons';
import { getChildChatSessions } from '../../api/ai';
import { useChatRead, useChatSessionScope, useVisibleChatPoll, type ChatReadReason } from '../../hooks/chatRead';
import { knownChildren } from './childSessions';
import type { AiChatSession } from '../../types';
import type { WorkspaceStatusSnapshot } from '../../api/workspaceStatus';
import { chatTitle, maskChatSecrets } from '../../utils/chatDisplay';

const statusLabelKeys = {
  RUNNING: 'childRunning', STOPPING: 'childStopping',
  WAITING_INPUT: 'waitingForYou',
  COMPLETED: 'childCompleted', CANCELLED: 'childCancelled',
  FAILED: 'childFailed', INTERRUPTED: 'childInterrupted',
  UNKNOWN: 'childUnknown',
} as const;

const ACTIVE_CHILD_STATES = new Set(['RUNNING', 'STOPPING', 'WAITING_INPUT']);

/** Pinned bottom bar for currently running sub-agents; disappears automatically once all finish. */
export function RunningSubagentsStrip({
  parentSessionId, sessions, workspaceStatus, onOpenSession,
}: {
  parentSessionId: string | null;
  sessions: AiChatSession[];
  workspaceStatus?: WorkspaceStatusSnapshot;
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  if (!parentSessionId || !workspaceStatus?.sessions?.length) return null;
  const sessionById = new Map(sessions.map(item => [item.id, item]));
  const runningChildren = workspaceStatus.sessions.filter(item => {
    if (item.parentSessionId !== parentSessionId) return false;
    const meta = sessionById.get(item.sessionId);
    if (meta?.archivedAt) return false;
    const state = item.active ? (item.runStatus === 'STOPPING' ? 'STOPPING' : 'RUNNING') : item.runStatus;
    return ACTIVE_CHILD_STATES.has(state);
  });
  if (!runningChildren.length) return null;

  return <div className="workspace-running-subagents-strip" role="status" aria-label={t('workspace.childSessions')}>
    <span className="workspace-child-line-label">
      <span className="workspace-running-dot" aria-hidden="true" />
      <TeamOutlined /> {t('workspace.childSessions')} ({runningChildren.length})
    </span>
    <div className="workspace-child-line-items">
      {runningChildren.map(status => {
        const meta = sessionById.get(status.sessionId);
        const state = status.active ? (status.runStatus === 'STOPPING' ? 'STOPPING' : 'RUNNING') : status.runStatus;
        const key = statusLabelKeys[state as keyof typeof statusLabelKeys] || statusLabelKeys.RUNNING;
        const name = chatTitle(meta, meta ? t('ai.chat.new_chat') : status.sessionId);
        const label = meta?.agentName ? maskChatSecrets(meta.agentName) : name;
        const title = `${name} · ${t(`workspace.${key}`)}`;
        return <button type="button" className="workspace-child-line-item" key={status.sessionId}
          title={title} onClick={() => onOpenSession(status.sessionId)}>
          <span className="workspace-child-line-status" data-state={state} aria-hidden="true" />
          <span>{label}</span>
          <Typography.Text type="secondary">{t(`workspace.${key}`)}</Typography.Text>
        </button>;
      })}
    </div>
  </div>;
}

/** One compact, scrollable line for active child agents; never a fixed drawer above the composer. */
export default function ChildSessionsPanel({ parentSessionId: selected, running = false, workspaceStatus, sessions, onOpenSession }: {
  parentSessionId: string | null;
  running?: boolean;
  workspaceStatus?: WorkspaceStatusSnapshot;
  sessions?: AiChatSession[];
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  const view = useChatSessionScope(selected);
  const parentSessionId = view.sessionId;
  const [loaded, setLoaded] = useState<{ view: typeof view; items: AiChatSession[] }>();
  const read = useChatRead(view);
  const refresh = useCallback((reason: ChatReadReason) => read(async current => {
    if (!parentSessionId) return;
    const response = await getChildChatSessions(parentSessionId);
    if (current() && response.code === 200 && Array.isArray(response.data)) setLoaded({ view, items: response.data });
  }, reason), [parentSessionId, read, view]);

  const statuses = new Map((workspaceStatus?.sessions || []).map(item => [item.sessionId, item]));
  const fallback = loaded?.view === view ? loaded.items : sessions ?? [];
  const known = parentSessionId && (knownChildren(parentSessionId, sessions ?? [], workspaceStatus)
    ?? knownChildren(parentSessionId, fallback, workspaceStatus));
  useVisibleChatPoll(refresh, parentSessionId && !known ? (running ? 2000 : 8000) : null);
  if (!parentSessionId) return null;
  const visible = (known || fallback.filter(child => child.parentSessionId === parentSessionId && !child.archivedAt)).slice(0, 8);
  if (!visible.length) return null;
  return <div className="workspace-child-line" role="group" aria-label={t('workspace.childSessions')}>
    <span className="workspace-child-line-label"><TeamOutlined /> {t('workspace.childSessions')}</span>
    <div className="workspace-child-line-items">
      {visible.map(session => {
        const status = statuses.get(session.id);
        const state = status?.active ? 'RUNNING' : status?.runStatus || 'UNKNOWN';
        const key = statusLabelKeys[state as keyof typeof statusLabelKeys] || statusLabelKeys.UNKNOWN;
        const name = chatTitle(session, t('ai.chat.new_chat'));
        return <button type="button" className="workspace-child-line-item" key={session.id}
          title={`${name} · ${t(`workspace.${key}`)}`}
          onClick={() => onOpenSession(session.id)}>
          <span className="workspace-child-line-status" data-state={state} aria-hidden="true" />
          <span>{session.agentName ? maskChatSecrets(session.agentName) : name}</span>
          <Typography.Text type="secondary">{t(`workspace.${key}`)}</Typography.Text>
        </button>;
      })}
    </div>
  </div>;
}
