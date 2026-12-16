import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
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
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import ReactMarkdown from 'react-markdown';
import PageShell from '../../layouts/PageShell';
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

const sections = ['library', 'experience', 'skills', 'mcp'] as const;

const { TextArea } = Input;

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
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [link, setLink] = useSearchParams();
  const linkedBase = link.get('base');
  const linkedEntry = link.get('entry');
  const linkedBlock = link.get('blockRef') || link.get('block');
  const linkedRevision = link.get('revision') ?? link.get('version');
  const [bases, setBases] = useState<KnowledgeBase[]>([]);
  const [entries, setEntries] = useState<KnowledgeEntry[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [loadingBases, setLoadingBases] = useState(true);
  const [loadingEntries, setLoadingEntries] = useState(false);
  const [entryPage, setEntryPage] = useState(0);
  const [entryPageSize] = useState(50);
  const [entryTotal, setEntryTotal] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [baseSearch, setBaseSearch] = useState('');
  const [entrySearch, setEntrySearch] = useState('');
  const [entryQuery, setEntryQuery] = useState('');
  const basesRequest = useRef(0);
  const entryRequest = useRef(0);
  const articleRoute = useMemo(() => ({ linkedBase, linkedEntry, linkedBlock, linkedRevision }),
    [linkedBase, linkedEntry, linkedBlock, linkedRevision]);
  const [reader, setReader] = useState<{
    route: typeof articleRoute; article?: KnowledgeEntry; error?: 'unavailable' | 'stale';
  }>();
  const article = reader?.route === articleRoute ? reader.article : undefined;
  const linkedEntryError = reader?.route === articleRoute ? reader.error : undefined;
  const [baseModal, setBaseModal] = useState<{ open: boolean; base: KnowledgeBase | null }>({ open: false, base: null });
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

  const selectedBase = bases.find(base => base.id === selectedId) ?? null;
  const readonly = selectedBase?.readonly || selectedBase?.scope === 'SYSTEM';

  const loadBases = useCallback(async (preferred?: string) => {
    const request = ++basesRequest.current;
    setLoadingBases(true);
    setError(null);
    try {
      const response = await getKnowledgeBases();
      if (request !== basesRequest.current) return;
      if (response.code !== 200) {
        setError(response.message || t('knowledge.loadFailed'));
        return;
      }
      const next = response.data ?? [];
      setBases(next);
      setSelectedId(current => {
        const target = preferred || current;
        if (target && next.some(base => base.id === target)) return target;
        return next.find(base => base.scope === 'SYSTEM')?.id ?? next[0]?.id ?? null;
      });
    } catch (failure) {
      if (request === basesRequest.current) setError(failure instanceof Error ? failure.message : t('knowledge.loadFailed'));
    } finally {
      if (request === basesRequest.current) setLoadingBases(false);
    }
  }, [t]);

  const loadEntries = useCallback(async (baseId: string | null, page = 0) => {
    const request = ++entryRequest.current;
    if (!baseId) {
      setEntries([]);
      setLoadingEntries(false);
      setEntryTotal(0);
      setEntryPage(0);
      return;
    }
    setLoadingEntries(true);
    setEntries([]);
    setEntryPage(page);
    try {
      const response = await getKnowledgeEntries(baseId, page, entryPageSize, entryQuery || undefined);
      if (request !== entryRequest.current) return;
      if (response.code === 200 && response.data) {
        setEntries(response.data.items ?? []);
        setEntryTotal(response.data.total ?? 0);
      } else {
        message.error(response.message || t('knowledge.loadFailed'));
      }
    } catch {
      if (request === entryRequest.current) message.error(t('knowledge.loadFailed'));
    } finally {
      if (request === entryRequest.current) setLoadingEntries(false);
    }
  }, [entryPageSize, entryQuery, t]);

  useEffect(() => {
    const timer = window.setTimeout(() => setEntryQuery(entrySearch.trim()), 250);
    return () => window.clearTimeout(timer);
  }, [entrySearch]);

  useEffect(() => {
    void loadBases(linkedBase ?? undefined);
  }, [linkedBase, loadBases]);
  useEffect(() => { void loadEntries(selectedId, 0); }, [selectedId, loadEntries]);

  useEffect(() => {
    const { linkedBase, linkedEntry, linkedBlock, linkedRevision } = articleRoute;
    if (linkedBlock || !linkedEntry || !linkedBase) return;
    const controller = new AbortController();
    void getKnowledgeEntry(linkedBase, linkedEntry, controller.signal).then(response => {
      if (controller.signal.aborted) return;
      if (response.code !== 200 || response.data?.id !== linkedEntry || response.data.knowledgeBaseId !== linkedBase) {
        setReader({ route: articleRoute, error: 'unavailable' });
        return;
      }
      if (linkedRevision != null && String(response.data.version) !== linkedRevision) {
        setReader({ route: articleRoute, error: 'stale' });
        return;
      }
      setReader({ route: articleRoute, article: response.data });
    }).catch(() => { if (!controller.signal.aborted) setReader({ route: articleRoute, error: 'unavailable' }); });
    return () => controller.abort();
  }, [articleRoute]);

  const filteredBases = useMemo(() => {
    const query = baseSearch.trim().toLowerCase();
    if (!query) return bases;
    return bases.filter(base =>
      base.name.toLowerCase().includes(query) || (base.description ?? '').toLowerCase().includes(query));
  }, [baseSearch, bases]);

  const openCreateBase = () => {
    baseForm.setFieldsValue({ name: '', description: '', enabled: true });
    setBaseModal({ open: true, base: null });
  };

  const openEditBase = () => {
    if (!selectedBase || selectedBase.readonly) return;
    baseForm.setFieldsValue({
      name: selectedBase.name,
      description: selectedBase.description ?? '',
      enabled: selectedBase.enabled,
    });
    setBaseModal({ open: true, base: selectedBase });
  };

  const saveBase = async (values: BaseFormValues) => {
    const payload: KnowledgeBaseInput = {
      name: values.name.trim(),
      description: values.description?.trim() || null,
      enabled: values.enabled,
    };
    setSaving(true);
    try {
      const response = baseModal.base
        ? await updateKnowledgeBase(baseModal.base.id, { ...payload, expectedVersion: baseModal.base.version })
        : await createKnowledgeBase(payload);
      if (response.code !== 200 || !response.data) {
        message.error(response.message || t('knowledge.saveFailed'));
        return;
      }
      message.success(t('common.success'));
      setBaseModal({ open: false, base: null });
      await loadBases(response.data.id);
    } catch {
      message.error(t('knowledge.saveFailed'));
    } finally {
      setSaving(false);
    }
  };

  const removeBase = async () => {
    if (!selectedBase || selectedBase.readonly) return;
    try {
      const response = await deleteKnowledgeBase(selectedBase.id);
      if (response.code !== 200) {
        message.error(response.message || t('common.deleteFailed'));
        return;
      }
      message.success(t('common.deleteSuccess'));
      setSelectedId(null);
      await loadBases();
    } catch {
      message.error(t('common.deleteFailed'));
    }
  };

  const removeEntry = async (entry: KnowledgeEntry) => {
    if (!selectedBase) return;
    try {
      const response = await deleteKnowledgeEntry(selectedBase.id, entry.id);
      if (response.code !== 200) {
        message.error(response.message || t('common.deleteFailed'));
        return;
      }
      message.success(t('common.deleteSuccess'));
      await loadEntries(selectedBase.id, entryPage);
      await loadBases(selectedBase.id);
    } catch {
      message.error(t('common.deleteFailed'));
    }
  };

  const onSavedEntry = async (baseId: string) => {
    if (selectedId === baseId) await loadEntries(baseId, entryPage);
    await loadBases(baseId);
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
        <KnowledgeSearch bases={bases} initialBase={section === 'library' ? selectedId ?? undefined : undefined} />
        {section === 'library' && <>
        <ConnectorManager />
        <Button icon={<ReloadOutlined />} loading={loadingBases} onClick={() => void loadBases(selectedId ?? undefined)}>
          {t('common.refresh')}
        </Button>
        <Button type="primary" icon={<PlusOutlined />} onClick={openCreateBase}>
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
      {error && <Alert type="error" showIcon title={error} action={<Button size="small" onClick={() => void loadBases()}>{t('common.retry')}</Button>} />}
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
                      onClick={() => setSelectedId(base.id)}>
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
                <Button size="small" icon={<EditOutlined />} onClick={openEditBase}>{t('common.edit')}</Button>
                <Popconfirm title={t('knowledge.deleteBaseConfirm')} onConfirm={() => void removeBase()}>
                  <Button size="small" danger icon={<DeleteOutlined />}>{t('common.delete')}</Button>
                </Popconfirm>
                <Button size="small" type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => setEditor({ kind: 'new', base: selectedBase })}>{labels.create}</Button>
                <Button size="small" icon={<ImportOutlined aria-hidden />} onClick={() => setEditor({ kind: 'import', base: selectedBase })}>{t('knowledge.importMarkdown')}</Button>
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
                {loadingEntries ? <div className="knowledge-loading"><Spin /></div> : (
                  <List
                    dataSource={entries}
                    locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.emptyEntries')} /> }}
                    renderItem={entry => (
                      <List.Item
                        className="knowledge-entry-item"
                        actions={!readonly ? [
                          <Button key="edit" size="small" type="link" icon={<EditOutlined aria-hidden />}
                            aria-label={`${labels.edit}: ${entry.title}`}
                            onClick={() => setEditor({ kind: 'edit', base: selectedBase, entryId: entry.id })}>{t('common.edit')}</Button>,
                          <Popconfirm key="delete" title={t('knowledge.deleteEntryConfirm')} onConfirm={() => void removeEntry(entry)}>
                            <Button size="small" type="link" danger icon={<DeleteOutlined />} onClick={event => event.stopPropagation()}>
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
                      onChange={page => void loadEntries(selectedBase.id, page - 1)}
                    />
                  </div>
                )}
              </>
            )}
            {!selectedBase && <Empty description={t('knowledge.emptyBases')} />}
          </Card>
        </Col>
      </Row>

      <Modal
        open={baseModal.open}
        className="knowledge-page-modal"
        title={baseModal.base ? t('knowledge.editBase') : t('knowledge.createBase')}
        onCancel={() => setBaseModal({ open: false, base: null })}
        onOk={() => baseForm.submit()}
        confirmLoading={saving}
        destroyOnHidden
      >
        <Form form={baseForm} layout="vertical" onFinish={values => void saveBase(values)}>
          {!baseModal.base && <Typography.Paragraph type="secondary">{t('knowledge.sharedBaseHint')}</Typography.Paragraph>}
          <Form.Item name="name" label={t('knowledge.name')} rules={[{ required: true, whitespace: true }, { max: 128 }]}>
            <Input maxLength={128} />
          </Form.Item>
          <Form.Item name="description" label={t('knowledge.description')} rules={[{ max: 1000 }]}>
            <TextArea rows={3} maxLength={1000} />
          </Form.Item>
          <Form.Item name="enabled" label={t('common.enabled')} valuePropName="checked">
            <Switch />
          </Form.Item>
        </Form>
      </Modal>
      </>}

      <KnowledgeWorkspace section={section} bases={bases} basesLoading={loadingBases} basesError={error}
        onReloadBases={() => void loadBases()} onSavedEntry={onSavedEntry}
        onOpenLibrary={() => setSection('library')} onOpenSkills={() => setSection('skills')} />
      <DocumentEditor target={editor} bases={bases} onClose={() => setEditor(undefined)} onSaved={onSavedEntry} />
      <BlockDialog target={linkedBlock ? {
        blockRef: linkedBlock, baseId: linkedBase ?? undefined, documentId: linkedEntry ?? undefined, revision: linkedRevision ?? undefined,
      } : undefined} onClose={() => setSection('library')} />
      <Modal open={!!article} className="knowledge-page-modal" title={article?.title} onCancel={closeArticle}
        width="min(760px, calc(100vw - 24px))" destroyOnHidden footer={<Button onClick={closeArticle}>{t('common.close')}</Button>}>
        {article && <article className="knowledge-md-preview" tabIndex={0}>
          <Typography.Text type="secondary">{labels.version} {article.version}</Typography.Text>
          {article.whenToUse && <Typography.Paragraph type="secondary">{article.whenToUse}</Typography.Paragraph>}
          <ReactMarkdown disallowedElements={['img']}>{article.content}</ReactMarkdown>
        </article>}
      </Modal>
    </PageShell>
  );
}
