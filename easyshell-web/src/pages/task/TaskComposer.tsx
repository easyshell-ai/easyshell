import { useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import { Alert, Button, Descriptions, Drawer, Form, Input, InputNumber, Modal, Select, Space, Steps, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getScript, getScriptList, getScriptParameters } from '../../api/script';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { createTask, submitTaskForApproval } from '../../api/task';
import type { Agent, ClusterVO, RiskAssessment, Script, ScriptSummary, TagVO, Task, TaskCreateRequest } from '../../types';
import DraftNavigationGuard from '../script/DraftNavigationGuard';

interface Props { scriptId?: string | null; onClose: () => void; onCreated: (taskId?: string) => void }
interface Review { request: TaskCreateRequest; scriptName: string; scriptPreview: string; targets: string[]; dynamic: boolean }
export default function TaskComposer(props: Props) {
  return <ComposerCatalog key={useSessionEpoch()} {...props} />;
}

interface Catalog {
  scripts: ScriptSummary[]; hosts: Agent[]; clusters: ClusterVO[]; tags: TagVO[];
  catalog: 'loading' | 'ready' | 'error';
}

function ComposerCatalog(props: Props) {
  const current = useSessionOwner();
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<Catalog>({ scripts: [], hosts: [], clusters: [], tags: [], catalog: 'loading' });
  useEffect(() => {
    let active = true;
    Promise.all([getScriptList(), getHostList(), getClusterList(), getTagList()]).then(([s, h, c, tags]) => {
      if (!active || !current()) return;
      if ([s, h, c, tags].some(response => response.code !== 200 || !Array.isArray(response.data))) throw new Error('catalog');
      setResult({ scripts: s.data, hosts: h.data, clusters: c.data, tags: tags.data, catalog: 'ready' });
    }).catch(() => {
      if (active && current()) setResult(previous => ({ ...previous, catalog: 'error' }));
    });
    return () => { active = false; };
  }, [attempt, current]);
  const retry = () => {
    setResult(previous => ({ ...previous, catalog: 'loading' }));
    setAttempt(value => value + 1);
  };
  return <TaskDraft key={props.scriptId == null ? 'new' : `script:${props.scriptId}`} {...props} {...result} loadCatalog={retry} />;
}

function TaskDraft({ scriptId, onClose, onCreated, scripts, hosts, clusters, tags, catalog, loadCatalog }:
  Props & Catalog & { loadCatalog: () => void }) {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const [form] = Form.useForm<TaskCreateRequest>();
  const [step, setStep] = useState(0);
  const [dirty, setDirty] = useState(false);
  const [source, setSource] = useState<'saved' | 'manual'>('saved');
  const [targetMode, setTargetMode] = useState<'agent' | 'cluster' | 'tag'>('agent');
  const [content, setContent] = useState('');
  const [saved, setSaved] = useState<{ id: number; revision: number; script: Script | null; keys: string[] }>();
  const [values, setValues] = useState<Record<string, string>>({});
  const [review, setReview] = useState<Review | null>(null);
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [showValues, setShowValues] = useState(false);
  const draftRevision = useRef(0);
  const operation = useRef<symbol | null>(null);
  const dialog = useRef<ReturnType<typeof Modal.confirm> | null>(null);
  const [sourceRetry, setSourceRetry] = useState(0);
  const [selectedId, setSelectedId] = useState(() => scriptId == null ? undefined
    : /^[1-9]\d*$/.test(scriptId) && Number.isSafeInteger(Number(scriptId)) ? Number(scriptId) : -1);
  const watched = Form.useWatch([], form);

  useEffect(() => () => {
    operation.current = null;
    dialog.current?.destroy();
    dialog.current = null;
  }, []);
  useEffect(() => {
    if (source !== 'saved' || !selectedId || !Number.isSafeInteger(selectedId) || selectedId <= 0) return;
    let active = true;
    Promise.all([getScript(selectedId), getScriptParameters(selectedId)]).then(([script, parameters]) => {
      if (!active || !current()) return;
      if (script.code !== 200 || script.data?.id !== selectedId || script.data.isTemplate || !script.data.content?.trim() || parameters.code !== 200 || !Array.isArray(parameters.data) || parameters.data.some(key => typeof key !== 'string')) throw new Error('script');
      setSaved({ id: selectedId, revision: sourceRetry, script: script.data, keys: [...new Set(parameters.data)] });
    }).catch(() => {
      if (active && current()) setSaved({ id: selectedId, revision: sourceRetry, script: null, keys: [] });
    });
    return () => { active = false; };
  }, [selectedId, source, sourceRetry, current]);
  const snapshot = source === 'saved' && saved?.id === selectedId && saved?.revision === sourceRetry ? saved : undefined;
  const selectedScript = snapshot?.script;
  const schema = source === 'manual' ? [...new Set([...content.matchAll(/\{\{\s*(\w+)\s*\}\}/g)].map(match => match[1]))] : snapshot?.keys ?? [];
  const schemaState = source === 'manual' || selectedScript ? 'ready' : snapshot || selectedId === -1 ? 'error' : 'loading';
  const invalidate = () => { ++draftRevision.current; setDirty(true); setReview(null); setShowValues(false); };
  const changeSource = () => { invalidate(); setValues({}); setSourceRetry(value => value + 1); };
  const finish = (leave: () => void) => {
    // Release the router's draft guard before the parent clears a deep link.
    flushSync(() => { setDirty(false); setSending(false); });
    if (current()) leave();
  };
  const close = () => {
    if (!current() || operation.current) return;
    ++draftRevision.current;
    if (!dirty) { onClose(); return; }
    dialog.current = Modal.confirm({ title: t('script.unsavedTitle'), content: t('script.unsavedBody'), okText: t('script.discard'), cancelText: t('common.cancel'), onOk: () => { if (current() && !operation.current) finish(onClose); } });
  };
  const prepareReview = async () => {
    const revision = ++draftRevision.current;
    const fields = await form.validateFields().catch(() => null);
    if (!current() || !fields || revision !== draftRevision.current || catalog !== 'ready' || schemaState !== 'ready') return;
    if (source === 'saved' && (!selectedScript || selectedScript.id !== fields.scriptId)) return;
    if (source === 'manual' && !content.trim()) { setError(t('task.pleaseInputScript')); return; }
    const targets = targetMode === 'agent' ? fields.agentIds : targetMode === 'cluster' ? fields.clusterIds : fields.tagIds;
    if (!targets?.length) { setError(t('task.composer.targetsRequired')); return; }
    if (targetMode === 'agent' && fields.agentIds?.some(id => !hosts.some(host => host.id === id && host.status === 1))) return;
    const request: TaskCreateRequest = { name: fields.name.trim(), timeoutSeconds: fields.timeoutSeconds || 600,
      ...(source === 'saved' ? { scriptId: selectedScript!.id } : { scriptContent: content }),
      ...(targetMode === 'agent' ? { agentIds: [...fields.agentIds!] } : targetMode === 'cluster' ? { clusterIds: [...fields.clusterIds!] } : { tagIds: [...fields.tagIds!] }),
      parameters: Object.fromEntries(schema.map(key => [key, values[key] || ''])),
    };
    const labels = targetMode === 'agent' ? fields.agentIds!.map(id => { const host = hosts.find(item => item.id === id)!; return `${host.hostname} (${host.ip})`; })
      : targetMode === 'cluster' ? fields.clusterIds!.map(id => clusters.find(item => item.id === id)?.name || String(id)) : fields.tagIds!.map(id => tags.find(item => item.id === id)?.name || String(id));
    setReview({ request: structuredClone(request), scriptName: selectedScript?.name || t('task.manualInput'), scriptPreview: selectedScript?.content || content, targets: labels, dynamic: targetMode !== 'agent' });
    setError(null); setStep(3); setShowValues(false);
  };
  const execute = async () => {
    if (!current() || !review || operation.current) return;
    const operationId = Symbol();
    operation.current = operationId;
    const owns = () => current() && operation.current === operationId;
    let confirming = false;
    setSending(true); setError(null);
    const payload = structuredClone(review.request);
    const release = () => { if (owns()) { operation.current = null; setSending(false); } };
    try {
      const response = await createTask(payload);
      if (!owns()) return;
      if (response.code === 200) { finish(() => onCreated((response.data as Task)?.id)); release(); }
      else if (response.code === 449 && response.data) {
        const risk = response.data as RiskAssessment;
        if (risk.overallRisk === 'BANNED') { setError(t('task.risk.notConfirmable')); release(); return; }
        dialog.current = Modal.confirm({ title: t('task.risk.title'), content: <><Tag color="warning">{risk.overallRisk}</Tag><p>{risk.explanation}</p><p>{t('task.risk.confirmHint')}</p></>,
          okText: t('task.risk.submitApproval'), cancelText: t('common.cancel'), onCancel: () => { if (!confirming) release(); },
          onOk: async () => {
            if (!owns() || confirming) return;
            confirming = true;
            try {
              const confirmation = await submitTaskForApproval(payload);
              if (!owns()) return;
              if (confirmation.code !== 200) throw new Error('confirmation');
              finish(onCreated);
            } catch { if (owns()) setError(t('task.risk.approvalFailed')); }
            finally { release(); }
          },
        });
      } else { setError(response.message || t('task.createFailed')); release(); }
    } catch { if (owns()) setError(t('task.createFailed')); release(); }
  };
  const fields = watched || {};
  return <Drawer open width="min(760px, 100vw)" title={t('task.createTask')} onClose={close} closable={!sending} mask={{ closable: !sending }} keyboard={!sending}
    footer={<Space wrap><Button onClick={close} disabled={sending}>{t('common.cancel')}</Button>{step > 0 && <Button disabled={sending} onClick={() => { ++draftRevision.current; setStep(step - 1); setReview(null); }}>{t('task.composer.back')}</Button>}
      {step < 2 ? <Button type="primary" disabled={catalog !== 'ready' || (step === 0 && (schemaState !== 'ready' || source === 'manual' && !content.trim()))} onClick={() => setStep(step + 1)}>{t('task.composer.next')}</Button>
        : step === 2 ? <Button type="primary" disabled={catalog !== 'ready' || schemaState !== 'ready'} onClick={() => void prepareReview()}>{t('task.composer.review')}</Button>
          : <Button type="primary" loading={sending} disabled={!review || sending} onClick={() => void execute()}>{t('task.executeTask')}</Button>}</Space>}>
    <DraftNavigationGuard dirty={dirty || sending} />
    <Steps current={step} size="small" responsive items={['source', 'targets', 'options', 'review'].map(key => ({ title: t(`task.composer.${key}`) }))} style={{ marginBottom: 24 }} />
    {catalog === 'error' && <Alert type="error" title={t('task.composer.catalogFailed')} action={<Button onClick={() => void loadCatalog()}>{t('common.refresh')}</Button>} />}
    {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 16 }} />}
    <Form form={form} layout="vertical" disabled={sending} initialValues={{ timeoutSeconds: 600, scriptId: selectedId }} onValuesChange={changed => {
      if ('scriptId' in changed) { changeSource(); setSelectedId(changed.scriptId); }
      else invalidate();
    }}>
      <div hidden={step !== 0}>
        <Form.Item label={t('task.scriptSource')}><Select aria-label={t('task.scriptSource')} value={source} onChange={value => { changeSource(); setSource(value); }} options={[{ value: 'saved', label: t('task.selectScript') }, { value: 'manual', label: t('task.manualInput') }]} /></Form.Item>
        {source === 'saved' ? <Form.Item name="scriptId" label={t('task.selectScript')}><Select showSearch optionFilterProp="label" options={[...scripts, ...(selectedScript && !scripts.some(item => item.id === selectedScript.id) ? [selectedScript] : [])].map(script => ({ value: script.id, label: `${script.name} (${script.scriptType})` }))} /></Form.Item>
          : <Form.Item label={t('task.scriptContent')} required><Input.TextArea aria-label={t('task.scriptContent')} rows={12} value={content} onChange={event => { invalidate(); setValues({}); setContent(event.target.value); }} style={{ fontFamily: 'monospace' }} /></Form.Item>}
        {source === 'saved' && schemaState === 'error' && <Alert type="error" title={t('task.composer.scriptFailed')} action={<Button onClick={() => setSourceRetry(value => value + 1)}>{t('common.retry')}</Button>} />}
        {selectedScript && <><Typography.Text type="secondary">{selectedScript.name} · v{selectedScript.version} · {selectedScript.scriptType}</Typography.Text><pre className="task-script-preview">{selectedScript.content}</pre></>}
      </div>
      <div hidden={step !== 1}>
        <Form.Item label={t('task.targetMode')}><Select value={targetMode} onChange={value => { invalidate(); setTargetMode(value); form.setFieldsValue({ agentIds: [], clusterIds: [], tagIds: [] }); }} options={[{ value: 'agent', label: t('task.byHost') }, { value: 'cluster', label: t('task.byCluster') }, { value: 'tag', label: t('task.byTag') }]} /></Form.Item>
        {targetMode === 'agent' ? <Form.Item name="agentIds" label={t('task.targetHost')}><Select mode="multiple" showSearch optionFilterProp="label" options={hosts.filter(host => host.status === 1).map(host => ({ value: host.id, label: `${host.hostname} (${host.ip})` }))} /></Form.Item>
          : targetMode === 'cluster' ? <Form.Item name="clusterIds" label={t('task.targetCluster')}><Select mode="multiple" options={clusters.map(cluster => ({ value: cluster.id, label: cluster.name }))} /></Form.Item>
            : <Form.Item name="tagIds" label={t('task.targetTag')}><Select mode="multiple" options={tags.map(tag => ({ value: tag.id, label: tag.name }))} /></Form.Item>}
        {targetMode !== 'agent' && <Alert type="info" title={t('task.composer.dynamicTargets')} />}
      </div>
      <div hidden={step !== 2}>
        <Form.Item name="name" label={t('task.col.name')} rules={[{ required: true, whitespace: true, message: t('task.pleaseInputName') }]}><Input /></Form.Item>
        <Form.Item name="timeoutSeconds" label={t('task.col.timeout')}><InputNumber min={10} max={86400} style={{ width: '100%' }} /></Form.Item>
        <Typography.Title level={5}>{t('task.parameters')}</Typography.Title>
        {!schema.length && <Typography.Paragraph type="secondary">{t('task.composer.noParameters')}</Typography.Paragraph>}
        {schema.map(key => <Form.Item key={key} label={key}>{/pass|secret|token|key|pwd/i.test(key)
          ? <Input.Password aria-label={key} value={values[key] || ''} autoComplete="off" onChange={event => { invalidate(); setValues(previous => ({ ...previous, [key]: event.target.value })); }} />
          : <Input aria-label={key} value={values[key] || ''} autoComplete="off" onChange={event => { invalidate(); setValues(previous => ({ ...previous, [key]: event.target.value })); }} />}</Form.Item>)}
      </div>
    </Form>
    {step === 3 && review && <>
      <Alert type="info" showIcon title={t('task.composer.explicitExecute')} style={{ marginBottom: 16 }} />
      <Descriptions column={1} bordered items={[{ key: 'name', label: t('task.col.name'), children: review.request.name }, { key: 'script', label: t('task.selectScript'), children: review.scriptName }, { key: 'targets', label: t('task.composer.targets'), children: review.targets.join(', ') }, { key: 'timeout', label: t('task.col.timeout'), children: review.request.timeoutSeconds }]} />
      {review.dynamic && <Alert type="warning" title={t('task.composer.dynamicTargets')} style={{ marginTop: 16 }} />}
      <Typography.Title level={5} style={{ marginTop: 24 }}>{t('task.parameters')}</Typography.Title><Button size="small" disabled={sending} onClick={() => setShowValues(value => !value)}>{t(showValues ? 'task.composer.hideValues' : 'task.composer.showValues')}</Button>
      {Object.entries(review.request.parameters || {}).map(([key, value]) => <p style={{ marginTop: 12 }} key={key}>{key}: {showValues ? value : '••••••'}</p>)}
      <Typography.Title level={5} style={{ marginTop: 24 }}>{t('task.scriptContent')}</Typography.Title>
      <pre className="task-script-preview">{review.scriptPreview}</pre>
    </>}
    {step === 1 && !(targetMode === 'agent' ? fields.agentIds : targetMode === 'cluster' ? fields.clusterIds : fields.tagIds)?.length && <Typography.Paragraph type="secondary">{t('task.composer.targetsRequired')}</Typography.Paragraph>}
  </Drawer>;
}
