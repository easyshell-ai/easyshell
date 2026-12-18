import { useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Form, Input, Modal, Select, Space, Tag, Typography, message } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getAgentDefaults } from '../../api/agent';
import { observeHosts, type BusinessFormProps, type DraftFields } from '../../api/businessDrafts';
import type { SecurityScan } from '../../api/security';
import { useVerifiedSession, type VerifiedSession } from '../../contexts/verifiedSession';
import type { Agent, AiChatSession, AiModelSettings } from '../../types';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useWorkspaceModels } from '../../hooks/useWorkspaceModels';
import { approvalRequest, useAutoApprovePolicy } from '../../hooks/useAutoApprovePolicy';
import HelpTip from '../../components/common/HelpTip';
import { ModelSettingsControls } from '../ai/ModelSettingsField';
import OpsFormField from '../ai/OpsFormField';
import HostIdentity from './HostIdentity';
import { agentToPeer, buildHostIdentityMap, matchesHostQuery, resolveHostIdentity, targetToPeer } from './hostIdentity';
import { resolveScanStatusPresentation } from './scanStatus';
import { securityScanDetailPath } from './securityNavigation';
import { useScanLaunch } from './useScanLaunch';
import './security.css';
import ScanAutoApproveField from './ScanAutoApproveField';

export interface ScanLaunchDialogProps {
  open: boolean;
  onClose: () => void;
  hosts?: Agent[];
  /** Legacy embeddings only; an investigation always uses a dedicated session. */
  sessions?: AiChatSession[];
  defaultAiSessionId?: string | null;
  onOpenChat?: (scan: SecurityScan) => void;
  onLaunched?: (scan: SecurityScan) => void;
}

interface LaunchFields {
  clusterIds?: number[];
  objective: string;
  scope?: string;
  agentKey?: string;
}

export default function ScanLaunchDialog(props: ScanLaunchDialogProps) {
  const session = useVerifiedSession();
  const navigate = useNavigate();
  if (!props.open || !session) return null;
  const openDetail = (id: number) => {
    props.onClose();
    navigate(securityScanDetailPath(id));
  };
  return <LaunchForm key={`${session.epoch}:${session.userId}`} {...props} session={session}
    openDetail={openDetail} onLaunched={scan => {
      if (!props.onLaunched) return openDetail(scan.id);
      props.onClose();
      props.onLaunched(scan);
    }} />;
}

export function ScanCardForm(card: BusinessFormProps) {
  const session = useVerifiedSession();
  if (!session || card.draft.type !== 'SECURITY_SCAN' || card.draft.businessId != null) return null;
  return <LaunchForm key={`${session.epoch}:${session.userId}:${card.draft.id}`} session={session} card={card} onClose={card.onCancel} />;
}

