import { useCallback, useState } from 'react';
import { Alert, Button, Collapse, Empty, Form, Input, Modal, Popconfirm, Select, Space, Tag, Typography, message } from 'antd';
import { CommentOutlined, EyeOutlined, ImportOutlined, PlusOutlined, ReloadOutlined, TeamOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  importSkill, installSkill, previewSkillImport,
  type Extension, type SkillImportPreview, type SkillInput,
} from '../../api/extensions';
import {
  confirmSkillUpdate, getSkillHistory, getSkillSnapshot, previewSkillUpdate, rollbackSkill, setSkillDiscovery,
  setSkillPublication, uninstallSkill, updateSkill,
} from '../../api/skillLifecycle';
import ExtensionGrant from './ExtensionGrant';
import { checked, failureMessage, useRemote, type Remote } from './remote';
import type { ApiResponse } from '../../types';

interface SkillDefinition {
  description: string;
  content: string;
  files: Record<string, string>;
  version?: string | null;
  source?: string | null;
}

function readSkill(json: string | null): SkillDefinition | null {
  try {
    const skill: Partial<SkillDefinition> | null = JSON.parse(json ?? 'null');
    if (!skill || typeof skill.content !== 'string') return null;
    const files = skill.files && typeof skill.files === 'object'
      ? Object.fromEntries(Object.entries(skill.files).filter(([, value]) => typeof value === 'string')) : {};
    return { description: typeof skill.description === 'string' ? skill.description : '', content: skill.content, files,
      version: typeof skill.version === 'string' ? skill.version : null, source: typeof skill.source === 'string' ? skill.source : null };
  } catch { /* Older or unavailable definitions have no reviewable body. */ }
  return null;
}

function SkillReview({ definition, extensionId }: { definition: SkillDefinition; extensionId?: string }) {
  const { t } = useTranslation();
  const files = Object.entries(definition.files);
  return <div className="knowledge-definition">
    {definition.description && <Typography.Paragraph>{definition.description}</Typography.Paragraph>}
    {definition.version && <Tag>{definition.version}</Tag>}
    {definition.source && <Typography.Paragraph type="secondary">{definition.source}</Typography.Paragraph>}
    <pre className="knowledge-review-body">{definition.content}</pre>
    {!!files.length && <>
      <Typography.Text strong>{t('knowledge.skillReferences', 'Reference files')}</Typography.Text>
      <Collapse items={files.map(([path, text]) => ({ key: path, label: path, children: <>
        {extensionId && path.length <= 240 && <Typography.Paragraph copyable code>{`@skill:${extensionId}#${path}`}</Typography.Paragraph>}
        <pre className="knowledge-review-body">{text}</pre>
      </> }))} />
    </>}
  </div>;
}

export function SkillEditor({ draft, revisionOf, onClose, onSaved }: {
  draft: SkillInput; revisionOf?: Extension; onClose: () => void; onSaved: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<SkillInput>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function save(values: SkillInput) {
    setSaving(true);
    setError('');
    try {
      const input = { ...draft, ...values, sourceUrl: null, version: values.version?.trim() || null };
      checked(await (revisionOf ? updateSkill(revisionOf.id, revisionOf.revision, input) : installSkill(input)), t('knowledge.skillSaveFailed'));
      onSaved();
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.skillSaveFailed')));
    } finally {
      setSaving(false);
    }
  }

  return <Modal open title={revisionOf ? t('knowledge.skillUpdate', 'Update Skill') : t('knowledge.editSkillDraft')}
    onCancel={() => !saving && onClose()} onOk={() => form.submit()}
    okText={t('knowledge.saveDraft')} confirmLoading={saving} width={760}>
    <Alert showIcon type="info" title={revisionOf
      ? t('knowledge.skillRevisionDraftHint', 'Saving a changed revision unpublishes the Skill until you review and publish it again.')
      : t('knowledge.skillDraftHint')} />
    {error && <Alert showIcon type="error" title={error} />}
    <Form form={form} layout="vertical" initialValues={draft} disabled={saving} onFinish={values => void save(values)}>
      <Form.Item name="name" label={t('knowledge.skillName')} rules={[{ required: true, max: 64 },
        { pattern: /^[a-z0-9]+(?:-[a-z0-9]+)*$/, message: t('knowledge.skillNameFormat') }]}><Input disabled={!!revisionOf} /></Form.Item>
      <Form.Item name="description" label={t('knowledge.skillDescription')} rules={[{ required: true, whitespace: true, max: 1024 }]}><Input /></Form.Item>
      <Form.Item name="content" label={t('knowledge.skillContent')} rules={[{ required: true, whitespace: true }]}><Input.TextArea rows={12} /></Form.Item>
      <Form.Item name="version" label={t('knowledge.skillVersion')} rules={[{ max: 128 }]}><Input /></Form.Item>
    </Form>
  </Modal>;
}

function SkillImport({ onClose, onSaved }: { onClose: () => void; onSaved: () => void }) {
  const { t } = useTranslation();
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
      const response = checked(await previewSkillImport(values.url.trim(), values.selectedSkill ?? null), t('knowledge.skillImportFailed'));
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
      checked(await importSkill(preview.token), t('knowledge.skillImportFailed'));
      onSaved();
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.skillImportFailed')));
    } finally {
      setBusy(false);
    }
  }

  return <Modal open title={t('knowledge.importSkill')} onCancel={() => !busy && onClose()} width={760}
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
      <Form.Item name="url" label={t('knowledge.skillSource')} rules={[{ required: true, type: 'url' }]}>
        <Input placeholder="https://example.com/skills" />
      </Form.Item>
      {!!choices.length && <Form.Item name="selectedSkill" label={t('knowledge.selectSkill')} rules={[{ required: true }]}>
        <Select options={choices.map(({ name, version }) => ({ value: name, label: version ? `${name} · ${version}` : name }))} />
      </Form.Item>}
    </Form>
    {preview?.skill && <>
      <Typography.Text strong>{preview.skill.name}</Typography.Text>
      <SkillReview definition={{ files: {}, ...preview.skill }} />
    </>}
  </Modal>;
}

