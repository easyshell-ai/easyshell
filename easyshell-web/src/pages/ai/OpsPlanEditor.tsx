import { useCallback, useRef, useState } from 'react';
import { Alert, Button, Form, Input, Modal, Radio, Select, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getAiConfig } from '../../api/ai';
import { getOpsPlan, listOpsPlans, saveOpsPlan, type OpsNetworkBinding, type OpsPlan, type OpsPlanInput } from '../../api/aiOps';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getMonitorProbes, type MonitorProbe } from '../../api/monitor';
import HelpTip from '../../components/common/HelpTip';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useWorkspaceModels } from '../../hooks/useWorkspaceModels';
import { businessErrorCode, operationError } from '../../i18n/visibleError';
import { opsPlanPath, readOpsPlansPage } from '../../router/paths';
import { requestSettings } from '../../utils/settingsNavigation';
import MonitorProbeEditor from '../monitor/MonitorProbeEditor';
import OpsFormField from './OpsFormField';
import WorkspaceModelSelect from './chat/WorkspaceModelSelect';
import { OpsApprovalField } from './OpsAutoApproval';
import { activePlanStates, configurationStatus } from './opsPlanActions';

const defaults: OpsPlanInput = {
  name: '',
  objective: '',
  targetType: 'agent',
  targetIds: [],
  networkTargets: [],
  probeIds: [],
  enabled: true,
  autoConfigure: true,
  notifyCompleted: false,
  notifyChannels: ['inapp'],
};

type Scope = 'agent' | 'cluster' | 'network';
type ScopeDraft = Pick<OpsPlanInput, 'targetIds' | 'networkTargets' | 'probeIds'> & {
  bindings: Record<string, string | undefined>;
};
type PlanFields = Omit<OpsPlanInput, 'targetType'> & ScopeDraft & { targetType: Scope };

const scopeFields = ['targetIds', 'networkTargets', 'probeIds', 'bindings'] as const;

function clusterKey(ids: string[]): string {
  return [...ids].sort().join(',');
}

function draftForScope(plan: OpsPlan | null, scope: Scope): ScopeDraft {
  const keepLegacy = plan && (plan.targetType != null || scope === 'network');
  return {
    targetIds: plan?.targetType === scope ? plan.targetIds : [],
    networkTargets: keepLegacy ? plan.networkTargets ?? [] : [],
    probeIds: keepLegacy ? plan.probeIds : [],
    bindings: scope === 'network' ? {} : Object.fromEntries((plan?.networkProbes ?? [])
      .map(binding => [String(binding.probeId), binding.agentId ?? undefined])),
  };
}

function addresses(targets?: string[]): string[] {
  return [...new Set(targets?.map(value => value.trim()).filter(Boolean))];
}

function sameSelection<T>(first: T[], second: T[]): boolean {
  return first.length === second.length && first.every((value, index) => value === second[index]);
}

function CatalogHint({ reload }: { reload: () => void }) {
  const { t } = useTranslation();
  return <div className="ops-catalog-hint">
    <HelpTip interactive title={t('aiOps.noResources')} ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.targetType') })} />
    <Button type="link" size="small" onClick={reload}>{t('common.refresh')}</Button>
  </div>;
}

