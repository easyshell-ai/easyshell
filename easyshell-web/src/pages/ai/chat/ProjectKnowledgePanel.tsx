import { useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Collapse, Empty, Form, Input, Modal, Progress, Select, Spin, Tabs, Tag, Typography, message } from 'antd';
import { ReloadOutlined, RobotOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { createKnowledgeEntry, getKnowledgeBases } from '../../../api/customKnowledge';
import { getSessionProjectKnowledge, type KnowledgeItem } from '../../../api/knowledge';
import { useChatSessionScope, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';
import MarkdownContent from '../../../components/MarkdownContent';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { checked, failureMessage, useRemote } from '../../knowledge/remote';

function todoReadyKey(item: KnowledgeItem) {
  return item.completed ? null : item.ready ? 'workspace.knowledge.todoReady' : 'workspace.knowledge.todoWaiting';
}

interface CopyValues { baseId: string; title: string; content: string }

function NoteCopyReview({ note, onClose, onSaved }: {
  note: KnowledgeItem;
  onClose: () => void;
  onSaved: (base: { id: string; name: string }) => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<CopyValues>();
  const [saving, setSaving] = useState(false);
  const inFlight = useRef(false);
  const [saveError, setSaveError] = useState('');
  const loadTargets = useCallback(async () => {
    const bases = checked(await getKnowledgeBases(), t('knowledge.loadFailed')) ?? [];
    return bases.filter(base => !base.readonly);
  }, [t]);
  const targets = useRemote(loadTargets, true, t('knowledge.loadFailed'));

  async function save(values: CopyValues) {
    if (inFlight.current) return;
    const target = targets.data?.find(base => base.id === values.baseId);
    if (!target || targets.loading || targets.error) {
      setSaveError(t('knowledge.selectLibraryTarget'));
      return;
    }
    inFlight.current = true;
    setSaving(true);
    setSaveError('');
    try {
      checked(await createKnowledgeEntry(target.id, {
        title: values.title.trim(), content: values.content, enabled: true,
      }), t('knowledge.entrySaveFailed'));
      onSaved(target);
    } catch (failure) {
      setSaveError(failureMessage(failure, t('knowledge.entrySaveFailed')));
    } finally {
      inFlight.current = false;
      setSaving(false);
    }
  }

  return <Modal open title={t('workspace.knowledge.reviewNoteCopy')} onCancel={() => !saving && onClose()}
    onOk={() => form.submit()} confirmLoading={saving} okText={t('knowledge.saveToLibrary')}
    okButtonProps={{ disabled: targets.loading || !!targets.error || !targets.data?.length }}>
    {targets.error && <Alert showIcon type="error" title={targets.error}
      action={<Button size="small" onClick={() => void targets.reload()}>{t('common.retry')}</Button>} />}
    {!targets.loading && !targets.error && !targets.data?.length && <Alert showIcon type="info" title={t('knowledge.createBaseFirst')}
      action={<Button size="small" href="/knowledge">{t('knowledge.sectionLibrary')}</Button>} />}
    {saveError && <Alert showIcon type="error" title={saveError} />}
    {note.originSessionId && <Typography.Paragraph type="secondary">
      {t('workspace.knowledge.fromSession')} {note.originSessionId.slice(0, 12)}…
    </Typography.Paragraph>}
    <Form form={form} layout="vertical" disabled={saving} onFinish={values => void save(values)}
      initialValues={{ title: maskChatSecrets(note.title), content: maskChatSecrets(note.body ?? '') }}>
      <Form.Item name="baseId" label={t('knowledge.libraryTarget')} rules={[{ required: true, message: t('knowledge.selectLibraryTarget') }]}>
        <Select loading={targets.loading} disabled={targets.loading || !!targets.error}
          options={targets.data?.map(base => ({ value: base.id, label: base.name }))} />
      </Form.Item>
      <Form.Item name="title" label={t('knowledge.entryTitle')} rules={[{ required: true, whitespace: true, max: 255 }]}><Input /></Form.Item>
      <Form.Item name="content" label={t('knowledge.markdown')} rules={[{ required: true, whitespace: true }]}><Input.TextArea rows={8} /></Form.Item>
    </Form>
  </Modal>;
}

/** AI notebook: shared by a cluster, otherwise private to the current session. */
export default function ProjectKnowledgePanel({ active, sessionId, clusterId }: {
  active: boolean;
  sessionId: string | null;
  clusterId: number | null;
}) {
  // Reset the displayed entries and tab state before rendering a different session.
  const view = useChatSessionScope(sessionId);
  const visibleSessionId = active ? view.sessionId : null;
  return <SessionNotebook key={visibleSessionId} sessionId={visibleSessionId} clusterId={clusterId} />;
}

function SessionNotebook({ sessionId, clusterId }: { sessionId: string | null; clusterId: number | null }) {
  const { t } = useTranslation();
  const [items, setItems] = useState<KnowledgeItem[]>([]);
  const [loading, setLoading] = useState(!!sessionId);
  const [reviewNote, setReviewNote] = useState<KnowledgeItem | null>(null);
  const [savedBase, setSavedBase] = useState<{ id: string; name: string } | null>(null);
  const pending = useRef<AbortController | null>(null);

  const refresh = useCallback((reason: ChatReadReason) => {
    if (!sessionId || document.hidden || (pending.current && reason === 'poll')) return;
    pending.current?.abort();
    const request = new AbortController();
    pending.current = request;
    void getSessionProjectKnowledge(sessionId, request.signal)
      .then(response => {
        if (request.signal.aborted) return;
        if (response.code !== 200) {
          setItems([]);
          message.error(t('workspace.knowledge.loadFailed'));
          return;
        }
        setItems(response.data || []);
      })
      .catch(() => {
        if (!request.signal.aborted) message.error(t('workspace.knowledge.loadFailed'));
      })
      .finally(() => {
        if (!request.signal.aborted) {
          pending.current = null;
          setLoading(false);
        }
      });
  }, [sessionId, t]);

  useLayoutEffect(() => () => pending.current?.abort(), []);
  useVisibleChatPoll(refresh, sessionId ? 10000 : null);

  const notes = useMemo(() => items.filter(item => item.kind === 'NOTE'), [items]);
  const plans = useMemo(() => items.filter(item => item.kind === 'PLAN'), [items]);
  const todos = useMemo(() => items.filter(item => item.kind === 'TODO'), [items]);
  const planTitle = (id?: string | null) => plans.find(plan => plan.id === id)?.title;
  const todosFor = (planId: string) => todos.filter(todo => todo.planId === planId);

  const markdown = (value?: string | null) => value
    ? <div className="knowledge-markdown"><MarkdownContent content={maskChatSecrets(value)} hideImages /></div>
    : null;

  const noteItems = notes.map(item => ({
    key: item.id,
    label: <span className="knowledge-list-title">{item.title}</span>,
    children: <div className="knowledge-list-body">
      {markdown(item.body)}
      {item.originSessionId && <div className="knowledge-item-meta">
        {t('workspace.knowledge.fromSession')} {item.originSessionId.slice(0, 12)}…
      </div>}
      <Button size="small" icon={<SaveOutlined aria-hidden />} onClick={() => setReviewNote(item)}>
        {t('knowledge.saveToLibrary')}
      </Button>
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
      <Button size="small" type="text" icon={<ReloadOutlined />} onClick={() => refresh('invalidate')}
        aria-label={t('common.refresh')} disabled={!sessionId} />
    </div>
    <p className="knowledge-intro">
      {!sessionId ? t('workspace.knowledge.noSession')
        : clusterId != null
          ? t('workspace.knowledge.clusterScope')
          : t('workspace.knowledge.sessionScope')}
    </p>
    {savedBase && <Alert showIcon type="success" title={t('knowledge.savedToLibrary')} closable
      onClose={() => setSavedBase(null)} action={<Button size="small" href={`/knowledge?base=${encodeURIComponent(savedBase.id)}`}>
        {savedBase.name}
      </Button>} />}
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
    {reviewNote && <NoteCopyReview note={reviewNote} onClose={() => setReviewNote(null)} onSaved={base => {
      setReviewNote(null);
      setSavedBase(base);
    }} />}
  </aside>;
}
