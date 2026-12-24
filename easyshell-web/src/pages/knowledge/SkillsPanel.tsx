import { lazy, Suspense, useCallback, useMemo, useRef, useState, type ComponentProps } from 'react';
import { Alert, Button, Empty, Form, Input, Modal, Popconfirm, Select, Space, Spin, Tag, Typography, message } from 'antd';
import { CommentOutlined, CopyOutlined, EditOutlined, EyeOutlined, HistoryOutlined, ImportOutlined, InfoCircleOutlined,
  LinkOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  importSkill, installSkill, previewSkillImport,
  type Extension, type SkillImportPreview, type SkillInput,
} from '../../api/extensions';
import {
  confirmSkillUpdate, getSkillHistory, getSkillSnapshot, previewSkillUpdate, rollbackSkill, setSkillDiscovery,
  setSkillPublication, uninstallSkill, updateSkill,
} from '../../api/skillLifecycle';
import { useDraftClose } from '../../components/form/useDraftClose';
import { checked, failureMessage, useRemote, type Remote } from './remote';
import type { ApiResponse } from '../../types';
import { checkedPackage, useSkillLabels } from './skillTools';
import './skills.css';

const SkillPackage = lazy(() => import('./SkillPackage'));

function PackageField(props: ComponentProps<typeof SkillPackage>) {
  return <Suspense fallback={<Spin />}><SkillPackage {...props} /></Suspense>;
}

const skillModal = {
  className: 'knowledge-page-modal knowledge-document-modal skill-modal',
  width: 'min(1100px, calc(100vw - 24px))',
  centered: true,
};

interface SkillDefinition {
  description: string;
  content: string;
  files: Record<string, string>;
  version?: string | null;
  source?: string | null;
}

function readSkill(json: string | null): Partial<SkillDefinition> {
  try {
    const skill: Partial<SkillDefinition> | null = JSON.parse(json ?? 'null');
    return {
      description: typeof skill?.description === 'string' ? skill.description : '',
      version: typeof skill?.version === 'string' ? skill.version : null,
      source: typeof skill?.source === 'string' ? skill.source : null,
      content: skill?.content, files: skill?.files,
    };
  } catch { return {}; }
}

function useSkillSnapshot(id?: string, revision?: number) {
  const { t } = useTranslation();
  const fallback = t('knowledge.skillBodyUnavailable');
  const load = useCallback(async () => {
    if (!id || revision == null) throw new Error();
    const snapshot = checked(await getSkillSnapshot(id, revision), fallback);
    if (snapshot?.revision?.revision !== revision) throw new Error();
    const { description, content, files = {}, source, version } = readSkill(snapshot.definitionJson);
    if (typeof content !== 'string' || !files || typeof files !== 'object' || Array.isArray(files)
      || Object.values(files).some(text => typeof text !== 'string')) throw new Error();
    const definition: SkillDefinition = { description: description ?? '', content, files, source, version: version || snapshot.revision.version };
    return { definition, digest: snapshot.revision.digest };
  }, [id, revision, fallback]);
  return useRemote(load, !!id && revision != null, fallback);
}

function SnapshotStatus({ snapshot }: { snapshot: ReturnType<typeof useSkillSnapshot> }) {
  const { t } = useTranslation();
  if (snapshot.loading) return <div className="skill-loading" role="status"><Spin />{t('common.loading')}</div>;
  if (snapshot.error) return <Alert showIcon type="error" title={snapshot.error}
    action={<Button onClick={() => void snapshot.reload()}>{t('common.retry')}</Button>} />;
  return null;
}

function SkillReview({ definition, extensionId, name }: { definition: SkillDefinition; extensionId?: string; name?: string }) {
  return <div className="knowledge-definition">
    <div className="knowledge-document-context">
      {name && <Typography.Text strong>{name}</Typography.Text>}
      {definition.version && <Tag>{definition.version}</Tag>}
      {definition.description && <Typography.Text>{definition.description}</Typography.Text>}
      {definition.source && <span className="skill-origin"><LinkOutlined /> {definition.source}</span>}
    </div>
    <PackageField value={definition.content} files={definition.files} extensionId={extensionId} />
  </div>;
}

