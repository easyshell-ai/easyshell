import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Collapse, Empty, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Spin, Switch, Tag, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import {
  deleteOpsRule, listOpsCollectors, listOpsRules, rollbackOpsRule, runOpsRule, saveOpsRule, setOpsRuleLocked, type OpsRule, type OpsRuleInput,
} from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import HelpTip from '../../components/common/HelpTip';
import { chatSessionPath, monitorProbePath, opsPlanRulePath } from '../../router/paths';
import type { ApiResponse } from '../../types';
import { opsCollectorUnit, opsComparator, opsComparators } from './opsPresentation';
import OpsFormField from './OpsFormField';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './ai-ops.css';

const defaultRule: OpsRuleInput = {
  name: '', collector: 'DISK_ROOT_PERCENT', comparator: 'GT', threshold: 70, intervalSeconds: 60, timeoutSeconds: 10, enabled: true,
};
const CUSTOM_SHELL = 'CUSTOM_SHELL';

function RuleEditor({ rule, rules, save, close, saving, unconfirmed, readRules, continueEditing }: {
  rule: OpsRule | null; rules: OpsRule[]; save: (values: OpsRuleInput) => void;
  close: () => void; saving: boolean; unconfirmed?: OpsRuleInput;
  readRules: () => Promise<ApiResponse<OpsRule[]>>; continueEditing: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<OpsRuleInput>();
  const catalog = useOpsResource(listOpsCollectors);
  const collector = Form.useWatch('collector', form) ?? rule?.collector ?? defaultRule.collector;
  const collectors = catalog.data ?? (rule ? [{ id: rule.collector, unit: rule.unit ?? opsCollectorUnit(rule.collector) }] : []);
  const current = collectors.find(item => item.id === collector);
  const custom = collector === CUSTOM_SHELL;
  const metricUnit = Form.useWatch('metricUnit', form);
  const advanced = useRef<HTMLDetailsElement>(null);
  const [checkingSave, setCheckingSave] = useState(false);
  const [matches, setMatches] = useState<OpsRule[]>();
  const [checkError, setCheckError] = useState(false);
  const roots = rules.filter(item => item.id !== rule?.id && !item.deleted && item.relatedRuleId == null
    && item.collector !== CUSTOM_SHELL
    && (item.agentId == null || item.agentId === rule?.agentId));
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
  return <Modal open className="ops-editor" title={t(rule ? 'aiOps.editRule' : 'aiOps.newRule')} onCancel={close} onOk={() => form.submit()}
    width="min(560px, calc(100vw - 24px))" okText={t('common.save')} confirmLoading={saving}
    okButtonProps={{ disabled: !current || !!unconfirmed }} cancelButtonProps={{ disabled: saving }}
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
    <Form form={form} className="ops-form" layout="vertical" disabled={saving}
      initialValues={rule ? { ...rule, reason: undefined, metricUnit: rule.unit } : defaultRule}
      onFinishFailed={({ errorFields: [first] }) => {
        if (!first) return;
        if (advanced.current?.querySelector(`[id="${first.name.join('_')}"]`)) advanced.current.open = true;
        requestAnimationFrame(() => form.scrollToField(first.name, { focus: true }));
      }}
      onFinish={values => {
        if (!current || unconfirmed) return;
        const metric = t(`aiOps.collectors.${values.collector}`, { defaultValue: values.collector });
        const name = values.name?.trim() || `${metric} ${opsComparator(values.comparator)} ${values.threshold}`;
        save({ ...values, name, relatedRuleId: custom ? 0 : values.relatedRuleId ?? 0,
          scriptContent: custom ? values.scriptContent : undefined, metricUnit: custom ? values.metricUnit : undefined });
      }}>
      {catalog.error && <Alert showIcon type="warning" title={t('aiOps.planView.catalogUnavailable')}
        action={<Button size="small" onClick={catalog.reload}>{t('common.retry')}</Button>} />}
      <Form.Item name="collector" label={t('aiOps.collector')} rules={[{ required: true }]}>
        <Select loading={catalog.loading} onChange={key => {
          if (key === CUSTOM_SHELL) form.setFieldValue('enabled', false);
        }} options={collectors.map(item => ({
          value: item.id, label: t(`aiOps.collectors.${item.id}`, { defaultValue: item.id }),
        }))} />
      </Form.Item>
      {custom && <OpsFormField name="scriptContent" label={t('task.scriptContent')}
          hint={t('aiOps.planView.customShellHint')}
          rules={[{ required: true, whitespace: true }]}>
          <Input.TextArea rows={4} maxLength={16384} placeholder={"awk 'NR == 1 { print $1 / 3600 }' /proc/uptime"}
            onChange={() => form.setFieldValue('enabled', false)} />
        </OpsFormField>}
      <div className="ops-fields">
        <Form.Item name="comparator" label={t('monitor.alertComparator')} rules={[{ required: true }]}>
          <Select options={Object.entries(opsComparators).map(([value, label]) => ({ value, label }))} />
        </Form.Item>
        <Form.Item name="threshold" label={t('monitor.alertThreshold')} rules={[{ required: true, type: 'number' }]}>
           <InputNumber suffix={opsCollectorUnit(collector, custom ? metricUnit ?? '' : current?.unit)} />
        </Form.Item>
        <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 5, max: 86400 }]}>
          <InputNumber min={5} max={86400} suffix="s" />
        </Form.Item>
      </div>
      <details ref={advanced} className="ops-raw ops-advanced">
        <summary>{t('settingsDialog.advanced')}</summary>
        <Form.Item name="name" label={t('aiOps.name')} rules={rule ? [{ required: true, whitespace: true }] : []}>
          <Input maxLength={128} />
        </Form.Item>
        {custom && <Form.Item name="metricUnit" label={t('monitor.metricUnit')}>
          <Input maxLength={32} onChange={() => form.setFieldValue('enabled', false)} />
        </Form.Item>}
        <Form.Item name="timeoutSeconds" label={t('monitor.timeout')} rules={[{ required: true, type: 'integer', min: 1, max: 120 }]}>
          <InputNumber min={1} max={120} suffix="s" />
        </Form.Item>
        {!custom && <OpsFormField name="relatedRuleId" label={t('aiOps.relatedRule')}
          hint={t('aiOps.planView.relatedRuleHint')}>
          <Select aria-label={t('aiOps.relatedRule')} allowClear options={roots.map(item => ({ value: item.id, label: item.name }))} />
        </OpsFormField>}
        <Form.Item name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
        {rule && <Form.Item name="reason" label={t('aiOps.changeReason')}><Input.TextArea rows={2} maxLength={512} /></Form.Item>}
      </details>
    </Form>
  </Modal>;
}

