import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Form, Input, Modal, Pagination, Radio, Select, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getAiConfig } from '../../api/ai';
import { getOpsPlan, getOpsPlanSubmission, saveOpsPlan, type OpsNetworkBinding, type OpsPlan, type OpsPlanInput } from '../../api/aiOps';
import { observeHosts, type BusinessDraft, type BusinessFormProps, type DraftFields } from '../../api/businessDrafts';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getMonitorPage, type MonitorProbe, type ProbeSummary } from '../../api/monitor';
import { getSessionEpoch } from '../../api/request';
import HelpTip from '../../components/common/HelpTip';
import { useDraftClose } from '../../components/form/useDraftClose';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useWorkspaceModels } from '../../hooks/useWorkspaceModels';
import type { AiModelSettings } from '../../types';
import { normalizeLanguage } from '../../i18n/localeResources';
import monitoringCopy from '../../i18n/planMonitoring.json';
import targetCopy from '../../i18n/planTargets.json';
import { businessErrorCode, operationError } from '../../i18n/visibleError';
import { opsPlanPath, readOpsPlansPage } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { hostStatusMap } from '../../utils/status';
import { useSubmissionKey } from '../../hooks/useSubmissionKey';
import { requestSettings } from '../../utils/settingsNavigation';
import MonitorProbeEditor from '../monitor/MonitorProbeEditor';
import OpsFormField from './OpsFormField';
import { draftChanged, useOpsDraft } from './ai-opsDraft';
import { ModelSettingsControls } from './ModelSettingsField';
import { OpsApprovalField } from './OpsAutoApproval';
import { nextScriptLevels } from './usePlanApprovalSave';
import { activePlanStates, configurationStatus } from './opsPlanActions';
import { matchesPlanSave, sameBindings, sameSelection } from './opsPlanSave';
import { planModel, useSimilarPlans } from './opsPlanSuggestions';
import { isTcpEndpoint } from './planTriggers';