export function SkillEditor({ draft, revisionOf, onClose, onSaved }: {
  draft: SkillInput; revisionOf?: Extension; onClose: () => void; onSaved: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<SkillInput>();
  const labels = useSkillLabels();
  const [files, setFiles] = useState(draft.files ?? {});
  const [fieldsChanged, setFieldsChanged] = useState(false);
  const [saving, setSaving] = useState(false);
  const saveLock = useRef(false);
  const [error, setError] = useState('');
  const filesChanged = Object.keys(files).length !== Object.keys(draft.files ?? {}).length
    || Object.entries(files).some(([path, text]) => draft.files?.[path] !== text);
  const requestClose = useDraftClose(true, fieldsChanged || filesChanged, saving, onClose);

  async function save(values: SkillInput) {
    if (saveLock.current) return;
    saveLock.current = true;
    setSaving(true);
    setError('');
    try {
      const input = { ...values, files, sourceUrl: null, version: values.version?.trim() || null };
      checkedPackage(await (revisionOf ? updateSkill(revisionOf.id, revisionOf.revision, input) : installSkill(input)),
        labels, t('knowledge.skillSaveFailed'));
      onSaved();
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.skillSaveFailed')));
    } finally {
      saveLock.current = false;
      setSaving(false);
    }
  }

  return <Modal {...skillModal} open mask={{ closable: false }}
    title={revisionOf ? t('knowledge.skillUpdate', 'Update Skill') : t('knowledge.editSkillDraft')}
    onCancel={requestClose} onOk={() => form.submit()} closable={!saving} keyboard={!saving}
    okText={t('knowledge.saveDraft')} confirmLoading={saving} cancelButtonProps={{ disabled: saving }}>
    <div className="knowledge-document-context skill-notice">
      <InfoCircleOutlined aria-hidden />
      <span>{revisionOf
        ? t('knowledge.skillRevisionDraftHint', 'Saving a changed revision unpublishes the Skill until you review and publish it again.')
        : t('knowledge.skillDraftHint')}</span>
    </div>
    <Form form={form} layout="vertical" initialValues={draft} disabled={saving} scrollToFirstError
      onValuesChange={(_, values) => {
        setFieldsChanged(values.name !== draft.name || values.description !== draft.description
          || values.content !== draft.content || (values.version ?? '') !== (draft.version ?? ''));
        setError('');
      }} onFinish={values => void save(values)}>
      <div className="skill-metadata">
        <Form.Item name="name" label={t('knowledge.skillName')} tooltip={t('knowledge.skillNameFormat')} rules={[{ required: true, max: 64 },
          { pattern: /^[a-z0-9]+(?:-[a-z0-9]+)*$/, message: t('knowledge.skillNameFormat') }]}>
          <Input disabled={!!revisionOf || saving} placeholder="service-check" spellCheck={false} />
        </Form.Item>
        <Form.Item name="version" label={t('knowledge.skillVersion')} rules={[{ max: 128 }]}><Input placeholder="1.0.0" /></Form.Item>
        <Form.Item name="description" label={t('knowledge.skillDescription')} rules={[{ required: true, whitespace: true, max: 1024 }]}>
          <Input.TextArea autoSize={{ minRows: 1, maxRows: 3 }} placeholder={labels.description} />
        </Form.Item>
      </div>
      <Form.Item name="content" className="knowledge-content-field" rules={[{ required: true, whitespace: true, message: labels.required }]}>
        <PackageField files={files} disabled={saving} onFilesChange={next => { setFiles(next); setError(''); }} />
      </Form.Item>
    </Form>
    {error && <Alert showIcon type="error" title={error} />}
  </Modal>;
}

function SkillSourceField({ showHint }: { showHint: boolean }) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  return <Form.Item name="url" label={t('knowledge.skillSource')} rules={[{ required: true, type: 'url' }]}
    extra={showHint ? labels.githubHint : undefined}>
    <Input prefix={<LinkOutlined aria-hidden />} spellCheck={false}
      placeholder="https://github.com/org/repo/tree/0123456789abcdef0123456789abcdef01234567/check" />
  </Form.Item>;
}