function LaunchForm({ onClose, hosts, onLaunched, openDetail, session, card }: Pick<ScanLaunchDialogProps,
  'onClose' | 'hosts' | 'onLaunched'> & {
    session: VerifiedSession;
    card?: BusinessFormProps;
    openDetail?: (id: number) => void;
  }) {
  const { t } = useTranslation();
  const { isCurrent, outcome, error, setError, stage, submit, recheck, copy, startNew, newRequest, submissionKey } =
    useScanLaunch({ session, card, onLaunched });
  const { policy, setPolicy, ready } = useAutoApprovePolicy(undefined, true, undefined, submissionKey);
  const locked = !!stage || !!outcome;
  const uid = useId();
  const formId = `scan-launch-${uid}`;
  const fieldId = (name: string) => `${card ? formId : 'security-scan'}-${name}`;
  const [form] = Form.useForm<LaunchFields>();
  const [initial] = useState(() => card?.draft.fields ?? {});
  const summary = useRef<HTMLDivElement>(null);
  const changes = useRef(0);
  const submitted = useRef(0);
  useLayoutEffect(() => {
    if (error) summary.current?.focus();
  }, [error]);

  const hostList = useOpsResource(getHostList, undefined, !hosts);
  const hostsLoading = !hosts && hostList.loading;
  const clusters = useOpsResource(getClusterList);
  const agents = useOpsResource(getAgentDefaults);
  const hostChoices = useMemo(() => hosts ?? hostList.data ?? [], [hosts, hostList.data]);
  const hostPeerMap = useMemo(() => buildHostIdentityMap(hostChoices.map(agentToPeer)), [hostChoices]);
  const online = useMemo(() => new Set(hostChoices.filter(host => host.connected ?? host.status === 1)
    .map(host => host.id)), [hostChoices]);
  const eligibleAgents = agents.data?.slots.filter(slot => slot.canBePrimary) ?? [];
  const agentKey = Form.useWatch('agentKey', form) ?? initial.agentKey ?? '';
  const validAgent = !agentKey || eligibleAgents.some(slot => slot.key === agentKey);

  const catalog = useWorkspaceModels();
  const [model, setModel] = useState<AiModelSettings>(() => ({
    provider: initial.provider, model: initial.model, reasoningEffort: initial.reasoningEffort,
  }));
  const matches = catalog.groups.flatMap(group => group.models).filter(item => model.provider
    ? item.provider === model.provider && item.model === model.model
    : !!model.model && (item.model === model.model || item.label === model.model));
  const validModel = (!model.provider && !model.model) || matches.length === 1;
  const settings = matches.length === 1 ? { ...model, provider: matches[0].provider, model: matches[0].model } : model;

  const staleVersion = card?.draft.staleTargets ? card.draft.version : undefined;
  const [selection, setSelection] = useState<{
    ids: string[]; status: 'ready' | 'pending' | 'failed'; reselected?: number;
  }>(() => ({
    ids: staleVersion != null || initial.targetType === 'cluster' ? [] : [...new Set(initial.targetIds)],
    status: 'ready',
  }));
  const selectionRevision = useRef(0);
  const observed = useRef<DraftFields['expectedGenerations']>(undefined);
  useLayoutEffect(() => {
    if (staleVersion != null) {
      selectionRevision.current++;
      observed.current = undefined;
    }
  }, [staleVersion]);
  const stale = staleVersion != null && staleVersion !== selection.reselected;
  const targets = stale ? [] : selection.ids;
  const validTargets = targets.length > 0 && targets.length <= 50 && targets.every(id => online.has(id));
  const canSubmit = !locked && ready && validModel && validAgent && validTargets && selection.status === 'ready';

  function edit(ids = targets, next = settings) {
    changes.current++;
    setError(null);
    if (!card) return;
    const { objective, scope, agentKey } = form.getFieldsValue();
    card.onEdit({
      objective, scope, agentKey, targetType: 'agent', targetIds: ids,
      ...(ids.length > 0 && observed.current && { expectedGenerations: observed.current }),
      provider: next.provider, model: next.model, reasoningEffort: next.reasoningEffort,
    });
  }

  function selectHosts(ids: string[]) {
    selectionRevision.current++;
    form.setFieldValue('clusterIds', []);
    observed.current = observeHosts(ids, hostChoices, observed.current);
    setSelection({ ids, status: 'ready', reselected: staleVersion });
    edit(ids);
  }

  // The cluster shortcut replaces hosts. Only the newest result may update the
  // selection; read current model settings when the asynchronous edit completes.
  const latestEdit = useRef(edit);
  useLayoutEffect(() => { latestEdit.current = edit; });
  async function applyClusters(ids: number[]) {
    const request = ++selectionRevision.current;
    observed.current = undefined;
    setSelection({ ids: [], status: ids.length ? 'pending' : 'ready', reselected: staleVersion });
    edit([]);
    if (!ids.length) return;
    try {
      const members = await Promise.all([...new Set(ids)].map(async id => {
        const response = await getClusterDetail(id);
        if (response.code !== 200 || response.data?.id !== id || !Array.isArray(response.data.agents)) {
          throw new Error('CLUSTER_UNAVAILABLE');
        }
        return response.data.agents;
      }));
      if (!isCurrent() || request !== selectionRevision.current) return;
      const unique = [...new Set(members.flat().map(member => member.id))];
      const next = unique.filter(id => online.has(id)).slice(0, 50);
      observed.current = observeHosts(next, hostChoices);
      setSelection({ ids: next, status: 'ready', reselected: staleVersion });
      latestEdit.current(next);
      const skipped = unique.length - next.length;
      if (skipped) message.warning(t('security.invest.launch.clusterSkipped', { count: skipped }));
    } catch {
      if (isCurrent() && request === selectionRevision.current) {
        setSelection({ ids: [], status: 'failed' });
      }
    }
  }

  function confirm(fields: LaunchFields) {
    if (!canSubmit || submitted.current !== changes.current) return;
    const autoApprove = approvalRequest(policy);
    void submit({
      objective: fields.objective.trim(),
      scope: fields.scope?.trim() || undefined,
      targetAgentIds: [...targets],
      ...(fields.agentKey && { agentKey: fields.agentKey }),
      ...(settings.provider && { provider: settings.provider, model: settings.model }),
      ...(settings.reasoningEffort && { reasoningEffort: settings.reasoningEffort }),
      ...(autoApprove && { autoApprove }),
    });
  }

  const recovery = outcome?.kind === 'recovery' ? outcome : undefined;
  const unconfirmed = outcome?.kind === 'unconfirmed';
  const handleClose = () => { if (!stage) onClose(); };
  const size = card ? 'middle' : 'large';
  const footer = <div className="security-launch-footer">
    <Button size={size} onClick={handleClose} disabled={!!stage}>
      {outcome ? t('security.scan.close') : t('security.scan.cancel')}
    </Button>
    {(unconfirmed || recovery?.unknown) && (
      <Button type={unconfirmed ? 'primary' : 'default'} size={size} loading={!!stage} onClick={() => void recheck()}>
        {t('security.invest.launch.recovery.recheckStatus')}
      </Button>
    )}
    {!card && (unconfirmed || recovery?.unknown) && (
      <Button size={size} disabled={!!stage} onClick={startNew}>{newRequest}</Button>
    )}
    {recovery && <Button type="primary" size={size} disabled={!!stage}
      onClick={() => openDetail?.(recovery.scan.id)} data-testid="security-recovery-open-detail">
      {t('security.invest.launch.recovery.openDetail')}
    </Button>}
    {!outcome && <Button type="primary" size={size} loading={!!stage} disabled={!canSubmit}
      htmlType="submit" form={formId} aria-label={t('security.invest.launch.submit')} data-testid="security-launch-submit">
      {t('security.invest.launch.submit')}
    </Button>}
  </div>;

  const help = <HelpTip interactive popoverTitle={t('security.invest.launch.safetyTitle')}
    title={<div className="security-launch-help">
      <div>{t('security.invest.launch.safetyNote')}</div>
      <div>{t('security.invest.launch.autoSessionNote')}</div>
    </div>} />;
  const content = recovery ? <RecoveryResult {...recovery} registered={copy.registered} /> : (
    <div className="security-launch-form">
      <Form id={formId} name={formId} form={form} layout="vertical" disabled={locked} clearOnDestroy
        initialValues={{ objective: initial.objective, scope: initial.scope, agentKey: initial.agentKey ?? '' }}
        onSubmitCapture={() => { submitted.current = changes.current; }}
        onFinish={confirm}
        onFinishFailed={({ outOfDate }) => {
          if (!outOfDate && !locked) setError({ title: t('security.scan.errors.required'), field: fieldId('objective') });
        }}
        onValuesChange={changed => {
          if ('clusterIds' in changed) void applyClusters(changed.clusterIds ?? []);
          else edit();
        }}>
        {error && <div tabIndex={-1} ref={summary} data-testid="security-launch-error">
          <Alert type="error" showIcon title={error.title} description={error.field
            ? <Button type="link" onClick={() => document.getElementById(error.field!)?.focus()}>
                {t('security.invest.launch.objectiveLabel')}
              </Button>
            : error.detail} />
        </div>}
        {unconfirmed && <Alert type="warning" showIcon title={copy.unknown} description={copy.check} />}
        {stage && <Typography.Text type="secondary" role="status">{stage}</Typography.Text>}
        <div className="security-launch-hosts">
          <Form.Item required htmlFor={fieldId('targets')} label={t('security.invest.launch.targetsLabel')}>
            <Select
              id={fieldId('targets')}
              aria-label={t('security.invest.launch.targetsLabel')}
              value={targets} onChange={selectHosts}
              onOpenChange={open => { if (open && card) hostList.reload(); }}
              mode="multiple" showSearch maxCount={50} maxTagCount="responsive"
              style={{ width: '100%' }} loading={hostsLoading} disabled={locked}
              placeholder={t('security.invest.launch.targetsPlaceholder')}
              filterOption={(input, option) => {
                const host = hostChoices.find(item => item.id === option?.value);
                return !!host && matchesHostQuery(agentToPeer(host), input);
              }}
              options={hostChoices.map(host => {
                const identity = hostPeerMap.get(host.id) ?? resolveHostIdentity(agentToPeer(host));
                const connected = online.has(host.id);
                const statusWord = connected ? t('security.invest.host.online') : t('security.invest.host.offline');
                const modeWord = host.authMode === 'bound' ? t('hostLifecycle.modes.bound') : t('hostLifecycle.modes.legacy');
                return { value: host.id, disabled: !connected, label: `${identity.primaryText} · ${statusWord} · ${modeWord}` };
              })}
              optionRender={option => {
                const host = hostChoices.find(item => item.id === option.value);
                if (!host) return option.label;
                return <Space size={6} wrap>
                  <HostIdentity identity={hostPeerMap.get(host.id) ?? resolveHostIdentity(agentToPeer(host))} />
                  <Tag color={host.authMode === 'bound' ? 'green' : 'default'}>
                    {host.authMode === 'bound' ? t('hostLifecycle.modes.bound') : t('hostLifecycle.modes.legacy')}
                  </Tag>
                </Space>;
              }}
            />
          </Form.Item>
          {(!!clusters.data?.length || clusters.loading) && (
            <OpsFormField name="clusterIds" fieldId={fieldId('clusters')}
              label={t('security.invest.launch.clustersLabel')} hint={t('security.invest.launch.clustersHint')}>
              <Select id={fieldId('clusters')} aria-label={t('security.invest.launch.clustersLabel')}
                mode="multiple" maxTagCount="responsive" allowClear
                loading={clusters.loading || selection.status === 'pending'}
                disabled={hostsLoading || locked}
                placeholder={t('security.invest.launch.clustersPlaceholder')}
                options={clusters.data?.map(cluster => ({
                  value: cluster.id,
                  label: `${cluster.name} · ${t('security.invest.launch.clusterHostCount', { count: cluster.agentCount })}`,
                }))} />
            </OpsFormField>
          )}
        </div>
        <div className="security-launch-target-actions">
          {!!targets.length && <Typography.Text type="secondary">
            {t('security.invest.launch.selectedCount', { count: targets.length })}
          </Typography.Text>}
          {online.size > 1 && <Button size="small" type="link" onClick={() => selectHosts([...online].slice(0, 50))}
            data-testid="security-select-all-online">
            {t('security.invest.launch.selectAllOnline', { count: Math.min(online.size, 50) })}
          </Button>}
          {(!!targets.length || selection.status !== 'ready') && <Button size="small" type="link" onClick={() => selectHosts([])}>
            {t('security.invest.launch.clearSelectedHosts')}
          </Button>}
        </div>
        {(stale || (!hostsLoading && targets.length > 0 && !validTargets)) &&
          <Alert showIcon type="warning" title={copy.targets} />}
        {(selection.status === 'failed' || clusters.error) &&
          <Alert type="error" showIcon title={t('security.invest.launch.clusterLoadFailed')}
            action={clusters.error && <Button size="small" onClick={clusters.reload}>{t('security.scan.retry')}</Button>} />}
        {!hosts && hostList.error &&
          <Alert type="error" showIcon title={t('security.scan.hostsLoadFailed')}
            action={<Button size="small" onClick={hostList.reload}>{t('security.scan.retry')}</Button>} />}

        <OpsFormField name="objective" fieldId={fieldId('objective')}
          label={t('security.invest.launch.objectiveLabel')} hint={t('security.invest.launch.objectiveExamples')}
          rules={[{ required: true, whitespace: true, message: t('security.scan.errors.required') }]}>
          <Input.TextArea id={fieldId('objective')} aria-label={t('security.invest.launch.objectiveLabel')}
            autoSize={{ minRows: card ? 2 : 3, maxRows: 7 }} maxLength={2000} placeholder={t('security.invest.launch.objectivePlaceholder')} />
        </OpsFormField>
        <Form.Item name="scope" htmlFor={fieldId('scope')} label={t('security.invest.launch.scopeLabel')}>
          <Input.TextArea id={fieldId('scope')} aria-label={t('security.invest.launch.scopeLabel')}
            autoSize={{ minRows: 1, maxRows: 5 }} maxLength={2000} placeholder={t('security.invest.launch.scopePlaceholder')} />
        </Form.Item>
        <div className="security-launch-ai">
          <OpsFormField name="agentKey" fieldId={fieldId('agent')}
            label={t('security.invest.launch.agentLabel')} hint={t('security.invest.launch.agentHint')}>
            <Select id={fieldId('agent')} aria-label={t('security.invest.launch.agentLabel')}
              disabled={locked} loading={agents.loading}
              options={[
                { value: '', label: agents.data
                  ? t('security.invest.launch.agentDefaultNamed', {
                    name: agents.data.slots.find(slot => slot.key === agents.data?.defaultAgentKey)?.displayName ?? agents.data.defaultAgentKey,
                  })
                  : t('security.invest.launch.agentDefault') },
                ...eligibleAgents.map(slot => ({ value: slot.key, label: slot.displayName })),
              ]} />
          </OpsFormField>
          {agents.error && <Alert showIcon type="warning" title={t('security.invest.launch.agentLoadFailed')} />}
          {!agents.loading && !validAgent && <Alert showIcon type="warning" title={copy.selection} />}
          <ModelSettingsControls value={settings} catalog={catalog} disabled={locked} onChange={next => {
            setModel(next);
            edit(targets, next);
          }} />
          {catalog.status !== 'loading' && !validModel && <Alert showIcon type="warning" title={copy.selection} />}
        </div>
        <ScanAutoApproveField policy={policy} disabled={locked || !ready} onChange={next => {
          changes.current++;
          void setPolicy(next);
        }} />
      </Form>
    </div>
  );

  if (card) return <div className="security-launch-inline">
    <div className="security-launch-note"><span>{copy.handoff}</span>{help}</div>
    {content}
    {footer}
  </div>;
  return <Modal open className="security-launch-modal" width={680} destroyOnHidden
    title={<div className="security-launch-heading">{t('security.invest.launch.title')}{!recovery && help}</div>}
    onCancel={handleClose} closable={!stage} mask={{ closable: !stage }} footer={footer}>
    {content}
  </Modal>;
}