const defaults: OpsPlanInput = {
  name: '',
  objective: '',
  targetType: 'agent',
  targetIds: [],
  networkTargets: [],
  probeIds: [],
  enabled: true,
  autoConfigure: true,
  autoApproveLevels: ['LOW', 'MEDIUM'],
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

// Preview only explicit network selections. The server validates and authorizes endpoints on save.
function tcpPort(address: string) {
  if (!isTcpEndpoint(address)) return;
  const separator = address.lastIndexOf(':');
  const host = address.slice(0, separator);
  const suffix = address.slice(separator + 1);
  const port = Number(suffix);
  if (suffix.length > 5 || port < 1 || port > 65535) return;
  if (host.startsWith('[')) {
    if (!/^\[[a-f\d:.]+\]$/i.test(host)) return;
    try { return new URL(`http://${host}`).hostname ? port : undefined; } catch { return; }
  }
  if (host.length <= 253 && host.replace(/\.$/, '').split('.').every(part =>
    /^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/i.test(part))) return port;
}

function draftScope(fields: DraftFields): Scope {
  return fields.targetType ?? (fields.networkTargets != null ? 'network' : 'agent');
}

function TargetSource({ draft, scope, targets, edited }: {
  draft: BusinessDraft; scope: Scope; targets: string[]; edited: boolean;
}) {
  const { i18n } = useTranslation();
  const copy = targetCopy[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  if (draft.staleTargets && !targets.length) return null;
  const saved = scope === 'network' ? addresses(draft.fields.networkTargets) : draft.fields.targetIds ?? [];
  const changed = edited || scope !== draftScope(draft.fields) || !sameSelection(targets, saved);
  const source = draft.targetSource;
  const empty = source === 'ONLINE_EMPTY' || source === 'ONLINE_LIMIT';
  const online = source === 'ONLINE_GLOBAL' || source === 'ONLINE_SCOPED';
  const matches = source === 'MANUAL' || scope === 'agent' && (!empty || !targets.length) && (!online || targets.length > 0);
  const text = changed || draft.staleTargets ? copy.edited : source && matches ? copy[source] : copy.unknown;
  return <div className="ops-card-setup" role="status">{text}</div>;
}

function ProposedScope({ scope, targets, options, hintId }: {
  scope: Scope; targets: string[]; options: { value: string; label: string; status?: number }[]; hintId: string;
}) {
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const copy = monitoringCopy[locale];
  const network = scope === 'network';
  const byId = new Map(network ? [] : options.map(option => [option.value, option] as const));
  const ports = network ? targets.map(tcpPort) : [];
  const hasTcp = ports.some(port => port != null);
  return <section className="ops-plan-hint" aria-label={copy.scope}>
    <strong>{copy.scope}</strong> · {copy.frequency}: {copy.unset}
    <div>{network ? copy.network : scope === 'cluster' ? copy.cluster : copy.local}</div>
    <div>{t(network ? 'monitor.target' : scope === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts')}:{' '}
      {targets.length ? targets.map((target, index) => {
        const { label, status } = byId.get(target) ?? {};
        const value = network ? target.replace(/^(\w+:\/\/)[^/?#]*@/, '$1***@').replace(/[?#].*$/, '…')
          : label ?? target;
        return <span key={target}>{index > 0 && '; '}<bdi>{maskChatSecrets(value)}</bdi>
          {scope === 'agent' && <> · {targetCopy[locale].current}: {t(typeof status === 'number'
            ? hostStatusMap[status]?.text ?? 'common.unknown' : 'common.unknown')}</>}
          {ports[index] != null && <> (TCP · {t('monitor.port')}: {ports[index]})</>}
        </span>;
      }) : copy.unset}
      {!hasTcp && <> · {network && 'TCP '}{t('monitor.port')}: {copy.unset}</>}
    </div>
    <div id={hintId}>{hasTcp ? copy.tcpOnly : copy.noTcp}</div>
  </section>;
}

// Only remember opt-outs. A draft or restored browser state cannot grant a new risk level.
function draftApprovalDefaults(key?: string) {
  if (!key) return defaults.autoApproveLevels;
  try {
    const excluded = sessionStorage.getItem(key)?.split(',') ?? [];
    return defaults.autoApproveLevels?.filter(level => !excluded.includes(level));
  } catch {
    return [];
  }
}

function initialFields(plan: OpsPlan | null, manual: boolean, draft?: BusinessDraft, exclusions?: string): PlanFields {
  if (!draft) {
    const targetType = plan ? plan.targetType ?? 'network' : 'agent';
    return { ...defaults, ...plan, ...draftForScope(plan, targetType), targetType,
      autoApproveLevels: plan ? plan.autoApproveLevels ?? [] : defaults.autoApproveLevels,
      autoConfigure: !manual && plan?.autoConfigure !== false };
  }
  const fields = draft.fields;
  const targetType = draftScope(fields);
  return {
    ...defaults, bindings: {}, targetType, autoApproveLevels: draftApprovalDefaults(exclusions),
    name: fields.name ?? '', objective: fields.objective ?? '',
    targetIds: draft.staleTargets || targetType === 'network' ? [] : fields.targetIds ?? [],
    networkTargets: draft.staleTargets || targetType !== 'network' ? [] : fields.networkTargets ?? [],
    enabled: fields.enabled ?? defaults.enabled, notifyCompleted: fields.notifyCompleted ?? defaults.notifyCompleted,
    notifyChannels: fields.notifyChannels ?? defaults.notifyChannels,
  };
}

function editableFields(values: PlanFields, model: AiModelSettings): DraftFields {
  const network = values.targetType === 'network';
  return {
    name: values.name, objective: values.objective, enabled: values.enabled,
    targetType: values.targetType === 'network' ? null : values.targetType,
    targetIds: network ? [] : values.targetIds ?? [], networkTargets: network ? addresses(values.networkTargets) : [],
    notifyChannels: values.notifyChannels ?? [], notifyCompleted: values.notifyCompleted,
    provider: model.provider, model: model.model, reasoningEffort: model.reasoningEffort,
  };
}

function CatalogHint({ reload }: { reload: () => void }) {
  const { t } = useTranslation();
  return <div className="ops-catalog-hint">
    <HelpTip interactive title={t('aiOps.noResources')} ariaLabel={t('aiOps.fieldHelp', { field: t('aiOps.targetType') })} />
    <Button type="link" size="small" onClick={reload}>{t('common.refresh')}</Button>
  </div>;
}

type EditorProps = {
  plan: OpsPlan | null; startManual?: boolean; approvalDisabled?: boolean; close: () => void; saved: (result: OpsPlan) => void;
};

export default function OpsPlanEditor(props: EditorProps) {
  const session = useVerifiedSession();
  return <PlanForm key={`${session?.epoch}:${session?.userId}`} {...props} owner={session?.userId} />;
}

export function OpsPlanCardForm(card: BusinessFormProps) {
  const session = useVerifiedSession();
  if (!session || card.draft.type !== 'OPS_PLAN' || card.draft.businessId != null) return null;
  return <PlanForm key={`${session.epoch}:${card.draft.id}`} plan={null} card={card} owner={session.userId}
    close={card.onCancel} saved={plan => card.onAccepted(plan.id)} />;
}

function PlanForm({ plan, startManual = false, approvalDisabled, close, saved, card, owner }: EditorProps & {
  card?: BusinessFormProps; owner?: number;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<PlanFields>();
  const uid = useId();
  const formName = card ? `opsPlan_${uid}` : undefined;
  const fieldId = (name: string) => formName ? `${formName}_${name}` : name;
  const [params] = useSearchParams();
  const plansPage = readOpsPlansPage(params);
  const exclusions = card && owner ? `easyshell:plan-opt-out:${owner}:${card.draft.id}` : undefined;
  const [initial] = useState(() => initialFields(plan, startManual, card?.draft, exclusions));
  const draftState = useOpsDraft(form, card ? undefined : initial);
  const [otherScopeChanged, setOtherScopeChanged] = useState(false);
  const [targetEditVersion, setTargetEditVersion] = useState<number>();
  const submission = useSubmissionKey('plan', plan ? undefined : owner, card?.draft.id);
  const submissionKey = submission.key;
  const observed = useRef<DraftFields['expectedGenerations']>(undefined);
  const [epoch] = useState(getSessionEpoch);
  const mounted = useRef(false);
  const current = () => mounted.current && epoch === getSessionEpoch();
  useLayoutEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const initialScope = initial.targetType;
  const type = Form.useWatch('targetType', form) ?? initialScope;
  const enabled = Form.useWatch('enabled', form) ?? initial.enabled;
  const approvalLevels = Form.useWatch('autoApproveLevels', form) ?? initial.autoApproveLevels ?? [];
  const autoConfigure = (Form.useWatch('autoConfigure', form) ?? initial.autoConfigure) !== false;
  const selectedTargetIds = Form.useWatch('targetIds', form) ?? initial.targetIds;
  const selectedProbeIds = Form.useWatch('probeIds', form) ?? initial.probeIds;
  const selectedObjective = Form.useWatch('objective', form) ?? initial.objective;
  const selectedChannels = Form.useWatch('notifyChannels', form) ?? initial.notifyChannels;
  const notifyCompleted = Form.useWatch('notifyCompleted', form) ?? initial.notifyCompleted;
  const initialProvider = plan?.provider === 'default' ? '' : plan?.provider ?? '';
  const initialModel = plan?.model ?? '';
  const catalog = useWorkspaceModels();
  const [selection, selectModel] = useState<AiModelSettings>(() => ({
    provider: card?.draft.fields.provider || initialProvider, model: card?.draft.fields.model || initialModel,
    reasoningEffort: card?.draft.fields.reasoningEffort ?? plan?.reasoningEffort,
  }));
  const resolvedModel = planModel(selection, catalog.groups);
  const modelSelection = card ? resolvedModel.value : selection;
  const checkSelection = !!card && resolvedModel.unavailable;
  const reasoningEffort = modelSelection.reasoningEffort ?? '';
  const modelChanged = modelSelection.provider !== initialProvider || modelSelection.model !== initialModel;
  const selectedAddresses = Form.useWatch('networkTargets', form);
  const bindings = Form.useWatch('bindings', { form, preserve: true });
  const drafts = useRef<Partial<Record<Scope, ScopeDraft>>>({});
  const legacySection = useRef<HTMLDetailsElement>(null);
  const advancedSection = useRef<HTMLDetailsElement>(null);
  const [advanced, setAdvanced] = useState(false);
  const [saving, setSaving] = useState(false);
  const saveInFlight = useRef(false);
  type FieldName = Parameters<typeof form.scrollToField>[0];
  const [error, setError] = useState<{ message: string; fields?: FieldName[] }>();
  const summary = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (error) summary.current?.focus();
  }, [error]);
  const [uncertainSave, setUnconfirmed] = useState<OpsPlanInput | 'create'>();
  const unconfirmed = uncertainSave ?? (submission.pending ? 'create' : undefined);
  const [checkedPlan, setCheckedPlan] = useState<OpsPlan | null>();
  const [checkingSave, setCheckingSave] = useState(false);
  const [checkError, setCheckError] = useState(false);
  const [creatingMonitor, setCreatingMonitor] = useState(false);
  const [probePage, setProbePage] = useState(1);
  const [retainedMonitors, setRetainedMonitors] = useState<Pick<ProbeSummary, 'id' | 'name' | 'kind' | 'target'>[]>([]);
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
  const loadProbes = useCallback(() => getMonitorPage({ page: probePage, size: 100 }), [probePage]);
  const probes = useOpsResource(loadProbes, undefined, showMonitors);
  const externalChannels = selectedChannels.some(channel => channel !== 'inapp');
  const config = useOpsResource(getAiConfig, undefined, advanced || !!card && externalChannels);
  const { readiness, loading: checkingModel } = useAiReadiness();
  const previousAddresses = plan?.networkTargets ?? [];
  const latestStatus = plan && configurationStatus(plan);
  const latestError = plan?.configuration ? plan.configuration.error : plan?.lastError;
  const currentAddresses = showAddresses ? addresses(selectedAddresses ?? initial.networkTargets) : [];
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
  const targetLabel = (label: string, id: string) => card && label !== id ? `${maskChatSecrets(label)} (${id})` : label;
  const targetOptions = type === 'cluster' ? (clusters.data ?? []).map(cluster => ({
    value: String(cluster.id), label: targetLabel(cluster.ruleSummary ? t('aiOps.ruleCluster', { name: cluster.name }) : cluster.name, String(cluster.id)),
  })) : (hosts.data ?? []).filter(host => host.lifecycleState !== 'DELETING').map(host => ({
    value: host.id, label: targetLabel(`${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}`, host.id),
    status: hosts.stale ? undefined : host.status,
  }));
  const pageMonitors = (probes.data?.items ?? []).map(row => row.probe)
    .filter(probe => ['HTTP', 'PING', 'TCP', 'BANDWIDTH'].includes(probe.kind) && !probe.managed);
  const networkMonitors = [...pageMonitors, ...retainedMonitors.filter(item => !pageMonitors.some(probe => probe.id === item.id))];
  const probeOptions = networkMonitors.map(probe => ({ value: probe.id, label: `${probe.name} · ${probe.target}` }));
  const paged = !!probes.data && probes.data.total > probes.data.size;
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
  const invalidChannels = !!card && externalChannels && (config.stale || selectedChannels.some(value =>
    !channelOptions.some(option => option.value === value)));
  const targets = type === 'network' ? currentAddresses : selectedTargetIds;
  const invalidTargets = type !== 'network' && (targetCatalog.stale || unavailableTargets.length > 0);
  const exceedsLimit = targets.length > 50 || type === 'cluster' && !!clusters.data?.some(cluster =>
    selectedTargetIds.includes(String(cluster.id)) && cluster.agentCount > 50);
  const missingTargets = !targets.length || exceedsLimit;
  const similar = useSimilarPlans(!!card && !invalidTargets && !missingTargets && !unconfirmed,
    type === 'network' ? null : type, targets, selectedObjective);
  const approvalBlocked = !!approvalDisabled || !!plan && (!Number.isSafeInteger(plan.approvalRevision) || plan.approvalRevision < 0);
  const staleVersion = card?.draft.staleTargets ? card.draft.version : undefined;
  useLayoutEffect(() => {
    if (staleVersion == null) return;
    observed.current = undefined;
    drafts.current = {};
    form.setFieldsValue({ targetIds: [], networkTargets: [] });
  }, [form, staleVersion]);

  const editCard = (model: AiModelSettings, selectionChanged = false) => {
    if (!card) return;
    if (selectionChanged) setTargetEditVersion(card.draft.version);
    const fields = editableFields(form.getFieldsValue(true), model);
    if (fields.targetType === 'agent') {
      if (selectionChanged) observed.current = observeHosts(fields.targetIds ?? [], hosts.data ?? [], observed.current);
      if (observed.current) fields.expectedGenerations = observed.current;
    }
    card.onEdit(fields);
  };

  const switchScope = (next: Scope) => {
    if (next === type) return;
    const { targetIds, networkTargets, probeIds, bindings } = form.getFieldsValue(true);
    drafts.current[type] = { targetIds, networkTargets, probeIds, bindings };
    if (!card) setOtherScopeChanged((Object.keys(drafts.current) as Scope[]).some(scope =>
      scope !== next && draftChanged(drafts.current[scope]!, draftForScope(plan, scope))));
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
    return !sameBindings(previous, next);
  };
  const willStartAi = (setup: boolean, isEnabled: boolean, scope: Scope, hosts: string[],
    monitors: number[], targets: string[], goal: string, rebind: boolean, effortChanged: boolean) => {
    if (!setup || !isEnabled || plan?.wakeEnabled === false) return false;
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
  const saveBlocked = !plan && !owner || !!unconfirmed || !!checkedPlan || Boolean(setupBlocked) || startsAi && checkingModel || checkSelection
    || !!card && (missingTargets || invalidTargets || invalidChannels || !selectedObjective.trim() || similar.loading);
  const disabled = saving || !!unconfirmed || !!checkedPlan;
  const busy = saving || checkingSave || creatingMonitor;
  const dirty = draftState.dirty || otherScopeChanged || modelChanged || reasoningEffort !== (plan?.reasoningEffort ?? '');
  const requestClose = useDraftClose(!card, dirty && !checkedPlan, busy, close);

  const fieldLabels: Record<string, string> = {
    name: t('aiOps.name'), objective: t('aiOps.objective'), targetIds: t(type === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts'),
    networkTargets: t('aiOps.planView.networkTargets'), probeIds: t('aiOps.planView.networkChecks'),
    bindings: t('aiOps.probeBindings'), notifyChannels: t('monitor.notifyChannels'),
  };
  const revealField = (name: FieldName) => {
    const field = Array.isArray(name) ? name[0] : name;
    const nested = field === 'bindings' || field === 'probeIds' && !primaryMonitor;
    if (advancedSection.current && (nested || field === 'notifyChannels' || field === 'networkTargets' && !primaryAddress)) {
      advancedSection.current.open = true;
      setAdvanced(true);
    }
    if (nested && legacySection.current) legacySection.current.open = true;
  };
  const focusField = (name: FieldName) => {
    revealField(name);
    requestAnimationFrame(() => form.scrollToField(name, { focus: true }));
  };
  const showFieldError = (name: FieldName, errorMessage: string) => {
    revealField(name);
    form.setFields([{ name, errors: [errorMessage] }]);
    setError({ message: t('opsPlanForm.invalid'), fields: [name] });
  };
  const closeMonitorEditor = () => {
    setCreatingMonitor(false);
    requestAnimationFrame(() => createMonitorButton.current?.focus());
  };
  const selectCreatedMonitor = (probe: MonitorProbe) => {
    setRetainedMonitors(previous => [...previous, probe]);
    form.setFieldValue('probeIds', [...(form.getFieldValue('probeIds') ?? []), probe.id]);
    draftState.refresh();
    probes.reload();
    setCreatingMonitor(false);
    focusField('probeIds');
  };

  const validReceipt = (result: OpsPlan | undefined) => !!result && Number.isSafeInteger(result.id) && result.id > 0
    && (!plan || result.id === plan.id) && (owner == null || result.actorId === owner);

  const checkSave = async (pending = unconfirmed) => {
    if (!pending || checkingSave || !current() || checkedPlan) return;
    setCheckingSave(true);
    setCheckError(false);
    setCheckedPlan(undefined);
    try {
      const response = plan ? await getOpsPlan(plan.id) : await getOpsPlanSubmission(submissionKey);
      if (!current()) return;
      if (!plan && response.code === 404) {
        setCheckedPlan(null);
        return;
      }
      if (response.code !== 200 || !validReceipt(response.data)) throw new Error();
      if (plan && (pending === 'create' || !matchesPlanSave(response.data, pending, plan))) {
        setCheckedPlan(null);
        return;
      }
      if (!plan) submission.clear();
      setUnconfirmed(pending);
      setCheckedPlan(response.data);
      if (card) saved(response.data);
    } catch {
      if (current()) setCheckError(true);
    } finally {
      if (current()) setCheckingSave(false);
    }
  };

  const submit = async (values: PlanFields) => {
    if (saveInFlight.current || saveBlocked || !current()) return;
    const useAi = !!card || (values.autoConfigure ?? plan?.autoConfigure) !== false;
    const targetType = values.targetType === 'network' ? null : values.targetType;
    const targetIds = targetType ? values.targetIds ?? [] : [];
    const probeIds = showMonitors ? values.probeIds ?? [] : [];
    const networkTargets = showAddresses ? addresses(form.getFieldValue('networkTargets')) : [];
    const networkProbes = legacyMonitors ? networkBindings(values.targetType, probeIds, values.bindings) : [];
    const changedBindings = bindingsChanged(probeIds, networkProbes)
      || (targetType === null && Boolean(plan?.networkProbes?.some(binding => binding.agentId)));
    const effort = reasoningEffort;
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
      ...(!plan || useAi !== (plan.autoConfigure !== false) ? { autoConfigure: useAi } : {}),
      ...(!sameSelection(values.autoApproveLevels ?? [], plan?.autoApproveLevels ?? [])
        ? { autoApproveLevels: values.autoApproveLevels ?? [], incidentScriptLevels: nextScriptLevels(
          values.autoApproveLevels ?? [], plan?.autoApproveLevels, plan?.incidentScriptLevels) } : {}),
      // Omit unchanged mappings so routine edits do not rebind an existing host generation.
      ...(changedBindings ? { networkProbes } : {}),
      ...(modelChanged ? { provider: modelSelection.provider || null, model: modelSelection.model || null } : {
        ...(plan?.provider ? { provider: plan.provider } : {}),
        ...(plan?.model ? { model: plan.model } : {}),
      }),
      ...(effortChanged ? { reasoningEffort: effort } : {}),
    };
    if (input.autoApproveLevels && approvalBlocked) {
      setError({ message: t('opsPlanForm.approvalChanged') });
      return;
    }
    saveInFlight.current = true;
    setSaving(true);
    setError(undefined);
    setCheckedPlan(undefined);
    setCheckError(false);
    try {
      const draft = await card?.beforeSubmit().catch(() => null);
      if (!current()) return;
      if (card && (!draft || draft.id !== submissionKey || !Number.isSafeInteger(draft.version)
        || draft.version < 1 || draft.version < card.draft.version)) {
        setError({ message: t('opsPlanForm.draftChanged') });
        return;
      }
      if (!plan && !submission.reserve()) {
        setError({ message: submission.copy.storage });
        return;
      }
      if (plan && (!plan.version || plan.version < 1 || !Number.isSafeInteger(plan.version))) {
        setError({ message: t('aiOps.referenceUnavailable') });
        return;
      }
      const response = await (plan && plan.version
        ? saveOpsPlan(input, plan.id, { version: plan.version, ...(input.autoApproveLevels && { approvalRevision: plan.approvalRevision }) })
        : saveOpsPlan(input, undefined, { key: submissionKey, draftVersion: draft?.version })).catch(() => null);
      const rejected = response && response.code >= 400 && response.code < 500 && response.code !== 408
        && businessErrorCode(response) !== 'AI_OPS_IDEMPOTENCY_CONFLICT';
      if (rejected && !plan) submission.clear();
      if (!current()) return;
      if (rejected) {
        const code = businessErrorCode(response);
        if (code === 'CHAT_DRAFT_CHANGED') card?.onConflict?.();
        const message = operationError(t, response, 'aiOps.saveFailed');
        if (code === 'AI_OPS_NAME_INVALID') showFieldError('name', message);
        else if (code === 'AI_OPS_OBJECTIVE_INVALID') showFieldError('objective', message);
        else if (code === 'AI_OPS_PLAN_CHANGED' && input.autoApproveLevels) setError({ message: t('opsPlanForm.approvalChanged') });
        else if (code === 'AI_OPS_NOTIFY_CHANNELS_INVALID') showFieldError('notifyChannels', message);
        else if (code === 'AI_OPS_NETWORK_TARGET_INVALID' || code === 'AI_OPS_NETWORK_TARGETS_INVALID') showFieldError('networkTargets', message);
        else if (code === 'AI_OPS_NETWORK_PROBE_NOT_FOUND') showFieldError('probeIds', message);
        else if (code === 'AI_OPS_TARGET_LIMIT') showFieldError(type !== 'network' ? 'targetIds'
          : primaryAddress ? 'networkTargets' : 'probeIds', t('opsPlanForm.limit'));
        else if (code === 'AI_OPS_HOST_UNAVAILABLE' || code === 'AI_OPS_CLUSTER_NOT_FOUND') {
          targetCatalog.reload();
          showFieldError('targetIds', message);
        } else if (networkProbes.length && (code === 'AI_OPS_NETWORK_BINDING_INVALID' || code === 'AI_OPS_NETWORK_HOST_UNAVAILABLE')) {
          showFieldError(['bindings', String(networkProbes[0].probeId)], t('aiOps.bindingUnavailable'));
        } else if (card && (response.code === 409 || response.code === 412)) setError({ message: t('opsPlanForm.draftChanged') });
        else setError({ message });
        return;
      }
      if (response?.code !== 200 || !validReceipt(response.data)) {
        setUnconfirmed(plan ? input : 'create');
        if (!plan) await checkSave('create');
        return;
      }
      if (!plan) submission.clear();
      setCheckedPlan(response.data);
      saved(response.data);
    } finally {
      saveInFlight.current = false;
      if (current()) setSaving(false);
    }
  };

  const saveLabel = card && similar.matches.length ? 'opsPlanForm.createAnyway' : card && enabled ? 'opsPlanForm.create'
    : !autoConfigure && (!plan || plan.autoConfigure !== false) ? 'aiOps.saveAndOpenRules'
    : !enabled ? 'aiOps.savePaused' : startsAi ? 'aiOps.saveAndInitialize' : 'common.save';
  const networkAddress = <OpsFormField name="networkTargets" fieldId={fieldId('networkTargets')} label={t('aiOps.planView.networkTargets')}
    hint={t('aiOps.planView.networkTargetsHint')} required={addressRequired}
    dependencies={['probeIds']} rules={[{ validator: (_, targets?: string[]) => (
      !primaryAddress || (legacyMonitors && form.getFieldValue('probeIds')?.length) || addresses(targets).length
        ? Promise.resolve() : Promise.reject(new Error(t('aiOps.networkAddressesRequired')))
    ) }, { type: 'array', max: 50, message: t('opsPlanForm.limit') }]}>
    <Select aria-label={t('aiOps.planView.networkTargets')} mode="tags" maxCount={50} placeholder="https://example.com/health" />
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
          value, label: `#${value}${probes.data && !paged && !probes.error ? ` · ${t('aiOps.referenceUnavailable')}` : ''}`,
        }))]} />
    </OpsFormField>
    {paged && probes.data && <Pagination simple size="small" current={probes.data.page} pageSize={probes.data.size}
      total={probes.data.total} showSizeChanger={false} onChange={page => {
        setRetainedMonitors(networkMonitors.filter(probe => selectedProbeIds.includes(probe.id)));
        setProbePage(page);
      }} />}
    {probes.data && !paged && !probes.error && !probeOptions.length && <Alert className="ops-no-monitors" showIcon type="info"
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
  const recovery = unconfirmed && <Alert className="ops-form-error ops-plan-recovery" type={checkedPlan ? 'success' : 'warning'} showIcon
    title={checkedPlan ? <Link to={opsPlanPath(checkedPlan.id, checkedPlan.autoConfigure === false ? 'rules' : undefined, plansPage)}
      onClick={close}>{maskChatSecrets(checkedPlan.name)}</Link> : t('aiOps.saveOutcomeUnknown')}
    action={!checkedPlan && <>
      <Button size="small" aria-label={t('aiOps.checkSave')} loading={checkingSave}
        onClick={() => void checkSave()}>{t('aiOps.checkSave')}</Button>
      {!card && !plan && <Button size="small" type="link" disabled={checkingSave || saving} onClick={() => {
        submission.startNew();
        form.setFieldValue('autoApproveLevels', []);
        draftState.refresh();
        setUnconfirmed(undefined);
        setCheckedPlan(undefined);
        setCheckError(false);
      }}>{submission.copy.newRequest}</Button>}
    </>}
    description={checkError ? t('aiOps.plansUnavailable') : checkedPlan === null && <>{t('aiOps.saveNotFound')}{' '}
      {plan && <Button type="link" onClick={() => setUnconfirmed(undefined)}>{t('common.edit')}</Button>}
    </>} />;
  const fields = <Form form={form} name={formName} layout="vertical" className="ops-form" disabled={disabled}
      initialValues={initial} onFinish={submit}
      onFinishFailed={({ errorFields, outOfDate }) => {
        if (outOfDate) return;
        const fields = errorFields.map(field => field.name);
        fields.forEach(revealField);
        setError({ message: t('opsPlanForm.invalid'), fields });
      }}
      onValuesChange={(changed: Partial<PlanFields>) => {
        if (changed.targetType) switchScope(changed.targetType);
        draftState.refresh();
        if (error) setError(undefined);
        if ('autoApproveLevels' in changed) {
          if (exclusions) {
            const excluded = defaults.autoApproveLevels?.filter(level => !changed.autoApproveLevels?.includes(level));
            try {
              if (excluded?.length) sessionStorage.setItem(exclusions, excluded.join(','));
              else sessionStorage.removeItem(exclusions);
            } catch {
              // Submission already requires tab storage for the idempotency reservation.
            }
          }
        } else editCard(modelSelection, 'targetIds' in changed || 'targetType' in changed || 'networkTargets' in changed);
      }}>
      {error && <div ref={summary} tabIndex={-1} className="ops-form-error ops-plan-summary">
        <Alert showIcon type="error" title={error.message} description={error.fields && <ul>{error.fields.map(name => {
          const path = Array.isArray(name) ? name : [name];
          return <li key={path.join('.')}><a href={`#${fieldId(path.join('_'))}`} onClick={event => {
            event.preventDefault();
            focusField(name);
          }}>{fieldLabels[path[0]]}</a></li>;
        })}</ul>} />
      </div>}
      {((type === 'agent' && hosts.error) || (type === 'cluster' && clusters.error)
         || showMonitors && probes.error || (advanced || externalChannels) && config.error) && <Alert showIcon type="warning" title={t('aiOps.optionsUnavailable')}
         action={<Button size="small" onClick={() => { hosts.reload(); clusters.reload(); probes.reload(); config.reload(); }}>{t('common.retry')}</Button>} />}
      <Form.Item name="name" label={t('aiOps.name')} rules={[{ required: !!plan, whitespace: !!plan, max: 128 }]}>
        <Input maxLength={128} placeholder={plan ? undefined : t('aiOps.planView.nameHint')} />
      </Form.Item>
      {card ? <div className="ops-card-setup">{t('aiOps.setupMethod')} · {t('aiOps.aiSetup')}</div>
        : <OpsFormField name="autoConfigure" label={t('aiOps.setupMethod')} hint={t('aiOps.manualSetupHint')}>
        <Radio.Group aria-label={t('aiOps.setupMethod')} options={[
          { value: true, label: t('aiOps.aiSetup') },
          { value: false, label: t('aiOps.manualSetup') },
        ]} />
      </OpsFormField>}
      <ModelSettingsControls catalog={catalog} value={modelSelection} disabled={disabled} onChange={next => {
        selectModel(next);
        if (error) setError(undefined);
        editCard(next);
      }} />
      <Form.Item name="autoApproveLevels">
        <OpsApprovalField key={submissionKey} disabled={disabled || approvalBlocked}
          scriptLevels={nextScriptLevels(approvalLevels, plan?.autoApproveLevels, plan?.incidentScriptLevels)} />
      </Form.Item>
      {checkSelection && catalog.status !== 'loading' && <Alert showIcon type="warning" className="ops-setup-blocked"
        title={t('opsPlanForm.modelUnavailable')} />}
      {setupBlocked && <Alert showIcon type="warning" className="ops-setup-blocked"
        title={t(readiness?.aiEnabled ? 'workspace.aiNotConfiguredTitle' : 'workspace.aiDisabledTitle')}
        action={<Button size="small" onClick={() => requestSettings('ai')}>{t('workspace.aiOpenSettings')}</Button>} />}
      {staleVersion != null && !targets.length && <Alert showIcon type="warning" className="ops-setup-blocked"
        title={t('opsPlanForm.staleTargets')} />}
      {card && exceedsLimit && <Alert showIcon type="warning" className="ops-setup-blocked" title={t('opsPlanForm.limit')} />}
      <div className="ops-target-fields">
        <Form.Item name="targetType" label={t('aiOps.targetType')}>
          <Select options={[
            { value: 'agent', label: t('aiOps.hosts') },
            { value: 'cluster', label: t('aiOps.clusters') },
            { value: 'network', label: t('aiOps.networkOnly') },
          ]} />
        </Form.Item>
        {type !== 'network' && <Form.Item key={type} name="targetIds" label={t(type === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts')}
          rules={[{ required: true, type: 'array', min: 1, message: t(type === 'cluster' ? 'task.pleaseSelectCluster' : 'task.pleaseSelectHost') },
            { type: 'array', max: 50, message: t('opsPlanForm.limit') },
            { validator: (_, ids?: string[]) => {
              if (!ids?.length || plan?.targetType === type && sameSelection(ids, plan.targetIds)) return Promise.resolve();
              return targetCatalog.stale || ids.some(id => !targetOptions.some(option => option.value === id))
                ? Promise.reject(new Error(t('aiOps.feedback.targetUnavailable'))) : Promise.resolve();
            } }]}
          extra={unavailableTargets.length && !targetCatalog.loading && !targetCatalog.error
            ? <div className="ops-catalog-hint">{t('aiOps.feedback.targetUnavailable')}
              <Button type="link" size="small" onClick={targetCatalog.reload}>{t('common.refresh')}</Button>
            </div> : !targetOptions.length && targetCatalog.data && !targetCatalog.error
             ? <CatalogHint reload={targetCatalog.reload} /> : undefined}>
          <Select mode="multiple" maxCount={50} showSearch={{ optionFilterProp: 'label' }} loading={targetCatalog.loading}
            onOpenChange={open => { if (open && card && type === 'agent') hosts.reload(); }}
            placeholder={t(type === 'cluster' ? 'task.pleaseSelectCluster' : 'task.pleaseSelectHost')}
            options={targetOptions} />
        </Form.Item>}
      </div>
      {primaryAddress && networkAddress}
      {primaryMonitor && networkChecks}
      {card && <TargetSource draft={card.draft} scope={type} targets={targets} edited={targetEditVersion === card.draft.version} />}
      <OpsFormField name="objective" fieldId={fieldId('objective')} label={t('aiOps.objective')} rules={[{ required: true, whitespace: true, max: 4000 }]}>
        <Input.TextArea aria-label={t('aiOps.objective')} placeholder={type === 'network' ? undefined : t('aiOps.objectiveExample')} rows={3} maxLength={4000} />
      </OpsFormField>
      <Form.Item className="ops-switch-field" name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
      {invalidChannels && !config.loading && !config.error && <Alert showIcon type="warning" title={t('opsPlanForm.channelsUnavailable')}
        action={<Button size="small" onClick={() => focusField('notifyChannels')}>{t('common.edit')}</Button>} />}
      <details ref={advancedSection} className="ops-raw ops-advanced" onToggle={event => setAdvanced(event.currentTarget.open)}>
        <summary>{t('settingsDialog.advanced')}</summary>
        {legacyAddresses && !primaryAddress && <div hidden={!advanced}>{networkAddress}</div>}
        {legacyMonitors && !primaryMonitor && <details ref={legacySection}
          className="ops-raw ops-existing-monitors">
          <summary>{t('aiOps.linkNetworkMonitors')}</summary>
          {networkChecks}
        </details>}
        <OpsFormField name="notifyChannels" fieldId={fieldId('notifyChannels')} label={t('monitor.notifyChannels')}
          hint={config.data && !config.error && channelOptions.length === 1 ? t('aiOps.noExternalChannels') : undefined}>
          <Select aria-label={t('monitor.notifyChannels')} mode="multiple" loading={config.loading} options={channelOptions}
            onOpenChange={open => { if (open) config.reload(); }} />
        </OpsFormField>
        <Button type="link" size="small" onClick={() => requestSettings('channels')}>{t('aiOps.manageChannels')}</Button>
        <OpsFormField name="notifyCompleted" fieldId={fieldId('notifyCompleted')} label={t('aiOps.notifyCompleted')} valuePropName="checked">
          <Switch aria-label={t('aiOps.notifyCompleted')} />
        </OpsFormField>
      </details>
      <div className="ops-plan-hint" role="status" aria-atomic="true">
        <strong>{t(notifyCompleted ? 'aiOps.notifyRecoveryOn' : 'aiOps.notifyRecoveryOff')}</strong>
        <div>{t('aiOps.notifyInApp')}</div>
        <div>{t(externalChannels ? 'aiOps.notifyExternalSelected' : 'aiOps.notifyExternalNone')}</div>
      </div>
    </Form>;
  if (card) return <div className="ops-editor ops-plan-card">
    {fields}
    <ProposedScope scope={type} targets={targets} options={targetOptions} hintId={fieldId('tcpScope')} />
    {similar.loading && <div className="ops-plan-hint" role="status">{t('opsPlanForm.checking')}</div>}
    {similar.error && <Alert type="warning" showIcon title={t('aiOps.plansUnavailable')}
      action={<Button size="small" onClick={similar.reload}>{t('common.retry')}</Button>} />}
    {!!similar.matches.length && <div className="ops-plan-hint" role="status">
      <strong>{t('opsPlanForm.similar')}</strong>
      <ul>{similar.matches.map(candidate => <li key={candidate.id}>
        <Link to={opsPlanPath(candidate.id)}>{t('opsPlanForm.view')} · {maskChatSecrets(candidate.name)}</Link>
        <span>{t(candidate.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}</span>
      </li>)}</ul>
    </div>}
    {recovery}
    <div className="ops-plan-card-actions">
      <Button disabled={saving || checkingSave} onClick={close}>{t('common.cancel')}</Button>
      <Button type="primary" loading={saving} disabled={saveBlocked} aria-describedby={fieldId('tcpScope')}
        onClick={() => form.submit()}>{t(saveLabel)}</Button>
    </div>
  </div>;
  return <><Modal open className="ops-editor ops-plan-modal" title={t(plan ? 'aiOps.editPlan' : 'aiOps.newPlan')} onCancel={requestClose} onOk={() => form.submit()}
    okText={t(saveLabel)} cancelText={t('common.cancel')} confirmLoading={saving} closable={!busy} cancelButtonProps={{ disabled: busy }}
    okButtonProps={{ disabled: saveBlocked || creatingMonitor }} footer={buttons => <>{recovery}{buttons}</>}
    mask={{ closable: !busy }} keyboard={!busy} width="min(640px, calc(100vw - 24px))">
    {fields}
  </Modal>
    {creatingMonitor && <MonitorProbeEditor networkOnly probes={networkMonitors} onClose={closeMonitorEditor} onSaved={selectCreatedMonitor} />}
  </>;
}
