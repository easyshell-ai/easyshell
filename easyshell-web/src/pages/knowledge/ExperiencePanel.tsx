import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Empty, Form, Input, Modal, Popconfirm, Progress, Segmented, Select, Space, Tag, Tooltip, Typography, message } from 'antd';
import { DeleteOutlined, EditOutlined, EyeOutlined, PushpinFilled, PushpinOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { createKnowledgeEntry, type KnowledgeBase } from '../../api/customKnowledge';
import { prepareSkillDraft, type SkillInput } from '../../api/extensions';
import { deleteMemory, getExperienceGeneration, getMemoryList, isGeneratingExperience, rebuildMemoryIndex,
  setExperiencePinned, startExperienceGeneration, type ExperienceGeneration } from '../../api/memory';
import { CHAT_NOTIFICATIONS_CHANGED } from '../../api/notifications';
import { deleteSop, getSopList } from '../../api/sop';
import HelpTip from '../../components/common/HelpTip';
import type { AiSessionSummary, AiSopTemplate } from '../../types';
import { checked, failureMessage } from './remote';
import { useExperiencePages } from './experiencePages';
import OpsExperiencePanel from './OpsExperiencePanel';

interface Props {
  bases: KnowledgeBase[];
  basesLoading: boolean;
  basesError: string | null;
  onDraft: (draft: SkillInput) => void;
  onReloadBases: () => void;
  onSavedEntry: (baseId: string) => Promise<void>;
  onOpenLibrary: () => void;
}

type ExperienceRecord =
  | { kind: 'summary'; item: AiSessionSummary }
  | { kind: 'procedure'; item: AiSopTemplate };

interface LibraryFormValues {
  baseId: string;
  title: string;
  content: string;
  whenToUse?: string;
  confirmShared?: boolean;
}

function legacySteps(stepsJson: string, t: TFunction): string {
  if (!stepsJson) return '';
  try {
    const parsed: unknown = JSON.parse(stepsJson);
    const envelope = parsed && typeof parsed === 'object' && 'steps' in parsed ? parsed : null;
    const steps = envelope?.steps ?? parsed;
    if (Array.isArray(steps) && steps.length) {
      if (envelope && Object.keys(envelope).some(key => key !== 'steps' && key !== 'estimated_risk')) return stepsJson;
      const descriptions = steps.map((step: unknown, index: number) => {
        if (typeof step === 'string' && step.trim()) return `${index + 1}. ${step}`;
        if (!step || typeof step !== 'object' || !('description' in step) || typeof step.description !== 'string') return '';
        if (!step.description.trim() || Object.keys(step).some(key => !['index', 'description', 'agent', 'tools'].includes(key))) return '';
        const number = 'index' in step && typeof step.index === 'number' ? step.index : index + 1;
        const lines = [`${number}. ${step.description}`];
        if ('agent' in step && step.agent != null) lines.push(`   - ${t('knowledge.procedureAgent')}: ${String(step.agent)}`);
        if ('tools' in step && step.tools != null) {
          const tools = Array.isArray(step.tools) && step.tools.every(tool => typeof tool === 'string')
            ? step.tools.join(', ') : JSON.stringify(step.tools);
          if (tools) lines.push(`   - ${t('knowledge.procedureTools')}: ${tools}`);
        }
        return lines.join('\n');
      });
      if (descriptions.every(Boolean)) {
        const risk = envelope && 'estimated_risk' in envelope && envelope.estimated_risk != null
          ? `${t('knowledge.procedureRisk')}: ${String(envelope.estimated_risk)}` : '';
        return [risk, descriptions.join('\n')].filter(Boolean).join('\n\n');
      }
    }
  } catch { /* Older records may contain plain text or malformed JSON. */ }
  return stepsJson;
}

function procedureMarkdown(procedure: AiSopTemplate, t: TFunction): string {
  return [`# ${procedure.title}`, procedure.description, procedure.triggerPattern, legacySteps(procedure.stepsJson, t)]
    .filter(Boolean).join('\n\n');
}

export default function ExperiencePanel(props: Props) {
  const { t } = useTranslation();
  const [source, setSource] = useState<'chat' | 'ops'>('chat');
  return <>
    <div className="knowledge-experience-source">
      <Segmented aria-label={t('knowledge.sectionExperience')} value={source} onChange={setSource}
        options={[
          { value: 'chat', label: t('knowledge.chatExperience') },
          { value: 'ops', label: t('knowledge.repairExperience') },
        ]} />
      <Typography.Text type="secondary">
        {t(source === 'chat' ? 'knowledge.chatSource' : 'knowledge.repairSource')}
        {source === 'chat' && <HelpTip popoverTitle={t('knowledge.experienceGuide')} title={
          <Space orientation="vertical" size={8} style={{ maxWidth: 300 }}>
            <Typography.Text>{t('knowledge.experienceHelp')}</Typography.Text>
            <Typography.Text>{t('knowledge.summaryTiming')}</Typography.Text>
            <Typography.Text>{t('knowledge.pinInChatGuide')}</Typography.Text>
          </Space>
        } />}
      </Typography.Text>
    </div>
    {source === 'chat' ? <ChatExperiencePanel {...props} /> :
      <section className="knowledge-section"><OpsExperiencePanel /></section>}
  </>;
}

function ChatExperiencePanel({ bases, basesLoading, basesError, onDraft, onReloadBases, onSavedEntry, onOpenLibrary }: Props) {
  const { t } = useTranslation();
  const loadMemories = useCallback(async (page: number, size: number) =>
    checked(await getMemoryList(page, size), t('knowledge.experienceLoadFailed')), [t]);
  const loadProcedures = useCallback(async (page: number, size: number) =>
    checked(await getSopList(page, size, undefined, 'recent'), t('knowledge.proceduresLoadFailed')), [t]);
  const memories = useExperiencePages(loadMemories, t('knowledge.experienceLoadFailed'));
  const procedures = useExperiencePages(loadProcedures, t('knowledge.proceduresLoadFailed'));
  const [libraryReviewKind, setLibraryReviewKind] = useState<ExperienceRecord['kind'] | null>(null);
  const [reviewProcedure, setReviewProcedure] = useState<AiSopTemplate | null>(null);
  const [busy, setBusy] = useState('');
  const [generation, setGeneration] = useState<ExperienceGeneration | null>(null);
  const [progressUnavailable, setProgressUnavailable] = useState(false);
  const generationVersion = useRef(0);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const [form] = Form.useForm<LibraryFormValues>();
  const writableBases = bases.filter(base => !base.readonly);
  const loading = memories.loading || procedures.loading;
  const hasMore = memories.hasMore || procedures.hasMore;
  const entries = [
    ...memories.data.map(item => ({ kind: 'summary' as const, item, time: Date.parse(item.createdAt) })),
    ...procedures.data.map(item => ({ kind: 'procedure' as const, item, time: Date.parse(item.createdAt) })),
  ].sort((left, right) => (right.time || 0) - (left.time || 0));
  // Only show a complete prefix of the timeline while a healthy source still has older pages.
  const cutoff = Math.max(...[memories, procedures].map(source => source.hasMore && !source.error
    ? (Date.parse(source.data.at(-1)?.createdAt ?? '') || 0) : -Infinity));
  const visibleEntries = entries.filter(entry => (entry.time || 0) >= cutoff);
  const generating = isGeneratingExperience(generation?.state);
  const affectedRows = generation ? generation.saved + generation.skipped + generation.failed : 0;
  const refreshMemories = memories.reload;

  useEffect(() => {
    let mounted = true;
    let checking = false;
    const refresh = async () => {
      if (checking || document.visibilityState === 'hidden') return;
      checking = true;
      const version = generationVersion.current;
      try {
        const result = checked(await getExperienceGeneration(), t('knowledge.generation.progressUnavailable'));
        if (mounted && version === generationVersion.current) {
          setProgressUnavailable(false);
          setGeneration(result);
        }
      } catch {
        if (mounted && version === generationVersion.current) setProgressUnavailable(true);
      } finally {
        checking = false;
      }
    };
    void refresh();
    const onVisibility = () => { void refresh(); };
    document.addEventListener('visibilitychange', onVisibility);
    const interval = generating || progressUnavailable ? window.setInterval(() => void refresh(), 2500) : undefined;
    return () => {
      mounted = false;
      document.removeEventListener('visibilitychange', onVisibility);
      window.clearInterval(interval);
    };
  }, [generating, progressUnavailable, t]);

  const completedGeneration = !generating && generation?.saved ? generation.id : null;
  useEffect(() => {
    if (!completedGeneration) return;
    void refreshMemories();
    window.dispatchEvent(new Event(CHAT_NOTIFICATIONS_CHANGED));
  }, [completedGeneration, refreshMemories]);

  async function generateSummaries() {
    setBusy('summarize');
    setError('');
    try {
      const progress = checked(await startExperienceGeneration(), t('knowledge.generateSummariesFailed'));
      generationVersion.current += 1;
      setGeneration(progress);
      setProgressUnavailable(false);
      if (progress.id) window.dispatchEvent(new Event(CHAT_NOTIFICATIONS_CHANGED));
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.generateSummariesFailed')));
    } finally {
      setBusy('');
    }
  }

  async function togglePin(item: AiSessionSummary) {
    const fallback = t('knowledge.pinFailed');
    setBusy(`pin:${item.id}`);
    setError('');
    try {
      checked(await setExperiencePinned(item.id, !item.pinnedAt), fallback);
      await memories.reload();
    } catch (failure) {
      setError(failureMessage(failure, fallback));
    } finally {
      setBusy('');
    }
  }

  async function rebuildIndex() {
    setBusy('rebuild');
    setError('');
    try {
      checked(await rebuildMemoryIndex(), t('knowledge.rebuildIndexFailed'));
      message.success(t('knowledge.rebuildIndexQueued'));
    } catch {
      setError(t('knowledge.rebuildIndexFailed'));
    } finally {
      setBusy('');
    }
  }

  async function prepareDraft(memoryId: number) {
    setBusy(`draft:${memoryId}`);
    setError('');
    try {
      const draft = checked(await prepareSkillDraft(memoryId), t('knowledge.draftFailed'));
      if (!draft) throw new Error(t('knowledge.draftFailed'));
      onDraft(draft);
    } catch (failure) {
      setError(failureMessage(failure, t('knowledge.draftFailed')));
    } finally {
      setBusy('');
    }
  }

  async function remove(kind: 'summary' | 'procedure', id: number) {
    setBusy('delete');
    setError('');
    try {
      const response = await (kind === 'summary' ? deleteMemory(id) : deleteSop(id));
      checked(response, t('common.deleteFailed'));
      await (kind === 'summary' ? memories.reload() : procedures.reload());
      message.success(t('common.deleteSuccess'));
    } catch (failure) {
      setError(failureMessage(failure, t('common.deleteFailed')));
    } finally {
      setBusy('');
    }
  }

  function openLibraryReview({ kind, item }: ExperienceRecord) {
    setSaveError('');
    const values = kind === 'summary'
      ? { title: item.originSessionId ? `${t('knowledge.sectionExperience')} · ${item.id}`
        : `${t('knowledge.sessionSummary')} · ${item.sessionId.slice(0, 8)}`, whenToUse: item.tags || '', content: item.summary || '' }
      : { title: item.title, whenToUse: item.triggerPattern || '', content: procedureMarkdown(item, t) };
    form.setFieldsValue({ baseId: undefined, confirmShared: false, ...values });
    setLibraryReviewKind(kind);
  }

  async function saveToLibrary(values: LibraryFormValues) {
    const target = writableBases.find(base => base.id === values.baseId);
    if (!target) {
      setSaveError(t('knowledge.selectLibraryTarget'));
      return;
    }
    if (target.scope === 'SHARED' && !values.confirmShared) {
      setSaveError(t('knowledge.confirmSharedExperience'));
      return;
    }
    setSaving(true);
    setSaveError('');
    try {
      checked(await createKnowledgeEntry(values.baseId, { title: values.title.trim(), content: values.content,
        whenToUse: values.whenToUse?.trim() || null, enabled: true, sortOrder: 0 }), t('knowledge.entrySaveFailed'));
      setLibraryReviewKind(null);
      message.success(t('knowledge.savedToLibrary'));
      await onSavedEntry(values.baseId);
    } catch (failure) {
      setSaveError(failureMessage(failure, t('knowledge.entrySaveFailed')));
    } finally {
      setSaving(false);
    }
  }

  function openProcedureDraft(procedure: AiSopTemplate) {
    const name = procedure.title.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-/, '').slice(0, 64).replace(/-$/, '');
    setReviewProcedure(null);
    onDraft({
      name: name || `reviewed-procedure-${procedure.id}`,
      description: (procedure.description || procedure.title).slice(0, 1024),
      content: procedureMarkdown(procedure, t),
      version: '1',
    });
  }

  return <>
    {error && <Alert showIcon type="error" title={error} closable onClose={() => setError('')} />}
    <section className="knowledge-section">
      <div className="knowledge-section-header">
        <Space wrap size={6}>
          <Button size="small" disabled={!!busy || generating} loading={busy === 'summarize' || generating}
            aria-label={generating ? t(`knowledge.generation.${generation?.state}`) : t('knowledge.generateSummaries')}
            onClick={() => void generateSummaries()}>
            {generating ? t(`knowledge.generation.${generation?.state}`) : t('knowledge.generateSummaries')}
          </Button>
          {!!memories.data.length && <Popconfirm title={t('knowledge.rebuildIndex')}
            description={t('knowledge.rebuildIndexConfirm')} onConfirm={rebuildIndex}>
            <Button size="small" disabled={!!busy} loading={busy === 'rebuild'}>{t('knowledge.rebuildIndex')}</Button>
          </Popconfirm>}
          <Button size="small" icon={<ReloadOutlined aria-hidden />} loading={loading} disabled={!!busy}
            onClick={() => void Promise.all([memories.reload(), procedures.reload()])}>{t('common.refresh')}</Button>
        </Space>
      </div>
      {progressUnavailable && <Alert showIcon type="warning" title={t('knowledge.generation.progressUnavailable')} />}
      {generation && <Alert showIcon
        type={generating || generation.state === 'NO_ELIGIBLE' ? 'info'
          : generation.state === 'COMPLETED' && !generation.failed ? 'success' : 'warning'}
        title={t(`knowledge.generation.${generation.state}`)}
        description={generation.state === 'NO_ELIGIBLE' ? t('knowledge.generation.noEligibleHelp')
          : <Space orientation="vertical" size={2} style={{ width: '100%' }}>
            {generating && <Progress size="small" percent={generation.total ? Math.round(100 * affectedRows / generation.total) : 0} />}
            <Typography.Text>{t('knowledge.generation.counts', { ...generation })}</Typography.Text>
          </Space>} />}
      {memories.error && <Alert showIcon type="error" title={memories.error} />}
      {procedures.error && <Alert showIcon type="error" title={procedures.error} />}
      {visibleEntries.length > 0 && <div role="list" aria-label={t('knowledge.chatExperience')}>
        {visibleEntries.map(entry => {
          const { kind, item, time } = entry;
          const isSummary = kind === 'summary';
          const description = isSummary ? item.summary : item.description;
          return <div role="listitem" className="knowledge-workspace-row" key={`${kind}:${item.id}`}>
            <div className="knowledge-workspace-main">
              <Space wrap size={6}>
                <Tag color={isSummary && item.pinnedAt ? 'blue' : undefined}>
                  {t(isSummary ? (item.pinnedAt ? 'knowledge.pinnedExperience' : 'knowledge.sessionSummary') : 'knowledge.legacyProcedure')}
                </Tag>
                {!isSummary && <Typography.Text strong>{item.title}</Typography.Text>}
                {isSummary && item.outcome && <Tag>{t(`memory.outcome.${item.outcome}`, item.outcome)}</Tag>}
                {isSummary && item.hostsInvolved && <Typography.Text type="secondary">{item.hostsInvolved}</Typography.Text>}
                {Number.isFinite(time) && <Typography.Text type="secondary">{new Date(time).toLocaleString()}</Typography.Text>}
              </Space>
              {description && <Typography.Paragraph ellipsis={{ rows: 2 }}>{description}</Typography.Paragraph>}
            </div>
            <Space wrap size={6}>
              {isSummary && <Tooltip title={t(item.pinnedAt ? 'knowledge.unpinExperience' : 'knowledge.pinExperience')}>
                <Button size="small" type="text" icon={item.pinnedAt ? <PushpinFilled aria-hidden /> : <PushpinOutlined aria-hidden />}
                  aria-label={t(item.pinnedAt ? 'knowledge.unpinExperience' : 'knowledge.pinExperience')}
                  aria-pressed={!!item.pinnedAt} disabled={!!busy} loading={busy === `pin:${item.id}`}
                  onClick={() => void togglePin(item)} />
              </Tooltip>}
              <Button size="small" icon={<SaveOutlined aria-hidden />} onClick={() => openLibraryReview(entry)}>{t('knowledge.saveToLibrary')}</Button>
              {isSummary ? <Button size="small" icon={<EditOutlined aria-hidden />} disabled={!!busy} loading={busy === `draft:${item.id}`}
                onClick={() => void prepareDraft(item.id)}>{t('knowledge.prepareSkillDraft')}</Button>
              : <Button size="small" icon={<EyeOutlined aria-hidden />} onClick={() => setReviewProcedure(item)}>
                {t('knowledge.reviewProcedure')}
              </Button>}
              <Popconfirm title={t(isSummary ? 'memory.confirmDelete' : 'sop.confirmDelete')} onConfirm={() => remove(kind, item.id)}>
                <Button size="small" danger icon={<DeleteOutlined aria-hidden />} disabled={!!busy}>{t('common.delete')}</Button>
              </Popconfirm>
            </Space>
          </div>;
        })}
      </div>}
      {hasMore && <Button size="small" loading={loading} disabled={!!busy}
        onClick={() => void Promise.all([memories.loadMore(), procedures.loadMore()])}>{t('knowledge.loadOlderExperience')}</Button>}
      {!loading && !memories.error && !procedures.error && !entries.length &&
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noExperience')} />}
    </section>
    <Modal open={libraryReviewKind !== null}
      title={t(libraryReviewKind === 'procedure' ? 'knowledge.reviewProcedure' : 'knowledge.reviewSummary')}
      onCancel={() => !saving && setLibraryReviewKind(null)}
      onOk={() => form.submit()} confirmLoading={saving} okText={t('knowledge.saveToLibrary')}
      okButtonProps={{ disabled: basesLoading || !!basesError || !writableBases.length }} destroyOnHidden>
      {libraryReviewKind === 'procedure' && <Alert showIcon type="info" title={t('knowledge.legacyProcedureHint')} />}
      {basesError && <Alert showIcon type="error" title={basesError}
        action={<Button size="small" onClick={onReloadBases}>{t('common.retry')}</Button>} />}
      {!basesLoading && !basesError && !writableBases.length && <Alert showIcon type="info" title={t('knowledge.createBaseFirst')}
        action={<Button size="small" onClick={onOpenLibrary}>{t('knowledge.sectionLibrary')}</Button>} />}
      {saveError && <Alert showIcon type="error" title={saveError} />}
      <Form form={form} layout="vertical" disabled={saving} onFinish={values => void saveToLibrary(values)}>
        <Form.Item name="baseId" label={t('knowledge.libraryTarget')} rules={[{ required: true, message: t('knowledge.selectLibraryTarget') }]}>
          <Select loading={basesLoading} disabled={basesLoading || !!basesError} placeholder={t('knowledge.selectLibraryTarget')}
            onChange={() => form.setFieldValue('confirmShared', false)}
            options={writableBases.map(base => ({ value: base.id, label: base.name }))} />
        </Form.Item>
        <Form.Item noStyle shouldUpdate>
          {({ getFieldValue }) => writableBases.some(base => base.id === getFieldValue('baseId') && base.scope === 'SHARED') && <>
            <Alert showIcon type="warning" title={t('knowledge.sharedBaseHint')} description={t('knowledge.sharedExperienceHint')} />
            <Form.Item name="confirmShared" valuePropName="checked" preserve={false} rules={[{
              validator: (_, checked) => checked ? Promise.resolve() : Promise.reject(new Error(t('knowledge.confirmSharedExperience'))),
            }]}>
              <Checkbox>{t('knowledge.confirmSharedExperience')}</Checkbox>
            </Form.Item>
          </>}
        </Form.Item>
        <Form.Item name="title" label={t('knowledge.entryTitle')} rules={[{ required: true, whitespace: true, max: 255 }]}><Input /></Form.Item>
        <Form.Item name="whenToUse" label={t('knowledge.whenToUse')} rules={[{ max: 1000 }]}><Input /></Form.Item>
        <Form.Item name="content" label={t('knowledge.markdown')} rules={[{ required: true, whitespace: true }]}><Input.TextArea rows={8} /></Form.Item>
      </Form>
    </Modal>
    <Modal open={!!reviewProcedure} title={reviewProcedure?.title} onCancel={() => setReviewProcedure(null)} destroyOnHidden
      footer={<Space wrap>
        <Button onClick={() => setReviewProcedure(null)}>{t('common.close')}</Button>
        {reviewProcedure && <Button type="primary" icon={<EditOutlined aria-hidden />} onClick={() => openProcedureDraft(reviewProcedure)}>{t('knowledge.prepareSkillDraft')}</Button>}
      </Space>}>
      {reviewProcedure && <>
        <Alert showIcon type="warning" title={t('knowledge.legacyProcedureHint')} />
        {reviewProcedure.description && <Typography.Paragraph>{reviewProcedure.description}</Typography.Paragraph>}
        {reviewProcedure.triggerPattern && <Typography.Paragraph type="secondary">{reviewProcedure.triggerPattern}</Typography.Paragraph>}
        {reviewProcedure.stepsJson && <pre className="knowledge-review-body">{legacySteps(reviewProcedure.stepsJson, t)}</pre>}
      </>}
    </Modal>
  </>;
}
