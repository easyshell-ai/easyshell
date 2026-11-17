import { useEffect, useState } from 'react';
import { Alert, Button, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { CaretRightOutlined } from '@ant-design/icons';
import { getChildChatSessions } from '../../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AiChatSession } from '../../types';
import type { ChatRunSnapshot } from '../../pages/ai/chat/types';
import type { WorkspaceStatusSnapshot } from '../../api/workspaceStatus';
import { maskChatSecrets } from '../../utils/chatDisplay';

const statusLabels = {
  RUNNING: ['childRunning', 'Working'], STOPPING: ['childStopping', 'Waiting to stop'],
  COMPLETED: ['childCompleted', 'Completed'], CANCELLED: ['childCancelled', 'Stopped'],
  FAILED: ['childFailed', 'Failed'], INTERRUPTED: ['childInterrupted', 'Interrupted'],
  UNKNOWN: ['childUnknown', 'Status unavailable'],
} as const;

function RunStatus({ status }: { status: ChatRunSnapshot['status'] }) {
  const { t } = useTranslation();
  const [key, defaultValue] = statusLabels[status];
  return <Tag style={{ marginInlineStart: 6 }}>{t(`workspace.${key}`, { defaultValue })}</Tag>;
}

export default function ChildSessionsPanel({ parentSessionId, running = false, workspaceStatus, onOpenSession }: {
  parentSessionId: string | null;
  running?: boolean;
  workspaceStatus?: WorkspaceStatusSnapshot;
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [failed, setFailed] = useState(false);
  const [open, setOpen] = useState(false);
  const [epoch, setEpoch] = useState(getSessionEpoch());
  useEffect(() => subscribeSessionEpoch(() => {
    setEpoch(getSessionEpoch());
    setSessions([]);
    setFailed(false);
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
        if (response.code !== 200) throw new Error('Child list unavailable');
        setSessions(response.data || []);
        setFailed(false);
      } catch {
        if (!disposed && epoch === getSessionEpoch()) setFailed(true);
      } finally {
        busy = false;
      }
    };
    void refresh();
    const timer = setInterval(() => { void refresh(); }, running ? 2000 : 8000);
    return () => { disposed = true; clearInterval(timer); };
  }, [parentSessionId, running, epoch]);

  const statuses = new Map((workspaceStatus?.sessions || []).map(item => [item.sessionId, item]));
  const activeSessions = sessions.filter(session => statuses.get(session.id)?.active === true);
  if (!parentSessionId || activeSessions.length === 0) return null;
  return <div className="workspace-child-sessions">
    <button type="button" className="workspace-disclosure" aria-expanded={open} onClick={() => setOpen(value => !value)}>
      <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
      <Typography.Text strong>{t('workspace.childSessions', { defaultValue: '子 Agent 任务' })}</Typography.Text>
      <Tag>{activeSessions.length}</Tag>
      {activeSessions.some(session => statuses.get(session.id)?.runStatus === 'RUNNING') && <Tag color="processing">{t('workspace.childRunning', { defaultValue: 'Working' })}</Tag>}
    </button>
    {open && <div className="workspace-child-list">
      {failed && <Alert type="warning" showIcon title={t('workspace.childListFailed', { defaultValue: 'Unable to load child tasks.' })} />}
      <Space wrap>
        {activeSessions.map(session => <Button key={session.id} style={{ height: 'auto', whiteSpace: 'normal', textAlign: 'start', maxWidth: '100%' }}
          onClick={() => onOpenSession(session.id)}>
          <span>{maskChatSecrets(session.title || session.id)}
            {session.agentName && <Typography.Text type="secondary"> · {maskChatSecrets(session.agentName)}</Typography.Text>}
            {statuses.get(session.id)?.runStatus && <RunStatus status={statuses.get(session.id)!.runStatus as ChatRunSnapshot['status']} />}
          </span>
        </Button>)}
      </Space>
    </div>}
  </div>;
}
