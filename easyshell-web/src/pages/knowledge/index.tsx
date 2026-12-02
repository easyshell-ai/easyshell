import { useCallback, useEffect, useMemo, useState } from 'react';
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
  Select,
  Space,
  Spin,
  Switch,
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
import ReactMarkdown from 'react-markdown';
import PageShell from '../../layouts/PageShell';
import { getAgentDefaults, type WorkspaceAgentSettings } from '../../api/agent';
import {
  createKnowledgeBase,
  createKnowledgeEntry,
  deleteKnowledgeBase,
  deleteKnowledgeEntry,
  getKnowledgeBases,
  getKnowledgeEntries,
  importKnowledgeEntries,
  updateKnowledgeBase,
  updateKnowledgeEntry,
  type KnowledgeBase,
  type KnowledgeBaseInput,
  type KnowledgeEntry,
  type KnowledgeEntryInput,
} from '../../api/customKnowledge';
import './knowledge.css';

const { TextArea } = Input;

interface BaseFormValues {
  name: string;
  description?: string;
  enabled: boolean;
  agentKeys?: string[];
}

interface EntryFormValues {
  title: string;
  whenToUse?: string;
  content: string;
  enabled: boolean;
}

function splitBlocks(content: string, delimiter: string): { title: string; body: string }[] {
  const marker = delimiter.trim();
  if (!marker || !content.trim()) return [];
  return content.split(marker)
    .map(block => block.trim())
    .filter(Boolean)
    .map((block, index) => {
      const [first, ...rest] = block.split(/\r?\n/);
      const title = first.replace(/^#+\s*/, '').trim() || `Block ${index + 1}`;
      return { title, body: rest.join('\n').trim() || block };
    });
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
  const [agents, setAgents] = useState<WorkspaceAgentSettings | null>(null);
  const [baseModal, setBaseModal] = useState<{ open: boolean; base: KnowledgeBase | null }>({ open: false, base: null });
  const [entryModal, setEntryModal] = useState<{ open: boolean; entry: KnowledgeEntry | null; readonly: boolean }>({
    open: false, entry: null, readonly: false,
  });
  const [importOpen, setImportOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [baseForm] = Form.useForm<BaseFormValues>();
  const [entryForm] = Form.useForm<EntryFormValues>();
  const [importForm] = Form.useForm<{ content: string; delimiter: string; whenToUse?: string }>();
  const entryContent = Form.useWatch('content', entryForm);
  const importContent = Form.useWatch('content', importForm);
  const importDelimiter = Form.useWatch('delimiter', importForm) ?? '##';

  const selectedBase = bases.find(base => base.id === selectedId) ?? null;
  const readonly = selectedBase?.readonly === true;

  const loadBases = useCallback(async (preferred?: string) => {
    setLoadingBases(true);
    setError(null);
    try {
      const response = await getKnowledgeBases();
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
      setError(failure instanceof Error ? failure.message : t('knowledge.loadFailed'));
    } finally {
      setLoadingBases(false);
    }
  }, [t]);

  const loadEntries = useCallback(async (baseId: string | null, page = 0) => {
    if (!baseId) {
      setEntries([]);
      setEntryTotal(0);
      setEntryPage(0);
      return;
    }
    setLoadingEntries(true);
    setEntryPage(page);
    try {
      const response = await getKnowledgeEntries(baseId, page, entryPageSize);
      if (response.code === 200 && response.data) {
        setEntries(response.data.items ?? []);
        setEntryTotal(response.data.total ?? 0);
      } else {
        message.error(response.message || t('knowledge.loadFailed'));
      }
    } catch {
      message.error(t('knowledge.loadFailed'));
    } finally {
      setLoadingEntries(false);
    }
  }, [entryPageSize, t]);

  useEffect(() => { void loadBases(); }, [loadBases]);
  useEffect(() => { void loadEntries(selectedId, 0); }, [selectedId, loadEntries]);
  useEffect(() => {
    getAgentDefaults().then(response => {
      if (response.code === 200 && response.data) setAgents(response.data);
    }).catch(() => {});
  }, []);

  const filteredBases = useMemo(() => {
    const query = baseSearch.trim().toLowerCase();
    if (!query) return bases;
    return bases.filter(base =>
      base.name.toLowerCase().includes(query) || (base.description ?? '').toLowerCase().includes(query));
  }, [baseSearch, bases]);

  const filteredEntries = useMemo(() => {
    const query = entrySearch.trim().toLowerCase();
    if (!query) return entries;
    return entries.filter(entry =>
      entry.title.toLowerCase().includes(query)
      || (entry.whenToUse ?? '').toLowerCase().includes(query)
      || entry.content.toLowerCase().includes(query));
  }, [entries, entrySearch]);

  const importPreview = useMemo(
    () => splitBlocks(importContent ?? '', importDelimiter ?? '##'),
    [importContent, importDelimiter],
  );

  const openCreateBase = () => {
    baseForm.setFieldsValue({ name: '', description: '', enabled: true, agentKeys: [] });
    setBaseModal({ open: true, base: null });
  };

  const openEditBase = () => {
    if (!selectedBase || selectedBase.readonly) return;
    baseForm.setFieldsValue({
      name: selectedBase.name,
      description: selectedBase.description ?? '',
      enabled: selectedBase.enabled,
      agentKeys: selectedBase.agentKeys,
    });
    setBaseModal({ open: true, base: selectedBase });
  };

  const saveBase = async (values: BaseFormValues) => {
    const payload: KnowledgeBaseInput = {
      name: values.name.trim(),
      description: values.description?.trim() || null,
      enabled: values.enabled,
      agentKeys: values.agentKeys ?? [],
    };
    setSaving(true);
    try {
      const response = baseModal.base
        ? await updateKnowledgeBase(baseModal.base.id, payload)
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

  const openCreateEntry = () => {
    entryForm.setFieldsValue({ title: '', whenToUse: '', content: '', enabled: true });
    setEntryModal({ open: true, entry: null, readonly: false });
  };

  const openEntry = (entry: KnowledgeEntry, viewOnly: boolean) => {
    entryForm.setFieldsValue({
      title: entry.title,
      whenToUse: entry.whenToUse ?? '',
      content: entry.content,
      enabled: entry.enabled,
    });
    setEntryModal({ open: true, entry, readonly: viewOnly || readonly });
  };

  const saveEntry = async (values: EntryFormValues) => {
    if (!selectedBase) return;
    const payload: KnowledgeEntryInput = {
      title: values.title.trim(),
      whenToUse: values.whenToUse?.trim() || null,
      content: values.content,
      enabled: values.enabled,
    };
    setSaving(true);
    try {
      const response = entryModal.entry
        ? await updateKnowledgeEntry(selectedBase.id, entryModal.entry.id, payload)
        : await createKnowledgeEntry(selectedBase.id, payload);
      if (response.code !== 200 || !response.data) {
        message.error(response.message || t('knowledge.saveFailed'));
        return;
      }
      message.success(t('common.success'));
      setEntryModal({ open: false, entry: null, readonly: false });
      await loadEntries(selectedBase.id, entryPage);
      await loadBases(selectedBase.id);
    } catch {
      message.error(t('knowledge.saveFailed'));
    } finally {
      setSaving(false);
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

  const saveImport = async (values: { content: string; delimiter: string; whenToUse?: string }) => {
    if (!selectedBase) return;
    setSaving(true);
    try {
      const response = await importKnowledgeEntries(selectedBase.id, {
        content: values.content,
        delimiter: values.delimiter?.trim() || '##',
        whenToUse: values.whenToUse?.trim() || null,
      });
      if (response.code !== 200) {
        message.error(response.message || t('knowledge.saveFailed'));
        return;
      }
      message.success(t('knowledge.imported', { count: response.data?.length ?? 0 }));
      setImportOpen(false);
      importForm.resetFields();
      await loadEntries(selectedBase.id, entryPage);
      await loadBases(selectedBase.id);
    } catch {
      message.error(t('knowledge.saveFailed'));
    } finally {
      setSaving(false);
    }
  };

  const agentOptions = (agents?.slots ?? []).map(slot => ({ value: slot.key, label: slot.displayName }));

  return (
    <PageShell
      title={t('knowledge.title')}
      icon={<BookOutlined />}
      extra={<Space wrap>
        <Button icon={<ReloadOutlined />} loading={loadingBases} onClick={() => void loadBases(selectedId ?? undefined)}>
          {t('common.refresh')}
        </Button>
        <Button type="primary" icon={<PlusOutlined />} onClick={openCreateBase}>
          {t('knowledge.newBase')}
        </Button>
      </Space>}
    >
      {error && <Alert type="error" showIcon title={error} action={<Button size="small" onClick={() => void loadBases()}>{t('common.retry')}</Button>} />}
      <Row gutter={[16, 16]} className="knowledge-layout">
        <Col xs={24} lg={7}>
          <Card size="small" className="knowledge-base-card" title={t('knowledge.bases')}>
            <Input
              allowClear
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
                    onClick={() => setSelectedId(base.id)}
                  >
                    <div className="knowledge-base-item-main">
                      <Space size={6} wrap>
                        <Typography.Text strong ellipsis>{base.name}</Typography.Text>
                        {base.scope === 'SYSTEM' && <Tag color="blue">{t('knowledge.systemBase')}</Tag>}
                        {!base.enabled && <Tag>{t('common.disabled')}</Tag>}
                      </Space>
                      {base.description && <Typography.Text type="secondary" ellipsis>{base.description}</Typography.Text>}
                      <Space size={6} wrap className="knowledge-base-meta">
                        <span>{t('knowledge.entryCount', { count: base.entryCount })}</span>
                        <span>{base.agentKeys.length ? t('knowledge.selectedAgents', { count: base.agentKeys.length }) : t('knowledge.allAgents')}</span>
                      </Space>
                    </div>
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
                  {selectedBase.readonly && <Tag color="blue">{t('knowledge.readonly')}</Tag>}
                </Space>
                {selectedBase.description && <Typography.Text type="secondary">{selectedBase.description}</Typography.Text>}
              </div>
            ) : t('knowledge.entries')}
            extra={selectedBase && (
              <Space wrap>
                {!selectedBase.readonly && <Button size="small" icon={<EditOutlined />} onClick={openEditBase}>{t('common.edit')}</Button>}
                {!selectedBase.readonly && (
                  <Popconfirm title={t('knowledge.deleteBaseConfirm')} onConfirm={() => void removeBase()}>
                    <Button size="small" danger icon={<DeleteOutlined />}>{t('common.delete')}</Button>
                  </Popconfirm>
                )}
                {!selectedBase.readonly && <Button size="small" type="primary" icon={<PlusOutlined />} onClick={openCreateEntry}>{t('knowledge.newEntry')}</Button>}
                {!selectedBase.readonly && <Button size="small" icon={<ImportOutlined />} onClick={() => { importForm.setFieldsValue({ delimiter: '##', content: '', whenToUse: '' }); setImportOpen(true); }}>{t('knowledge.importMarkdown')}</Button>}
              </Space>
            )}
          >
            {selectedBase && (
              <>
                {selectedBase.readonly && <Alert type="info" showIcon title={t('knowledge.systemReadonly')} className="knowledge-readonly-note" />}
                <Input
                  allowClear
                  prefix={<SearchOutlined />}
                  placeholder={t('knowledge.entrySearch')}
                  value={entrySearch}
                  onChange={event => setEntrySearch(event.target.value)}
                  className="knowledge-entry-search"
                />
                {loadingEntries ? <div className="knowledge-loading"><Spin /></div> : (
                  <List
                    dataSource={filteredEntries}
                    locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.emptyEntries')} /> }}
                    renderItem={entry => (
                      <List.Item
                        className="knowledge-entry-item"
                        onClick={() => openEntry(entry, true)}
                        actions={!selectedBase.readonly ? [
                          <Button key="edit" size="small" type="link" icon={<EditOutlined />} onClick={event => {
                            event.stopPropagation();
                            openEntry(entry, false);
                          }}>{t('common.edit')}</Button>,
                          <Popconfirm key="delete" title={t('knowledge.deleteEntryConfirm')} onConfirm={() => void removeEntry(entry)}>
                            <Button size="small" type="link" danger icon={<DeleteOutlined />} onClick={event => event.stopPropagation()}>
                              {t('common.delete')}
                            </Button>
                          </Popconfirm>,
                        ] : []}
                      >
                        <div className="knowledge-entry-main">
                          <Space size={6} wrap>
                            <Typography.Text strong>{entry.title}</Typography.Text>
                            {!entry.enabled && <Tag>{t('common.disabled')}</Tag>}
                          </Space>
                          {entry.whenToUse && <Typography.Text type="secondary" className="knowledge-when">{entry.whenToUse}</Typography.Text>}
                          <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }} className="knowledge-excerpt">
                            {excerpt(entry.content)}
                          </Typography.Paragraph>
                        </div>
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
          <Form.Item name="name" label={t('knowledge.name')} rules={[{ required: true, whitespace: true }, { max: 128 }]}>
            <Input maxLength={128} />
          </Form.Item>
          <Form.Item name="description" label={t('knowledge.description')} rules={[{ max: 1000 }]}>
            <TextArea rows={3} maxLength={1000} />
          </Form.Item>
          <Form.Item name="enabled" label={t('common.enabled')} valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="agentKeys" label={t('knowledge.agentVisibility')} extra={t('knowledge.agentVisibilityHint')}>
            <Select mode="multiple" allowClear options={agentOptions} placeholder={t('knowledge.allAgents')} />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        open={entryModal.open}
        className="knowledge-page-modal"
        title={entryModal.readonly ? t('knowledge.viewEntry') : entryModal.entry ? t('knowledge.editEntry') : t('knowledge.newEntry')}
        onCancel={() => setEntryModal({ open: false, entry: null, readonly: false })}
        width="min(1100px, calc(100vw - 24px))"
        destroyOnHidden
        footer={entryModal.readonly ? <Button onClick={() => setEntryModal({ open: false, entry: null, readonly: false })}>{t('common.close')}</Button> : undefined}
        onOk={entryModal.readonly ? undefined : () => entryForm.submit()}
        confirmLoading={saving}
      >
        <Form form={entryForm} layout="vertical" disabled={entryModal.readonly} onFinish={values => void saveEntry(values)}>
          <Row gutter={12}>
            <Col xs={24} md={16}>
              <Form.Item name="title" label={t('knowledge.entryTitle')} rules={[{ required: true, whitespace: true }, { max: 255 }]}>
                <Input maxLength={255} />
              </Form.Item>
            </Col>
            <Col xs={24} md={8}>
              <Form.Item name="enabled" label={t('common.enabled')} valuePropName="checked">
                <Switch />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="whenToUse" label={t('knowledge.whenToUse')} rules={[{ max: 1000 }]}>
            <Input maxLength={1000} placeholder={t('knowledge.whenToUsePlaceholder')} />
          </Form.Item>
          <Row gutter={12}>
            <Col xs={24} lg={12}>
              <Form.Item name="content" label={t('knowledge.markdown')} extra={t('knowledge.markdownHint')} rules={[{ required: true, whitespace: true }]}>
                <TextArea rows={18} className="knowledge-md-input" />
              </Form.Item>
            </Col>
            <Col xs={24} lg={12}>
              <div className="knowledge-preview-label">{t('knowledge.preview')}</div>
              <div className="knowledge-md-preview">
                {entryContent?.trim() ? <ReactMarkdown>{entryContent}</ReactMarkdown> : <Typography.Text type="secondary">{t('knowledge.noContent')}</Typography.Text>}
              </div>
            </Col>
          </Row>
        </Form>
      </Modal>

      <Modal
        open={importOpen}
        className="knowledge-page-modal"
        title={t('knowledge.importTitle')}
        onCancel={() => setImportOpen(false)}
        onOk={() => importForm.submit()}
        confirmLoading={saving}
        width="min(900px, calc(100vw - 24px))"
        destroyOnHidden
      >
        <Form form={importForm} layout="vertical" onFinish={values => void saveImport(values)}>
          <Row gutter={12}>
            <Col xs={24} md={8}>
              <Form.Item name="delimiter" label={t('knowledge.delimiter')} extra={t('knowledge.delimiterHint')} initialValue="##">
                <Input maxLength={32} />
              </Form.Item>
            </Col>
            <Col xs={24} md={16}>
              <Form.Item name="whenToUse" label={t('knowledge.whenToUse')} rules={[{ max: 1000 }]}>
                <Input maxLength={1000} placeholder={t('knowledge.whenToUsePlaceholder')} />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="content" label={t('knowledge.importContent')} rules={[{ required: true, whitespace: true }]}>
            <TextArea rows={14} />
          </Form.Item>
          <div className="knowledge-import-preview">
            <Typography.Text strong>{t('knowledge.importPreview', { count: importPreview.length })}</Typography.Text>
            {importPreview.length ? (
              <ol>
                {importPreview.slice(0, 8).map((block, index) => <li key={`${block.title}-${index}`}>{block.title}</li>)}
              </ol>
            ) : <Typography.Text type="secondary">{t('knowledge.noBlocks')}</Typography.Text>}
          </div>
        </Form>
      </Modal>
    </PageShell>
  );
}
