import { useCallback, useEffect, useMemo, useState } from 'react';
import { Button, Checkbox, Empty, Progress, Spin, Tabs, Tag, Typography, message } from 'antd';
import { ReloadOutlined, RobotOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSessionProjectKnowledge, type KnowledgeItem } from '../../../api/knowledge';

function todoReadyLabel(item: KnowledgeItem) {
  return item.completed ? null : item.ready ? '可开始' : '等待依赖';
}

/** AI notebook: shared by a cluster, otherwise private to the current session. */
export default function ProjectKnowledgePanel({ active, sessionId, clusterId }: {
  active: boolean;
  sessionId: string | null;
  clusterId: number | null;
}) {
  const { t } = useTranslation();
  const [items, setItems] = useState<KnowledgeItem[]>([]);
  const [loading, setLoading] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setItems([]); return; }
    setLoading(true);
    try {
      const response = await getSessionProjectKnowledge(sessionId);
      if (response.code === 200) setItems(response.data || []);
    } catch {
      message.error(t('workspace.knowledge.loadFailed', { defaultValue: '项目知识加载失败' }));
    } finally { setLoading(false); }
  }, [sessionId, t]);

  useEffect(() => {
    if (!active || !sessionId) return;
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, 10000);
    return () => window.clearInterval(timer);
  }, [active, sessionId, refresh]);

  const notes = useMemo(() => items.filter(item => item.kind === 'NOTE'), [items]);
  const plans = useMemo(() => items.filter(item => item.kind === 'PLAN'), [items]);
  const todos = useMemo(() => items.filter(item => item.kind === 'TODO'), [items]);
  const planTitle = (id?: string | null) => plans.find(plan => plan.id === id)?.title;
  const todosFor = (planId: string) => todos.filter(todo => todo.planId === planId);

  const noteRow = (item: KnowledgeItem) => <div className="knowledge-read-row" key={item.id}>
    <Typography.Text strong>{item.title}</Typography.Text>
    {item.body && <div className="knowledge-item-body">{item.body}</div>}
    {item.originSessionId && <div className="knowledge-item-meta">
      {t('workspace.knowledge.fromSession', { defaultValue: '来自会话' })} {item.originSessionId.slice(0, 12)}…
    </div>}
  </div>;

  const todoRow = (item: KnowledgeItem) => <div className={`knowledge-item${item.completed ? ' is-done' : ''}`} key={item.id}>
    <div className="knowledge-item-main">
      <Checkbox checked={item.completed} disabled aria-label={item.completed ? '已完成' : '未完成'} />
      <div style={{ minWidth: 0 }}>
        <div className="knowledge-item-title">
          <Typography.Text delete={item.completed}>{item.title}</Typography.Text>
          {todoReadyLabel(item) && <Tag color={item.ready ? 'green' : 'default'}>{todoReadyLabel(item)}</Tag>}
        </div>
        {item.planId && <div className="knowledge-item-meta">{t('workspace.knowledge.plan', { defaultValue: '所属计划' })}: {planTitle(item.planId) || item.planId}</div>}
        {item.body && <div className="knowledge-item-body">{item.body}</div>}
      </div>
    </div>
  </div>;

  const planPane = (plan: KnowledgeItem) => {
    const children = todosFor(plan.id);
    const done = children.filter(todo => todo.completed).length;
    return <div className="knowledge-plan" key={plan.id}>
      <div className="knowledge-read-row">
        <Typography.Text strong>{plan.title}</Typography.Text>
        {plan.body && <div className="knowledge-item-body">{plan.body}</div>}
      </div>
      {!!children.length && <div className="knowledge-plan-progress">
        <Progress percent={Math.round(done * 100 / children.length)} size="small" />
        {children.map(todoRow)}
      </div>}
    </div>;
  };

  return <aside className="workspace-info-panel workspace-knowledge-column"
    aria-label={t('workspace.knowledge.title', { defaultValue: 'AI 项目笔记' })}>
    <div className="workspace-info-heading">
      <Typography.Text strong><RobotOutlined /> {t('workspace.knowledge.title', { defaultValue: 'AI 项目笔记' })}</Typography.Text>
      <Button size="small" type="text" icon={<ReloadOutlined />} onClick={() => void refresh()}
        aria-label={t('common.refresh')} />
    </div>
    <p className="knowledge-intro">
      {!sessionId ? t('workspace.knowledge.noSession', { defaultValue: '选择会话后查看 AI 笔记。' })
        : clusterId != null
          ? t('workspace.knowledge.clusterScope', { defaultValue: '与当前集群内的会话共享；内容由 AI 维护，用户只读。' })
          : t('workspace.knowledge.sessionScope', { defaultValue: '当前会话未绑定集群，笔记只属于本会话；内容由 AI 维护，用户只读。' })}
    </p>
    <Spin spinning={loading}>
      <Tabs size="small" defaultActiveKey="notes" items={[
        { key: 'notes', label: `${t('workspace.knowledge.notes', { defaultValue: '笔记' })} ${notes.length}`,
          children: notes.length ? <>{notes.map(noteRow)}</>
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noNotes', { defaultValue: 'AI 还没有记录笔记' })} /> },
        { key: 'todos', label: `${t('workspace.knowledge.todos', { defaultValue: '待办' })} ${todos.length}`,
          children: todos.length ? <>{todos.map(todoRow)}</>
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noTodos', { defaultValue: 'AI 还没有创建待办' })} /> },
        { key: 'plans', label: `${t('workspace.knowledge.plansShort', { defaultValue: '计划' })} ${plans.length}`,
          children: plans.length ? <>{plans.map(planPane)}</>
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workspace.knowledge.noPlans', { defaultValue: 'AI 还没有创建计划' })} /> },
      ]} />
    </Spin>
  </aside>;
}
