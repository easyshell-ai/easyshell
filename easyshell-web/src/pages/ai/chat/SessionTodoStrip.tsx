import { useCallback, useMemo, useState, useSyncExternalStore } from 'react';
import { Button, Typography } from 'antd';
import {
  CheckCircleOutlined, CheckSquareOutlined, ClockCircleOutlined, DownOutlined,
  LoadingOutlined, MinusCircleOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { getSessionTodos, type SessionTodo } from '../../../api/sessionTodos';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';

function stateIcon(state: SessionTodo['state']) {
  if (state === 'COMPLETED') return <CheckCircleOutlined />;
  if (state === 'IN_PROGRESS') return <LoadingOutlined />;
  if (state === 'CANCELLED') return <MinusCircleOutlined />;
  return <ClockCircleOutlined />;
}

/** OpenChamber-style task strip: compact above the composer, expandable, read-only. */
export default function SessionTodoStrip({ sessionId, isStreaming }: {
  sessionId: string | null;
  isStreaming: boolean;
}) {
  const { t } = useTranslation();
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  // Never carry a locator across login, or reuse the first A's response after A/B/A.
  const view = useMemo(() => ({ epoch: getSessionEpoch(), sessionId }), [sessionId]);
  const [loaded, setLoaded] = useState<{ view: typeof view; items: SessionTodo[] }>();
  const [expandedView, setExpandedView] = useState<typeof view>();
  const read = useChatRead(view);
  const refresh = useCallback((reason: ChatReadReason) => read(async current => {
    if (!sessionId) return;
    const response = await getSessionTodos(sessionId);
    if (!current() || response.code !== 200 || !Array.isArray(response.data)) return;
    const items = response.data;
    setLoaded(previous => previous?.view === view && JSON.stringify(previous.items) === JSON.stringify(items)
      ? previous : { view, items });
  }, reason), [read, sessionId, view]);
  useVisibleChatPoll(refresh, sessionId && view.epoch === epoch ? (isStreaming ? 3000 : 10000) : null);

  if (!sessionId || view.epoch !== epoch || loaded?.view !== view || !loaded.items.length) return null;
  const { items } = loaded;
  const expanded = expandedView === view;
  const done = items.filter(item => item.state === 'COMPLETED').length;
  const active = items.find(item => item.state === 'IN_PROGRESS')
    || items.find(item => item.state === 'PENDING');
  return <div className="workspace-todo-strip">
    <button type="button" className="workspace-todo-summary" aria-expanded={expanded}
      onClick={() => setExpandedView(expanded ? undefined : view)}>
      <CheckSquareOutlined />
      <span className="workspace-todo-label">{t('workspace.sessionTodos.title')}</span>
      <span className="workspace-todo-progress">{done}/{items.length}</span>
      {!expanded && active && <span className="workspace-todo-current">{active.text}</span>}
      <DownOutlined className="workspace-todo-chevron" rotate={expanded ? 180 : 0} />
    </button>
    {expanded && <div className="workspace-todo-list" role="list">
      {items.map(item => <div className={`workspace-todo-row${item.state === 'COMPLETED' ? ' is-done' : ''}`}
        role="listitem" key={item.id}>
        <span className="workspace-todo-icon" data-state={item.state}>{stateIcon(item.state)}</span>
        <Typography.Text delete={item.state === 'COMPLETED'}>{item.text}</Typography.Text>
        {item.state === 'IN_PROGRESS' && <span className="workspace-todo-state">
          {t('workspace.sessionTodos.inProgress')}
        </span>}
      </div>)}
      <Button type="link" size="small" className="workspace-todo-refresh" onClick={() => void refresh('hint')}>
        {t('common.refresh')}
      </Button>
    </div>}
  </div>;
}
