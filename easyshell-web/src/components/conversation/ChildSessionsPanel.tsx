import { useEffect, useState } from 'react';
import { Alert, Button, Drawer, Empty, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChildChatSessions, getChatMessages, getChatRecovery, sendChatRunStream, stopChatRun } from '../../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { AgentEvent, AiChatMessage, AiChatSession } from '../../types';
import type { ChatRunSnapshot } from '../../pages/ai/chat/types';
import MarkdownContent from '../MarkdownContent';
import MessageAttachments from './MessageAttachments';
import { maskChatSecrets } from '../../utils/chatDisplay';

const active = (run: ChatRunSnapshot | null) => !!run && ['RUNNING', 'STOPPING'].includes(run.status);
const statusLabels = {
  RUNNING: ['childRunning', 'Working'], STOPPING: ['childStopping', 'Waiting to stop'],
  COMPLETED: ['childCompleted', 'Completed'], CANCELLED: ['childCancelled', 'Stopped'],
  FAILED: ['childFailed', 'Failed'], INTERRUPTED: ['childInterrupted', 'Interrupted'],
  UNKNOWN: ['childUnknown', 'Status unavailable'],
} as const;

function RunStatus({ status }: { status: ChatRunSnapshot['status'] }) {
  const { t } = useTranslation();
  const [key, defaultValue] = statusLabels[status];
  return <Tag>{t(`workspace.${key}`, { defaultValue })}</Tag>;
}

const eventLabel = (event: AgentEvent) => {
  if (event.type === 'TOOL_CALL') return ['childToolCall', 'Using tool'];
  if (event.type === 'TOOL_RESULT') return ['childToolResult', 'Tool result'];
  if (event.type === 'ERROR') return ['childFailed', 'Failed'];
  if (event.type === 'APPROVAL' || event.type === 'STEP_CHECKPOINT' || event.type === 'PLAN_AWAIT_CONFIRMATION') return ['childAwaitingConfirmation', 'Waiting for confirmation'];
  return ['childProgress', 'Progress'];
};

