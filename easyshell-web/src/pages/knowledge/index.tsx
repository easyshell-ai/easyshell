import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import {
  Alert,
  Button,
  Card,
  Col,
  Empty,
  Form,
  Input,
  List,
  Modal,
  Pagination,
  Popconfirm,
  Row,
  Space,
  Spin,
  Switch,
  Tabs,
  Tag,
  Typography,
  message,
} from 'antd';
import {
  BookOutlined,
  DeleteOutlined,
  EditOutlined,
  ImportOutlined,
  PlusOutlined,
  ReloadOutlined,
  SearchOutlined,
  TeamOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import PageShell from '../../layouts/PageShell';
import FormModal from '../../components/form/FormModal';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import {
  createKnowledgeBase,
  deleteKnowledgeBase,
  deleteKnowledgeEntry,
  getKnowledgeBases,
  getKnowledgeEntries,
  getKnowledgeEntry,
  updateKnowledgeBase,
  type KnowledgeBase,
  type KnowledgeBaseInput,
  type KnowledgeEntry,
} from '../../api/customKnowledge';
import './knowledge.css';
import KnowledgeWorkspace from './KnowledgeWorkspace';
import DocumentEditor from './DocumentEditor';
import KnowledgeSearch from './KnowledgeSearch';
import BlockDialog from './BlockDialog';
import { useDocumentLabels } from './documentTools';
import ConnectorManager from './connectors/ConnectorManager';
import { checked, useCurrentScope, useRemote } from './remote';

const sections = ['library', 'experience', 'skills', 'mcp'] as const;

const { TextArea } = Input;
const entryPageSize = 50;
const emptyBases: KnowledgeBase[] = [];

interface BaseFormValues {
  name: string;
  description?: string;
  enabled: boolean;
}

function excerpt(content: string): string {
  return content
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/[#>*_`~-]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

export default function KnowledgePage() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  return <KnowledgeLibrary key={epoch} epoch={epoch} />;
}

function KnowledgeLibrary({ epoch }: { epoch: number }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [link, setLink] = useSearchParams();
  const linkedBase = link.get('base');
  const linkedEntry = link.get('entry');
  const linkedBlock = link.get('blockRef') || link.get('block');
  const linkedRevision = link.get('revision') ?? link.get('version');
  const [selection, setSelection] = useState({ linkedBase, linkedEntry, id: linkedBase });
  if (selection.linkedBase !== linkedBase || selection.linkedEntry !== linkedEntry) {
    setSelection({ linkedBase, linkedEntry, id: linkedEntry || selection.linkedBase !== linkedBase ? linkedBase : selection.id });
  }
  const [baseSearch, setBaseSearch] = useState('');
  const [entrySearch, setEntrySearch] = useState('');
  const [entryQuery, setEntryQuery] = useState('');
  const articleRoute = useMemo(() => ({ linkedBase, linkedEntry, linkedBlock, linkedRevision }),
    [linkedBase, linkedEntry, linkedBlock, linkedRevision]);
  const [reader, setReader] = useState<{
    route: typeof articleRoute; article?: KnowledgeEntry; error?: 'unavailable' | 'stale';
  }>();
  const [baseModal, setBaseModal] = useState<{ open: boolean; base: KnowledgeBase | null }>({ open: false, base: null });
  const [baseDirty, setBaseDirty] = useState(false);
  const [editor, setEditor] = useState<React.ComponentProps<typeof DocumentEditor>['target']>();
  const [saving, setSaving] = useState(false);
  const section = linkedBlock || (linkedBase && linkedEntry) ? 'library' : sections.find(key => key === link.get('section')) ?? 'library';
  const setSection = (key: string) => {
    const next = new URLSearchParams(link);
    for (const field of ['entry', 'block', 'blockRef', 'revision', 'version']) next.delete(field);
    if (key === 'library') next.delete('section');
    else next.set('section', key);
    setLink(next, { replace: true });
  };
  const [baseForm] = Form.useForm<BaseFormValues>();
  const baseDefaults = {
    name: baseModal.base?.name ?? '', description: baseModal.base?.description ?? '', enabled: baseModal.base?.enabled ?? true,
  };

  const fallback = t('knowledge.loadFailed');
  const readBases = useCallback(async () => checked(await getKnowledgeBases(), fallback), [fallback]);
  const catalog = useRemote(readBases, section === 'library' || section === 'experience', fallback);
  const bases = catalog.data ?? emptyBases;
  const loadingBases = catalog.loading;
  const error = catalog.error || null;
  const selectedBase = bases.find(base => base.id === selection.id)
    ?? bases.find(base => base.scope === 'SYSTEM') ?? bases[0] ?? null;
  const selectedId = selectedBase?.id ?? null;
  // Keep the initial fallback selected even if a later catalog refresh reorders the bases.
  if (selection.linkedBase === linkedBase && selection.linkedEntry === linkedEntry
    && !loadingBases && !error && selectedId && selection.id !== selectedId) {
    setSelection({ linkedBase, linkedEntry, id: selectedId });
  }
  const article = reader?.route === articleRoute && reader.article?.knowledgeBaseId === selectedId ? reader.article : undefined;
  const linkedEntryError = linkedEntry && linkedBase && !linkedBlock && !loadingBases && !error && selectedId !== linkedBase
    ? 'unavailable' : reader?.route === articleRoute ? reader.error : undefined;
  const readonly = selectedBase?.readonly || selectedBase?.scope === 'SYSTEM';
  const scope = useMemo(() => ({ selectedId, section, articleRoute }), [selectedId, section, articleRoute]);
  const current = useCurrentScope(scope, epoch);
  const [previousScope, setPreviousScope] = useState(scope);
  const mutation = useRef<typeof scope | null>(null);
  if (previousScope !== scope) {
    setPreviousScope(scope);
    setReader(undefined);
    setEditor(undefined);
    setBaseModal({ open: false, base: null });
    setSaving(false);
  }
  const [page, setPage] = useState({ selectedId, entryQuery, number: 0 });
  const entryPage = page.selectedId === selectedId && page.entryQuery === entryQuery ? page.number : 0;
  if (page.selectedId !== selectedId || page.entryQuery !== entryQuery) setPage({ selectedId, entryQuery, number: 0 });
  const readEntries = useCallback(async () => {
    const data = checked(await getKnowledgeEntries(selectedId!, entryPage, entryPageSize, entryQuery || undefined), fallback);
    if (!data || data.page !== entryPage || !Array.isArray(data.items)
      || data.items.some(entry => entry.knowledgeBaseId !== selectedId)) throw new Error();
    return data;
  }, [selectedId, entryPage, entryQuery, fallback]);
  const documents = useRemote(readEntries, section === 'library' && !!selectedId, fallback);
  const entries = documents.data?.items ?? [];
  const entryTotal = documents.data?.total ?? 0;
  const loadingEntries = documents.loading;

  useEffect(() => {
    if (entryQuery === entrySearch.trim()) return;
    const timer = window.setTimeout(() => setEntryQuery(entrySearch.trim()), 250);
    return () => window.clearTimeout(timer);
  }, [entryQuery, entrySearch]);

  useEffect(() => {
    const { linkedBase, linkedEntry, linkedBlock, linkedRevision } = articleRoute;
    if (linkedBlock || !linkedEntry || !linkedBase || selectedId !== linkedBase) return;
    const controller = new AbortController();
    void getKnowledgeEntry(linkedBase, linkedEntry, controller.signal).then(response => {
      if (controller.signal.aborted || !current()) return;
      if (response.code !== 200 || response.data?.id !== linkedEntry || response.data.knowledgeBaseId !== linkedBase) {
        setReader({ route: articleRoute, error: 'unavailable' });
        return;
      }
      if (linkedRevision != null && String(response.data.version) !== linkedRevision) {
        setReader({ route: articleRoute, error: 'stale' });
        return;
      }
      setReader({ route: articleRoute, article: response.data });
    }).catch(() => { if (!controller.signal.aborted && current()) setReader({ route: articleRoute, error: 'unavailable' }); });
    return () => controller.abort();
  }, [articleRoute, selectedId, current]);

  const filteredBases = useMemo(() => {
    const query = baseSearch.trim().toLowerCase();
    if (!query) return bases;
    return bases.filter(base =>
      base.name.toLowerCase().includes(query) || (base.description ?? '').toLowerCase().includes(query));
  }, [baseSearch, bases]);

  const openCreateBase = () => {
    if (!current() || saving || loadingBases) return;
    setBaseDirty(false);
    setBaseModal({ open: true, base: null });
  };

  const openEditBase = () => {
    if (!current() || !selectedBase || readonly || saving) return;
    setBaseDirty(false);
    setBaseModal({ open: true, base: selectedBase });
  };

  const saveBase = async (values: BaseFormValues) => {
    if (!current() || !baseModal.open || mutation.current === scope || (baseModal.base &&
      (readonly || baseModal.base.id !== selectedId || baseModal.base.version !== selectedBase?.version))) return;
    const payload: KnowledgeBaseInput = {
      name: values.name.trim(),
      description: values.description?.trim() || null,
      enabled: values.enabled,
    };
    mutation.current = scope;
    setSaving(true);
    try {
      const response = baseModal.base
        ? await updateKnowledgeBase(baseModal.base.id, { ...payload, expectedVersion: baseModal.base.version })
        : await createKnowledgeBase(payload);
      if (!current()) return;
      if (response.code !== 200 || !response.data?.id || (baseModal.base && response.data.id !== baseModal.base.id)) {
        message.error(response.message || t('knowledge.saveFailed'));
        return;
      }
      message.success(t('common.success'));
      setBaseModal({ open: false, base: null });
      await catalog.reload(true);
      if (current()) setSelection({ linkedBase, linkedEntry, id: response.data.id });
    } catch {
      if (current()) message.error(t('knowledge.saveFailed'));
    } finally {
      if (mutation.current === scope) mutation.current = null;
      if (current()) setSaving(false);
    }
  };

  const removeBase = async () => {
    if (!current() || !selectedBase || readonly || mutation.current === scope) return;
    mutation.current = scope;
    setSaving(true);
    try {
      const response = await deleteKnowledgeBase(selectedBase.id);
      if (!current()) return;
      if (response.code !== 200) {
        message.error(response.message || t('common.deleteFailed'));
        return;
      }
      message.success(t('common.deleteSuccess'));
      await catalog.reload(true);
    } catch {
      if (current()) message.error(t('common.deleteFailed'));
    } finally {
      if (mutation.current === scope) mutation.current = null;
      if (current()) setSaving(false);
    }
  };

  const removeEntry = async (entry: KnowledgeEntry) => {
    if (!current() || !selectedBase || readonly || entry.knowledgeBaseId !== selectedId || mutation.current === scope) return;
    mutation.current = scope;
    setSaving(true);
    try {
      const response = await deleteKnowledgeEntry(selectedBase.id, entry.id);
      if (!current()) return;
      if (response.code !== 200) {
        message.error(response.message || t('common.deleteFailed'));
        return;
      }
      message.success(t('common.deleteSuccess'));
      if (entryPage > 0 && entries.length === 1) {
        setPage(previous => previous === page ? { ...page, number: entryPage - 1 } : previous);
        await catalog.reload(true);
      } else {
        await onSavedEntry(selectedBase.id);
      }
    } catch {
      if (current()) message.error(t('common.deleteFailed'));
    } finally {
      if (mutation.current === scope) mutation.current = null;
      if (current()) setSaving(false);
    }
  };

  const onSavedEntry = async (baseId: string) => {
    if (!current() || (section === 'library' && baseId !== selectedId)) return;
    if (section === 'experience') setSelection({ linkedBase, linkedEntry, id: baseId });
    await Promise.all([catalog.reload(true), documents.reload(true)]);
  };
  const closeArticle = () => {
    setReader(undefined);
    if (linkedEntry) setSection('library');
  };


  return (
    <PageShell
      title={t('knowledge.title')}
      icon={<BookOutlined />}
      extra={section === 'library' || section === 'experience' ? <>
        <KnowledgeSearch key={JSON.stringify([section, selectedId])} bases={bases} initialBase={section === 'library' ? selectedId ?? undefined : undefined} />
        {section === 'library' && <>
        <ConnectorManager />
        <Button icon={<ReloadOutlined />} loading={loadingBases} disabled={saving} onClick={() => void catalog.reload()}>
          {t('common.refresh')}
        </Button>
        <Button type="primary" icon={<PlusOutlined />} disabled={loadingBases || saving} onClick={openCreateBase}>
          {t('knowledge.newBase')}
        </Button>
        </>}
      </> : undefined}
    >
      <Tabs
        activeKey={section}
        onChange={setSection}
        items={[
          { key: 'library', label: t('knowledge.sectionLibrary') },
          { key: 'experience', label: t('knowledge.sectionExperience') },
          { key: 'skills', label: t('knowledge.sectionSkills') },
          { key: 'mcp', label: 'MCP' },
        ]}
      />
      {section === 'library' && <>
      {error && <Alert type="error" showIcon title={error} action={<Button size="small" onClick={() => void catalog.reload()}>{t('common.retry')}</Button>} />}
      {linkedEntryError === 'unavailable' && <Alert type="warning" showIcon title={t('knowledge.linkUnavailable')} />}
      {linkedEntryError === 'stale' && <Alert type="warning" showIcon title={labels.stale}
        action={<Button onClick={() => {
          const next = new URLSearchParams(link);
          next.delete('version');
          next.delete('revision');
          setLink(next, { replace: true });
        }}>{labels.latest}</Button>} />}
      <Row gutter={[16, 16]} className="knowledge-layout">
        <Col xs={24} lg={7}>
          <Card size="small" className="knowledge-base-card" title={t('knowledge.bases')}>
            <Input
              allowClear
              aria-label={t('knowledge.baseSearch')}
              prefix={<SearchOutlined />}
              placeholder={t('knowledge.baseSearch')}
              value={baseSearch}
              onChange={event => setBaseSearch(event.target.value)}
              className="knowledge-base-search"
            />
            {loadingBases ? <div className="knowledge-loading"><Spin /></div> : (
              <List
                dataSource={filteredBases}
                locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.emptyBases')} /> }}
                renderItem={base => (
                  <List.Item
                    className={`knowledge-base-item${base.id === selectedId ? ' is-active' : ''}`}
                  >
                    <button type="button" className="knowledge-base-item-main" aria-pressed={base.id === selectedId}
                      onClick={() => {
                        if (base.id !== selectedId && linkedEntry) setSection('library');
                        setSelection({ linkedBase, linkedEntry, id: base.id });
                      }}>
                      <span className="knowledge-document-context">
                        <Typography.Text strong ellipsis>{base.name}</Typography.Text>
                        <Tag color={base.scope === 'SYSTEM' ? 'blue' : undefined}>{base.scope === 'SYSTEM' ? t('knowledge.systemBase') : labels.local}</Tag>
                        {base.scope === 'SHARED' && <Tag>{t('knowledge.sharedBase')}</Tag>}
                        {!base.enabled && <Tag>{t('common.disabled')}</Tag>}
                      </span>
                      {base.description && <Typography.Text type="secondary" ellipsis>{base.description}</Typography.Text>}
                      <span className="knowledge-base-meta">{t('knowledge.entryCount', { count: base.entryCount })}</span>
                    </button>
                  </List.Item>
                )}
              />
            )}
          </Card>
        </Col>

        <Col xs={24} lg={17}>
          <Card
            size="small"
            className="knowledge-entry-card"
            title={selectedBase ? (
              <div className="knowledge-entry-heading">
                <Space size={6} wrap>
                  <Typography.Text strong>{selectedBase.name}</Typography.Text>
                  {readonly && <Tag color="blue">{t('knowledge.readonly')}</Tag>}
                </Space>
                {selectedBase.description && <Typography.Text type="secondary">{selectedBase.description}</Typography.Text>}
              </div>
            ) : t('knowledge.entries')}
            extra={selectedBase && !readonly && (
              <Space wrap>
                <Button size="small" disabled={saving} icon={<EditOutlined />} onClick={openEditBase}>{t('common.edit')}</Button>
                <Popconfirm key={selectedBase.id} title={t('knowledge.deleteBaseConfirm')} onConfirm={() => void removeBase()}>
                  <Button size="small" disabled={saving} danger icon={<DeleteOutlined />}>{t('common.delete')}</Button>
                </Popconfirm>
                <Button size="small" disabled={saving} type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => setEditor({ kind: 'new', base: selectedBase })}>{labels.create}</Button>
                <Button size="small" disabled={saving} icon={<ImportOutlined aria-hidden />} onClick={() => setEditor({ kind: 'import', base: selectedBase })}>{t('knowledge.importMarkdown')}</Button>
              </Space>
            )}
          >
            {selectedBase && (
              <>
                {readonly && <Alert type="info" showIcon title={t('knowledge.systemReadonly')} className="knowledge-readonly-note" />}
                <Input
                  allowClear
                  aria-label={t('knowledge.entrySearch')}
                  prefix={<SearchOutlined />}
                  placeholder={t('knowledge.entrySearch')}
                  value={entrySearch}
                  onChange={event => setEntrySearch(event.target.value)}
                  className="knowledge-entry-search"
                />
                {documents.error ? <Alert type="error" showIcon title={documents.error}
                  action={<Button onClick={() => void documents.reload()}>{t('common.retry')}</Button>} />
                  : loadingEntries ? <div className="knowledge-loading"><Spin /></div> : (
                  <List
                    dataSource={entries}
                    locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.emptyEntries')} /> }}
                    renderItem={entry => (
                      <List.Item key={entry.id}
                        className="knowledge-entry-item"
                        actions={!readonly ? [
                          <Button key="edit" disabled={saving} size="small" type="link" icon={<EditOutlined aria-hidden />}
                            aria-label={`${labels.edit}: ${entry.title}`}
                            onClick={() => setEditor({ kind: 'edit', base: selectedBase, entryId: entry.id })}>{t('common.edit')}</Button>,
                          <Popconfirm key="delete" title={t('knowledge.deleteEntryConfirm')} onConfirm={() => void removeEntry(entry)}>
                            <Button size="small" disabled={saving} type="link" danger icon={<DeleteOutlined />} onClick={event => event.stopPropagation()}>
                              {t('common.delete')}
                            </Button>
                          </Popconfirm>,
                        ] : []}
                      >
                        <button className="knowledge-entry-main" type="button" onClick={() => setReader({ route: articleRoute, article: entry })}>
                          <span className="knowledge-document-context">
                            <Typography.Text strong>{entry.title}</Typography.Text>
                            <span>{labels.version} {entry.version}</span>
                            {!entry.enabled && <Tag>{t('common.disabled')}</Tag>}
                          </span>
                          {entry.whenToUse && <Typography.Text type="secondary" className="knowledge-when">{entry.whenToUse}</Typography.Text>}
                          <Typography.Text type="secondary" className="knowledge-excerpt">
                            {excerpt(entry.content)}
                          </Typography.Text>
                        </button>
                      </List.Item>
                    )}
                  />
                )}
                {entryTotal > entryPageSize && (
                  <div className="knowledge-pagination">
                    <Pagination
                      size="small"
                      current={entryPage + 1}
                      pageSize={entryPageSize}
                      total={entryTotal}
                      showSizeChanger={false}
                      onChange={number => setPage({ selectedId, entryQuery, number: number - 1 })}
                    />
                  </div>
                )}
              </>
            )}
            {!selectedBase && <Empty description={t('knowledge.emptyBases')} />}
          </Card>
        </Col>
      </Row>

      <FormModal
        open={baseModal.open}
        dirty={baseDirty}
        busy={saving}
        className="knowledge-page-modal knowledge-base-modal"
        centered
        width={500}
        title={<span className="knowledge-base-title"><BookOutlined aria-hidden />
          {baseModal.base ? t('knowledge.editBase') : t('knowledge.createBase')}</span>}
        onCancel={() => { if (!saving) setBaseModal({ open: false, base: null }); }}
        onOk={() => baseForm.submit()}
        okText={t(baseModal.base ? 'common.save' : 'common.create')}
        destroyOnHidden
      >
        <Form<BaseFormValues> form={baseForm} layout="vertical" disabled={saving} initialValues={baseDefaults}
          onValuesChange={(_, values) => setBaseDirty(values.name !== baseDefaults.name
            || values.description !== baseDefaults.description || values.enabled !== baseDefaults.enabled)}
          scrollToFirstError={{ focus: true }} clearOnDestroy onFinish={values => void saveBase(values)}>
          {!baseModal.base && <Typography.Paragraph type="secondary">{labels.baseHint}</Typography.Paragraph>}
          <Form.Item name="name" label={t('knowledge.name')} rules={[{ required: true, whitespace: true }, { max: 128 }]}>
            <Input maxLength={128} />
          </Form.Item>
          <Form.Item name="description" label={t('knowledge.description')} rules={[{ max: 1000 }]}>
            <TextArea rows={4} maxLength={1000} />
          </Form.Item>
          <div className="knowledge-base-options">
            {(!baseModal.base || baseModal.base.scope === 'SHARED') &&
              <span><TeamOutlined aria-hidden />{t('knowledge.sharedBaseHint')}</span>}
            <Form.Item name="enabled" label={t('common.enabled')} valuePropName="checked">
              <Switch />
            </Form.Item>
          </div>
        </Form>
      </FormModal>
      </>}

      <KnowledgeWorkspace section={section} bases={bases} basesLoading={loadingBases} basesError={error}
        onReloadBases={() => void catalog.reload()} onSavedEntry={onSavedEntry}
        onOpenLibrary={() => setSection('library')} onOpenSkills={() => setSection('skills')} />
      <DocumentEditor key={JSON.stringify([section, selectedId, articleRoute])} target={editor} bases={bases} onClose={() => {
        if (current()) setEditor(previous => previous === editor ? undefined : previous);
      }} onSaved={onSavedEntry} />
      <BlockDialog target={linkedBlock ? {
        blockRef: linkedBlock, baseId: linkedBase ?? undefined, documentId: linkedEntry ?? undefined, revision: linkedRevision ?? undefined,
      } : undefined} onClose={() => setSection('library')} />
      <Modal open={!!article} className="knowledge-page-modal" title={article?.title} onCancel={closeArticle}
        width="min(760px, calc(100vw - 24px))" destroyOnHidden footer={<Button onClick={closeArticle}>{t('common.close')}</Button>}>
        {article && <article className="knowledge-md-preview" tabIndex={0}>
          <Typography.Text type="secondary">{labels.version} {article.version}</Typography.Text>
          {article.whenToUse && <Typography.Paragraph type="secondary">{article.whenToUse}</Typography.Paragraph>}
          <ReactMarkdown remarkPlugins={[remarkGfm]} disallowedElements={['img']}>{article.content}</ReactMarkdown>
        </article>}
      </Modal>
    </PageShell>
  );
}
