import { useCallback, useState } from 'react';
import { Alert, Button, Empty, Form, Input, Modal, Popconfirm, Select, Space, Tag, Typography, message } from 'antd';
import { DeleteOutlined, EditOutlined, EyeOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { createKnowledgeEntry, type KnowledgeBase } from '../../api/customKnowledge';
import { prepareSkillDraft, type SkillInput } from '../../api/extensions';
import { deleteMemory, getMemoryList } from '../../api/memory';
import { deleteSop, getSopList } from '../../api/sop';
import type { AiSessionSummary, AiSopTemplate } from '../../types';
import { checked, failureMessage, useRemote } from './remote';

interface Props {
  bases: KnowledgeBase[];
  basesLoading: boolean;
  basesError: string | null;
  manage: boolean;
  onDraft: (draft: SkillInput) => void;
  onReloadBases: () => void;
  onSavedEntry: (baseId: string) => Promise<void>;
  onOpenLibrary: () => void;
}

function legacySteps(stepsJson: string): string {
  if (!stepsJson) return '';
  try {
    const parsed: unknown = JSON.parse(stepsJson);
    const steps: unknown = parsed && typeof parsed === 'object' && 'steps' in parsed ? parsed.steps : parsed;
    if (Array.isArray(steps) && steps.length) {
      const descriptions = steps.map((step: unknown) => {
        if (typeof step === 'string') return step;
        if (!step || typeof step !== 'object' || !('description' in step) || typeof step.description !== 'string') return '';
        return step.description;
      });
      if (descriptions.every(description => description.trim())) return descriptions.map((description, i) => `${i + 1}. ${description}`).join('\n');
    }
  } catch { /* Older records may contain plain text or malformed JSON. */ }
  return stepsJson;
}

export default function ExperiencePanel({ bases, basesLoading, basesError, manage, onDraft, onReloadBases, onSavedEntry, onOpenLibrary }: Props) {
  const { t } = useTranslation();
  const loadMemories = useCallback(async () => checked(await getMemoryList(0, 100), t('knowledge.experienceLoadFailed'))?.content ?? [], [t]);
  const loadProcedures = useCallback(async () => checked(await getSopList(0, 100), t('knowledge.proceduresLoadFailed'))?.content ?? [], [t]);
  const memories = useRemote(loadMemories, true, t('knowledge.experienceLoadFailed'));
  const procedures = useRemote(loadProcedures, true, t('knowledge.proceduresLoadFailed'));
  const [reviewSummary, setReviewSummary] = useState<AiSessionSummary | null>(null);
  const [reviewProcedure, setReviewProcedure] = useState<AiSopTemplate | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [draftError, setDraftError] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const [form] = Form.useForm<{ baseId: string; title: string; content: string; whenToUse?: string }>();
  const writableBases = bases.filter(base => !base.readonly);

  async function prepareDraft(memoryId: number) {
    setBusy(`draft:${memoryId}`);
    setDraftError('');
    try {
      const draft = checked(await prepareSkillDraft(memoryId), t('knowledge.draftFailed'));
      if (!draft) throw new Error(t('knowledge.draftFailed'));
      onDraft(draft);
    } catch (failure) {
      setDraftError(failureMessage(failure, t('knowledge.draftFailed')));
    } finally {
      setBusy('');
    }
  }

  async function remove(kind: 'memory' | 'procedure', id: number) {
    setBusy(`${kind}:${id}`);
    setError('');
    try {
      checked(await (kind === 'memory' ? deleteMemory(id) : deleteSop(id)), t('common.deleteFailed'));
      await (kind === 'memory' ? memories.reload() : procedures.reload());
      message.success(t('common.deleteSuccess'));
    } catch (failure) {
      setError(failureMessage(failure, t('common.deleteFailed')));
    } finally {
      setBusy('');
    }
  }

  function openSummary(item: AiSessionSummary) {
    setSaveError('');
    form.setFieldsValue({ baseId: undefined, title: `${t('knowledge.sessionSummary')} · ${item.sessionId.slice(0, 8)}`,
      whenToUse: item.tags || '', content: item.summary || '' });
    setReviewSummary(item);
  }

  async function saveSummary(values: { baseId: string; title: string; content: string; whenToUse?: string }) {
    if (!writableBases.some(base => base.id === values.baseId)) {
      setSaveError(t('knowledge.selectLibraryTarget'));
      return;
    }
    setSaving(true);
    setSaveError('');
    try {
      checked(await createKnowledgeEntry(values.baseId, { title: values.title.trim(), content: values.content,
        whenToUse: values.whenToUse?.trim() || null, enabled: true, sortOrder: 0 }), t('knowledge.entrySaveFailed'));
      setReviewSummary(null);
      message.success(t('knowledge.savedToLibrary'));
      await onSavedEntry(values.baseId);
    } catch (failure) {
      setSaveError(failureMessage(failure, t('knowledge.entrySaveFailed')));
    } finally {
      setSaving(false);
    }
  }

  function openProcedureDraft(procedure: AiSopTemplate) {
    const steps = legacySteps(procedure.stepsJson);
    const name = procedure.title.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-/, '').slice(0, 64).replace(/-$/, '');
    setReviewProcedure(null);
    onDraft({ name: name || 'reviewed-procedure', description: (procedure.description || procedure.title).slice(0, 1024),
      content: [`# ${procedure.title}`, procedure.description, procedure.triggerPattern, steps].filter(Boolean).join('\n\n'), version: '1' });
  }

  return <>
    {error && <Alert showIcon type="error" title={error} closable onClose={() => setError('')} />}
    <section className="knowledge-section">
      <div className="knowledge-section-header">
        <Typography.Title level={5}>{t('knowledge.sessionSummaries')}</Typography.Title>
        <Button size="small" icon={<ReloadOutlined />} loading={memories.loading} onClick={() => void memories.reload()}>{t('common.refresh')}</Button>
      </div>
      {(memories.error || draftError) && <Alert showIcon type="error" title={memories.error || draftError} />}
      {memories.data?.map(item => <article className="knowledge-workspace-row" key={item.id}>
        <div className="knowledge-workspace-main">
          <Typography.Paragraph ellipsis={{ rows: 2 }}>{item.summary || t('knowledge.sessionSummary')}</Typography.Paragraph>
          <Space wrap size={6}>
            {item.outcome && <Tag>{t(`memory.outcome.${item.outcome}`, item.outcome)}</Tag>}
            <Typography.Text type="secondary">{item.hostsInvolved}</Typography.Text>
            {item.createdAt && <Typography.Text type="secondary">{new Date(item.createdAt).toLocaleString()}</Typography.Text>}
          </Space>
        </div>
        <Space wrap size={6}>
          <Button size="small" icon={<SaveOutlined aria-hidden />} onClick={() => openSummary(item)}>{t('knowledge.saveToLibrary')}</Button>
          {manage && <Button size="small" icon={<EditOutlined aria-hidden />} disabled={!!busy} loading={busy === `draft:${item.id}`}
            onClick={() => void prepareDraft(item.id)}>{t('knowledge.prepareSkillDraft')}</Button>}
          <Popconfirm title={t('memory.confirmDelete')} onConfirm={() => remove('memory', item.id)}>
            <Button size="small" danger icon={<DeleteOutlined />} disabled={!!busy}>{t('common.delete')}</Button>
          </Popconfirm>
        </Space>
      </article>)}
      {!memories.loading && !memories.error && !memories.data?.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noExperience')} />}
    </section>
    <section className="knowledge-section">
      <div className="knowledge-section-header">
        <Typography.Title level={5}>{t('knowledge.learnedProcedures')}</Typography.Title>
        <Button size="small" icon={<ReloadOutlined />} loading={procedures.loading} onClick={() => void procedures.reload()}>{t('common.refresh')}</Button>
      </div>
      {procedures.error && <Alert showIcon type="error" title={procedures.error} />}
      {procedures.data?.map(procedure => <article className="knowledge-workspace-row" key={procedure.id}>
        <div className="knowledge-workspace-main">
          <Space wrap size={6}><Typography.Text strong>{procedure.title}</Typography.Text><Tag color="gold">{t('knowledge.reviewRequired')}</Tag></Space>
          <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }}>{procedure.description}</Typography.Paragraph>
        </div>
        <Space wrap size={6}>
          <Button size="small" icon={<EyeOutlined aria-hidden />} onClick={() => setReviewProcedure(procedure)}>{t('knowledge.reviewProcedure')}</Button>
          <Popconfirm title={t('sop.confirmDelete')} onConfirm={() => remove('procedure', procedure.id)}>
            <Button size="small" danger icon={<DeleteOutlined />} disabled={!!busy}>{t('common.delete')}</Button>
          </Popconfirm>
        </Space>
      </article>)}
      {!procedures.loading && !procedures.error && !procedures.data?.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('knowledge.noProcedures')} />}
    </section>
    <Modal open={!!reviewSummary} title={t('knowledge.reviewSummary')} onCancel={() => !saving && setReviewSummary(null)}
      onOk={() => form.submit()} confirmLoading={saving} okText={t('knowledge.saveToLibrary')}
      okButtonProps={{ disabled: basesLoading || !!basesError || !writableBases.length }} destroyOnHidden>
      {basesError && <Alert showIcon type="error" title={basesError}
        action={<Button size="small" onClick={onReloadBases}>{t('common.retry')}</Button>} />}
      {!basesLoading && !basesError && !writableBases.length && <Alert showIcon type="info" title={t('knowledge.createBaseFirst')}
        action={<Button size="small" onClick={onOpenLibrary}>{t('knowledge.sectionLibrary')}</Button>} />}
      {saveError && <Alert showIcon type="error" title={saveError} />}
      <Form form={form} layout="vertical" disabled={saving} onFinish={values => void saveSummary(values)}>
        <Form.Item name="baseId" label={t('knowledge.libraryTarget')} rules={[{ required: true, message: t('knowledge.selectLibraryTarget') }]}>
          <Select loading={basesLoading} disabled={basesLoading || !!basesError} placeholder={t('knowledge.selectLibraryTarget')}
            options={writableBases.map(base => ({ value: base.id, label: base.name }))} />
        </Form.Item>
        <Form.Item name="title" label={t('knowledge.entryTitle')} rules={[{ required: true, whitespace: true, max: 255 }]}><Input /></Form.Item>
        <Form.Item name="whenToUse" label={t('knowledge.whenToUse')} rules={[{ max: 1000 }]}><Input /></Form.Item>
        <Form.Item name="content" label={t('knowledge.markdown')} rules={[{ required: true, whitespace: true }]}><Input.TextArea rows={8} /></Form.Item>
      </Form>
    </Modal>
    <Modal open={!!reviewProcedure} title={reviewProcedure?.title} onCancel={() => setReviewProcedure(null)} destroyOnHidden
      footer={<Space wrap>
        <Button onClick={() => setReviewProcedure(null)}>{t('common.close')}</Button>
        {manage && reviewProcedure && <Button type="primary" icon={<EditOutlined aria-hidden />} onClick={() => openProcedureDraft(reviewProcedure)}>{t('knowledge.prepareSkillDraft')}</Button>}
      </Space>}>
      {reviewProcedure && <>
        <Alert showIcon type="warning" title={t('knowledge.legacyProcedureHint')} />
        {reviewProcedure.description && <Typography.Paragraph>{reviewProcedure.description}</Typography.Paragraph>}
        {reviewProcedure.triggerPattern && <Typography.Paragraph type="secondary">{reviewProcedure.triggerPattern}</Typography.Paragraph>}
        {reviewProcedure.stepsJson && <pre className="knowledge-review-body">{legacySteps(reviewProcedure.stepsJson)}</pre>}
      </>}
    </Modal>
  </>;
}