function SkillImport({ onClose, onSaved }: { onClose: () => void; onSaved: () => void }) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const [form] = Form.useForm<{ url: string; selectedSkill?: string }>();
  const [choices, setChoices] = useState<SkillImportPreview['choices']>([]);
  const [preview, setPreview] = useState<SkillImportPreview | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function loadPreview(values: { url: string; selectedSkill?: string }) {
    setBusy(true);
    setError('');
    setPreview(null);
    try {
      const response = checkedPackage(await previewSkillImport(values.url.trim(), values.selectedSkill ?? null), labels, t('knowledge.skillImportFailed'));
      if (!response) throw new Error(t('knowledge.skillImportFailed'));
      if (response.choices?.length) setChoices(response.choices);
      if (response.skill && response.token) setPreview(response);
      else if (!response.choices?.length) throw new Error(t('knowledge.skillImportFailed'));
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.skillImportFailed')));
    } finally {
      setBusy(false);
    }
  }

  async function save() {
    if (!preview?.skill || !preview.token) return;
    setBusy(true);
    setError('');
    try {
      checkedPackage(await importSkill(preview.token), labels, t('knowledge.skillImportFailed'));
      onSaved();
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.skillImportFailed')));
    } finally {
      setBusy(false);
    }
  }

  return <Modal {...skillModal} open title={t('knowledge.importSkill')} onCancel={() => !busy && onClose()} width={preview ? skillModal.width : 680}
    footer={<Space wrap>
      <Button disabled={busy} onClick={onClose}>{t('common.cancel')}</Button>
      <Button loading={busy && !preview} onClick={() => form.submit()}>{t('knowledge.previewSkill')}</Button>
      <Button type="primary" disabled={!preview} loading={busy && !!preview} onClick={() => void save()}>{t('knowledge.importSkillDraft')}</Button>
    </Space>}>
    {error && <Alert showIcon type="error" title={error} />}
    <Form form={form} layout="vertical" disabled={busy} onFinish={values => void loadPreview(values)}
      onValuesChange={changed => {
        setPreview(null);
        setError('');
        if ('url' in changed) {
          setChoices([]);
          form.setFieldValue('selectedSkill', undefined);
        }
      }}>
      <SkillSourceField showHint={!error && !preview} />
      {!!choices.length && <Form.Item name="selectedSkill" label={t('knowledge.selectSkill')} rules={[{ required: true }]}>
        <Select options={choices.map(({ name, version }) => ({ value: name, label: version ? `${name} · ${version}` : name }))} />
      </Form.Item>}
    </Form>
    {preview?.skill && <SkillReview name={preview.skill.name} definition={preview.skill} />}
  </Modal>;
}

function ImportedSkillUpdate({ extension, onClose, onSaved }: {
  extension: Extension; onClose: () => void; onSaved: () => void;
}) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const [form] = Form.useForm<{ url: string }>();
  const [preview, setPreview] = useState<Awaited<ReturnType<typeof previewSkillUpdate>>['data']>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const fallback = t('knowledge.skillImportFailed');

  async function loadPreview({ url }: { url: string }) {
    setBusy(true);
    setError('');
    setPreview(undefined);
    try {
      setPreview(checkedPackage(await previewSkillUpdate(extension.id, extension.revision, url.trim()), labels, fallback));
    } catch (failure) {
      setError(failureMessage(failure, fallback));
    } finally {
      setBusy(false);
    }
  }

  async function save() {
    if (!preview) return;
    setBusy(true);
    setError('');
    try {
      checkedPackage(await confirmSkillUpdate(extension.id, preview.token), labels, fallback);
      onSaved();
    } catch (failure) {
      setPreview(undefined);
      setError(failureMessage(failure, fallback));
    } finally {
      setBusy(false);
    }
  }

  return <Modal {...skillModal} open title={t('knowledge.skillUpdate', 'Update Skill')}
    onCancel={() => !busy && onClose()} width={preview ? skillModal.width : 680}
    footer={<Space wrap>
      <Button disabled={busy} onClick={onClose}>{t('common.cancel')}</Button>
      <Button loading={busy && !preview} onClick={() => form.submit()}>{t('knowledge.previewSkill')}</Button>
      <Button type="primary" disabled={!preview} loading={busy && !!preview} onClick={() => void save()}>{t('knowledge.saveDraft')}</Button>
    </Space>}>
    <Alert showIcon type="info" title={t('knowledge.skillRevisionDraftHint', 'Saving a changed revision unpublishes the Skill until you review and publish it again.')} />
    {error && <Alert showIcon type="error" title={error} />}
    <Form form={form} layout="vertical" disabled={busy} initialValues={{ url: extension.sourceUrl }}
      onValuesChange={() => { setPreview(undefined); setError(''); }} onFinish={values => void loadPreview(values)}>
      <SkillSourceField showHint={!error && !preview} />
    </Form>
    {preview && <SkillReview name={preview.skill.name} definition={{ ...preview.skill, content: preview.skill.body }} />}
  </Modal>;
}

