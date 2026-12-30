import { useCallback, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { DeleteOutlined, EditOutlined, LockOutlined, PlayCircleOutlined, PlusOutlined, ReloadOutlined, UnlockOutlined } from '@ant-design/icons';
import { businessErrorCode, operationError } from '../../i18n/visibleError';
import { Link, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import {
  deleteOpsRule, listOpsCollectors, listOpsRules, rollbackOpsRule, runOpsRule, saveOpsRule, setOpsRuleLocked,
  type OpsPlan, type OpsRule, type OpsRuleInput,
} from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import HelpTip from '../../components/common/HelpTip';
import { useDraftClose } from '../../components/form/useDraftClose';
import { chatSessionPath, monitorProbePath, opsPlanRulePath, selectPlanRule, MONITOR_RULES_PATH } from '../../router/paths';
import type { ApiResponse } from '../../types';
import { opsCollectorUnit, opsComparator, opsComparators } from './opsPresentation';
import OpsFormField from './OpsFormField';
import { useOpsDraft } from './ai-opsDraft';
import OpsTriggerTable, { InstanceAlert, Sample } from './OpsTriggerTable';
import OpsSourceEditor from './OpsSourceEditor';
import { planTriggerRows, type HostTemplate, type PlanBinding, type PlanSources, type PlanTrigger } from './planTriggers';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './ai-ops.css';

const defaultRule: OpsRuleInput = {
  name: '', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 70, intervalSeconds: 60, timeoutSeconds: 10, enabled: true,
};
const CUSTOM_SHELL = 'CUSTOM_SHELL';

function RuleEditor({ rule, rules, draft, hostOptions, save, close, saving, unconfirmed, readRules, continueEditing }: {
  rule: OpsRule | null; rules: OpsRule[]; save: (values: OpsRuleInput) => void;
  draft?: OpsRuleInput; hostOptions: { value: string; label: string }[];
  close: () => void; saving: boolean; unconfirmed?: OpsRuleInput;
  readRules: () => Promise<ApiResponse<OpsRule[]>>; continueEditing: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<OpsRuleInput>();
  const [initial] = useState(() => rule ? { ...rule, reason: undefined, metricUnit: rule.unit } : draft ?? defaultRule);
  const draftState = useOpsDraft(form, initial);
  const catalog = useOpsResource(listOpsCollectors);
  const collector = Form.useWatch('collector', form) ?? rule?.collector ?? defaultRule.collector;
  const agentId = Form.useWatch('agentId', form) ?? rule?.agentId;
  const collectors = catalog.data ?? (rule ? [{ id: rule.collector, unit: rule.unit ?? opsCollectorUnit(rule.collector) }] : []);
  const current = collectors.find(item => item.id === collector);
  const custom = collector === CUSTOM_SHELL;
  const metricUnit = Form.useWatch('metricUnit', form);
  const advanced = useRef<HTMLDetailsElement>(null);
  const [checkingSave, setCheckingSave] = useState(false);
  const busy = saving || checkingSave;
  const requestClose = useDraftClose(true, draftState.dirty, busy, close);
  const [matches, setMatches] = useState<OpsRule[]>();
  const [checkError, setCheckError] = useState(false);
  const roots = rules.filter(item => item.id !== rule?.id && !item.deleted && item.relatedRuleId == null
    && item.collector !== CUSTOM_SHELL
    && (item.agentId == null || item.agentId === agentId));
  const checkSave = async () => {
    if (!unconfirmed || checkingSave) return;
    setCheckingSave(true);
    setCheckError(false);
    setMatches(undefined);
    try {
      const response = await readRules();
      if (response.code !== 200 || !response.data) throw new Error();
      setMatches(response.data.filter(saved => !saved.deleted && (!rule || rule.id === saved.id)
        && saved.name === unconfirmed.name && saved.collector === unconfirmed.collector
        && saved.comparator === unconfirmed.comparator && saved.threshold === unconfirmed.threshold));
    } catch {
      setCheckError(true);
    } finally {
      setCheckingSave(false);
    }
  };
  return <Modal open className="ops-editor" title={t(rule ? 'aiOps.editRule' : 'aiOps.newRule')} onCancel={requestClose} onOk={() => form.submit()}
    width="min(560px, calc(100vw - 24px))" okText={t('common.save')} cancelText={t('common.cancel')} confirmLoading={saving}
    closable={!busy} keyboard={!busy} mask={{ closable: !busy }}
    okButtonProps={{ disabled: !current || !!unconfirmed }} cancelButtonProps={{ disabled: busy }}
    footer={buttons => <>
      {unconfirmed && <Alert className="ops-form-error" type="warning" showIcon title={t('aiOps.saveOutcomeUnknown')}
        action={<Button size="small" loading={checkingSave} onClick={() => void checkSave()}>{t('aiOps.checkSave')}</Button>}
        description={checkError ? t('aiOps.rulesUnavailable') : matches && (matches.length
          ? <ul>{matches.map(item => <li key={item.id}>{item.name} · {t('aiOps.version', { version: item.version })}</li>)}</ul>
          : <>{t('aiOps.saveNotFound')}{' '}<Button type="link" onClick={() => {
            setMatches(undefined);
            continueEditing();
          }}>{t('common.edit')}</Button></>)} />}
      {buttons}
    </>}>
    <Form form={form} className="ops-form" layout="vertical" disabled={saving || !!unconfirmed}
      initialValues={initial}
      onValuesChange={(changed: Partial<OpsRuleInput>) => {
        if ('agentId' in changed) form.setFieldValue('relatedRuleId', undefined);
        if (changed.collector === CUSTOM_SHELL || 'scriptContent' in changed || 'metricUnit' in changed) form.setFieldValue('enabled', false);
        draftState.refresh();
      }}
      onFinishFailed={({ errorFields }) => {
        const [first] = errorFields;
        if (!first) return;
        if (advanced.current && errorFields.some(({ name }) => advanced.current?.contains(document.getElementById(name.join('_'))))) {
          advanced.current.open = true;
        }
        requestAnimationFrame(() => form.scrollToField(first.name, { focus: true }));
      }}
      onFinish={values => {
        if (!current || unconfirmed) return;
        const metric = t(`aiOps.collectors.${values.collector}`, { defaultValue: values.collector });
        const name = values.name?.trim() || `${metric} ${opsComparator(values.comparator)} ${values.threshold}`;
        save({ ...values, name, agentId: rule?.agentId ?? values.agentId, relatedRuleId: custom ? 0 : values.relatedRuleId ?? 0,
          scriptContent: custom ? values.scriptContent : undefined, metricUnit: custom ? values.metricUnit : undefined });
      }}>
      {catalog.error && <Alert showIcon type="warning" title={t('aiOps.planView.catalogUnavailable')}
        action={<Button size="small" onClick={catalog.reload}>{t('common.retry')}</Button>} />}
      {!rule && (!!hostOptions.length || !!draft?.agentId) && <Form.Item name="agentId" label={t('aiOps.executionHost')}>
        <Select allowClear placeholder={t('aiOps.allHosts')} options={hostOptions} />
      </Form.Item>}
      <Form.Item name="collector" label={t('aiOps.collector')} rules={[{ required: true }]}>
        <Select loading={catalog.loading} options={collectors.map(item => ({
          value: item.id, label: t(`aiOps.collectors.${item.id}`, { defaultValue: item.id }),
        }))} />
      </Form.Item>
      {custom && <OpsFormField name="scriptContent" label={t('task.scriptContent')}
          hint={t('aiOps.planView.customShellHint')}
          rules={[{ required: true, whitespace: true }]}>
          <Input.TextArea className="es-form-code" spellCheck={false} autoCapitalize="off" autoCorrect="off"
            autoSize={{ minRows: 4, maxRows: 12 }} maxLength={16384} placeholder={"awk 'NR == 1 { print $1 / 3600 }' /proc/uptime"} />
        </OpsFormField>}
      <div className="ops-fields">
        <Form.Item name="comparator" label={t('monitor.alertComparator')} rules={[{ required: true }]}>
          <Select options={Object.entries(opsComparators).map(([value, label]) => ({ value, label }))} />
        </Form.Item>
        <Form.Item name="threshold" label={t('monitor.alertThreshold')} rules={[{ required: true, type: 'number' }]}>
          <InputNumber suffix={opsCollectorUnit(collector, custom ? metricUnit ?? '' : current?.unit)} />
        </Form.Item>
        <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 5, max: 86400 }]}>
          <InputNumber min={5} max={86400} suffix={t('common.seconds')} />
        </Form.Item>
      </div>
      <Form.Item className="ops-switch-field" name="enabled" label={t('monitor.enabled')} valuePropName="checked">
        <Switch />
      </Form.Item>
      <details ref={advanced} className="ops-raw ops-advanced">
        <summary>{t('settingsDialog.advanced')}</summary>
        <Form.Item name="name" label={t('monitor.name')} rules={rule ? [{ required: true, whitespace: true }] : []}>
          <Input maxLength={128} />
        </Form.Item>
        {custom && <Form.Item name="metricUnit" label={t('monitor.metricUnit')}>
          <Input maxLength={32} />
        </Form.Item>}
        <Form.Item name="timeoutSeconds" label={t('monitor.timeout')} rules={[{ required: true, type: 'integer', min: 1, max: 120 }]}>
          <InputNumber min={1} max={120} suffix={t('common.seconds')} />
        </Form.Item>
        {!custom && <OpsFormField name="relatedRuleId" label={t('aiOps.relatedRule')}
          hint={t('aiOps.planView.relatedRuleHint')}>
          <Select aria-label={t('aiOps.relatedRule')} allowClear options={roots.map(item => ({ value: item.id, label: item.name }))} />
        </OpsFormField>}
        {rule && <Form.Item name="reason" label={t('aiOps.changeReason')}><Input.TextArea rows={2} maxLength={512} /></Form.Item>}
      </details>
    </Form>
  </Modal>;
}