function ChildHistory({ session, epoch }: { session: AiChatSession; epoch: number }) {
  const { t } = useTranslation();
  const [messages, setMessages] = useState<AiChatMessage[]>([]);
  const [run, setRun] = useState<ChatRunSnapshot | null>(null);
  const [events, setEvents] = useState<AgentEvent[]>([]);
  const [content, setContent] = useState('');
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [stopping, setStopping] = useState(false);
  useEffect(() => {
    let disposed = false;
    let busy = false;
    let attachedRun: string | undefined;
    let controller: AbortController | undefined;
    const valid = () => !disposed && epoch === getSessionEpoch();
    const loadHistory = async () => {
      const response = await getChatMessages(session.id);
      if (valid() && response.code === 200 && Array.isArray(response.data)) {
        setMessages(response.data);
        setContent('');
      }
    };
    const refresh = async () => {
      if (busy || !valid()) return;
      busy = true;
      try {
        const response = await getChatRecovery(session.id);
        if (!valid()) return;
        if (response.code !== 200 || response.data.sessionId !== session.id) throw new Error('Recovery unavailable');
        const snapshot = response.data;
        setError(false);
        setMessages(snapshot.messages);
        setRun(snapshot.run);
        if (snapshot.run && snapshot.run.runId !== attachedRun) {
          controller?.abort();
          attachedRun = snapshot.run.runId;
          setEvents([]);
          setContent(snapshot.run.content);
          if (active(snapshot.run)) {
            let streamedContent = '';
            // Supplying the recovered run selects the existing GET-only transport.
            controller = sendChatRunStream(null, event => {
              if (!valid()) return;
              if (event.type === 'CONTENT') {
                streamedContent += event.content || '';
                setContent(streamedContent);
              } else if (event.type !== 'SESSION') {
                setEvents(previous => [...previous.slice(-99), event]);
              }
            }, () => {
              if (valid()) { setError(true); void loadHistory().catch(() => {}); }
            }, () => {
              if (valid()) void refresh();
            }, snapshot.run);
          } else {
            setEvents(snapshot.run.events.map(item => item.event).filter(event => !['CONTENT', 'SESSION'].includes(event.type)).slice(-100));
          }
        }
      } catch {
        if (valid()) {
          setError(true);
          await loadHistory().catch(() => {});
        }
      } finally {
        busy = false;
        if (valid()) setLoading(false);
      }
    };
    void refresh();
    // Status and child-run discovery fallback; event delivery stays on the recovered transport.
    const timer = setInterval(() => { void refresh(); }, 2000);
    return () => { disposed = true; clearInterval(timer); controller?.abort(); };
  }, [session.id, epoch]);

  const stop = async () => {
    if (!run || !active(run) || stopping || epoch !== getSessionEpoch()) return;
    setStopping(true);
    try {
      const response = await stopChatRun(run.runId);
      if (epoch !== getSessionEpoch()) return;
      if (response.code !== 200) throw new Error('Stop failed');
      setRun(previous => previous?.runId === run.runId ? { ...previous, status: 'STOPPING' } : previous);
    } catch { if (epoch === getSessionEpoch()) setError(true); }
    finally { if (epoch === getSessionEpoch()) setStopping(false); }
  };
  const liveAlreadyPersisted = !!run?.assistantMessageId && messages.some(message => message.id === run.assistantMessageId);
  const visibleEvents = events.filter(event => [event.stepDescription, event.toolName, event.content, event.toolResult].some(value => value?.trim()));
  return <Space orientation="vertical" style={{ width: '100%' }} size="middle">
    <Typography.Text type="secondary">{t('workspace.childReadOnly', { defaultValue: 'Child agent conversations are read-only. Adjust the task in the parent conversation.' })}</Typography.Text>
    {error && <Alert type="warning" showIcon title={t('workspace.childLoadFailed', { defaultValue: 'Some child conversation updates are unavailable. Showing the available history.' })} />}
    {run && <Space wrap><RunStatus status={run.status} />{active(run) && <Button danger loading={stopping} disabled={run.status === 'STOPPING'} onClick={() => void stop()}>{t('workspace.childStop', { defaultValue: 'Stop child task' })}</Button>}</Space>}
    {loading ? <Spin /> : messages.length === 0 && !content ? <Empty description={t('workspace.childNoMessages', { defaultValue: 'No messages yet' })} /> : null}
    {messages.filter(message => message.role !== 'system').map(message => <section key={message.id}>
      <Typography.Text>{message.role === 'user' ? t('workspace.childUser', { defaultValue: 'User' }) : message.role === 'tool' ? t('workspace.childToolResult', { defaultValue: 'Tool result' }) : t('workspace.childAgent', { defaultValue: 'Agent' })}</Typography.Text>
      <MarkdownContent content={maskChatSecrets(message.content)} />
      <MessageAttachments attachments={message.attachments} sessionId={session.id} />
    </section>)}
    {content && !liveAlreadyPersisted && <section><Typography.Text>{t('workspace.childAgent', { defaultValue: 'Agent' })}</Typography.Text><MarkdownContent content={maskChatSecrets(content)} /></section>}
    {visibleEvents.length > 0 && <details><summary>{t('workspace.childEvents', { defaultValue: 'Task activity' })}</summary>
      {visibleEvents.map((event, index) => {
        const [key, defaultValue] = eventLabel(event);
        return <div key={index} style={{ marginTop: 8 }}><Typography.Text strong>{t(`workspace.${key}`, { defaultValue })}</Typography.Text>{event.toolName && <div>{maskChatSecrets(event.toolName)}</div>}<MarkdownContent content={maskChatSecrets([event.stepDescription, event.content, event.toolResult].filter(Boolean).join('\n\n'))} /></div>;
      })}
    </details>}
  </Space>;
}