export default function OpsRules({ planId, plansPage = 1, planEnabled = true, hostNames, probeNames, refreshInterval, onChanged }: {
  planId: number; plansPage?: number; planEnabled?: boolean;
  hostNames?: ReadonlyMap<string, string>;
  probeNames?: ReadonlyMap<number, string>;
  refreshInterval?: number;
  onChanged?: () => void;
}) {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const load = useCallback(() => listOpsRules(planId), [planId]);
  const rules = useOpsResource(load, refreshInterval);
  const { data: definitions, stale: readFailed } = rules;
  const selectedRules = params.getAll('rule');
  const [selectedRule] = selectedRules;
  const selectedReady = !!selectedRule && definitions?.some(rule => String(rule.id) === selectedRule);
  useEffect(() => {
    if (selectedReady) document.getElementById(`ops-rule-${selectedRule}`)?.scrollIntoView?.({ block: 'nearest' });
  }, [selectedReady, selectedRule]);
  const [editor, setEditor] = useState<{ rule: OpsRule | null }>();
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

  const mutate = async <T,>(action: () => Promise<ApiResponse<T>>, success?: (result: T) => void,
    onUnknown: () => void = () => { message.error(t('aiOps.ruleSaveFailed')); }) => {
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
        const code = response.errorCode ?? response.message;
        const messageKey = code === 'AI_OPS_RULE_TRIAL_REQUIRED' ? 'aiOps.planView.trialRequired'
          : code === 'AI_OPS_COLLECTOR_APPROVAL_REQUIRED' ? 'components.approval.needConfirm'
          : code === 'AI_OPS_CUSTOM_COLLECTOR_SCRIPT_INVALID' || code === 'AI_OPS_COLLECTOR_SCRIPT_BLOCKED'
            ? 'aiOps.planView.customShellRejected' : undefined;
        message.error(messageKey ? t(messageKey) : response.message || t('aiOps.ruleSaveFailed'));
        return;
      }
      success?.(response.data);
      rules.reload();
      onChanged?.();
    } catch {
      onUnknown();
    } finally {
      mutationInFlight.current = false;
      setBusy(false);
    }
  };

  const rows = (definitions ?? []).map(rule => {
    const activeCount = readFailed ? undefined : rule.activeInstanceCount;
    const storedActiveCount = rule.instances.filter(instance => instance.status === 'ACTIVE').length;
    // The projection confirms a subset of the stored ACTIVE instances without identifying which ones.
    const activeInstanceLabel = activeCount === 0 ? 'aiOps.status.INACTIVE'
      : activeCount === storedActiveCount ? 'aiOps.status.ACTIVE' : 'aiOps.monitoringUnconfirmed';
    const trialStatus = readFailed && rule.collectorTrial ? 'UNKNOWN' : rule.collectorTrial?.status;
    const trialInProgress = trialStatus === 'PENDING' || trialStatus === 'RUNNING';
    const trialHosts = [...new Set(rule.instances.filter(instance => instance.status !== 'RETIRED').map(instance => instance.agentId))];
    const trialUnavailable = !planEnabled || !trialHosts.length;
    const relatedRule = definitions?.find(item => item.id === rule.relatedRuleId);
    const historyHelp = rule.changes.some(change => change.action === 'CREATE' && change.definition?.enabled === false)
      && rule.changes.some(change => change.action === 'ENABLE');
    return {
        key: rule.id,
        label: <div className="ops-rule-heading" id={`ops-rule-${rule.id}`}>
          <Space wrap size={[8, 4]}>
            <Typography.Text strong>{rule.name}</Typography.Text>
            {rule.locked && <Tag color="gold">{t('aiOps.locked')}</Tag>}
            {rule.deleted && <Tag>{t('aiOps.removed')}</Tag>}
            {!rule.deleted && !readFailed && <Tag>{t(rule.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff')}</Tag>}
            {!rule.deleted && <Tag>{activeCount === undefined ? t('aiOps.monitoringUnconfirmed')
              : activeCount === 0 ? t('aiOps.status.INACTIVE') : t('aiOps.activeInstances', { count: activeCount })}</Tag>}
            {!rule.deleted && !readFailed && !rule.enabled && rule.approvalStatus && <Tag
              color={rule.approvalStatus === 'approved' ? undefined : 'warning'}>
              {t(`approval.filter.${rule.approvalStatus}`)}
            </Tag>}
            {!rule.deleted && trialStatus && <Tag color={
              trialStatus === 'FAILED' || trialStatus === 'UNKNOWN' || trialStatus === 'SCOPE_CHANGED' ? 'warning' : undefined
            }>{t(`aiOps.collectorTrial.${trialStatus}`)}</Tag>}
          </Space>
          <Typography.Text type="secondary">
             {t(`aiOps.collectors.${rule.collector}`, { defaultValue: rule.collector })} {opsComparator(rule.comparator)} {rule.threshold} {opsCollectorUnit(rule.collector, rule.unit)}
            {' · '}{t('aiOps.planView.frequency', { seconds: rule.intervalSeconds })}
          </Typography.Text>
        </div>,
        children: <div className="ops-stack">
          <div className="ops-record-meta">
            <span>{t('aiOps.version', { version: rule.version })}</span>
            {rule.agentId && <span>{t('aiOps.executionHost')}: {hostReference(rule.agentId)}</span>}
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
          {!rule.deleted && !readFailed && rule.approvalStatus === 'pending' && <Link to="/approvals">{t('approval.title')}</Link>}
          {!rule.deleted && <div className="ops-detail-actions">
            <Button size="small" disabled={busy} onClick={() => { setUnconfirmed(undefined); setEditor({ rule }); }}>{t('common.edit')}</Button>
            <Button size="small" disabled={busy} onClick={() => void mutate(() => setOpsRuleLocked(planId, rule.id, !rule.locked))}>
              {t(rule.locked ? 'aiOps.unlockRule' : 'aiOps.lockRule')}
            </Button>
            <Button size="small" disabled={busy || readFailed || trialUnavailable || trialInProgress || rule.approvalStatus === 'pending'} onClick={() => {
              setTrial({ id: rule.id, hosts: trialHosts });
              setTrialHost(trialHosts.length === 1 ? trialHosts[0] : undefined);
            }}>{t('aiOps.trialRun')}</Button>
            {!readFailed && trialUnavailable && <HelpTip interactive title={t('aiOps.trialUnavailable')}
              ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.trialRun') })} />}
            <Popconfirm title={t('aiOps.deleteRule')} onConfirm={() => mutate(() => deleteOpsRule(planId, rule.id))}>
              <Button size="small" disabled={busy} danger>{t('common.delete')}</Button>
            </Popconfirm>
          </div>}
           {!readFailed && !!rule.instances.length && <div>
             <Typography.Text strong>{t('aiOps.instances')}</Typography.Text>
             <ul className="ops-rule-instances">{rule.instances.map(instance => {
                const status = instance.status === 'ACTIVE' ? t(activeInstanceLabel)
                  : t(`aiOps.status.${instance.status}`, { defaultValue: instance.status });
                const name = probeNames?.get(instance.probeId) ?? hostLabel(instance.agentId);
               return <li key={instance.probeId}>
                 <div>{instance.status === 'RETIRED' ? <span>{name}</span>
                   : <Link to={monitorProbePath(instance.probeId, planId, plansPage, 'rules', rule.id)}>{name}</Link>}
                   {hostNames?.has(instance.agentId) && <small>{t('monitor.agent')}: {hostReference(instance.agentId)}</small>}
                 </div>
                 <span className="ops-plan-state" data-tone={status === t('aiOps.status.ACTIVE') ? 'active' : undefined}>{status}</span>
               </li>;
            })}</ul>
          </div>}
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
                {change.version < rule.version && change.action !== 'DELETE' && <Button size="small" type="link" disabled={busy}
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
        </div>,
    };
  });

  return <div className="ops-stack ops-rule-panel">
    <div className="ops-work-toolbar">
      <Space size={4}>
        <Typography.Text strong>{t('aiOps.rules')}</Typography.Text>
        <HelpTip interactive title={t('aiOps.planView.hostRuleHint')} ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.rules') })} />
      </Space>
      <Space wrap>
        <Button onClick={() => { setUnconfirmed(undefined); setEditor({ rule: null }); }}>{t('aiOps.newRule')}</Button>
        <Button onClick={rules.reload}>{t('common.refresh')}</Button>
      </Space>
    </div>
    {readFailed && <Alert type="error" showIcon title={t('aiOps.rulesUnavailable')}
      action={<Button onClick={rules.reload}>{t('common.retry')}</Button>} />}
    <Spin spinning={rules.loading}>
      {!readFailed && definitions?.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('aiOps.noRules')} />}
      {!!rows.length && <Collapse className="ops-plan-rule-list" items={rows}
        activeKey={selectedRules} onChange={keys => {
          const next = new URLSearchParams(params);
          next.delete('rule');
          keys.forEach(key => next.append('rule', key));
          setParams(next, { replace: true });
        }} />}
    </Spin>
    {editor && <RuleEditor rule={editor.rule} rules={definitions ?? []} saving={busy} unconfirmed={unconfirmed}
      readRules={load} continueEditing={() => setUnconfirmed(undefined)}
      close={() => {
        if (busy) return;
        if (unconfirmed) rules.reload();
        setEditor(undefined);
      }}
      save={values => {
        void mutate(() => saveOpsRule(planId, values, editor.rule?.id), result => {
          if (result) setEditor(undefined);
          else setUnconfirmed(values);
        }, () => setUnconfirmed(values));
      }} />}
    {trial && <Modal open className="ops-editor" title={t('aiOps.trialRun')} onCancel={() => { if (!busy) setTrial(undefined); }}
      okText={t('aiOps.trialRun')}
       confirmLoading={busy} okButtonProps={{ disabled: readFailed || !trialHost }} onOk={() => {
         if (!readFailed && trialHost) void mutate(() => runOpsRule(planId, trial.id, trialHost), result => {
          message.success(result?.status ? t(`aiOps.status.${result.status}`, { defaultValue: result.status }) : t('aiOps.runAccepted'));
          setTrial(undefined);
        });
      }}>
        {readFailed ? <Alert showIcon type="warning" title={t('aiOps.monitoringUnconfirmed')} /> : trial.hosts.length === 1
          ? <Typography.Text>{t('monitor.agent')}: {hostLabel(trial.hosts[0])}</Typography.Text> :
          <Select aria-label={t('aiOps.hosts')} style={{ width: '100%' }} value={trialHost} onChange={setTrialHost}
           options={trial.hosts.map(hostId => ({ value: hostId, label: hostLabel(hostId) }))} />}
    </Modal>}
    {version && <Modal open className="ops-editor" title={`${t('aiOps.rollbackRule')} · ${t('aiOps.version', { version: version.version })}`}
      confirmLoading={busy} onCancel={() => { if (!busy) setVersion(undefined); }}
      onOk={() => void mutate(() => rollbackOpsRule(planId, version.ruleId, version.version, rollbackReason.trim()), () => setVersion(undefined))}>
      <Input.TextArea aria-label={t('aiOps.changeReason')} placeholder={t('aiOps.changeReason')} rows={2} maxLength={512}
        value={rollbackReason} onChange={event => setRollbackReason(event.target.value)} />
    </Modal>}
  </div>;
}