export default function OpsRules({ planId, plan, plansPage = 1, planEnabled = true, planStale, hostNames, hostIds,
  resource, sources, rows, networkAction, clusterNames }: {
  planId: number; plansPage?: number; planEnabled?: boolean; planStale?: boolean;
  hostNames?: ReadonlyMap<string, string>;
  hostIds?: string[];
  clusterNames?: ReadonlyMap<string, string>;
  plan?: OpsPlan; sources?: PlanSources; rows?: PlanTrigger[]; networkAction?: ReactNode;
  resource?: ReturnType<typeof useOpsResource<OpsRule[]>>;
}) {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const load = useCallback(() => listOpsRules(planId), [planId]);
  const standalone = useOpsResource(load, undefined, !resource);
  const rules = resource ?? standalone;
  const { data: definitions, stale: readFailed } = rules;
  const hasHosts = !plan || plan.targetType != null;
  const stale = !!planStale || hasHosts && readFailed || !!sources?.stale;
  const refresh = () => {
    if (hasHosts) rules.reload();
    sources?.reload();
  };
  const [editor, setEditor] = useState<{ rule: OpsRule | null; draft?: OpsRuleInput }>();
  const [source, setSource] = useState<{ binding?: PlanBinding; submitted?: OpsRuleInput }>();
  const [unconfirmed, setUnconfirmed] = useState<OpsRuleInput>();
  const [busy, setBusy] = useState(false);
  const mutationInFlight = useRef(false);
  const [trial, setTrial] = useState<{ id: number; hosts: string[] }>();
  const [trialHost, setTrialHost] = useState<string>();
  const [version, setVersion] = useState<{ ruleId: number; version: number }>();
  const [rollbackReason, setRollbackReason] = useState('');
  const hostLabel = (id: string) => hostNames ? hostNames.get(id) ?? t('aiOps.referenceUnavailable') : id;
  const hostReference = (id: string) => hostNames?.has(id)
    ? <Link to={`/host/${encodeURIComponent(id)}`}>{hostLabel(id)}</Link> : hostLabel(id);

  const mutate = async <T,>(action: () => Promise<ApiResponse<T>>, failureKey: string,
    success?: (result: T) => void, onUnknown: () => void = () => { message.error(t(failureKey)); },
    submitted?: OpsRuleInput) => {
    if (mutationInFlight.current) return;
    mutationInFlight.current = true;
    setBusy(true);
    try {
      const response = await action();
      if (!response || response.code === 408 || response.code >= 500 || !Number.isFinite(response.code)) {
        onUnknown();
        return;
      }
      if (response.code !== 200) {
        if (submitted && businessErrorCode(response) === 'MONITOR_SOURCE_REUSABLE') {
          setEditor({ rule: null, draft: { ...submitted, relatedRuleId: submitted.relatedRuleId || undefined } });
          setSource({ submitted });
          return;
        }
        message.error(operationError(t, response, failureKey));
        return;
      }
      success?.(response.data);
      refresh();
    } catch {
      onUnknown();
    } finally {
      mutationInFlight.current = false;
      setBusy(false);
    }
  };

  const hostDetail = ({ definition: rule, instances, active, wakeAllowed }: HostTemplate) => {
    const activeCount = stale ? undefined : active;
    const storedActiveCount = rule.instances.filter(instance => instance.status === 'ACTIVE').length;
    // A standalone definition only has an aggregate count; never guess which hosts were active.
    const activeInstanceLabel = activeCount === 0 ? 'aiOps.status.INACTIVE'
      : activeCount === storedActiveCount ? 'aiOps.status.ACTIVE' : 'aiOps.monitoringUnconfirmed';
    const trialStatus = readFailed && rule.collectorTrial ? 'UNKNOWN' : rule.collectorTrial?.status;
    const trialInProgress = trialStatus === 'PENDING' || trialStatus === 'RUNNING';
    const trialHosts = [...new Set(rule.instances.filter(instance => instance.status !== 'RETIRED').map(instance => instance.agentId))];
    const trialUnavailable = stale || !planEnabled || !trialHosts.length;
    const relatedRule = definitions?.find(item => item.id === rule.relatedRuleId);
    const historyHelp = rule.changes.some(change => change.action === 'CREATE' && change.definition?.enabled === false)
      && rule.changes.some(change => change.action === 'ENABLE');
    return <div className="ops-stack ops-rule-detail">
          <div className="ops-work-toolbar">
            <div className="ops-rule-properties">
              <strong>{t(rule.instances.length ? 'aiOps.instances' : 'monitorRules.rules')}</strong>
              <span>{t('aiOps.version', { version: rule.version })}</span>
              {rule.agentId && !rule.instances.length && <span>{t('aiOps.executionHost')}: {hostReference(rule.agentId)}</span>}
            </div>
            {!rule.deleted && <div className="ops-detail-actions">
              <Button icon={<EditOutlined aria-hidden />} disabled={busy || stale} onClick={() => { setUnconfirmed(undefined); setEditor({ rule }); }}>
                {t('common.edit')}
              </Button>
              <Button icon={rule.locked ? <UnlockOutlined aria-hidden /> : <LockOutlined aria-hidden />} disabled={busy || stale} onClick={() => void mutate(() =>
                setOpsRuleLocked(planId, rule.id, !rule.locked), 'aiOps.ruleSaveFailed')}>
                {t(rule.locked ? 'aiOps.unlockRule' : 'aiOps.lockRule')}
              </Button>
              <Button icon={<PlayCircleOutlined aria-hidden />} disabled={busy || readFailed || trialUnavailable || trialInProgress || rule.approvalStatus === 'pending'}
                onClick={() => {
                  setTrial({ id: rule.id, hosts: trialHosts });
                  setTrialHost(trialHosts.length === 1 ? trialHosts[0] : undefined);
                }}>{t('aiOps.trialRun')}</Button>
              {!readFailed && trialUnavailable && <HelpTip interactive title={t('aiOps.trialUnavailable')}
                ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.trialRun') })} />}
              <Popconfirm title={t('aiOps.deleteRule')} description={maskChatSecrets(rule.name)}
                okText={t('common.delete')} okButtonProps={{ danger: true }} cancelText={t('common.cancel')}
                onConfirm={() => mutate(() => deleteOpsRule(planId, rule.id), 'common.deleteFailed')}>
                <Button icon={<DeleteOutlined aria-hidden />} disabled={busy || stale} danger>{t('common.delete')}</Button>
              </Popconfirm>
            </div>}
          </div>
          {rule.relatedRuleId != null && <Typography.Text type="secondary">
            {t('aiOps.relatedRule')}: {relatedRule
              ? <Link to={opsPlanRulePath(planId, relatedRule.id, plansPage)}>{maskChatSecrets(relatedRule.name)}</Link>
              : t('aiOps.referenceUnavailable')}
          </Typography.Text>}
          {rule.scriptContent && <details className="ops-raw">
            <summary>{t('task.scriptContent')}</summary>
            <pre>{maskChatSecrets(rule.scriptContent)}</pre>
          </details>}
          {!rule.deleted && !stale && rule.approvalStatus && (rule.enabled || rule.approvalStatus === 'pending') && <div className="ops-rule-properties">
            {rule.enabled && t(`approval.filter.${rule.approvalStatus}`)}
            {rule.approvalStatus === 'pending' && <Link to="/approvals">{t('approval.title')}</Link>}
          </div>}
          {rule.collectorTrial?.errorCode && <details className="ops-raw">
            <summary>{t('aiOps.planView.diagnostics')}</summary><pre>{maskChatSecrets(rule.collectorTrial.errorCode)}</pre>
          </details>}
          {!readFailed && !!rule.instances.length && <ul className="ops-rule-instances" aria-label={t('aiOps.instances')}>
            {rule.instances.map(instance => {
              const binding = instances.get(instance.probeId);
              const status = instance.status !== 'ACTIVE' ? `aiOps.status.${instance.status}`
                : stale || sources ? 'aiOps.monitoringUnconfirmed' : activeInstanceLabel;
              const eligible = wakeAllowed == null ? undefined
                : wakeAllowed && instance.status === 'ACTIVE' && binding?.sub.eligible;
              const name = binding ? maskChatSecrets(binding.row.probe.name) : hostLabel(instance.agentId);
              const state = <span className="ops-plan-state" data-tone={status === 'aiOps.status.ACTIVE' ? 'active'
                : status === 'aiOps.monitoringUnconfirmed' ? 'unknown' : undefined}>
                {t(status, { defaultValue: instance.status })}
              </span>;
              return <li key={instance.probeId} data-focused-instance={params.get('probeId') === String(instance.probeId)}>
                <div className="ops-rule-properties">
                  {instance.status === 'RETIRED' || sources && !binding ? <span>{name}</span>
                    : <Link className="ops-plan-resource-link" to={monitorProbePath(instance.probeId, planId, plansPage, 'rules', rule.id)}>
                      {binding && rule.instances.length === 1 && name === rule.name ? t('aiOps.openTriggerProbe') : name}
                    </Link>}
                  {binding && <span>{t('aiOps.executionHost')}: {hostReference(instance.agentId)}</span>}
                  {!stale && binding && rule.instances.length > 1 && <InstanceAlert binding={binding} />}
                  {!binding && state}
                  {sources && !binding && instance.status !== 'RETIRED' && !sources.loading && <span>{t('aiOps.referenceUnavailable')}</span>}
                </div>
                {binding && <Sample binding={binding} stale={stale} active={eligible} />}
              </li>;
            })}
          </ul>}
          {!!rule.changes.length && <details className="ops-raw">
             <summary>{t('aiOps.history')} · {rule.changes.length}</summary>
             {historyHelp && <p className="ops-plan-muted">{t('aiOps.planView.ruleHistoryHelp')}</p>}
             <ol className="ops-rule-history">{[...rule.changes].sort((a, b) => a.version - b.version).map(change => <li key={change.version}>
              <Space wrap size={6}>
                <Tag>{t('aiOps.version', { version: change.version })}</Tag>
                <Typography.Text>{t(`aiOps.ruleAction.${change.action}`, { defaultValue: change.action })}</Typography.Text>
                {change.actorId != null && <Typography.Text type="secondary">{t('aiOps.changeActor', { id: change.actorId })}</Typography.Text>}
                {change.changedAt && <Typography.Text type="secondary">{dayjs(change.changedAt).format('YYYY-MM-DD HH:mm')}</Typography.Text>}
                {change.sourceSessionId && <Link to={chatSessionPath(change.sourceSessionId)}>{t('aiOps.sourceSession')}</Link>}
                {change.version < rule.version && change.action !== 'DELETE' && <Button size="small" type="link" disabled={busy || stale}
                  onClick={() => { setVersion({ ruleId: rule.id, version: change.version }); setRollbackReason(''); }}>
                  {t('aiOps.rollbackRule')}
                </Button>}
              </Space>
              {change.definition && <div><Typography.Text type="secondary">
                 {t(`aiOps.collectors.${change.definition.collector}`, { defaultValue: change.definition.collector })}
                   {' · '}{opsComparator(change.definition.comparator)} {change.definition.threshold} {opsCollectorUnit(change.definition.collector, change.unit)}
                   {' · '}{t('aiOps.planView.frequency', { seconds: change.definition.intervalSeconds })}
                   {typeof change.definition.enabled === 'boolean' && ` · ${t(change.definition.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff')}`}
              </Typography.Text></div>}
               {change.reason && <Typography.Paragraph>{maskChatSecrets(change.reason)}</Typography.Paragraph>}
             </li>)}</ol>
          </details>}
        </div>;
  };

  return <div className="ops-stack ops-rule-panel">
    <div className="ops-work-toolbar">
      <h4>{t('aiOps.planView.wakeRules')}
        <HelpTip interactive title={t('aiOps.planView.wakeHint')} ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.planView.wakeRules') })} />
      </h4>
      <div className="ops-toolbar-actions">
        <Button type="text" icon={<ReloadOutlined aria-hidden />} aria-label={t('common.refresh')} title={t('common.refresh')} onClick={refresh} />
        {networkAction}
        {hasHosts && <Button disabled={stale} onClick={() => { setUnconfirmed(undefined); setEditor({ rule: null }); }}>{t('aiOps.newRule')}</Button>}
        {plan && <Button icon={<PlusOutlined aria-hidden />} disabled={stale} onClick={() => setSource({})}>{t('planRules.add')}</Button>}
      </div>
    </div>
    {(hasHosts && readFailed || sources?.stale) && <Alert type="error" showIcon title={t('aiOps.rulesUnavailable')}
      action={<Button onClick={refresh}>{t('common.retry')}</Button>} />}
    {sources?.overflow && <Link to={`${MONITOR_RULES_PATH}&planId=${planId}&plansPage=${plansPage}`}>{t('planRules.overflow')}</Link>}
    <OpsTriggerTable planId={planId} plan={plan} plansPage={plansPage} rows={rows ?? planTriggerRows(definitions ?? [], planEnabled)}
      hostDetail={hostDetail} hostReference={hostReference} hostLabel={hostLabel}
      loading={hasHosts && rules.loading || !!sources?.loading} stale={stale} busy={busy}
      reload={sources?.reload ?? refresh} reloadHost={refresh} clusterNames={clusterNames} edit={binding => setSource({ binding })} />
    {source && <OpsSourceEditor planId={planId} plan={plan} hostNames={hostNames} hostIds={hostIds} clusterNames={clusterNames}
      binding={source.binding} submitted={source.submitted} close={() => setSource(undefined)}
      saved={focus => {
        setSource(undefined);
        setEditor(undefined);
        setParams(selectPlanRule(params, focus), { replace: true });
        sources?.reload();
      }} />}
    {editor && !source && <RuleEditor rule={editor.rule} draft={editor.draft} rules={definitions ?? []}
      hostOptions={[...new Set(hostIds)].filter(id => hostNames?.has(id)).map(value => ({ value, label: hostLabel(value) }))}
      saving={busy} unconfirmed={unconfirmed}
      readRules={load} continueEditing={() => setUnconfirmed(undefined)}
      close={() => {
        if (busy) return;
        if (unconfirmed) refresh();
        setEditor(undefined);
      }}
      save={values => {
        void mutate(() => saveOpsRule(planId, values, editor.rule?.id), 'aiOps.ruleSaveFailed', result => {
          if (result) setEditor(undefined);
          else setUnconfirmed(values);
        }, () => setUnconfirmed(values), editor.rule ? undefined : values);
      }} />}
    {trial && <Modal open className="ops-editor" title={t('aiOps.trialRun')} onCancel={() => { if (!busy) setTrial(undefined); }}
      okText={t('aiOps.trialRun')} cancelText={t('common.cancel')}
       confirmLoading={busy} okButtonProps={{ disabled: stale || !planEnabled || !trialHost }} onOk={() => {
         if (!stale && planEnabled && trialHost) void mutate(() => runOpsRule(planId, trial.id, trialHost), 'monitor.runFailed', result => {
          message.success(result?.status ? t(`aiOps.status.${result.status}`, { defaultValue: t('aiOps.runAccepted') }) : t('aiOps.runAccepted'));
          setTrial(undefined);
        });
      }}>
        {readFailed ? <Alert showIcon type="warning" title={t('aiOps.monitoringUnconfirmed')} /> : trial.hosts.length === 1
          ? <Typography.Text>{t('monitor.agent')}: {hostLabel(trial.hosts[0])}</Typography.Text> :
          <Select aria-label={t('aiOps.hosts')} style={{ width: '100%' }} value={trialHost} onChange={setTrialHost}
           options={trial.hosts.map(hostId => ({ value: hostId, label: hostLabel(hostId) }))} />}
    </Modal>}
    {version && <Modal open className="ops-editor" title={`${t('aiOps.rollbackRule')} · ${t('aiOps.version', { version: version.version })}`}
      confirmLoading={busy} okText={t('aiOps.rollbackRule')} cancelText={t('common.cancel')}
      onCancel={() => { if (!busy) setVersion(undefined); }}
      onOk={() => void mutate(() => rollbackOpsRule(planId, version.ruleId, version.version, rollbackReason.trim()),
        'aiOps.ruleSaveFailed', () => setVersion(undefined))}>
      <Input.TextArea aria-label={t('aiOps.changeReason')} placeholder={t('aiOps.changeReason')} rows={2} maxLength={512}
        value={rollbackReason} onChange={event => setRollbackReason(event.target.value)} />
    </Modal>}
  </div>;
}