export default function OpsPlanEditor({ plan, startManual = false, approvalDisabled, close, saved }: {
  plan: OpsPlan | null; startManual?: boolean; approvalDisabled?: boolean; close: () => void; saved: (result: OpsPlan) => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<PlanFields>();
  const [params] = useSearchParams();
  const plansPage = readOpsPlansPage(params);
  const initialScope = plan ? plan.targetType ?? 'network' : 'agent';
  const type = Form.useWatch('targetType', form) ?? initialScope;
  const enabled = Form.useWatch('enabled', form) ?? plan?.enabled ?? defaults.enabled;
  const autoConfigure = (Form.useWatch('autoConfigure', form) ?? (!startManual && plan?.autoConfigure !== false)) !== false;
  const selectedTargetIds = Form.useWatch('targetIds', form) ?? plan?.targetIds ?? [];
  const selectedProbeIds = Form.useWatch('probeIds', form) ?? plan?.probeIds ?? [];
  const selectedObjective = Form.useWatch('objective', form) ?? plan?.objective ?? '';
  const reasoningEffort = Form.useWatch('reasoningEffort', form) ?? plan?.reasoningEffort ?? '';
  const initialProvider = plan?.provider === 'default' ? '' : plan?.provider ?? '';
  const initialModel = plan?.model ?? '';
  const [modelSelection, selectModel] = useState({ provider: initialProvider, model: initialModel });
  const workspaceModels = useWorkspaceModels();
  const modelChanged = modelSelection.provider !== initialProvider || modelSelection.model !== initialModel;
  const selectedAddresses = Form.useWatch('networkTargets', form);
  const bindings = Form.useWatch('bindings', { form, preserve: true });
  const drafts = useRef<Partial<Record<Scope, ScopeDraft>>>({});
  const legacySection = useRef<HTMLDetailsElement>(null);
  const advancedSection = useRef<HTMLDetailsElement>(null);
  const [advanced, setAdvanced] = useState(false);
  const [saving, setSaving] = useState(false);
  const saveInFlight = useRef(false);
  const [error, setError] = useState('');
  const [unconfirmed, setUnconfirmed] = useState<OpsPlanInput>();
  const [checkedPlans, setCheckedPlans] = useState<OpsPlan[]>();
  const [checkingSave, setCheckingSave] = useState(false);
  const [checkError, setCheckError] = useState(false);
  const [creatingMonitor, setCreatingMonitor] = useState(false);
  const [createdMonitors, setCreatedMonitors] = useState<MonitorProbe[]>([]);
  const createMonitorButton = useRef<HTMLButtonElement>(null);

  const hasLegacyFields = plan != null && (initialScope !== 'network' || type === 'network');
  const legacyAddresses = hasLegacyFields && Boolean(plan.networkTargets?.length);
  const legacyMonitors = hasLegacyFields && Boolean(plan.probeIds.length);
  const primaryAddress = type === 'network' && autoConfigure;
  const primaryMonitor = type === 'network' && !autoConfigure;
  const showAddresses = primaryAddress || legacyAddresses;
  const showMonitors = primaryMonitor || legacyMonitors;
  const addressRequired = primaryAddress && !(legacyMonitors && selectedProbeIds.length);
  const monitorRequired = primaryMonitor && !(legacyAddresses && addresses(selectedAddresses).length);
  const hosts = useOpsResource(getHostList, undefined, type === 'agent');
  const clusters = useOpsResource(getClusterList, undefined, type === 'cluster');
  const probes = useOpsResource(getMonitorProbes, undefined, showMonitors);
  const config = useOpsResource(getAiConfig, undefined, advanced);
  const { readiness, loading: checkingModel } = useAiReadiness();
  const previousAddresses = plan?.networkTargets ?? [];
  const latestStatus = plan && configurationStatus(plan);
  const latestError = plan?.configuration ? plan.configuration.error : plan?.lastError;
  const currentAddresses = showAddresses ? addresses(selectedAddresses ?? draftForScope(plan, type).networkTargets) : [];
  const usesDefaultProvider = !modelSelection.provider || modelSelection.provider === readiness?.chatProvider;
  const usesDefaultModel = !modelSelection.model || modelSelection.model === readiness?.chatModel;
  const modelBlocked = readiness && (!readiness.aiEnabled || (usesDefaultProvider && usesDefaultModel && !readiness.chatReady));
  const selectedClusters = type === 'cluster' && legacyMonitors && selectedProbeIds.length ? clusterKey(selectedTargetIds) : '';
  const loadClusterHosts = useCallback(async () => {
    const responses = selectedClusters ? await Promise.all(selectedClusters.split(',').map(id => getClusterDetail(Number(id)))) : [];
    if (responses.some(response => response.code !== 200 || !response.data)) throw new Error();
    return { code: 200, message: '', data: responses.flatMap(response => response.data.agents) };
  }, [selectedClusters]);
  const clusterHosts = useOpsResource(loadClusterHosts);
  const targetOptions = type === 'cluster' ? (clusters.data ?? []).map(cluster => ({
    value: String(cluster.id), label: cluster.ruleSummary ? t('aiOps.ruleCluster', { name: cluster.name }) : cluster.name,
  })) : (hosts.data ?? []).map(host => ({
    value: host.id, label: `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}`,
  }));
  const networkMonitors = (probes.data ?? []).filter(probe => probe.kind !== 'SHELL' && !probe.managed);
  const probeOptions = [...networkMonitors, ...createdMonitors.filter(created => !networkMonitors.some(probe => probe.id === created.id))]
    .map(probe => ({ value: probe.id, label: `${probe.name} · ${probe.target}` }));
  const targetCatalog = type === 'cluster' ? clusters : hosts;
  const unavailableTargets = selectedTargetIds.filter(id => !targetOptions.some(option => option.value === id));
  const unavailableProbes = selectedProbeIds.filter(id => !probeOptions.some(option => option.value === id));
  const hostNames = new Map([...(hosts.data ?? []), ...(clusterHosts.data ?? [])].map(host => [host.id, host.hostname || host.id]));
  const mappedHostIds = type === 'cluster' ? [...new Set((clusterHosts.data ?? []).map(host => host.id))] : selectedTargetIds;
  const mappedHostOptions = mappedHostIds.map(id => ({ value: id, label: hostNames.get(id) ?? id }));
  const loadingMembers = type === 'cluster' && !!selectedClusters && clusterHosts.loading;
  const channelOptions = [
    { value: 'inapp', label: t('scheduled.channel.inapp') },
    ...Object.entries(config.data?.channels ?? {}).filter(([key, channel]) => key !== 'inapp' && channel.enabled)
      .map(([key]) => ({
        value: key, label: t(`scheduled.channel.${key === 'wechat-work' ? 'wechatWork' : key}`, { defaultValue: key }),
      })),
  ];

  const switchScope = (next: Scope) => {
    if (next === type) return;
    const { targetIds, networkTargets, probeIds, bindings } = form.getFieldsValue(true);
    drafts.current[type] = { targetIds, networkTargets, probeIds, bindings };
    const draft = drafts.current[next] ?? draftForScope(plan, next);
    for (const field of scopeFields) form.setFieldValue(field, draft[field]);
  };

  const networkBindings = (scope: Scope, ids: number[], hostsByProbe: ScopeDraft['bindings']): OpsNetworkBinding[] => scope === 'network' ? []
    : ids.flatMap(probeId => {
      const agentId = hostsByProbe?.[String(probeId)];
      return agentId ? [{ probeId, agentId }] : [];
    });
  const bindingsChanged = (probeIds: number[], next: OpsNetworkBinding[]) => {
    const previous = (plan?.networkProbes ?? []).filter(binding => binding.agentId && probeIds.includes(binding.probeId));
    return previous.length !== next.length || next.some(binding => !previous.some(old =>
      old.probeId === binding.probeId && old.agentId === binding.agentId));
  };
  const willStartAi = (setup: boolean, isEnabled: boolean, scope: Scope, hosts: string[],
    monitors: number[], targets: string[], goal: string, rebind: boolean, effortChanged: boolean) => {
    if (!setup || !isEnabled) return false;
    if (!plan?.enabled || plan.autoConfigure === false || !sameSelection(targets, previousAddresses)) return true;
    const changed = scope !== initialScope || !sameSelection(hosts, plan.targetIds)
      || !sameSelection(monitors, plan.probeIds) || goal.trim() !== plan.objective || rebind || modelChanged || effortChanged;
    return changed && (activePlanStates.has(latestStatus ?? '') || latestError === 'AI_OPS_PLAN_CHANGED');
  };
  const startsAi = willStartAi(autoConfigure, enabled, type, selectedTargetIds, showMonitors ? selectedProbeIds : [],
    currentAddresses, selectedObjective, bindingsChanged(selectedProbeIds,
      networkBindings(type, selectedProbeIds, bindings ?? draftForScope(plan, type).bindings)),
    reasoningEffort !== (plan?.reasoningEffort ?? ''));
  const setupBlocked = startsAi && modelBlocked;

  type FieldName = Parameters<typeof form.scrollToField>[0];
  const focusField = (name: FieldName) => {
    const field = Array.isArray(name) ? name[0] : name;
    if ((field === 'bindings' || field === 'networkTargets' && !primaryAddress || field === 'probeIds' && !primaryMonitor)
      && legacySection.current) {
      if (advancedSection.current) advancedSection.current.open = true;
      legacySection.current.open = true;
    }
    requestAnimationFrame(() => form.scrollToField(name, { focus: true }));
  };
  const showFieldError = (name: FieldName, errorMessage: string) => {
    form.setFields([{ name, errors: [errorMessage] }]);
    focusField(name);
  };
  const closeMonitorEditor = () => {
    setCreatingMonitor(false);
    requestAnimationFrame(() => createMonitorButton.current?.focus());
  };
  const selectCreatedMonitor = (probe: MonitorProbe) => {
    setCreatedMonitors(previous => [...previous, probe]);
    form.setFieldValue('probeIds', [...(form.getFieldValue('probeIds') ?? []), probe.id]);
    probes.reload();
    setCreatingMonitor(false);
    focusField('probeIds');
  };

  const submit = async (values: PlanFields) => {
    if (saveInFlight.current || unconfirmed) return;
    const useAi = (values.autoConfigure ?? plan?.autoConfigure) !== false;
    const targetType = values.targetType === 'network' ? null : values.targetType;
    const targetIds = targetType ? values.targetIds ?? [] : [];
    const probeIds = showMonitors ? values.probeIds ?? [] : [];
    const networkTargets = showAddresses ? addresses(form.getFieldValue('networkTargets')) : [];
    const networkProbes = legacyMonitors ? networkBindings(values.targetType, probeIds, values.bindings) : [];
    const changedBindings = bindingsChanged(probeIds, networkProbes)
      || (targetType === null && Boolean(plan?.networkProbes?.some(binding => binding.agentId)));
    const effort = values.reasoningEffort ?? '';
    const effortChanged = effort !== (plan?.reasoningEffort ?? '');
    if ((checkingModel || modelBlocked) && willStartAi(useAi, values.enabled, values.targetType, targetIds, probeIds,
      networkTargets, values.objective, changedBindings, effortChanged)) return;
    const objective = values.objective.trim();
    const name = values.name?.trim() || Array.from(objective.split(/\r?\n/, 1)[0]).slice(0, 64).join('');
    const input: OpsPlanInput = {
      name, objective, targetType, targetIds, probeIds,
      // Omission retains persisted endpoints; send [] when they are no longer in scope.
      ...(networkTargets.length || previousAddresses.length ? { networkTargets } : {}),
      enabled: values.enabled, notifyCompleted: values.notifyCompleted, notifyChannels: values.notifyChannels ?? [],
      ...(useAi !== (plan?.autoConfigure !== false) ? { autoConfigure: useAi } : {}),
      ...(!sameSelection(values.autoApproveLevels ?? [], plan?.autoApproveLevels ?? [])
        ? { autoApproveLevels: values.autoApproveLevels ?? [] } : {}),
      // Omit unchanged mappings so routine edits do not rebind an existing host generation.
      ...(changedBindings ? { networkProbes } : {}),
      ...(modelChanged ? { provider: modelSelection.provider || null, model: modelSelection.model || null } : {
        ...(plan?.provider ? { provider: plan.provider } : {}),
        ...(plan?.model ? { model: plan.model } : {}),
      }),
      ...(effortChanged ? { reasoningEffort: effort } : {}),
    };
    saveInFlight.current = true;
    setSaving(true);
    setError('');
    setCheckedPlans(undefined);
    setCheckError(false);
    try {
      const response = await saveOpsPlan(input, plan?.id);
      if (!response || response.code === 200 && !response.data || response.code === 408
        || response.code >= 500 || !Number.isFinite(response.code)) {
        setUnconfirmed(input);
        return;
      }
      if (response.code !== 200) {
        const code = businessErrorCode(response);
        const message = operationError(t, response, 'aiOps.saveFailed');
        if (code === 'AI_OPS_NAME_INVALID') showFieldError('name', message);
        else if (code === 'AI_OPS_NETWORK_TARGET_INVALID' || code === 'AI_OPS_NETWORK_TARGETS_INVALID') showFieldError('networkTargets', message);
        else if (code === 'AI_OPS_NETWORK_PROBE_NOT_FOUND') showFieldError('probeIds', message);
        else if (code === 'AI_OPS_HOST_UNAVAILABLE' || code === 'AI_OPS_CLUSTER_NOT_FOUND') showFieldError('targetIds', message);
        else if (networkProbes.length && (code === 'AI_OPS_NETWORK_BINDING_INVALID' || code === 'AI_OPS_NETWORK_HOST_UNAVAILABLE')) {
          showFieldError(['bindings', String(networkProbes[0].probeId)], t('aiOps.bindingUnavailable'));
        } else setError(message);
        return;
      }
      saved(response.data);
    } catch {
      setUnconfirmed(input);
    } finally {
      saveInFlight.current = false;
      setSaving(false);
    }
  };

  const checkSave = async () => {
    if (!unconfirmed || checkingSave) return;
    setCheckingSave(true);
    setCheckError(false);
    setCheckedPlans(undefined);
    try {
      const response = plan ? await getOpsPlan(plan.id) : await listOpsPlans();
      if (response.code !== 200 || !response.data) throw new Error();
      const plans = Array.isArray(response.data) ? response.data : [response.data];
      setCheckedPlans(plans.filter(candidate => candidate.name === unconfirmed.name && candidate.objective === unconfirmed.objective
        && candidate.targetType === unconfirmed.targetType && sameSelection(candidate.targetIds, unconfirmed.targetIds)
        && sameSelection(candidate.probeIds, unconfirmed.probeIds)
        && (candidate.provider ?? '') === (unconfirmed.provider ?? '')
        && (candidate.model ?? '') === (unconfirmed.model ?? '')
        && (candidate.reasoningEffort ?? '') === (unconfirmed.reasoningEffort ?? plan?.reasoningEffort ?? '')));
    } catch {
      setCheckError(true);
    } finally {
      setCheckingSave(false);
    }
  };

  const saveLabel = !autoConfigure && (!plan || plan.autoConfigure !== false) ? 'aiOps.saveAndOpenRules'
    : !enabled ? 'aiOps.savePaused' : startsAi ? 'aiOps.saveAndInitialize' : 'common.save';
  const networkAddress = <OpsFormField name="networkTargets" label={t('aiOps.planView.networkTargets')}
    hint={t('aiOps.planView.networkTargetsHint')} required={addressRequired}
    dependencies={['probeIds']} rules={[{ validator: (_, targets?: string[]) => (
      !primaryAddress || (legacyMonitors && form.getFieldValue('probeIds')?.length) || addresses(targets).length
        ? Promise.resolve() : Promise.reject(new Error(t('aiOps.networkAddressesRequired')))
    ) }]}>
    <Select aria-label={t('aiOps.planView.networkTargets')} mode="tags" placeholder="https://example.com/health" />
  </OpsFormField>;
  const networkChecks = <>
    <OpsFormField name="probeIds" label={t('aiOps.planView.networkChecks')} hint={t('aiOps.probeHint')} required={monitorRequired}
      dependencies={['networkTargets']} rules={[{ validator: (_, ids?: number[]) => (
        !primaryMonitor || (legacyAddresses && addresses(form.getFieldValue('networkTargets')).length) || ids?.length
          ? Promise.resolve() : Promise.reject(new Error(t('aiOps.networkMonitorRequired')))
      ) }]}>
      <Select aria-label={t('aiOps.planView.networkChecks')} mode="multiple" showSearch={{ optionFilterProp: 'label' }}
        placeholder={t('aiOps.networkProbes')} loading={probes.loading}
        options={[...probeOptions, ...unavailableProbes.map(value => ({
          value, label: `#${value}${probes.data && !probes.error ? ` · ${t('aiOps.referenceUnavailable')}` : ''}`,
        }))]} />
    </OpsFormField>
    {probes.data && !probes.error && !probeOptions.length && <Alert className="ops-no-monitors" showIcon type="info"
      title={t('aiOps.noLinkableMonitors')} />}
    <div className="ops-catalog-hint ops-network-actions">
      <Button ref={createMonitorButton} type="link" size="small" onClick={() => setCreatingMonitor(true)}>{t('monitor.create')}</Button>
      <Button type="link" size="small" onClick={probes.reload}>{t('common.refresh')}</Button>
    </div>
    {type !== 'network' && !!selectedProbeIds.length && <div className="ops-probe-bindings">
      <strong>{t('aiOps.probeBindings')} <HelpTip interactive title={t('aiOps.bindingHint')}
        ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.probeBindings') })} /></strong>
      {clusterHosts.error && <Alert type="warning" showIcon title={t('aiOps.clusterMembersUnavailable')}
        action={<Button size="small" onClick={clusterHosts.reload}>{t('common.retry')}</Button>} />}
      {selectedProbeIds.map(probeId => {
        const probe = probeOptions.find(option => option.value === probeId);
        const field: ['bindings', string] = ['bindings', String(probeId)];
        const agentId = bindings?.[String(probeId)];
        const options = agentId && !mappedHostIds.includes(agentId)
          ? [...mappedHostOptions, { value: agentId, label: hostNames.get(agentId) ?? agentId, disabled: true }]
          : mappedHostOptions;
        return <Form.Item key={`${type}:${probeId}`} name={field}
          label={t('aiOps.bindingHost', { name: probe?.label ?? `#${probeId}` })} dependencies={['targetIds', 'probeIds']}
          rules={[{ validator: (_, host?: string) => {
            if (!host) return Promise.resolve();
            const values = form.getFieldsValue(true);
            const ids = values.targetIds ?? [];
            const scopeChanged = values.targetType !== plan?.targetType || clusterKey(ids) !== clusterKey(plan?.targetIds ?? []);
            if (!scopeChanged && !bindingsChanged(values.probeIds, networkBindings(values.targetType, values.probeIds, values.bindings))) {
              return Promise.resolve();
            }
            const allowed = values.targetType === 'cluster'
              ? selectedClusters === clusterKey(ids) && !clusterHosts.error && mappedHostIds.includes(host)
              : ids.includes(host);
            return allowed ? Promise.resolve() : Promise.reject(new Error(t('aiOps.bindingUnavailable')));
          } }]}>
          <Select allowClear showSearch={{ optionFilterProp: 'label' }} placeholder={t('aiOps.investigateOnly')}
            loading={loadingMembers} options={options} />
        </Form.Item>;
      })}
    </div>}
  </>;
  return <><Modal open className="ops-editor" title={t(plan ? 'aiOps.editPlan' : 'aiOps.newPlan')} onCancel={close} onOk={() => form.submit()}
    okText={t(saveLabel)} cancelText={t('common.cancel')} confirmLoading={saving} closable={!saving} cancelButtonProps={{ disabled: saving }}
     okButtonProps={{ disabled: !!unconfirmed || Boolean(setupBlocked) || startsAi && checkingModel }}
     footer={buttons => <>
       {unconfirmed && <Alert className="ops-form-error" type="warning" showIcon title={t('aiOps.saveOutcomeUnknown')}
         action={<Button size="small" loading={checkingSave} onClick={() => void checkSave()}>{t('aiOps.checkSave')}</Button>}
         description={checkError ? t('aiOps.plansUnavailable') : checkedPlans && (checkedPlans.length
           ? <ul>{checkedPlans.map(candidate => <li key={candidate.id}>
             <Link to={opsPlanPath(candidate.id, candidate.autoConfigure === false ? 'rules' : undefined, plansPage)}
               onClick={close}>{candidate.name}</Link>
           </li>)}</ul> : <>{t('aiOps.saveNotFound')}{' '}
             <Button type="link" onClick={() => setUnconfirmed(undefined)}>{t('common.edit')}</Button>
           </>)} />}
      {error && <Alert className="ops-form-error" type="error" showIcon title={error} />}{buttons}
    </>}
     mask={{ closable: !saving && !creatingMonitor }} keyboard={!saving && !creatingMonitor} width="min(640px, calc(100vw - 24px))">
    <Form form={form} layout="vertical" className="ops-form" disabled={saving}
       initialValues={{ ...defaults, ...plan, ...draftForScope(plan, initialScope), targetType: initialScope,
          autoConfigure: !startManual && plan?.autoConfigure !== false, reasoningEffort: plan?.reasoningEffort ?? '' }} onFinish={submit}
      onFinishFailed={({ errorFields }) => { if (errorFields[0]) focusField(errorFields[0].name); }}
      onValuesChange={() => { if (error) setError(''); }}>
      {((type === 'agent' && hosts.error) || (type === 'cluster' && clusters.error)
        || showMonitors && probes.error || advanced && config.error) && <Alert showIcon type="warning" title={t('aiOps.optionsUnavailable')}
        action={<Button size="small" onClick={() => { hosts.reload(); clusters.reload(); probes.reload(); config.reload(); }}>{t('common.retry')}</Button>} />}
      <Form.Item name="name" label={t('aiOps.name')} rules={plan ? [{ required: true, whitespace: true, max: 128 }] : []}>
        <Input maxLength={128} placeholder={plan ? undefined : t('aiOps.planView.nameHint')} />
      </Form.Item>
      <OpsFormField name="autoConfigure" label={t('aiOps.setupMethod')} hint={t('aiOps.manualSetupHint')}>
        <Radio.Group aria-label={t('aiOps.setupMethod')} options={[
          { value: true, label: t('aiOps.aiSetup') },
          { value: false, label: t('aiOps.manualSetup') },
        ]} />
       </OpsFormField>
       <Form.Item label={t('workspaceModels.label')}>
         <WorkspaceModelSelect {...workspaceModels} {...modelSelection} inForm disabled={saving}
           onChange={(provider, model) => selectModel({ provider, model })} />
       </Form.Item>
       <Form.Item name="reasoningEffort" label={t('workspace.reasoningEffort.label')}>
         <Select options={[
           { value: '', label: t('workspace.reasoningEffort.default') },
           { value: 'low', label: t('workspace.reasoningEffort.low') },
           { value: 'medium', label: t('workspace.reasoningEffort.medium') },
           { value: 'high', label: t('workspace.reasoningEffort.high') },
         ]} />
       </Form.Item>
       {setupBlocked && <Alert showIcon type="warning" className="ops-setup-blocked"
        title={t(readiness?.aiEnabled ? 'workspace.aiNotConfiguredTitle' : 'workspace.aiDisabledTitle')}
        action={<Button size="small" onClick={() => requestSettings('ai')}>{t('workspace.aiOpenSettings')}</Button>} />}
      <div className="ops-target-fields">
        <Form.Item name="targetType" label={t('aiOps.targetType')}>
          <Select onChange={switchScope} options={[
            { value: 'agent', label: t('aiOps.hosts') },
            { value: 'cluster', label: t('aiOps.clusters') },
            { value: 'network', label: t('aiOps.networkOnly') },
          ]} />
        </Form.Item>
        {type !== 'network' && <Form.Item key={type} name="targetIds" label={t(type === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts')}
          rules={[{ required: true, message: t(type === 'cluster' ? 'task.pleaseSelectCluster' : 'task.pleaseSelectHost') }]}
          extra={!targetOptions.length && targetCatalog.data && !targetCatalog.error
             ? <CatalogHint reload={targetCatalog.reload} /> : undefined}>
          <Select mode="multiple" showSearch={{ optionFilterProp: 'label' }} loading={targetCatalog.loading}
            placeholder={t(type === 'cluster' ? 'task.pleaseSelectCluster' : 'task.pleaseSelectHost')}
            options={[...targetOptions, ...unavailableTargets.map(value => ({
              value, label: `${value}${targetCatalog.data && !targetCatalog.error ? ` · ${t('aiOps.referenceUnavailable')}` : ''}`,
            }))]} />
        </Form.Item>}
      </div>
      {primaryAddress && networkAddress}
      {primaryMonitor && networkChecks}
      <OpsFormField name="objective" label={t('aiOps.objective')} rules={[{ required: true, whitespace: true }]}>
        <Input.TextArea aria-label={t('aiOps.objective')} placeholder={type === 'network' ? undefined : t('aiOps.objectiveExample')} rows={3} maxLength={4000} />
      </OpsFormField>
      <Form.Item className="ops-switch-field" name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
      <Form.Item name="autoApproveLevels">
        <OpsApprovalField disabled={saving || approvalDisabled} />
      </Form.Item>
      <details ref={advancedSection} className="ops-raw ops-advanced" onToggle={event => setAdvanced(event.currentTarget.open)}>
        <summary>{t('settingsDialog.advanced')}</summary>
        {legacyMonitors && !primaryMonitor && <details ref={legacySection}
          className="ops-raw ops-existing-monitors">
          <summary>{t('aiOps.linkNetworkMonitors')}</summary>
          {networkChecks}
        </details>}
        <OpsFormField name="notifyChannels" label={t('monitor.notifyChannels')}
          hint={config.data && !config.error && channelOptions.length === 1 ? t('aiOps.noExternalChannels') : undefined}>
          <Select aria-label={t('monitor.notifyChannels')} mode="multiple" loading={config.loading} options={channelOptions}
            onOpenChange={open => { if (open) config.reload(); }} />
        </OpsFormField>
        <Button type="link" size="small" onClick={() => requestSettings('channels')}>{t('aiOps.manageChannels')}</Button>
        <OpsFormField name="notifyCompleted" label={t('aiOps.notifyCompleted')} valuePropName="checked"
          hint={t('aiOps.notifyHint')}><Switch aria-label={t('aiOps.notifyCompleted')} /></OpsFormField>
      </details>
    </Form>
  </Modal>
    {creatingMonitor && <MonitorProbeEditor networkOnly probes={networkMonitors} onClose={closeMonitorEditor} onSaved={selectCreatedMonitor} />}
  </>;
}
