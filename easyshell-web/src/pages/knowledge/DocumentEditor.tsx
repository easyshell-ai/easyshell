import { lazy, memo, Suspense, useCallback, useDeferredValue, useRef, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Checkbox, Form, Input, Modal, Pagination, Segmented, Select, Spin, Switch, Typography, message } from 'antd';
import { BookOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {
  importKnowledgeEntries, previewKnowledgeImport, type KnowledgeBase, type KnowledgeImportInput,
} from '../../api/customKnowledge';
import {
  getKnowledgeDocument, previewKnowledgeDocument, saveKnowledgeDocument,
  type DocumentInput, type DocumentPreview, type KnowledgeDocument, type PreviewBlock, type SplitRule,
} from '../../api/knowledge';
import { businessErrorCode } from '../../i18n/visibleError';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { useDraftClose } from '../../components/form/useDraftClose';
import { useCurrentScope } from './remote';
import type { ApiResponse } from '../../types';
import { useDocumentLabels, useKnowledgeRequest, type DocumentLabels } from './documentTools';

const MarkdownField = lazy(() => import('./MarkdownField'));

export const MarkdownPreview = memo(function MarkdownPreview({ text }: { text: string }) {
  const { t } = useTranslation();
  if (!text.trim()) return <div className="knowledge-empty-preview">{t('knowledge.noContent')}</div>;
  return <article className="knowledge-md-preview" tabIndex={0} aria-label={t('knowledge.preview')}>
    {text.length > 100_000 ? <pre>{text}</pre>
      : <ReactMarkdown remarkPlugins={[remarkGfm]} disallowedElements={['img']}>{text}</ReactMarkdown>}
  </article>;
});

type EditorTarget =
  | { kind: 'new' | 'import'; base: KnowledgeBase }
  | { kind: 'edit'; base: KnowledgeBase; entryId: string }
  | { kind: 'experience'; procedure: boolean; title: string; content: string; whenToUse: string };

interface Props {
  target?: EditorTarget;
  bases: KnowledgeBase[];
  basesLoading?: boolean;
  basesError?: string | null;
  onReloadBases?: () => void;
  onOpenLibrary?: () => void;
  onClose: () => void;
  onSaved: (baseId: string) => Promise<void>;
}

interface Fields {
  baseId?: string;
  confirmShared?: boolean;
  title: string;
  content: string;
  whenToUse: string;
  enabled: boolean;
  mode: SplitRule['mode'];
  headingLevel: number;
  delimiter: string;
  legacyDelimiter: string;
  format: 'document' | 'legacy';
}

type Preview =
  | { kind: 'document'; request: DocumentInput; preview: DocumentPreview }
  | { kind: 'legacy'; request: KnowledgeImportInput; preview: { blocks: PreviewBlock[]; blockCount: number } }
  | { kind: 'error'; error: string; conflict: boolean };

function problem(response: ApiResponse<unknown>, labels: DocumentLabels, fallback: string) {
  const code = businessErrorCode(response);
  const conflict = code === 'KNOWLEDGE_ENTRY_VERSION_CONFLICT' || (response.code === 409 && code !== 'KNOWLEDGE_PREVIEW_CHANGED');
  const errors: Record<string, string> = {
    KNOWLEDGE_PREVIEW_CHANGED: labels.previewChanged,
    NO_KNOWLEDGE_BLOCKS: labels.noBody,
    TOO_MANY_IMPORT_BLOCKS: labels.tooManyEntries,
    TOO_MANY_KNOWLEDGE_BLOCKS: labels.tooManyBlocks,
    KNOWLEDGE_ENTRY_CONTENT_TOO_LONG: labels.tooLarge,
    KNOWLEDGE_PARSE_TIMEOUT: labels.timedOut,
  };
  const error = conflict ? labels.conflict : response.code === 403 || response.code === 404
    ? labels.unavailable : errors[code ?? ''] ?? fallback;
  return { kind: 'error' as const, error, conflict };
}

function BlockPreview({ preview, editing }: { preview: Exclude<Preview, { kind: 'error' }>; editing: boolean }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [page, setPage] = useState(1);
  const { blocks, blockCount } = preview.preview;
  const size = 10;
  return <>
    <div className="knowledge-preview-stats">
      <strong>{t(preview.kind === 'legacy' ? 'knowledge.entryCount' : 'knowledge.importPreview', { count: blockCount })}</strong>
      {editing && preview.kind === 'document' &&
        (['added', 'updated', 'removed', 'unchanged'] as const).map(key =>
          <span key={key}>{labels[key]}: {preview.preview.changes[key]}</span>)}
    </div>
    <div className="knowledge-blocks" tabIndex={0} aria-label={labels.blocks} role="region" key={page}>
      {blocks.slice((page - 1) * size, page * size).map(block =>
        <section key={block.ordinal} className="knowledge-block">
          <div className="knowledge-block-heading">
            <span>#{block.ordinal}</span>
            <strong>{block.headingPath.join(' / ') || block.title}</strong>
            {!!block.lines.length && <span>{labels.lines} {block.lines.join('–')}</span>}
          </div>
          {!block.complete && <Typography.Text type="warning">{labels.longPreview}</Typography.Text>}
          <pre>{block.content}</pre>
        </section>)}
    </div>
    {blockCount > size && <Pagination simple={{ readOnly: true }} current={page} pageSize={size}
      total={blockCount} showSizeChanger={false} onChange={setPage} />}
  </>;
}

function useDocument(baseId?: string, entryId?: string) {
  const load = useCallback(async (signal: AbortSignal) => {
    const result = await getKnowledgeDocument(baseId!, entryId!, signal);
    const doc = result.data;
    if (result.code !== 200 || !doc?.entry || doc.entry.id !== entryId || doc.entry.knowledgeBaseId !== baseId
      || !Number.isSafeInteger(doc.entry.version)) throw new Error();
    return doc;
  }, [baseId, entryId]);
  return useKnowledgeRequest(baseId && entryId ? load : null);
}

function EditorForm({ target, initial, bases, basesLoading, basesError, onReloadBases, onOpenLibrary, onSaved, onClose,
  setBusy, busy, setDirty, requestClose }: Props & {
    target: EditorTarget; initial?: KnowledgeDocument; busy: boolean; setBusy: (value: boolean) => void;
    setDirty: (value: boolean) => void; requestClose: () => void;
  }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [form] = Form.useForm<Fields>();
  const [initialFields] = useState<Fields>(() => ({
    baseId: target.kind === 'experience' ? undefined : target.base.id,
    title: target.kind === 'experience' ? target.title : initial?.entry.title ?? '',
    content: target.kind === 'experience' ? target.content : initial?.entry.content ?? '',
    whenToUse: target.kind === 'experience' ? target.whenToUse : initial?.entry.whenToUse ?? '',
    enabled: initial?.entry.enabled ?? true,
    mode: initial?.mode ?? 'MARKDOWN', headingLevel: initial?.headingLevel ?? 2,
    delimiter: initial?.delimiter ?? '---', legacyDelimiter: '##', format: 'document',
  }));
  const [fields, setFields] = useState(initialFields);
  const [revision, setRevision] = useState(initial?.entry.version);
  const [compare, setCompare] = useState(false);
  const [view, setView] = useState<'blocks' | 'markdown'>(target.kind === 'new' ? 'markdown' : 'blocks');
  const [fileError, setFileError] = useState('');
  const [savingError, setSavingError] = useState<ReturnType<typeof problem>>();
  const saving = useRef(false);
  const current = useCurrentScope(target, getSessionEpoch());
  const writable = bases.filter(base => !base.readonly && base.scope !== 'SYSTEM');
  const base = writable.find(item => item.id === fields.baseId);
  const baseId = base ? fields.baseId : undefined;
  const entryId = initial?.entry.id;
  const latest = useDocument(baseId, compare ? entryId : undefined);
  const review = target.kind === 'experience';
  const legacy = target.kind === 'import' && fields.format === 'legacy';
  const custom = fields.mode === 'LINE' || fields.mode === 'LITERAL';
  const delimiter = custom ? fields.delimiter : null;
  const { content, title, enabled, headingLevel, mode, legacyDelimiter, whenToUse } = fields;
  const previewText = useDeferredValue(content);
  const allowed = !!base && (!review || (!basesLoading && !basesError));
  const ready = allowed && !!content.trim() && (legacy || (!!title.trim() && (!custom || !!delimiter?.trim())));
  const loadPreview = useCallback(async (signal: AbortSignal): Promise<Preview> => {
    const usage = whenToUse.trim() || null;
    if (legacy) {
      const request = { content, whenToUse: usage, delimiter: legacyDelimiter.trim() || '##' };
      const result = await previewKnowledgeImport(baseId!, request);
      if (result.code !== 200 || !result.data?.length) return problem(result, labels, labels.previewFailed);
      const blocks = result.data.map((block, index) => ({
        ...block, ordinal: index + 1, headingPath: [block.title], lines: [], complete: true,
      }));
      return { kind: 'legacy', request, preview: { blocks, blockCount: blocks.length } };
    }
    const draft = { title: title.trim(), content, whenToUse: usage, enabled, mode, headingLevel, delimiter };
    const request: DocumentInput = entryId && revision != null ? { ...draft, entryId, expectedVersion: revision } : draft;
    const result = await previewKnowledgeDocument(baseId!, request, signal);
    if (result.code !== 200 || !result.data?.previewDigest || !result.data.blocks?.length
      || result.data.blockCount !== result.data.blocks.length) return problem(result, labels, labels.previewFailed);
    return { kind: 'document', request, preview: result.data };
  }, [baseId, content, delimiter, enabled, entryId, headingLevel, labels, legacy, legacyDelimiter, mode, revision, title, whenToUse]);
  const { data, failed, pending, retry } = useKnowledgeRequest(ready ? loadPreview : null, 300);
  const preview = data?.kind !== 'error' ? data : undefined;
  const error = savingError ?? (data?.kind === 'error' ? data : undefined);
  const failure = error?.error || (failed && labels.previewFailed);
  const count = preview?.preview.blockCount;

  function update() {
    const next = form.getFieldsValue(true);
    setFields(next);
    setDirty((Object.keys(initialFields) as (keyof Fields)[]).some(key => next[key] !== initialFields[key]));
    setSavingError(undefined);
    setFileError('');
  }

  async function loadFile(file: File) {
    setBusy(true);
    try {
      if (file.size > 6_000_000) return setFileError(labels.tooLarge);
      const text = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
      if (!current()) return;
      if (text.length > 2_000_000) return setFileError(labels.tooLarge);
      const input = { content: text, title: title || file.name.replace(/\.(md|markdown|txt)$/i, '').slice(0, 255) };
      form.setFieldsValue(input);
      update();
    } catch {
      if (current()) setFileError(labels.fileError);
    } finally {
      if (current()) setBusy(false);
    }
  }

  async function save(values: Fields) {
    if (!current() || !base || !preview || !allowed || busy || saving.current || savingError || fileError || (review && baseId !== values.baseId)) return;
    if (review && base.scope === 'SHARED' && !values.confirmShared) return;
    saving.current = true;
    setBusy(true);
    try {
      if (preview.kind === 'legacy') {
        const response = await importKnowledgeEntries(base.id, preview.request);
        if (!current()) return;
        if (response.code !== 200 || !Array.isArray(response.data) || response.data.some(item => item.knowledgeBaseId !== base.id)) {
          return setSavingError(problem(response, labels, t('knowledge.entrySaveFailed')));
        }
        message.success(t('knowledge.imported', { count: response.data.length }));
      } else {
        const response = await saveKnowledgeDocument(base.id, { ...preview.request, previewDigest: preview.preview.previewDigest });
        if (!current()) return;
        if (response.code !== 200 || response.data?.knowledgeBaseId !== base.id || (entryId && response.data.id !== entryId)) {
          return setSavingError(problem(response, labels, t('knowledge.entrySaveFailed')));
        }
        message.success(t(review ? 'knowledge.savedToLibrary' : 'common.success'));
      }
      onClose();
      await onSaved(base.id);
    } catch {
      if (current()) setSavingError(problem({ code: 500, message: '', data: null }, labels, t('knowledge.entrySaveFailed')));
    } finally {
      saving.current = false;
      if (current()) setBusy(false);
    }
  }

  const documentFields = (
    <div className="knowledge-document-scroll">
      {review ? <>
        {target.procedure && <Alert showIcon type="info" title={t('knowledge.legacyProcedureHint')} />}
        {basesError && <Alert showIcon type="error" title={basesError}
          action={<Button size="small" onClick={onReloadBases}>{t('common.retry')}</Button>} />}
        {!basesLoading && !basesError && !writable.length && <Alert showIcon type="info" title={t('knowledge.createBaseFirst')}
          action={<Button size="small" onClick={onOpenLibrary}>{t('knowledge.sectionLibrary')}</Button>} />}
        <Form.Item name="baseId" label={t('knowledge.libraryTarget')} rules={[{ required: true, message: t('knowledge.selectLibraryTarget') }]}>
          <Select loading={basesLoading} disabled={busy || basesLoading || !!basesError} placeholder={t('knowledge.selectLibraryTarget')}
            onChange={() => form.setFieldValue('confirmShared', false)}
            options={writable.map(item => ({ value: item.id, label: item.name }))} />
        </Form.Item>
        {base?.scope === 'SHARED' && <>
          <Alert showIcon type="warning" title={t('knowledge.sharedBaseHint')} description={t('knowledge.sharedExperienceHint')} />
          <Form.Item name="confirmShared" valuePropName="checked" preserve={false} rules={[{
            validator: (_, checked) => checked ? Promise.resolve() : Promise.reject(new Error(t('knowledge.confirmSharedExperience'))),
          }]}>
            <Checkbox>{t('knowledge.confirmSharedExperience')}</Checkbox>
          </Form.Item>
        </>}
      </> : <div className="knowledge-document-context">
        <BookOutlined aria-hidden /><strong>{target.base.name}</strong>
        {revision != null && <span>{labels.version} {revision}</span>}
        {initial?.operatedBy != null && <span>{labels.operator} #{initial.operatedBy}</span>}
      </div>}
      {!review && !base && <Alert type="error" showIcon title={labels.unavailable} />}
      {target.kind === 'import' && <Form.Item name="format" label={labels.importAs}>
        <Segmented block options={[{ value: 'document', label: labels.whole }, { value: 'legacy', label: labels.legacy }]} />
      </Form.Item>}
      <div className="knowledge-fields knowledge-document-meta">
        {!legacy && <Form.Item name="title" label={t('knowledge.entryTitle')} rules={[{ required: true, whitespace: true, max: 255 }]}>
          <Input maxLength={255} />
        </Form.Item>}
        <Form.Item name="whenToUse" label={t('knowledge.whenToUse')} rules={[{ max: 1000 }]}>
          <Input maxLength={1000} placeholder={t('knowledge.whenToUsePlaceholder')} />
        </Form.Item>
        {!legacy && <Form.Item className="knowledge-switch" name="enabled" label={t('common.enabled')} valuePropName="checked">
          <Switch />
        </Form.Item>}
      </div>
      <div className="knowledge-fields knowledge-split">
        {legacy ? <Form.Item name="legacyDelimiter" label={t('knowledge.delimiter')}>
          <Input maxLength={32} placeholder="##" />
        </Form.Item> : <>
          <Form.Item name="mode" label={labels.rule}>
            <Select options={(['MARKDOWN', 'LINE', 'LITERAL', 'NONE'] as const).map(value => ({ value, label: labels[value] }))} />
          </Form.Item>
          {mode === 'MARKDOWN' && <Form.Item name="headingLevel" label={labels.level}>
            <Select options={[1, 2, 3, 4, 5, 6].map(value => ({ value, label: '#'.repeat(value) }))} />
          </Form.Item>}
          {custom && <Form.Item name="delimiter" label={t('knowledge.delimiter')} rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={32} />
          </Form.Item>}
        </>}
        <Typography.Text type="secondary" className="knowledge-rule-hint">
          {legacy ? labels.legacyHint : mode === 'LITERAL' ? labels.literalHint : mode === 'NONE' ? labels.noneHint : labels.fenceHint}
        </Typography.Text>
      </div>
      {fileError && <Alert type="error" showIcon title={fileError} />}
      <Suspense fallback={<Spin />}>
        <Form.Item name="content" className="knowledge-content-field" rules={[{ required: true, whitespace: true,
          message: t('knowledge.noContent') }]}>
          <MarkdownField label={t(target.kind === 'import' ? 'knowledge.importContent' : 'knowledge.markdown')}
            disabled={busy} onFile={review ? undefined : loadFile}
            tabs={<Segmented value={view} onChange={setView} aria-label={t('knowledge.preview')} options={[
              { value: 'markdown', label: t('knowledge.preview') }, { value: 'blocks', label: labels.blocks },
            ]} />}>
            <div role="status" aria-atomic="true" className="knowledge-sr">
              {count ? t(legacy ? 'knowledge.entryCount' : 'knowledge.importPreview', { count }) : ''}
            </div>
            {view === 'markdown' ? <MarkdownPreview text={previewText} />
              : preview ? <BlockPreview preview={preview} editing={!!entryId} />
                : <div className="knowledge-empty-preview">{pending ? <Spin /> : !failure && t('knowledge.noBlocks')}</div>}
          </MarkdownField>
        </Form.Item>
      </Suspense>
    </div>
  );

  return <>
    <Form form={form} initialValues={initialFields} layout="vertical" disabled={busy}
      onValuesChange={update} onFinish={values => void save(values)}>
      {documentFields}
      {failure && <Alert type="error" showIcon title={failure} action={error?.conflict && entryId
        ? <Button onClick={() => setCompare(true)}>{labels.latest}</Button>
        : <Button onClick={() => { setSavingError(undefined); retry(); }}>{t('common.retry')}</Button>} />}
      <div className="knowledge-document-actions">
        <Button onClick={requestClose}>{t('common.cancel')}</Button>
        <Button type="primary" htmlType="submit" loading={busy}
          disabled={!!failure || !!fileError || pending || !writable.length || !!basesError || (ready && !preview)}>
          {review ? t('knowledge.saveToLibrary') : target.kind === 'import' ? t('knowledge.importMarkdown') : t('common.save')}
        </Button>
      </div>
    </Form>
    <Modal open={compare} title={labels.latest} onCancel={() => setCompare(false)} className="knowledge-page-modal"
      okText={labels.rebase} okButtonProps={{ disabled: !latest.data }} onOk={() => {
        if (!latest.data) return;
        setRevision(latest.data.entry.version);
        setSavingError(undefined);
        setCompare(false);
        retry();
      }}>
      {latest.pending && <Spin />}
      {latest.failed && <Alert type="error" showIcon title={labels.unavailable} />}
      {latest.data && <>
        <strong>{latest.data.entry.title} · {labels.version} {latest.data.entry.version}</strong>
        <div className="knowledge-document-context">
          <span>{t(latest.data.entry.enabled ? 'common.enabled' : 'common.disabled')}</span>
          <span>{labels[latest.data.mode]} {latest.data.mode === 'MARKDOWN' ? '#'.repeat(latest.data.headingLevel) : latest.data.delimiter}</span>
          {latest.data.operatedBy != null && <span>{labels.operator} #{latest.data.operatedBy}</span>}
        </div>
        {latest.data.entry.whenToUse && <p>{latest.data.entry.whenToUse}</p>}
        <pre className="knowledge-review-body">{latest.data.entry.content}</pre>
      </>}
    </Modal>
  </>;
}

export default function DocumentEditor(props: Props) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  return <EditorDialog key={epoch} {...props} />;
}

function EditorDialog(props: Props) {
  const { target, onClose } = props;
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const [savingTarget, setSavingTarget] = useState<EditorTarget>();
  const [dirtyTarget, setDirtyTarget] = useState<EditorTarget>();
  const busy = !!target && savingTarget === target;
  const requestClose = useDraftClose(!!target, !!target && dirtyTarget === target, busy, onClose);
  const edit = target?.kind === 'edit' ? target : null;
  const { data, failed, retry, pending } = useDocument(edit?.base.id, edit?.entryId);
  const title = target?.kind === 'import' ? t('knowledge.importTitle') : target?.kind === 'experience'
    ? t(target.procedure ? 'knowledge.reviewProcedure' : 'knowledge.reviewSummary') : edit ? labels.edit : labels.create;
  const key = !target ? null : target.kind === 'experience' ? [target.kind, target.procedure]
    : [target.kind, target.base.id, edit?.entryId];
  // Keep the dialog mounted through close so Ant Design can restore the opener's focus.
  return <Modal open={!!target} title={title} footer={null} onCancel={requestClose} closable={!busy} keyboard={!busy}
    width="min(1160px, calc(100vw - 24px))" centered destroyOnHidden mask={{ closable: false }}
    className="knowledge-document-modal knowledge-page-modal">
    {pending && <Spin />}
    {failed && <Alert type="error" showIcon title={labels.unavailable} action={<Button onClick={retry}>{t('common.retry')}</Button>} />}
    {target && (!edit || data) && <EditorForm key={JSON.stringify(key)} {...props} target={target} initial={data}
      requestClose={requestClose} setDirty={value => setDirtyTarget(value ? target : undefined)}
      setBusy={value => setSavingTarget(value ? target : undefined)} busy={busy} />}
  </Modal>;
}