function ImportedSkillUpdate({ extension, onClose, onSaved }: {
  extension: Extension; onClose: () => void; onSaved: () => void;
}) {
  const { t } = useTranslation();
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
      setPreview(checked(await previewSkillUpdate(extension.id, extension.revision, url.trim()), fallback));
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
      checked(await confirmSkillUpdate(extension.id, preview.token), fallback);
      onSaved();
    } catch (failure) {
      setPreview(undefined);
      setError(failureMessage(failure, fallback));
    } finally {
      setBusy(false);
    }
  }

  return <Modal open title={t('knowledge.skillUpdate', 'Update Skill')} onCancel={() => !busy && onClose()} width={760}
    footer={<Space wrap>
      <Button disabled={busy} onClick={onClose}>{t('common.cancel')}</Button>
      <Button loading={busy && !preview} onClick={() => form.submit()}>{t('knowledge.previewSkill')}</Button>
      <Button type="primary" disabled={!preview} loading={busy && !!preview} onClick={() => void save()}>{t('knowledge.saveDraft')}</Button>
    </Space>}>
    <Alert showIcon type="info" title={t('knowledge.skillRevisionDraftHint', 'Saving a changed revision unpublishes the Skill until you review and publish it again.')} />
    {error && <Alert showIcon type="error" title={error} />}
    <Form form={form} layout="vertical" disabled={busy} initialValues={{ url: extension.sourceUrl }}
      onValuesChange={() => { setPreview(undefined); setError(''); }} onFinish={values => void loadPreview(values)}>
      <Form.Item name="url" label={t('knowledge.skillSource')} rules={[{ required: true, type: 'url' }]}>
        <Input />
      </Form.Item>
    </Form>
    {preview && <SkillReview definition={{ ...preview.skill, content: preview.skill.body }} />}
  </Modal>;
}

function RevisionReview({ extension, revision, onRollback, busy }: {
  extension: Extension; revision: number; onRollback: (revision: number) => Promise<void>; busy: boolean;
}) {
  const { t } = useTranslation();
  const fallback = t('knowledge.skillBodyUnavailable');
  const load = useCallback(async () => checked(await getSkillSnapshot(extension.id, revision), fallback), [extension.id, revision, fallback]);
  const snapshot = useRemote(load, true, fallback);
  const definition = snapshot.data ? readSkill(snapshot.data.definitionJson) : null;
  return <>
    {snapshot.loading && <Typography.Text>{t('common.loading')}</Typography.Text>}
    {snapshot.error && <Alert showIcon type="error" title={snapshot.error} />}
    {!snapshot.loading && !snapshot.error && snapshot.data && <>
      <Typography.Paragraph copyable code>{snapshot.data.revision.digest}</Typography.Paragraph>
      {definition ? <SkillReview definition={definition} /> : <Alert showIcon type="warning" title={fallback} />}
      {definition && revision < extension.revision && <Popconfirm
        title={t('knowledge.skillRollbackConfirm', 'Create an unpublished revision from this snapshot?')}
        onConfirm={() => onRollback(revision)}>
        <Button disabled={busy} loading={busy}>{t('knowledge.skillRollback', 'Roll back to this snapshot')}</Button>
      </Popconfirm>}
    </>}
  </>;
}