function RecoveryResult({ scan, unknown, error, registered }: {
  scan: SecurityScan; unknown: boolean; error?: string; registered: string;
}) {
  const { t } = useTranslation();
  const status = resolveScanStatusPresentation(scan);
  const peers = scan.targets.map(targetToPeer);
  return <div className="security-launch-result" data-testid="security-launch-recovery">
    <Alert type="warning" showIcon title={unknown
      ? t('security.invest.launch.recovery.unknownTitle', { id: scan.id })
      : t('security.invest.launch.recovery.failedTitle', { id: scan.id })}
      description={unknown ? t('security.invest.launch.recovery.unknownDesc') : registered} />
    {error && !unknown && <Alert type="error" showIcon title={error} />}
    <Descriptions size="small" column={1} bordered>
      <Descriptions.Item label={t('security.scan.scanId')}>
        <Typography.Text strong data-testid="security-scan-id">#{scan.id}</Typography.Text>
      </Descriptions.Item>
      <Descriptions.Item label={t('security.scan.status')}>
        <Tag color={status.tagColor}>{t(status.labelKey)}</Tag>
      </Descriptions.Item>
      <Descriptions.Item label={t('security.scan.session')}>
        <Typography.Text code>{scan.aiSessionId}</Typography.Text>
      </Descriptions.Item>
    </Descriptions>
    {scan.targets.length > 0 && <div>
      <Typography.Text strong>{t('security.scan.targets')}</Typography.Text>
      <ul className="security-launch-targets" data-testid="security-scan-targets">
        {scan.targets.map(target => <li key={`${target.agentId}:${target.generation ?? 'unknown'}`}>
          <Space size={6} wrap>
            <HostIdentity identity={resolveHostIdentity(targetToPeer(target), peers)} compact />
            <Tag>{t(`security.scanTargetState.${target.state}`)}</Tag>
          </Space>
        </li>)}
      </ul>
    </div>}
  </div>;
}
