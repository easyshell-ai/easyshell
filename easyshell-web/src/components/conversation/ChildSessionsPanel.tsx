import { useEffect, useState } from 'react';
import { Alert, Button, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { CaretRightOutlined } from '@ant-design/icons';
import { getChildChatSessions, getChatRecovery } from '../../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AiChatSession } from '../../types';
import type { ChatRunSnapshot } from '../../pages/ai/chat/types';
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

export default function ChildSessionsPanel({ parentSessionId, running = false, onOpenSession }: {
  parentSessionId: string | null;
  running?: boolean;
  onOpenSession: (sessionId: string) => void;
}) {
  const { t } = useTranslation();
  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [statuses, setStatuses] = useState<Record<string, ChatRunSnapshot['status']>>({});
  const [failed, setFailed] = useState(false);
  const [open, setOpen] = useState(false);
  const [epoch, setEpoch] = useState(getSessionEpoch());
  useEffect(() => subscribeSessionEpoch(() => {
    setEpoch(getSessionEpoch());
    setSessions([]);
    setStatuses({});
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
        const results = await Promise.allSettled((response.data || []).map(async session => {
          const recovery = await getChatRecovery(session.id);
          return recovery.code === 200 && recovery.data.sessionId === session.id && recovery.data.run
            ? [session.id, recovery.data.run.status] as const : null;
        }));
        if (!disposed && epoch === getSessionEpoch()) {
          setStatuses(Object.fromEntries(results.flatMap(result =>
            result.status === 'fulfilled' && result.value ? [result.value] : [])));
        }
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

  if (!parentSessionId || (sessions.length === 0 && !failed)) return null;
  return <div className="workspace-child-sessions">
    <button type="button" className="workspace-disclosure" aria-expanded={open} onClick={() => setOpen(value => !value)}>
      <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
      <Typography.Text strong>{t('workspace.childSessions', { defaultValue: '子 Agent 任务' })}</Typography.Text>
      <Tag>{sessions.length}</Tag>
      {Object.values(statuses).some(status => status === 'RUNNING') && <Tag color="processing">{t('workspace.childRunning', { defaultValue: 'Working' })}</Tag>}
    </button>
    {open && <div className="workspace-child-list">
      {failed && <Alert type="warning" showIcon title={t('workspace.childListFailed', { defaultValue: 'Unable to load child tasks.' })} />}
      <Space wrap>
        {sessions.map(session => <Button key={session.id} style={{ height: 'auto', whiteSpace: 'normal', textAlign: 'start', maxWidth: '100%' }}
          onClick={() => onOpenSession(session.id)}>
          <span>{maskChatSecrets(session.title || session.id)}
            {session.agentName && <Typography.Text type="secondary"> · {maskChatSecrets(session.agentName)}</Typography.Text>}
            {statuses[session.id] && <RunStatus status={statuses[session.id]} />}
          </span>
        </Button>)}
      </Space>
    </div>}
  </div>;
}
