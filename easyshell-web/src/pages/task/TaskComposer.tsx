import { Fragment, useEffect, useId, useMemo, useRef, useState } from 'react';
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
  const inputId = useId();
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
  const sourceReady = schemaState === 'ready' && (source === 'saved' || !!content.trim());
  const targetField = targetMode === 'agent' ? 'agentIds' : targetMode === 'cluster' ? 'clusterIds' : 'tagIds';
  const targetLabel = t(targetMode === 'agent' ? 'task.targetHost' : targetMode === 'cluster' ? 'task.targetCluster' : 'task.targetTag');
  const { targetOptions, targetNames } = useMemo(() => {
    const targetOptions: { value: string | number; label: string }[] = targetMode === 'agent'
      ? hosts.filter(host => host.status === 1).map(host => ({ value: host.id, label: `${host.hostname} (${host.ip})` }))
      : (targetMode === 'cluster' ? clusters : tags).map(item => ({ value: item.id, label: item.name }));
    return { targetOptions, targetNames: new Map(targetOptions.map(({ value, label }) => [value, label])) };
  }, [targetMode, hosts, clusters, tags]);
  const targetIssue = (fields?: Partial<TaskCreateRequest>) => {
    if (!fields?.[targetField]?.length) return 'task.composer.targetsRequired';
    if (targetMode === 'agent' && fields.agentIds?.some(id => !targetNames.has(id))) return 'task.pleaseSelectOnlineHost';
  };
  const targetError = step === 1 ? targetIssue(watched) : undefined;
  const parameterValue = (key: string) => Object.hasOwn(values, key) ? values[key] : '';
  const invalidate = () => { ++draftRevision.current; setDirty(true); setReview(null); setShowValues(false); };
  const changeSource = () => { invalidate(); setValues({}); setSourceRetry(value => value + 1); };
  const editStep = (next: number) => {
    ++draftRevision.current;
    setError(null);
    setReview(null);
    setStep(next);
  };
  const advance = () => {
    // Form watchers are batched; check the live selection after a last-moment removal.
    if (step === 1 && targetIssue(form.getFieldsValue())) return;
    editStep(step + 1);
  };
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
    if (!current() || revision !== draftRevision.current || catalog !== 'ready') return;
    if (!fields) {
      if (form.getFieldError('name').length) form.focusField('name');
      return;
    }
    if (!sourceReady || (source === 'saved' && selectedScript?.id !== fields.scriptId)) return editStep(0);
    if (targetIssue(fields)) return editStep(1);
    const request: TaskCreateRequest = { name: fields.name.trim(), timeoutSeconds: fields.timeoutSeconds || 600,
      ...(source === 'saved' ? { scriptId: selectedScript!.id } : { scriptContent: content }),
      ...(targetMode === 'agent' ? { agentIds: [...fields.agentIds!] } : targetMode === 'cluster' ? { clusterIds: [...fields.clusterIds!] } : { tagIds: [...fields.tagIds!] }),
      parameters: Object.fromEntries(schema.map(key => [key, parameterValue(key)])),
    };
    const labels = fields[targetField]!.map(id => targetNames.get(id) || String(id));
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
  const parameters = Object.entries(review?.request.parameters ?? {});
  return <Drawer open size="min(760px, 100vw)" title={t('task.createTask')} onClose={close} closable={!sending} mask={{ closable: !sending }} keyboard={!sending}
    footer={<Space wrap><Button onClick={close} disabled={sending}>{t('common.cancel')}</Button>{step > 0 && <Button disabled={sending} onClick={() => editStep(step - 1)}>{t('task.composer.back')}</Button>}
      {step < 2 ? <Button type="primary" disabled={catalog !== 'ready' || !sourceReady || !!targetError} onClick={advance}>{t('task.composer.next')}</Button>
        : step === 2 ? <Button type="primary" disabled={catalog !== 'ready' || schemaState !== 'ready'} onClick={() => void prepareReview()}>{t('task.composer.review')}</Button>
          : <Button type="primary" loading={sending} disabled={!review || sending} onClick={() => void execute()}>{t('task.executeTask')}</Button>}</Space>}>
    <DraftNavigationGuard dirty={dirty || sending} />
    <Steps current={step} size="small" responsive items={['source', 'targets', 'options', 'review'].map(key => ({ title: t(`task.composer.${key}`) }))} style={{ marginBottom: 24 }} />
    {catalog === 'error' && <Alert type="error" title={t('task.composer.catalogFailed')} action={<Button onClick={() => void loadCatalog()}>{t('common.refresh')}</Button>} />}
    <Form form={form} layout="vertical" disabled={sending} initialValues={{ timeoutSeconds: 600, scriptId: selectedId }} onValuesChange={changed => {
      if ('scriptId' in changed) { changeSource(); setSelectedId(changed.scriptId); }
      else invalidate();
    }}>
      <div hidden={step !== 0}>
        <Form.Item label={t('task.scriptSource')} htmlFor={`${inputId}-source`}>
          <Select id={`${inputId}-source`} aria-label={t('task.scriptSource')} value={source} onChange={value => { changeSource(); setSource(value); }}
            options={[{ value: 'saved', label: t('task.selectScript') }, { value: 'manual', label: t('task.manualInput') }]} />
        </Form.Item>
        {source === 'saved' ? <Form.Item name="scriptId" label={t('task.selectScript')} required>
          <Select placeholder={t('task.pleaseSelectScript')} showSearch={{ optionFilterProp: 'label' }}
            options={[...scripts, ...(selectedScript && !scripts.some(item => item.id === selectedScript.id) ? [selectedScript] : [])]
              .map(script => ({ value: script.id, label: `${script.name} (${script.scriptType})` }))} />
        </Form.Item> : <Form.Item label={t('task.scriptContent')} htmlFor={`${inputId}-content`} required>
          <Input.TextArea id={`${inputId}-content`} aria-required aria-label={t('task.scriptContent')} placeholder={t('task.pleaseInputScript')} rows={12}
            value={content} onChange={event => { invalidate(); setValues({}); setContent(event.target.value); }} style={{ fontFamily: 'monospace' }} />
        </Form.Item>}
        {source === 'saved' && schemaState === 'error' && <Alert type="error" title={t('task.composer.scriptFailed')} action={<Button onClick={() => setSourceRetry(value => value + 1)}>{t('common.retry')}</Button>} />}
        {selectedScript && <><Typography.Text type="secondary">{selectedScript.name} · v{selectedScript.version} · {selectedScript.scriptType}</Typography.Text><pre className="task-script-preview">{selectedScript.content}</pre></>}
      </div>
      <div hidden={step !== 1}>
        <Form.Item label={t('task.targetMode')} htmlFor={`${inputId}-mode`}>
          <Select id={`${inputId}-mode`} aria-label={t('task.targetMode')} value={targetMode} onChange={value => {
            invalidate();
            setTargetMode(value);
            form.setFieldsValue({ agentIds: [], clusterIds: [], tagIds: [] });
          }} options={[{ value: 'agent', label: t('task.byHost') }, { value: 'cluster', label: t('task.byCluster') }, { value: 'tag', label: t('task.byTag') }]} />
        </Form.Item>
        <Form.Item key={targetField} name={targetField} label={targetLabel} required extra={targetError && t(targetError)}>
          <Select mode="multiple" showSearch={{ optionFilterProp: 'label' }} options={targetOptions} />
        </Form.Item>
        {targetMode !== 'agent' && <Alert type="info" title={t('task.composer.dynamicTargets')} />}
      </div>
      <div hidden={step !== 2}>
        <Form.Item name="name" label={t('task.col.name')} rules={[{ required: true, whitespace: true, message: t('task.pleaseInputName') }]}><Input /></Form.Item>
        <Form.Item name="timeoutSeconds" label={t('task.col.timeout')}><InputNumber min={10} max={86400} style={{ width: '100%' }} /></Form.Item>
        <Typography.Title level={5}>{t('task.parameters')}</Typography.Title>
        {!schema.length && <Typography.Paragraph type="secondary">{t('task.composer.noParameters')}</Typography.Paragraph>}
        {schema.map((key, index) => {
          const id = `${inputId}-parameter-${index}`;
          return <Form.Item key={key} label={key} htmlFor={id}>
            <Input.Password id={id} aria-label={key} value={parameterValue(key)} autoComplete="new-password" onChange={event => {
              invalidate();
              setValues(previous => ({ ...previous, [key]: event.target.value }));
            }} />
          </Form.Item>;
        })}
      </div>
    </Form>
    {step === 3 && review && <div className="task-composer-review">
      {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 16 }} />}
      <Alert type="info" showIcon title={t('task.composer.explicitExecute')} style={{ marginBottom: 16 }} />
      <Descriptions column={1} bordered items={[{ key: 'name', label: t('task.col.name'), children: review.request.name }, { key: 'script', label: t('task.selectScript'), children: review.scriptName }, { key: 'targets', label: t('task.composer.targets'), children: review.targets.join(', ') }, { key: 'timeout', label: t('task.col.timeout'), children: review.request.timeoutSeconds }]} />
      {review.dynamic && <Alert type="warning" title={t('task.composer.dynamicTargets')} style={{ marginTop: 16 }} />}
      <Typography.Title level={5} style={{ marginTop: 24 }}>{t('task.parameters')}</Typography.Title>
      {parameters.some(([, value]) => value.length > 0) && <Button size="small" disabled={sending} aria-expanded={showValues} aria-controls={`${inputId}-parameters`} onClick={() => setShowValues(value => !value)}>{t(showValues ? 'task.composer.hideValues' : 'task.composer.showValues')}</Button>}
      {parameters.length ? <dl id={`${inputId}-parameters`} className="task-review-parameters">
        {parameters.map(([key, value]) => <Fragment key={key}>
          <dt>{key}:</dt>
          <dd>{!value ? '—' : showValues ? value : '••••••'}</dd>
        </Fragment>)}
      </dl> : <Typography.Paragraph type="secondary">{t('task.composer.noParameters')}</Typography.Paragraph>}
      <Typography.Title level={5} style={{ marginTop: 24 }}>{t('task.scriptContent')}</Typography.Title>
      <pre className="task-script-preview">{review.scriptPreview}</pre>
    </div>}
  </Drawer>;
}