interface HistoryProps {
  extension: Extension;
  current: ReturnType<typeof useSkillSnapshot>;
  onRollback: (revision: number) => Promise<void>;
  onCopy?: (definition: SkillDefinition) => void;
  busy: boolean;
}

function RevisionReview({ extension, current, revision, onRollback, onCopy, busy }: HistoryProps & { revision: number }) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const previous = useSkillSnapshot(extension.id, revision === extension.revision ? undefined : revision);
  const snapshot = revision === extension.revision ? current : previous;
  const definition = snapshot.data?.definition;
  return <>
    <SnapshotStatus snapshot={snapshot} />
    {definition && <>
      <Typography.Paragraph copyable code>{snapshot.data?.digest}</Typography.Paragraph>
      <SkillReview definition={definition} />
      <Space wrap>
        {onCopy && <Button icon={<CopyOutlined aria-hidden />} disabled={busy} onClick={() => onCopy(definition)}>{labels.fork}</Button>}
        {revision < extension.revision && <Popconfirm
          title={t('knowledge.skillRollbackConfirm', 'Create an unpublished revision from this snapshot?')}
          onConfirm={() => onRollback(revision)}>
          <Button disabled={busy} loading={busy}>{t('knowledge.skillRollback', 'Roll back to this snapshot')}</Button>
        </Popconfirm>}
      </Space>
    </>}
  </>;
}

function SkillHistory(props: HistoryProps) {
  const { extension, busy } = props;
  const { t } = useTranslation();
  const [beforeRevision, setBeforeRevision] = useState<number>();
  const [selected, setSelected] = useState<number | undefined>(extension.revision);
  const fallback = t('knowledge.skillBodyUnavailable');
  const load = useCallback(async () => checked(await getSkillHistory(extension.id, beforeRevision), fallback), [extension.id, beforeRevision, fallback]);
  const history = useRemote(load, true, fallback);
  const oldest = history.data?.at(-1)?.revision;
  return <>
    {history.error && <Alert showIcon type="error" title={history.error} />}
    <div className="skill-history">
      <Select aria-label={t('knowledge.skillHistory', 'Revision history')} loading={history.loading}
        disabled={busy || history.loading || !!history.error} value={selected} placeholder={t('knowledge.skillHistory', 'Revision history')}
        onChange={setSelected} options={history.data?.map(entry => ({ value: entry.revision,
          label: [t('knowledge.skillRevision', 'Revision {{number}}', { number: entry.revision }), entry.version, new Date(entry.createdAt).toLocaleString()]
            .filter(Boolean).join(' · ') }))} />
      {!!oldest && oldest > 1 && <Button disabled={busy || history.loading} onClick={() => { setSelected(undefined); setBeforeRevision(oldest - 1); }}>
        {t('knowledge.skillOlderRevisions', 'Older revisions')}
      </Button>}
      {beforeRevision !== undefined && <Button disabled={busy || history.loading} onClick={() => { setSelected(undefined); setBeforeRevision(undefined); }}>
        {t('knowledge.skillLatestRevisions', 'Latest revisions')}
      </Button>}
    </div>
    {selected !== undefined && <RevisionReview key={selected} {...props} revision={selected} />}
  </>;
}

