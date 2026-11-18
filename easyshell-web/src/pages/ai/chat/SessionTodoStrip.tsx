import { useCallback, useEffect, useState } from 'react';
import { Button, Typography } from 'antd';
import {
  CheckCircleOutlined, CheckSquareOutlined, ClockCircleOutlined, DownOutlined,
  LoadingOutlined, MinusCircleOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionTodos, type SessionTodo } from '../../../api/sessionTodos';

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
  const [items, setItems] = useState<SessionTodo[]>([]);
  const [expanded, setExpanded] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setItems([]); return; }
    try {
      const response = await getSessionTodos(sessionId);
      setItems(response.code === 200 ? (response.data || []) : []);
    } catch {
      setItems([]);
    }
  }, [sessionId]);

  useEffect(() => {
    if (!sessionId) { setItems([]); return; }
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, isStreaming ? 3000 : 10000);
    return () => window.clearInterval(timer);
  }, [sessionId, isStreaming, refresh]);

  if (!sessionId || !items.length) return null;
  const done = items.filter(item => item.state === 'COMPLETED').length;
  const active = items.find(item => item.state === 'IN_PROGRESS')
    || items.find(item => item.state === 'PENDING');
  return <div className="workspace-todo-strip">
    <button type="button" className="workspace-todo-summary" aria-expanded={expanded}
      onClick={() => setExpanded(value => !value)}>
      <CheckSquareOutlined />
      <span className="workspace-todo-label">{t('workspace.sessionTodos.title', { defaultValue: '待办' })}</span>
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
          {t('workspace.sessionTodos.inProgress', { defaultValue: '进行中' })}
        </span>}
      </div>)}
      <Button type="link" size="small" className="workspace-todo-refresh" onClick={() => void refresh()}>
        {t('common.refresh', { defaultValue: '刷新' })}
      </Button>
    </div>}
  </div>;
}
