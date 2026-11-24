import { useEffect, useState } from 'react';
import { Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { TeamOutlined } from '@ant-design/icons';
import { getChildChatSessions } from '../../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AiChatSession } from '../../types';
import type { WorkspaceStatusSnapshot } from '../../api/workspaceStatus';
import { maskChatSecrets } from '../../utils/chatDisplay';

const statusLabels = {
  RUNNING: ['childRunning', 'Working'], STOPPING: ['childStopping', 'Waiting to stop'],
  WAITING_INPUT: ['waitingForYou', 'Waiting for you'],
  COMPLETED: ['childCompleted', 'Completed'], CANCELLED: ['childCancelled', 'Stopped'],
  FAILED: ['childFailed', 'Failed'], INTERRUPTED: ['childInterrupted', 'Interrupted'],
  UNKNOWN: ['childUnknown', 'Status unavailable'],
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
        const [key, fallback] = statusLabels[state as keyof typeof statusLabels] || statusLabels.RUNNING;
        const label = maskChatSecrets(meta?.agentName || meta?.title || status.sessionId);
        const title = `${maskChatSecrets(meta?.title || status.sessionId)} · ${t(`workspace.${key}`, { defaultValue: fallback })}`;
        return <button type="button" className="workspace-child-line-item" key={status.sessionId}
          title={title} onClick={() => onOpenSession(status.sessionId)}>
          <span className="workspace-child-line-status" data-state={state} aria-hidden="true" />
          <span>{label}</span>
          <Typography.Text type="secondary">{t(`workspace.${key}`, { defaultValue: fallback })}</Typography.Text>
        </button>;
      })}
    </div>
  </div>;
}

/** One compact, scrollable line for active child agents; never a fixed drawer above the composer. */
export default function ChildSessionsPanel({ parentSessionId, running = false, workspaceStatus, onOpenSession }: {
  parentSessionId: string | null;
  running?: boolean;
  workspaceStatus?: WorkspaceStatusSnapshot;
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [epoch, setEpoch] = useState(getSessionEpoch());
  useEffect(() => subscribeSessionEpoch(() => {
    setEpoch(getSessionEpoch());
    setSessions([]);
  }), []);

  useEffect(() => {
    if (!parentSessionId) return;
    let disposed = false;
    let busy = false;
    const refresh = async () => {
      if (busy) return;
      busy = true;
      try {
        const response = await getChildChatSessions(parentSessionId);
        if (disposed || epoch !== getSessionEpoch()) return;
        if (response.code === 200) setSessions(response.data || []);
      } finally {
        busy = false;
      }
    };
    void refresh();
    const timer = setInterval(() => { void refresh(); }, running ? 2000 : 8000);
    return () => { disposed = true; clearInterval(timer); };
  }, [parentSessionId, running, epoch]);

  const statuses = new Map((workspaceStatus?.sessions || []).map(item => [item.sessionId, item]));
  const visible = sessions.filter(session => !session.archivedAt).slice(0, 8);
  if (!parentSessionId || !visible.length) return null;
  return <div className="workspace-child-line" role="group" aria-label={t('workspace.childSessions')}>
    <span className="workspace-child-line-label"><TeamOutlined /> {t('workspace.childSessions')}</span>
    <div className="workspace-child-line-items">
      {visible.map(session => {
        const status = statuses.get(session.id);
        const state = status?.active ? 'RUNNING' : status?.runStatus || 'UNKNOWN';
        const [key, fallback] = statusLabels[state as keyof typeof statusLabels] || statusLabels.UNKNOWN;
        return <button type="button" className="workspace-child-line-item" key={session.id}
          title={`${maskChatSecrets(session.title || session.id)} · ${t(`workspace.${key}`, { defaultValue: fallback })}`}
          onClick={() => onOpenSession(session.id)}>
          <span className="workspace-child-line-status" data-state={state} aria-hidden="true" />
          <span>{maskChatSecrets(session.agentName || session.title || session.id)}</span>
          <Typography.Text type="secondary">{t(`workspace.${key}`, { defaultValue: fallback })}</Typography.Text>
        </button>;
      })}
    </div>
  </div>;
}