export default function SkillsPanel({ extensions, onDraft }: {
  extensions: Remote<Extension[]>; onDraft: (draft: SkillInput) => void;
}) {
  const { t } = useTranslation();
  const labels = useSkillLabels();
  const [viewId, setViewId] = useState<string>();
  const [update, setUpdate] = useState<{ extension: Extension; definition: SkillDefinition }>();
  const [historyOpen, setHistoryOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState('');
  const skills = useMemo(() => extensions.data?.filter(extension => extension.kind === 'SKILL').map(extension => {
    const { description, version } = readSkill(extension.definitionJson);
    return { extension, description, version };
  }) ?? [], [extensions.data]);
  const viewed = skills.find(row => row.extension.id === viewId)?.extension;
  const snapshot = useSkillSnapshot(viewed?.id, viewed?.revision);
  const definition = snapshot.data?.definition;

  function copyDraft(copy: SkillDefinition) {
    if (!viewed) return;
    setViewId(undefined);
    onDraft({ name: `${viewed.name.slice(0, 58).replace(/-$/, '')}-local`, description: copy.description,
      content: copy.content, files: copy.files, version: copy.version });
  }

  async function act<T>(operation: () => Promise<ApiResponse<T>>, onSuccess?: () => void) {
    setBusy(true);
    setActionError('');
    try {
      checked(await operation(), t('knowledge.skillStatusFailed'));
      onSuccess?.();
      await extensions.reload(true);
      message.success(t('common.success'));
    } catch (failure) {
      setActionError(failureMessage(failure, t('knowledge.skillStatusFailed')));
    } finally {
      setBusy(false);
    }
  }

  function openSkill(id: string) {
    setViewId(id);
    setHistoryOpen(false);
    setActionError('');
  }

  function updated() {
    setUpdate(undefined);
    setHistoryOpen(false);
    message.success(t('knowledge.skillSaved'));
    void extensions.reload(true);
  }

  const controlsDisabled = busy || extensions.loading || !!extensions.error;

  return <section className="knowledge-section">
    <div className="knowledge-section-header">
      <Typography.Title level={5}>{t('knowledge.sectionSkills')}</Typography.Title>
      <Space wrap size={6}>
        <Button size="small" icon={<ReloadOutlined aria-hidden />} loading={extensions.loading} onClick={() => void extensions.reload()}>{t('common.refresh')}</Button>
        <Button size="small" icon={<ImportOutlined aria-hidden />} onClick={() => setImportOpen(true)}>{t('knowledge.importSkill')}</Button>
        <Button size="small" type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => onDraft({ name: '', description: '', content: '', version: '1' })}>{t('knowledge.newSkill')}</Button>
      </Space>
    </div>
    {extensions.error && <Alert showIcon type="error" title={extensions.error} />}
    {skills.map(({ extension, description, version }) => <article className="knowledge-workspace-row" key={extension.id}>
      <div className="knowledge-workspace-main">
        <Space wrap size={6}>
          <Typography.Text strong>{extension.name}</Typography.Text>
          {version && <Tag>{version}</Tag>}
          <Tag color={extension.enabled ? 'green' : 'default'}>{t(extension.enabled ? 'knowledge.published' : 'knowledge.draft')}</Tag>
        </Space>
        <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }}>{description}</Typography.Paragraph>
      </div>
      <Space wrap size={6}>
        <Button size="small" icon={<EyeOutlined aria-hidden />} onClick={() => openSkill(extension.id)}>{t('knowledge.viewSkill')}</Button>
        {extension.enabled && <Button size="small" icon={<CommentOutlined aria-hidden />}
          href={`/ai/chat?skill=${encodeURIComponent(extension.id)}`}>{t('knowledge.openSkillInChat')}</Button>}
      </Space>
    </article>)}
    {!extensions.loading && !extensions.error && !skills.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noSkills')} />}
    {viewed && !update && <Modal {...skillModal} open title={viewed.name} onCancel={() => !busy && setViewId(undefined)}
      footer={<Space wrap>
        <Button disabled={busy} onClick={() => setViewId(undefined)}>{t('common.close')}</Button>
        {!historyOpen && (viewed.enabled || definition) && <Popconfirm title={t(viewed.enabled ? 'knowledge.unpublishConfirm' : 'knowledge.publishConfirm')}
          onConfirm={() => act(() => setSkillPublication(viewed.id, viewed.revision, !viewed.enabled))}>
          <Button type={viewed.enabled ? 'default' : 'primary'} loading={busy} disabled={controlsDisabled}>
            {t(viewed.enabled ? 'knowledge.unpublish' : 'knowledge.publish')}
          </Button>
        </Popconfirm>}
      </Space>}>
      {actionError && <Alert showIcon type="error" title={actionError} />}
      <div className="skill-actions">
        {!historyOpen && <>
          <Tag>{t('knowledge.skillRevision', 'Revision {{number}}', { number: viewed.revision })}</Tag>
          <Tag color={viewed.enabled ? 'green' : 'default'}>{t(viewed.enabled ? 'knowledge.published' : 'knowledge.draft')}</Tag>
          {viewed.approvalMode === 'AUTO' && <Tag color="blue">{t('knowledge.skillAutoDiscovery', 'Automatic discovery')}</Tag>}
        </>}
        <Button type={historyOpen ? 'primary' : 'text'} icon={<HistoryOutlined aria-hidden />} disabled={busy}
          aria-pressed={historyOpen} onClick={() => setHistoryOpen(!historyOpen)}>{t('knowledge.skillHistory', 'Revision history')}</Button>
      </div>
      {historyOpen ? <SkillHistory key={`${viewed.id}:${viewed.revision}`} extension={viewed} current={snapshot} busy={controlsDisabled}
        onCopy={viewed.sourceUrl ? copyDraft : undefined}
        onRollback={revision => act(() => rollbackSkill(viewed.id, viewed.revision, revision), () => setHistoryOpen(false))} />
        : <>
        <SnapshotStatus snapshot={snapshot} />
        {definition && <SkillReview key={`${viewed.id}:${viewed.revision}`} definition={{ ...definition, source: definition.source ?? viewed.sourceUrl }}
          extensionId={viewed.enabled ? viewed.id : undefined} />}
        <Space wrap>
          <Button icon={viewed.sourceUrl ? <ImportOutlined aria-hidden /> : <EditOutlined aria-hidden />}
            disabled={controlsDisabled || !definition} onClick={() => definition && setUpdate({ extension: viewed, definition })}>
            {t('knowledge.skillUpdate', 'Update Skill')}</Button>
          {viewed.sourceUrl && definition && <Button icon={<CopyOutlined aria-hidden />} disabled={controlsDisabled}
            onClick={() => copyDraft(definition)}>{labels.fork}</Button>}
          <Popconfirm title={viewed.approvalMode === 'AUTO' ? t('knowledge.skillDisableDiscovery', 'Disable automatic discovery?')
            : t('knowledge.skillEnableDiscoveryConfirm', 'Let the AI discover this revision in eligible chats?')}
            onConfirm={() => act(() => setSkillDiscovery(viewed.id, viewed.revision, viewed.approvalMode !== 'AUTO'))}>
            <Button disabled={controlsDisabled || !definition}>{viewed.approvalMode === 'AUTO'
              ? t('knowledge.skillDisableDiscoveryAction', 'Disable discovery') : t('knowledge.skillEnableDiscovery', 'Enable discovery')}</Button>
          </Popconfirm>
          {!viewed.enabled && <Popconfirm title={t('knowledge.skillUninstallConfirm', 'Permanently remove this Skill and its revisions?')}
            onConfirm={() => act(() => uninstallSkill(viewed.id, viewed.revision), () => setViewId(undefined))}>
            <Button danger disabled={controlsDisabled}>{t('knowledge.skillUninstall', 'Uninstall')}</Button>
          </Popconfirm>}
        </Space>
      </>}
    </Modal>}
    {update && (update.extension.sourceUrl
      ? <ImportedSkillUpdate extension={update.extension} onClose={() => setUpdate(undefined)} onSaved={updated} />
      : <SkillEditor draft={{ name: update.extension.name, description: update.definition.description, content: update.definition.content,
          version: update.definition.version, files: update.definition.files }}
          revisionOf={update.extension} onClose={() => setUpdate(undefined)} onSaved={updated} />)}
    {importOpen && <SkillImport onClose={() => setImportOpen(false)} onSaved={() => {
      setImportOpen(false);
      message.success(t('knowledge.skillSaved'));
      void extensions.reload(true);
    }} />}
  </section>;
}