function SkillHistory({ extension, onRollback, busy }: {
  extension: Extension; onRollback: (revision: number) => Promise<void>; busy: boolean;
}) {
  const { t } = useTranslation();
  const [beforeRevision, setBeforeRevision] = useState<number>();
  const [selected, setSelected] = useState<number>();
  const fallback = t('knowledge.skillBodyUnavailable');
  const load = useCallback(async () => checked(await getSkillHistory(extension.id, beforeRevision), fallback), [extension.id, beforeRevision, fallback]);
  const history = useRemote(load, true, fallback);
  const oldest = history.data?.at(-1)?.revision;
  return <>
    {history.error && <Alert showIcon type="error" title={history.error} />}
    <Space wrap>
      <Select aria-label={t('knowledge.skillHistory', 'Revision history')} style={{ minWidth: 240 }} loading={history.loading}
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
    </Space>
    {selected !== undefined && <RevisionReview key={selected} extension={extension} revision={selected} onRollback={onRollback} busy={busy} />}
  </>;
}

export default function SkillsPanel({ extensions, manage, onDraft }: {
  extensions: Remote<Extension[]>; manage: boolean; onDraft: (draft: SkillInput) => void;
}) {
  const { t } = useTranslation();
  const [viewId, setViewId] = useState<string>();
  const [grant, setGrant] = useState<Extension>();
  const [update, setUpdate] = useState<Extension>();
  const [historyOpen, setHistoryOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState('');
  const skills = extensions.data?.filter(extension => extension.kind === 'SKILL') ?? [];
  const viewed = skills.find(extension => extension.id === viewId);
  const definition = viewed ? readSkill(viewed.definitionJson) : null;

  async function act<T>(operation: () => Promise<ApiResponse<T>>, onSuccess?: () => void) {
    setBusy(true);
    setActionError('');
    try {
      checked(await operation(), t('knowledge.skillStatusFailed'));
      onSuccess?.();
      await extensions.reload();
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
    void extensions.reload();
  }

  const updateDefinition = update ? readSkill(update.definitionJson) : null;
  const controlsDisabled = busy || extensions.loading || !!extensions.error;

  return <section className="knowledge-section">
    <div className="knowledge-section-header">
      <Typography.Title level={5}>{t('knowledge.sectionSkills')}</Typography.Title>
      <Space wrap size={6}>
        <Button size="small" icon={<ReloadOutlined />} loading={extensions.loading} onClick={() => void extensions.reload()}>{t('common.refresh')}</Button>
        {manage && <>
          <Button size="small" icon={<ImportOutlined aria-hidden />} onClick={() => setImportOpen(true)}>{t('knowledge.importSkill')}</Button>
          <Button size="small" type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => onDraft({ name: '', description: '', content: '', version: '1' })}>{t('knowledge.newSkill')}</Button>
        </>}
      </Space>
    </div>
    {extensions.error && <Alert showIcon type="error" title={extensions.error} />}
    {skills.map(extension => <article className="knowledge-workspace-row" key={extension.id}>
      <div className="knowledge-workspace-main">
        <Space wrap size={6}>
          <Typography.Text strong>{extension.name}</Typography.Text>
          <Tag color={extension.enabled ? 'green' : 'default'}>{t(extension.enabled ? 'knowledge.published' : 'knowledge.draft')}</Tag>
        </Space>
        <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }}>{readSkill(extension.definitionJson)?.description}</Typography.Paragraph>
      </div>
      <Space wrap size={6}>
        <Button size="small" icon={<EyeOutlined aria-hidden />} onClick={() => openSkill(extension.id)}>{t('knowledge.viewSkill')}</Button>
        {extension.enabled && extension.assigned && <Button size="small" icon={<CommentOutlined aria-hidden />}
          href={`/ai/chat?skill=${encodeURIComponent(extension.id)}`}>{t('knowledge.openSkillInChat')}</Button>}
        {manage && <Button size="small" icon={<TeamOutlined aria-hidden />} onClick={() => setGrant(extension)}>{t('knowledge.manageAccess')}</Button>}
      </Space>
    </article>)}
    {!extensions.loading && !extensions.error && !skills.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noSkills')} />}
    {viewed && !update && <Modal open title={viewed.name} width={760} onCancel={() => !busy && setViewId(undefined)}
      footer={<Space wrap>
        <Button disabled={busy} onClick={() => setViewId(undefined)}>{t('common.close')}</Button>
        {manage && (viewed.enabled || definition) && <Popconfirm title={t(viewed.enabled ? 'knowledge.unpublishConfirm' : 'knowledge.publishConfirm')}
          onConfirm={() => act(() => setSkillPublication(viewed.id, viewed.revision, !viewed.enabled))}>
          <Button type={viewed.enabled ? 'default' : 'primary'} loading={busy} disabled={controlsDisabled}>
            {t(viewed.enabled ? 'knowledge.unpublish' : 'knowledge.publish')}
          </Button>
        </Popconfirm>}
      </Space>}>
      {actionError && <Alert showIcon type="error" title={actionError} />}
      <Space wrap>
        <Tag>{t('knowledge.skillRevision', 'Revision {{number}}', { number: viewed.revision })}</Tag>
        {viewed.approvalMode === 'AUTO' && <Tag color="blue">{t('knowledge.skillAutoDiscovery', 'Automatic discovery')}</Tag>}
      </Space>
      {definition ? <SkillReview definition={{ ...definition, source: definition.source ?? viewed.sourceUrl }}
        extensionId={viewed.enabled && viewed.assigned ? viewed.id : undefined} />
        : <Alert showIcon type="warning" title={t('knowledge.skillBodyUnavailable')} />}
      {manage && <>
        <Space wrap>
          <Button disabled={controlsDisabled || !definition} onClick={() => setUpdate(viewed)}>{t('knowledge.skillUpdate', 'Update Skill')}</Button>
          <Button disabled={busy} aria-expanded={historyOpen} onClick={() => setHistoryOpen(!historyOpen)}>{t('knowledge.skillHistory', 'Revision history')}</Button>
          <Popconfirm title={viewed.approvalMode === 'AUTO' ? t('knowledge.skillDisableDiscovery', 'Disable automatic discovery?')
            : t('knowledge.skillEnableDiscoveryConfirm', 'Let the AI discover this revision in assigned users’ eligible chats?')}
            onConfirm={() => act(() => setSkillDiscovery(viewed.id, viewed.revision, viewed.approvalMode !== 'AUTO'))}>
            <Button disabled={controlsDisabled || !definition}>{viewed.approvalMode === 'AUTO'
              ? t('knowledge.skillDisableDiscoveryAction', 'Disable discovery') : t('knowledge.skillEnableDiscovery', 'Enable discovery')}</Button>
          </Popconfirm>
          {!viewed.enabled && <Popconfirm title={t('knowledge.skillUninstallConfirm', 'Permanently remove this Skill, its revisions, and its grants?')}
            onConfirm={() => act(() => uninstallSkill(viewed.id, viewed.revision), () => setViewId(undefined))}>
            <Button danger disabled={controlsDisabled}>{t('knowledge.skillUninstall', 'Uninstall')}</Button>
          </Popconfirm>}
        </Space>
        {historyOpen && <SkillHistory key={`${viewed.id}:${viewed.revision}`} extension={viewed} busy={controlsDisabled}
          onRollback={revision => act(() => rollbackSkill(viewed.id, viewed.revision, revision), () => setHistoryOpen(false))} />}
      </>}
    </Modal>}
    {manage && update && updateDefinition && (update.sourceUrl
      ? <ImportedSkillUpdate extension={update} onClose={() => setUpdate(undefined)} onSaved={updated} />
      : <SkillEditor draft={{ name: update.name, description: updateDefinition.description, content: updateDefinition.content,
          version: updateDefinition.version }} revisionOf={update} onClose={() => setUpdate(undefined)} onSaved={updated} />)}
    {manage && importOpen && <SkillImport onClose={() => setImportOpen(false)} onSaved={() => {
      setImportOpen(false);
      message.success(t('knowledge.skillSaved'));
      void extensions.reload();
    }} />}
    {manage && grant && <ExtensionGrant extension={grant} onClose={() => setGrant(undefined)} onSaved={() => {
      setGrant(undefined);
      void extensions.reload();
    }} />}
  </section>;
}