function ChildList({ parentSessionId, epoch, interval, onSelect }: {
  parentSessionId: string; epoch: number; interval: number; onSelect: (session: AiChatSession) => void;
}) {
  const { t } = useTranslation();
  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [statuses, setStatuses] = useState<Record<string, ChatRunSnapshot['status']>>({});
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let disposed = false;
    let busy = false;
    const refresh = async () => {
      if (busy) return;
      busy = true;
      try {
        const response = await getChildChatSessions(parentSessionId);
        if (!disposed && epoch === getSessionEpoch()) {
          if (response.code !== 200) throw new Error('List unavailable');
          setSessions(response.data);
          setFailed(false);
          const results = await Promise.allSettled(response.data.map(async session => {
            const recovery = await getChatRecovery(session.id);
            return recovery.code === 200 && recovery.data.sessionId === session.id && recovery.data.run
              ? [session.id, recovery.data.run.status] as const : null;
          }));
          if (!disposed && epoch === getSessionEpoch()) setStatuses(Object.fromEntries(results.flatMap(result => result.status === 'fulfilled' && result.value ? [result.value] : [])));
        }
      } catch { if (!disposed && epoch === getSessionEpoch()) setFailed(true); }
      finally { busy = false; }
    };
    void refresh();
    const timer = setInterval(() => { void refresh(); }, interval);
    return () => { disposed = true; clearInterval(timer); };
  }, [parentSessionId, epoch, interval]);
  return <>
    {(sessions.length > 0 || failed) && <aside style={{ padding: '8px 16px' }} aria-label={t('workspace.childSessions', { defaultValue: 'Child tasks' })}>
      {failed && <Alert type="warning" title={t('workspace.childListFailed', { defaultValue: 'Unable to load child tasks.' })} />}
      <Space wrap>{sessions.map(session => <Button key={session.id} style={{ height: 'auto', whiteSpace: 'normal', textAlign: 'start' }} onClick={() => onSelect(session)}>
        <span>{maskChatSecrets(session.title || session.id)}{session.agentName && <Typography.Text type="secondary"> · {maskChatSecrets(session.agentName)}</Typography.Text>}{statuses[session.id] && <RunStatus status={statuses[session.id]} />}</span>
      </Button>)}</Space>
    </aside>}
  </>;
}

function ScopedChildSessions({ parentSessionId, epoch, running }: { parentSessionId: string; epoch: number; running: boolean }) {
  const { t } = useTranslation();
  const [stack, setStack] = useState<AiChatSession[]>([]);
  const selected = stack.at(-1);
  const select = (session: AiChatSession) => {
    if (epoch !== getSessionEpoch() || session.id === parentSessionId || stack.some(item => item.id === session.id)) return;
    setStack(previous => [...previous, session]);
  };
  return <>
    <ChildList parentSessionId={parentSessionId} epoch={epoch} interval={running || selected ? 2000 : 8000} onSelect={session => setStack([session])} />
    <Drawer placement="right" open={!!selected} onClose={() => setStack([])} width="min(640px, 100vw)" title={maskChatSecrets(selected?.title || t('workspace.childSessions', { defaultValue: 'Child tasks' }))}>
      {selected && <>
        <Button onClick={() => setStack(previous => previous.slice(0, -1))}>{t('workspace.childBack', { defaultValue: 'Back to parent' })}</Button>
        <Typography.Paragraph type="secondary">{maskChatSecrets(selected.agentName || '')}</Typography.Paragraph>
        <ChildList key={`list:${selected.id}`} parentSessionId={selected.id} epoch={epoch} interval={2000} onSelect={select} />
        <ChildHistory key={selected.id} session={selected} epoch={epoch} />
      </>}
    </Drawer>
  </>;
}

export default function ChildSessionsPanel({ parentSessionId, running = false }: { parentSessionId: string | null; running?: boolean }) {
  const [scopeEpoch] = useState(getSessionEpoch);
  const [epoch, setEpoch] = useState(getSessionEpoch);
  useEffect(() => subscribeSessionEpoch(() => setEpoch(getSessionEpoch())), []);
  return parentSessionId && scopeEpoch === epoch && epoch === getSessionEpoch()
    ? <ScopedChildSessions key={`${epoch}:${parentSessionId}`} parentSessionId={parentSessionId} epoch={epoch} running={running} /> : null;
}
