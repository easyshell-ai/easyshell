import { useCallback, useEffect, useMemo, useState } from 'react';
import { Button, Checkbox, Collapse, Empty, Progress, Spin, Tabs, Tag, Typography, message } from 'antd';
import { ReloadOutlined, RobotOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getProjectKnowledge, getSessionProjectKnowledge, type KnowledgeItem } from '../../../api/knowledge';
import MarkdownContent from '../../../components/MarkdownContent';
import { maskChatSecrets } from '../../../utils/chatDisplay';

function todoReadyKey(item: KnowledgeItem) {
  return item.completed ? null : item.ready ? 'workspace.knowledge.todoReady' : 'workspace.knowledge.todoWaiting';
}

/** AI notebook: shared by a cluster, otherwise private to the current session. */
export default function ProjectKnowledgePanel({ active, sessionId, clusterId }: {
  active: boolean;
  sessionId: string | null;
  clusterId: number | null;
}) {
  const { t } = useTranslation();
  const [items, setItems] = useState<KnowledgeItem[]>([]);
  const [loading, setLoading] = useState(true);

  const refresh = useCallback(async () => {
    if (!sessionId && clusterId == null) { setItems([]); setLoading(false); return; }
    try {
      const response = sessionId
        ? await getSessionProjectKnowledge(sessionId)
        : await getProjectKnowledge(clusterId!);
      if (response.code === 200) setItems(response.data || []);
    } catch {
      message.error(t('workspace.knowledge.loadFailed'));
    } finally { setLoading(false); }
  }, [sessionId, clusterId, t]);

  useEffect(() => {
    if (!active || (!sessionId && clusterId == null)) return;
    setLoading(true);
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, 10000);
    return () => window.clearInterval(timer);
  }, [active, sessionId, clusterId, refresh]);

  const notes = useMemo(() => items.filter(item => item.kind === 'NOTE'), [items]);
  const plans = useMemo(() => items.filter(item => item.kind === 'PLAN'), [items]);
  const todos = useMemo(() => items.filter(item => item.kind === 'TODO'), [items]);
  const planTitle = (id?: string | null) => plans.find(plan => plan.id === id)?.title;
  const todosFor = (planId: string) => todos.filter(todo => todo.planId === planId);

  const markdown = (value?: string | null) => value
    ? <div className="knowledge-markdown"><MarkdownContent content={maskChatSecrets(value)} /></div>
    : null;

  const noteItems = notes.map(item => ({
    key: item.id,
    label: <span className="knowledge-list-title">{item.title}</span>,
    children: <div className="knowledge-list-body">
      {markdown(item.body)}
      {item.originSessionId && <div className="knowledge-item-meta">
        {t('workspace.knowledge.fromSession')} {item.originSessionId.slice(0, 12)}…
      </div>}
    </div>,
  }));

  const todoRow = (item: KnowledgeItem) => {
    const readyKey = todoReadyKey(item);
    return <div className={`knowledge-item${item.completed ? ' is-done' : ''}`} key={item.id}>
    <div className="knowledge-item-main">
      <Checkbox checked={item.completed} disabled aria-label={item.completed ? t('workspace.knowledge.todoCompleted') : t('workspace.knowledge.todoIncomplete')} />
      <div style={{ minWidth: 0 }}>
        <div className="knowledge-item-title">
          <Typography.Text delete={item.completed}>{item.title}</Typography.Text>
          {readyKey && <Tag color={item.ready ? 'green' : 'default'}>{t(readyKey)}</Tag>}
        </div>
        {item.planId && <div className="knowledge-item-meta">{t('workspace.knowledge.plan')}: {planTitle(item.planId) || item.planId}</div>}
      </div>
    </div>
  </div>;
  };

  const planItems = plans.map(plan => {
    const children = todosFor(plan.id);
    const done = children.filter(todo => todo.completed).length;
    return {
      key: plan.id,
      label: <span className="knowledge-list-title">{plan.title}</span>,
      children: <div className="knowledge-list-body">
        {markdown(plan.body)}
        {!!children.length && <div className="knowledge-plan-progress">
          <Progress percent={Math.round(done * 100 / children.length)} size="small" />
          {children.map(todoRow)}
        </div>}
      </div>,
    };
  });

  return <aside className="workspace-info-panel workspace-knowledge-column"
    aria-label={t('workspace.knowledge.title')}>
    <div className="workspace-info-heading">
      <Typography.Text strong><RobotOutlined /> {t('workspace.knowledge.title')}</Typography.Text>
      <Button size="small" type="text" icon={<ReloadOutlined />} onClick={() => void refresh()}
        aria-label={t('common.refresh')} />
    </div>
    <p className="knowledge-intro">
      {!sessionId && clusterId == null ? t('workspace.knowledge.noSession')
        : clusterId != null
          ? t('workspace.knowledge.clusterScope')
          : t('workspace.knowledge.sessionScope')}
    </p>
    <Spin spinning={loading}>
      <Tabs size="small" defaultActiveKey="notes" items={[
        { key: 'notes', label: `${t('workspace.knowledge.notes')} ${notes.length}`,
          children: notes.length ? <Collapse size="small" ghost items={noteItems} />
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noNotes')} /> },
        { key: 'todos', label: `${t('workspace.knowledge.todos')} ${todos.length}`,
          children: todos.length ? <div className="knowledge-todo-list">{todos.map(todoRow)}</div>
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noTodos')} /> },
        { key: 'plans', label: `${t('workspace.knowledge.plansShort')} ${plans.length}`,
          children: plans.length ? <Collapse size="small" ghost items={planItems} />
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noPlans')} /> },
      ]} />
    </Spin>
  </aside>;
}
