import { useCallback, useEffect, useState } from 'react';
import { Button, Drawer, Empty, Spin, Tag, Typography } from 'antd';
import { CheckCircleOutlined, ClockCircleOutlined, LoadingOutlined, MinusCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionTodos, type SessionTodo } from '../../../api/sessionTodos';

const stateMeta: Record<SessionTodo['state'], { color: string; icon: React.ReactNode; label: string }> = {
  PENDING: { color: 'default', icon: <ClockCircleOutlined />, label: '待处理' },
  IN_PROGRESS: { color: 'processing', icon: <LoadingOutlined />, label: '进行中' },
  COMPLETED: { color: 'success', icon: <CheckCircleOutlined />, label: '完成' },
  CANCELLED: { color: 'default', icon: <MinusCircleOutlined />, label: '取消' },
};

export default function SessionTodosPanel({ open, onClose, sessionId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
}) {
  const { t } = useTranslation();
  const [items, setItems] = useState<SessionTodo[]>([]);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setItems([]); return; }
    setLoading(true);
    try {
      const response = await getSessionTodos(sessionId);
      if (response.code !== 200) throw new Error('todos unavailable');
      setItems(response.data || []);
      setFailed(false);
    } catch {
      setItems([]);
      setFailed(true);
    } finally { setLoading(false); }
  }, [sessionId]);

  useEffect(() => {
    if (!open) return;
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, 5000);
    return () => window.clearInterval(timer);
  }, [open, refresh]);

  return <Drawer title={t('workspace.sessionTodos.title', { defaultValue: '本会话任务' })} open={open}
    onClose={onClose} width="min(480px, 100vw)" destroyOnClose={false}
    extra={<Button size="small" icon={<ReloadOutlined />} onClick={() => void refresh()}
      aria-label={t('common.refresh')} />}>
    <p className="knowledge-intro">
      {t('workspace.sessionTodos.hint', { defaultValue: 'AI 为当前这一轮工作维护的短清单，只读；它不同于跨会话的项目待办。' })}
    </p>
    <Spin spinning={loading}>
      {failed && <div className="knowledge-item-meta">{t('workspace.sessionTodos.failed', { defaultValue: '任务清单加载失败' })}</div>}
      {!failed && !items.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.sessionTodos.empty', { defaultValue: 'AI 还没有创建本会话任务' })} />}
      <div className="session-todo-list">
        {items.map(item => {
          const meta = stateMeta[item.state] || stateMeta.PENDING;
          return <div className={`session-todo-row${item.state === 'COMPLETED' ? ' is-done' : ''}`} key={item.id}>
            <span className="session-todo-icon">{meta.icon}</span>
            <Typography.Text delete={item.state === 'COMPLETED'}>{item.text}</Typography.Text>
            <Tag color={meta.color}>{meta.label}</Tag>
          </div>;
        })}
      </div>
    </Spin>
  </Drawer>;
}
