import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Button, Checkbox, Drawer, Empty, Form, Input, Modal, Popconfirm, Progress, Select, Space,
  Spin, Tag, Typography, message,
} from 'antd';
import { DeleteOutlined, EditOutlined, PlusOutlined, PushpinFilled, PushpinOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  addSessionSource, createProjectKnowledge, deleteProjectKnowledge, deleteSessionSource, getProjectKnowledge,
  getSessionKnowledgePins, getSessionSources, pinSessionKnowledge, unpinSessionKnowledge, updateProjectKnowledge,
  type KnowledgeItem, type KnowledgeKind, type SourceContext,
} from '../../../api/knowledge';

interface FormValues { kind: KnowledgeKind; title: string; body?: string; planId?: string; dependsOn?: string[]; }

export default function ProjectKnowledgePanel({ open, onClose, sessionId, workspaceClusterId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
  workspaceClusterId: number;
}) {
  const { t } = useTranslation();
  const [items, setItems] = useState<KnowledgeItem[]>([]);
  const [pins, setPins] = useState<Set<string>>(new Set());
  const [loading, setLoading] = useState(false);
  const [editing, setEditing] = useState<KnowledgeItem | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [sources, setSources] = useState<SourceContext[]>([]);
  const [sourceOpen, setSourceOpen] = useState(false);
  const [sourceSaving, setSourceSaving] = useState(false);
  const [sourceForm] = Form.useForm<{ kind: SourceContext['kind']; title: string; reference?: string; content?: string }>();
  const [form] = Form.useForm<FormValues>();
  const planId = Form.useWatch('planId', form);
  const kind = Form.useWatch('kind', form);

  const refresh = useCallback(async () => {
    setLoading(true);
    try {
      const [listResponse, pinResponse, sourceResponse] = await Promise.all([
        getProjectKnowledge(workspaceClusterId),
        sessionId ? getSessionKnowledgePins(sessionId) : Promise.resolve(null),
        sessionId ? getSessionSources(sessionId) : Promise.resolve(null),
      ]);
      if (listResponse.code === 200) setItems(listResponse.data || []);
      if (pinResponse && pinResponse.code === 200) setPins(new Set((pinResponse.data || []).map(item => item.id)));
      if (sourceResponse && sourceResponse.code === 200) setSources(sourceResponse.data || []);
    } catch {
      message.error(t('workspace.knowledge.loadFailed', { defaultValue: '项目知识加载失败' }));
    } finally {
      setLoading(false);
    }
  }, [sessionId, t, workspaceClusterId]);

  useEffect(() => {
    if (!open) return;
    void refresh();
  }, [open, refresh]);

  const plans = useMemo(() => items.filter(item => item.kind === 'PLAN'), [items]);
  const notes = useMemo(() => items.filter(item => item.kind === 'NOTE'), [items]);
  const todos = useMemo(() => items.filter(item => item.kind === 'TODO'), [items]);
  const planTodos = (id: string) => todos.filter(todo => todo.planId === id);
  const looseTodos = todos.filter(todo => !todo.planId);
  const pinnedItems = items.filter(item => pins.has(item.id));

  const openCreate = (nextKind: KnowledgeKind) => {
    setEditing(null);
    form.setFieldsValue({ kind: nextKind, title: '', body: '', planId: undefined, dependsOn: [] });
    setModalOpen(true);
  };

  const openEdit = (item: KnowledgeItem) => {
    setEditing(item);
    form.setFieldsValue({ kind: item.kind, title: item.title, body: item.body || '',
      planId: item.planId || undefined, dependsOn: item.dependsOn || [] });
    setModalOpen(true);
  };

  const submit = async () => {
    const values = await form.validateFields();
    setSaving(true);
    try {
      if (editing) {
        const response = await updateProjectKnowledge(editing.id, {
          title: values.title, body: values.body || '',
          completed: editing.completed,
          planId: values.kind === 'TODO' ? (values.planId || null) : null,
          dependsOn: values.kind === 'TODO' ? (values.dependsOn || []) : [],
          expectedVersion: editing.version,
        });
        if (response.code !== 200) throw new Error(response.message);
      } else {
        const response = await createProjectKnowledge({
          workspaceClusterId, kind: values.kind, title: values.title, body: values.body || '',
          planId: values.kind === 'TODO' ? (values.planId || null) : null,
          dependsOn: values.kind === 'TODO' ? (values.dependsOn || []) : [],
          originSessionId: sessionId || null,
          linkedSessionId: values.kind === 'PLAN' ? (sessionId || null) : null,
        });
        if (response.code !== 200) throw new Error(response.message);
      }
      setModalOpen(false);
      setEditing(null);
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.knowledge.saveFailed', { defaultValue: '保存失败，可能已被其他人修改' }));
    } finally {
      setSaving(false);
    }
  };

  const remove = async (item: KnowledgeItem) => {
    try {
      const response = await deleteProjectKnowledge(item.id, item.version);
      if (response.code !== 200) throw new Error(response.message);
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.knowledge.deleteFailed', { defaultValue: '删除失败' }));
    }
  };

  const toggleDone = async (item: KnowledgeItem, completed: boolean) => {
    try {
      const response = await updateProjectKnowledge(item.id, { completed, expectedVersion: item.version });
      if (response.code !== 200) throw new Error(response.message);
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.knowledge.saveFailed', { defaultValue: '保存失败，可能已被其他人修改' }));
    }
  };

  const addSource = async () => {
    if (!sessionId) return;
    const values = await sourceForm.validateFields();
    setSourceSaving(true);
    try {
      const response = await addSessionSource(sessionId, { kind: values.kind, title: values.title,
        reference: values.reference, content: values.content });
      if (response.code !== 200) throw new Error(response.message);
      setSourceOpen(false);
      sourceForm.resetFields();
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.knowledge.sourceSaveFailed', { defaultValue: '来源上下文保存失败' }));
    } finally { setSourceSaving(false); }
  };

  const removeSource = async (source: SourceContext) => {
    if (!sessionId) return;
    try {
      const response = await deleteSessionSource(sessionId, source.id);
      if (response.code !== 200) throw new Error(response.message);
      await refresh();
    } catch (error) {
      message.error((error as Error).message || t('workspace.knowledge.sourceDeleteFailed', { defaultValue: '来源上下文删除失败' }));
    }
  };

  const togglePin = async (item: KnowledgeItem) => {
    if (!sessionId) return;
    try {
      if (pins.has(item.id)) await unpinSessionKnowledge(sessionId, item.id);
      else await pinSessionKnowledge(sessionId, item.id);
      await refresh();
    } catch {
      message.error(t('workspace.knowledge.pinFailed', { defaultValue: '固定失败' }));
    }
  };

  const itemRow = (item: KnowledgeItem, withCheckbox = false) => (
    <div className={`knowledge-item${item.completed ? ' is-done' : ''}`} key={item.id}>
      <div className="knowledge-item-main">
        {withCheckbox && <Checkbox checked={item.completed} onChange={event => void toggleDone(item, event.target.checked)}
          aria-label={t('workspace.knowledge.done', { defaultValue: '完成' })} />}
        <div style={{ minWidth: 0 }}>
          <div className="knowledge-item-title">
            <Typography.Text delete={item.completed}>{item.title}</Typography.Text>
            {item.kind === 'TODO' && !item.completed && <Tag color={item.ready ? 'green' : 'default'}>
              {item.ready ? t('workspace.knowledge.ready', { defaultValue: '可开始' })
                : t('workspace.knowledge.waiting', { defaultValue: '等待依赖' })}
            </Tag>}
          </div>
          {item.body && <div className="knowledge-item-body">{item.body}</div>}
          {item.kind === 'TODO' && item.dependsOn.length > 0 && <div className="knowledge-item-meta">
            {t('workspace.knowledge.dependsOn', { defaultValue: '依赖' })}: {item.dependsOn
              .map(id => items.find(candidate => candidate.id === id)?.title || id).join('、')}
          </div>}
        </div>
      </div>
      <Space size={2}>
        {sessionId && <Button type="text" size="small" onClick={() => void togglePin(item)}
          aria-label={pins.has(item.id) ? t('workspace.knowledge.unpin', { defaultValue: '取消固定' })
            : t('workspace.knowledge.pin', { defaultValue: '固定到会话' })}
          icon={pins.has(item.id) ? <PushpinFilled /> : <PushpinOutlined />} />}
        <Button type="text" size="small" onClick={() => openEdit(item)}
          aria-label={t('workspace.knowledge.edit', { defaultValue: '编辑' })} icon={<EditOutlined />} />
        <Popconfirm title={t('workspace.knowledge.confirmDelete', { defaultValue: '删除这条项目知识？' })}
          onConfirm={() => void remove(item)}>
          <Button type="text" size="small" danger
            aria-label={t('workspace.knowledge.delete', { defaultValue: '删除' })} icon={<DeleteOutlined />} />
        </Popconfirm>
      </Space>
    </div>
  );

  return <Drawer title={t('workspace.knowledge.title', { defaultValue: '项目知识' })} open={open}
    onClose={onClose} width="min(520px, 100vw)" destroyOnClose={false}>
    <Spin spinning={loading}>
      <div className="knowledge-toolbar">
        <Button icon={<PlusOutlined />} onClick={() => openCreate('NOTE')}>
          {t('workspace.knowledge.addNote', { defaultValue: '笔记' })}
        </Button>
        <Button icon={<PlusOutlined />} onClick={() => openCreate('PLAN')}>
          {t('workspace.knowledge.addPlan', { defaultValue: '计划' })}
        </Button>
        <Button icon={<PlusOutlined />} onClick={() => openCreate('TODO')}>
          {t('workspace.knowledge.addTodo', { defaultValue: '待办' })}
        </Button>
      </div>
      {!items.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.knowledge.empty', { defaultValue: '还没有项目笔记、计划或待办' })} />}
      {!!pinnedItems.length && <section className="knowledge-section">
        <h4>{t('workspace.knowledge.pinned', { defaultValue: '本会话固定' })}</h4>
        {pinnedItems.map(item => itemRow(item, item.kind === 'TODO'))}
      </section>}
      {sessionId && <section className="knowledge-section">
        <div className="knowledge-source-head">
          <h4>{t('workspace.knowledge.sources', { defaultValue: '来源上下文' })}</h4>
          <Button size="small" icon={<PlusOutlined />} onClick={() => { sourceForm.setFieldsValue({ kind: 'ISSUE' }); setSourceOpen(true); }}>
            {t('workspace.knowledge.addSource', { defaultValue: '添加工单/告警/日志' })}
          </Button>
        </div>
        {!sources.length && <div className="knowledge-item-meta">
          {t('workspace.knowledge.noSources', { defaultValue: '未添加外部来源；服务端不会主动抓取 URL。' })}
        </div>}
        {sources.map(source => <div className="knowledge-item" key={source.id}>
          <div className="knowledge-item-main">
            <div style={{ minWidth: 0 }}>
              <div className="knowledge-item-title"><Tag>{source.kind}</Tag><Typography.Text>{source.title}</Typography.Text></div>
              {source.reference && <div className="knowledge-item-meta">{source.reference}</div>}
              {source.content && <div className="knowledge-item-body">{source.content.slice(0, 400)}</div>}
            </div>
          </div>
          <Popconfirm title={t('workspace.knowledge.confirmDelete', { defaultValue: '删除这条项目知识？' })}
            onConfirm={() => void removeSource(source)}>
            <Button type="text" size="small" danger icon={<DeleteOutlined />}
              aria-label={t('workspace.knowledge.delete', { defaultValue: '删除' })} />
          </Popconfirm>
        </div>)}
      </section>}
      {!!notes.length && <section className="knowledge-section">
        <h4>{t('workspace.knowledge.notes', { defaultValue: '笔记' })}</h4>
        {notes.map(item => itemRow(item))}
      </section>}
      {!!plans.length && <section className="knowledge-section">
        <h4>{t('workspace.knowledge.plans', { defaultValue: '计划' })}</h4>
        {plans.map(plan => {
          const children = planTodos(plan.id);
          const done = children.filter(todo => todo.completed).length;
          return <div className="knowledge-plan" key={plan.id}>
            {itemRow(plan)}
            {!!children.length && <div className="knowledge-plan-progress">
              <Progress percent={children.length ? Math.round(done * 100 / children.length) : 0} size="small" />
              {children.map(todo => itemRow(todo, true))}
            </div>}
          </div>;
        })}
      </section>}
      {!!looseTodos.length && <section className="knowledge-section">
        <h4>{t('workspace.knowledge.looseTodos', { defaultValue: '待办' })}</h4>
        {looseTodos.map(item => itemRow(item, true))}
      </section>}
    </Spin>
    <Modal title={editing ? t('workspace.knowledge.editItem', { defaultValue: '编辑项目知识' })
      : t('workspace.knowledge.newItem', { defaultValue: '新建项目知识' })}
      open={modalOpen} onCancel={() => { setModalOpen(false); setEditing(null); }}
      onOk={() => void submit()} confirmLoading={saving} destroyOnClose>
      <Form form={form} layout="vertical">
        <Form.Item name="kind" label={t('workspace.knowledge.kind', { defaultValue: '类型' })} rules={[{ required: true }]}>
          <Select disabled={!!editing} options={[
            { value: 'NOTE', label: t('workspace.knowledge.notes', { defaultValue: '笔记' }) },
            { value: 'PLAN', label: t('workspace.knowledge.plans', { defaultValue: '计划' }) },
            { value: 'TODO', label: t('workspace.knowledge.todos', { defaultValue: '待办' }) },
          ]} />
        </Form.Item>
        <Form.Item name="title" label={t('workspace.knowledge.itemTitle', { defaultValue: '标题' })}
          rules={[{ required: true, max: 200 }]}>
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item name="body" label={t('workspace.knowledge.body', { defaultValue: '内容' })}>
          <Input.TextArea rows={6} maxLength={20000} showCount />
        </Form.Item>
        {kind === 'TODO' && <>
          <Form.Item name="planId" label={t('workspace.knowledge.plan', { defaultValue: '所属计划' })}>
            <Select allowClear options={plans.map(plan => ({ value: plan.id, label: plan.title }))} />
          </Form.Item>
          <Form.Item name="dependsOn" label={t('workspace.knowledge.dependencies', { defaultValue: '依赖待办' })}>
            <Select mode="multiple" options={todos.filter(todo => todo.id !== editing?.id && (!planId || todo.planId === planId))
              .map(todo => ({ value: todo.id, label: todo.title }))} />
          </Form.Item>
        </>}
      </Form>
    </Modal>
    <Modal title={t('workspace.knowledge.addSource', { defaultValue: '添加工单/告警/日志' })}
      open={sourceOpen} onCancel={() => setSourceOpen(false)} onOk={() => void addSource()}
      confirmLoading={sourceSaving} destroyOnClose>
      <Form form={sourceForm} layout="vertical">
        <Form.Item name="kind" label={t('workspace.knowledge.sourceKind', { defaultValue: '来源类型' })} rules={[{ required: true }]}>
          <Select options={[
            { value: 'ISSUE', label: 'Issue / Ticket' },
            { value: 'ALERT', label: 'Alert' },
            { value: 'DASHBOARD', label: 'Dashboard' },
            { value: 'TASK_LOG', label: 'Task log' },
            { value: 'URL', label: 'URL reference' },
            { value: 'NOTE', label: 'Note' },
          ]} />
        </Form.Item>
        <Form.Item name="title" label={t('workspace.knowledge.itemTitle', { defaultValue: '标题' })} rules={[{ required: true, max: 200 }]}>
          <Input maxLength={200} />
        </Form.Item>
        <Form.Item name="reference" label={t('workspace.knowledge.sourceReference', { defaultValue: '引用/链接（可选，不自动抓取）' })}>
          <Input maxLength={1000} />
        </Form.Item>
        <Form.Item name="content" label={t('workspace.knowledge.body', { defaultValue: '内容' })}>
          <Input.TextArea rows={6} maxLength={50000} showCount />
        </Form.Item>
      </Form>
    </Modal>
  </Drawer>;
}
