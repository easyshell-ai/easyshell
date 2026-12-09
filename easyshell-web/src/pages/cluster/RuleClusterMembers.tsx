import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Dropdown, Grid, Input, Modal, Select, Space, Tag, Tooltip, Typography } from 'antd';
import {
  CodeOutlined,
  FileSearchOutlined,
  FolderOpenOutlined,
  MoreOutlined,
  PlusOutlined,
  PushpinOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { Link, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
import { getClusterRuleBatchHosts, pinClusterRuleHost, unpinClusterRuleHost } from '../../api/clusterRules';
import { InventoryAssetTable, inventoryPagination, useInventoryTablePreferences } from '../../components/common/InventoryAssetTable';
import type { Agent, ClusterDetailVO, ClusterFieldValue } from '../../types';
import type { ClusterRule, RuleBatch, RuleHostResult } from '../../types/clusterRules';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import { isEmptyClusterFieldValue, missingRequiredClusterFields } from './clusterCustomFields';
import { RuleEvidenceSource, RuleReason } from './RuleHostResults';
import { formatRuleTime, readRuleResponse, ruleErrorCode, ruleErrorText, RuleRequestError } from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';
import { connectionOf, HostConnection, RosterConnections, type Connection } from './ClusterConnection';
import ClusterMemberFields from './ClusterMemberFields';

type Filter = 'all' | 'fixed' | Connection;
const online = (agent: Agent) => connectionOf(agent) === 'online';
const hasGeneration = (value: number | null | undefined): value is number => Number.isSafeInteger(value) && Number(value) > 0;

export function MemberCompactMetadata({ host, showAddress }: { host: Agent; showAddress: boolean }) {
  const metadata = [host.agentVersion, showAddress ? host.ip : undefined, host.os].filter(Boolean).join(' · ');
  return metadata ? <span className="cluster-host-compact-meta" title={metadata}>{metadata}</span> : null;
}

export function MemberSystemAgent({ host }: { host: Agent }) {
  return <div className="cluster-host-system">
    <strong title={host.agentVersion}>{host.agentVersion || '—'}</strong>
    {host.os && <span title={host.os}>{host.os}</span>}
  </div>;
}

export function MemberResourceUsage({ host }: { host: Agent }) {
  const { t, i18n } = useTranslation();
  const usage = [
    { key: 'cpu', label: 'CPU', value: host.cpuUsage },
    { key: 'mem', label: t('host.memory'), value: host.memUsage },
    { key: 'disk', label: t('host.disk'), value: host.diskUsage },
  ];
  if (!online(host) || usage.every(({ value }) => !Number.isFinite(value))) return <span>—</span>;
  const percent = new Intl.NumberFormat(i18n.resolvedLanguage, { style: 'percent', maximumFractionDigits: 0 });
  return <dl className="cluster-host-resource-values">
    {usage.map(({ key, label, value }) => <div key={key}>
      <dt title={label}>{label}</dt>
      <dd>{typeof value === 'number' && Number.isFinite(value) ? percent.format(value / 100) : '—'}</dd>
    </div>)}
  </dl>;
}

export default function RuleClusterMembers({ detail, rule, reload, mutationsDisabled, openPin, onCloseEntry, onReceipt }: {
  detail: ClusterDetailVO;
  rule?: ClusterRule;
  reload: () => void;
  mutationsDisabled: boolean;
  openPin: boolean;
  onCloseEntry: () => void;
  onReceipt: (batch: RuleBatch) => void;
}) {
  const { t } = useTranslation();
  const [modal, modalContext] = Modal.useModal();
  const navigate = useNavigate();
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<Filter>('all');
  const [paging, setPaging] = useState({ current: 1, pageSize: 20 });
  const screens = Grid.useBreakpoint();
  const compact = !screens.md;
  const [selection, setSelection] = useState<string[]>([]);
  const [pin, setPin] = useState<{ host?: Agent } | null>(null);
  const [evidence, setEvidence] = useState<Agent | null>(null);
  const [unpinning, setUnpinning] = useState<string>();
  const [failure, setFailure] = useState<string | null>();
  const unpinRequest = useRef<AbortController | null>(null);
  const dialogTrigger = useRef<HTMLElement>(null);
  const pins = new Set(rule?.pinnedAgentIds ?? []);
  const term = query.trim().toLowerCase();
  const filtered = detail.agents.filter(agent => {
    if (filter === 'fixed' ? !pins.has(agent.id) : filter !== 'all' && connectionOf(agent) !== filter) return false;
    return `${agent.hostname ?? ''} ${agent.ip ?? ''} ${agent.os ?? ''} ${agent.agentVersion ?? ''} ${agent.id}`.toLowerCase().includes(term);
  });
  const currentPage = Math.min(paging.current, Math.max(1, Math.ceil(filtered.length / paging.pageSize)));
  if (currentPage !== paging.current) setPaging({ ...paging, current: currentPage });
  const setFilters = (nextQuery: string, nextFilter: Filter) => {
    setQuery(nextQuery);
    setFilter(nextFilter);
    setPaging(previous => ({ ...previous, current: 1 }));
  };
  const selectedMembers = selection.filter(id => detail.agents.some(agent => agent.id === id));
  const workspace = detail.agents.filter(agent => online(agent) && (selectedMembers.length === 0 || selectedMembers.includes(agent.id)))
    .slice(0, 10).map(agent => agent.id);
  useEffect(() => () => unpinRequest.current?.abort(), []);
  const openEvidence = (host: Agent, trigger: HTMLElement) => { dialogTrigger.current = trigger; setEvidence(host); };
  const openPinDialog = (trigger: HTMLElement, host?: Agent) => { dialogTrigger.current = trigger; setPin({ host }); };
  const restoreFocus = () => requestAnimationFrame(() => dialogTrigger.current?.focus());

  async function unpin(host: Agent) {
    if (unpinRequest.current || mutationsDisabled) return;
    const controller = new AbortController();
    unpinRequest.current = controller;
    setUnpinning(host.id);
    setFailure(undefined);
    try {
      const live = readRuleResponse(await getHostList()).find(agent => agent.id === host.id);
      if (controller.signal.aborted) return;
      if (!hasGeneration(live?.generation) || (hasGeneration(host.generation) && live.generation !== host.generation)) {
        throw new RuleRequestError('CLUSTER_CANDIDATE_CHANGED');
      }
      readRuleResponse(await unpinClusterRuleHost(detail.id, host.id, live.generation, controller.signal));
    } catch (error) {
      if (!controller.signal.aborted) setFailure(ruleErrorCode(error));
    } finally {
      if (!controller.signal.aborted) {
        unpinRequest.current = null;
        setUnpinning(undefined);
        reload();
      }
    }
  }

  const columns: ColumnsType<Agent> = [
    {
      title: t('cluster.agent.hostname'),
      key: 'hostname',
      fixed: compact ? undefined : 'left',
      ellipsis: true,
      render: (_, host) => <div className="cluster-workspace-host">
        <div className="cluster-workspace-host-head">
          <Link className="cluster-workspace-host-link" title={host.hostname || host.id} to={`/host/${encodeURIComponent(host.id)}`}>
            {host.hostname || host.id}
          </Link>
          {pins.has(host.id) && (
            <Tag icon={<PushpinOutlined />} color="blue" style={{ marginInlineEnd: 0, flex: 'none' }}>
              {t('ruleCluster.pinned')}
            </Tag>
          )}
        </div>
        {!screens.lg && <MemberCompactMetadata host={host} showAddress={compact} />}
        <ClusterMemberFields fields={detail.customFields} values={detail.memberFieldValues?.[host.id]} />
      </div>,
    },
    {
      title: t('cluster.agent.ip'),
      dataIndex: 'ip',
      key: 'ip',
      width: 132,
      responsive: ['md'],
      render: (ip: string) => <span className="cluster-host-ip">{ip || '—'}</span>,
    },
    {
      title: t('cluster.agent.status'),
      key: 'connection',
      width: compact ? 78 : 108,
      className: 'cluster-roster-connection-cell',
      render: (_, host) => <HostConnection host={host} />,
    },
    {
      title: t('inventoryDetailExperience.systemAgent'),
      key: 'systemAgent',
      width: 156,
      responsive: ['lg'],
      render: (_, host) => <MemberSystemAgent host={host} />,
    },
    {
      title: t('cluster.detail.resources'),
      key: 'resources',
      width: 174,
      responsive: ['xl'],
      render: (_, host) => <MemberResourceUsage host={host} />,
    },
    {
      title: <span className="cluster-roster-action-heading">{t('common.actions')}</span>,
      key: 'actions',
      fixed: compact ? undefined : 'right',
      width: compact ? 44 : 116,
      className: 'cluster-roster-action-cell',
      align: 'right',
      render: (_, host) => (
        <div className="cluster-row-actions">
          <Tooltip title={t('host.terminal')}>
            <Button
              type="text"
              size="small"
              className="cluster-row-quick-action"
              icon={<CodeOutlined aria-hidden />}
              aria-label={`${t('host.terminal')} · ${host.hostname || host.id}`}
              disabled={!online(host)}
              onClick={() => navigate(`/terminal/${encodeURIComponent(host.id)}`)}
            />
          </Tooltip>
          <Tooltip title={t('ruleCluster.evidence')}>
            <Button
              type="text"
              size="small"
              className="cluster-row-quick-action"
              icon={<FileSearchOutlined aria-hidden />}
              aria-label={`${t('ruleCluster.evidence')} · ${host.hostname || host.id}`}
              disabled={!rule}
              onClick={event => openEvidence(host, event.currentTarget)}
            />
          </Tooltip>
          <Dropdown trigger={['click']} menu={{
            items: [
              { key: 'terminal', icon: <CodeOutlined aria-hidden />, label: t('host.terminal'), disabled: !online(host) },
              { key: 'evidence', icon: <FileSearchOutlined aria-hidden />, label: t('ruleCluster.evidence'), disabled: !rule },
              { key: 'pin', icon: <PushpinOutlined aria-hidden />, label: t(pins.has(host.id) ? 'ruleCluster.unpin' : 'ruleCluster.pin'),
                disabled: mutationsDisabled || !!unpinning },
            ],
            onClick: ({ key }) => {
              const trigger = document.getElementById(`cluster-member-actions-${host.id}`);
              if (key === 'terminal') navigate(`/terminal/${encodeURIComponent(host.id)}`);
              if (key === 'evidence' && trigger) openEvidence(host, trigger);
              if (key === 'pin' && !pins.has(host.id) && trigger) openPinDialog(trigger, host);
              if (key === 'pin' && pins.has(host.id)) void modal.confirm({
                title: t('ruleCluster.unpin'), content: t('ruleCluster.unpinHint'),
                okText: t('ruleCluster.unpin'), cancelText: t('common.cancel'), onOk: () => unpin(host),
              });
            },
          }}>
            <Button id={`cluster-member-actions-${host.id}`} type="text" size="small" icon={<MoreOutlined aria-hidden />}
              aria-haspopup="menu" aria-label={`${t('common.actions')} · ${host.hostname || host.id}`} />
          </Dropdown>
        </div>
      ),
    },
  ];
  const table = useInventoryTablePreferences<Agent>({
    columns, preferenceKey: 'rule-cluster-members', lockedColumns: ['hostname', 'actions'], compact, size: 'middle',
  });
  const closePin = () => { setPin(null); if (openPin) onCloseEntry(); restoreFocus(); };

  return <section className="cluster-workspace-panel" aria-labelledby="cluster-roster-heading">
    {modalContext}
    <div className="cluster-workspace-panel-head">
      <div className="cluster-workspace-stack">
        <h4 id="cluster-roster-heading">{t('clusterWorkspace.roster', { count: detail.agents.length })}</h4>
        <RosterConnections agents={detail.agents} />
      </div>
      <Button icon={<PlusOutlined aria-hidden />} onClick={event => openPinDialog(event.currentTarget)}
        disabled={mutationsDisabled}>{t('ruleCluster.pin')}</Button>
    </div>
    {failure !== undefined && (
      <div style={{ padding: '12px 16px 0' }}>
        <Alert type="error" showIcon title={ruleErrorText(t, failure)} />
      </div>
    )}
    <div className="cluster-workspace-toolbar">
      <Input aria-label={t('cluster.addHosts.search')} placeholder={t('cluster.addHosts.search')} allowClear
        className="cluster-workspace-search" prefix={<SearchOutlined aria-hidden />}
        value={query} onChange={event => setFilters(event.target.value, filter)} />
      <Select<Filter> aria-label={t('ruleCluster.memberFilter')} value={filter} onChange={value => setFilters(query, value)} popupMatchSelectWidth={false} options={[
        { value: 'all', label: t('host.filterAll') },
        { value: 'online', label: t('cluster.agent.online') },
        { value: 'offline', label: t('cluster.agent.offline') },
        { value: 'unknown', label: t('clusterWorkspace.connectionUnknown') },
        { value: 'fixed', label: t('ruleCluster.pinned') },
      ]} />
      {(query.trim() || filter !== 'all') && <Button onClick={() => setFilters('', 'all')}>
        {t('inventoryDetailExperience.clearFilters')}
      </Button>}
      <div className="cluster-workspace-table-tools">
        {workspace.length > 0 && <Dropdown trigger={['click']} menu={{ items: [
          { key: 'terminal', icon: <CodeOutlined aria-hidden />, label: t('cluster.detail.openTerminals') },
          { key: 'files', icon: <FolderOpenOutlined aria-hidden />, label: t('cluster.detail.openFiles') },
        ], onClick: ({ key }) => navigate(`/${key}?hosts=${workspace.map(encodeURIComponent).join(',')}`) }}>
          <Button aria-haspopup="menu">{t('clusterWorkspace.hostTools')}</Button>
        </Dropdown>}
        {table.settingsTrigger}
      </div>
    </div>
    <div className="cluster-roster-table-wrap">
      <InventoryAssetTable<Agent> {...table.tableProps} className="cluster-roster-table" tableLayout="fixed" rowKey="id" dataSource={filtered}
        pagination={inventoryPagination({ current: currentPage, pageSize: paging.pageSize, total: filtered.length, compact,
          onChange: (current, pageSize) => setPaging({ current, pageSize }) })}
        locale={{ emptyText: t(detail.agents.length ? 'host.noMatchingRecords' : 'clusterWorkspace.noRuleMembers') }}
        rowSelection={{ columnWidth: compact ? 34 : 44, fixed: !compact, selectedRowKeys: selectedMembers,
          onChange: keys => setSelection(keys.map(String)), preserveSelectedRowKeys: true }} />
    </div>
    {(pin || openPin) && !mutationsDisabled && <RulePinDialog detail={detail} pinned={pins} initialHost={pin?.host}
      onClose={closePin} onChanged={reload} />}
    {evidence && <MemberEvidence key={evidence.id} clusterId={detail.id} pickedHost={evidence}
      host={detail.agents.find(agent => agent.id === evidence.id)} pinned={pins.has(evidence.id)} batch={rule?.latestSuccessfulBatch ?? null}
      onClose={() => { setEvidence(null); restoreFocus(); }} onReceipt={batch => { setEvidence(null); onReceipt(batch); }} />}
  </section>;
}

function RulePinDialog({ detail, pinned, initialHost, onClose, onChanged }: {
  detail: ClusterDetailVO;
  pinned: Set<string>;
  initialHost?: Agent;
  onClose: () => void;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const { result, retry } = useRuleQuery(getHostList);
  const [selected, setSelected] = useState(initialHost?.id);
  const [fields, setFields] = useState<Record<string, ClusterFieldValue>>({});
  const [error, setError] = useState<string | null>();
  const [saving, setSaving] = useState(false);
  const controller = useRef<AbortController | null>(null);
  const options = (result?.data ?? []).filter(host => hasGeneration(host.generation) && !pinned.has(host.id)
    && host.lifecycleState !== 'DELETING' && !host.lifecyclePending);
  const host = options.find(agent => agent.id === selected);
  const existing = detail.agents.some(agent => agent.id === selected);
  const definitions = existing ? [] : detail.customFields ?? [];
  useEffect(() => () => controller.current?.abort(), []);

  const submit = async () => {
    if (!host || !hasGeneration(host.generation) || controller.current) return;
    if (initialHost?.id === host.id && hasGeneration(initialHost.generation) && initialHost.generation !== host.generation) {
      setError('CLUSTER_CANDIDATE_CHANGED');
      return;
    }
    if (missingRequiredClusterFields(definitions, fields).length > 0) {
      setError('RULE_FIELDS_INVALID');
      return;
    }
    const operation = new AbortController();
    controller.current = operation;
    setSaving(true);
    setError(undefined);
    try {
      const values = Object.fromEntries(Object.entries(fields).filter(([key, value]) =>
        definitions.some(field => String(field.id) === key) && !isEmptyClusterFieldValue(value)));
      const response = await pinClusterRuleHost(detail.id, host.id, host.generation,
        Object.keys(values).length ? values : undefined, operation.signal);
      if (operation.signal.aborted) return;
      readRuleResponse(response);
      onChanged();
      onClose();
    } catch (failure) {
      if (!operation.signal.aborted) {
        setError(ruleErrorCode(failure));
        onChanged();
      }
    } finally {
      if (!operation.signal.aborted) {
        controller.current = null;
        setSaving(false);
      }
    }
  };

  return <Modal open title={t('ruleCluster.pin')} onCancel={saving ? undefined : onClose} onOk={() => void submit()}
    okText={t('ruleCluster.pin')} cancelText={t('common.cancel')} confirmLoading={saving}
    okButtonProps={{ disabled: !host }} cancelButtonProps={{ disabled: saving }}
    closable={!saving} keyboard={!saving} mask={{ closable: !saving }}
    width="min(580px, calc(100vw - 24px))">
    <div className="cluster-rule-stack" style={{ marginTop: 8 }}>
      <div className="cluster-workspace-note">{t('ruleCluster.pinHint')}</div>
      {error !== undefined && <Alert type="error" showIcon title={ruleErrorText(t, error)} />}
      {result && !result.data && <Alert type="error" showIcon title={t('cluster.addHosts.loadFailed')}
        action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
      <label className="cluster-rule-label">
        <span>{t('cluster.agent.hostname')}</span>
        <Select<string> aria-label={t('cluster.agent.hostname')} value={host?.id} disabled={saving || !result?.data}
          loading={!result} placeholder={t('cluster.customFields.selectPlaceholder')} showSearch={{ optionFilterProp: 'label' }}
          options={options.map(agent => ({ value: agent.id, label: `${agent.hostname || agent.id}${agent.ip ? ` · ${agent.ip}` : ''}` }))}
          onChange={id => { setSelected(id); setFields({}); setError(undefined); }} />
      </label>
      {host && definitions.length > 0 && (
        <div className="cluster-add-host-fields">
          <Typography.Text strong style={{ display: 'block', marginBottom: 10 }}>
            {t('cluster.customFields.newHostValues')}
          </Typography.Text>
          <ClusterCustomFieldInputs fields={definitions} values={fields} disabled={saving} onChange={setFields} />
        </div>
      )}
    </div>
  </Modal>;
}

function MemberEvidence({ clusterId, pickedHost, host, pinned, batch, onClose, onReceipt }: {
  clusterId: number;
  pickedHost: Agent;
  host?: Agent;
  pinned: boolean;
  batch: RuleBatch | null;
  onClose: () => void;
  onReceipt: (batch: RuleBatch) => void;
}) {
  const { t, i18n } = useTranslation();
  const agentId = pickedHost.id;
  const batchId = batch?.id;
  const load = useCallback(async (signal: AbortSignal) => {
    let data: RuleHostResult | null = null;
    if (batchId !== undefined) {
      const size = 100;
      for (let page = 1; !signal.aborted; page += 1) {
        const response = readRuleResponse(await getClusterRuleBatchHosts(clusterId, batchId, page, size, signal));
        data = response.items.find(item => item.agentId === agentId) ?? null;
        if (data || page * size >= response.total) break;
      }
    }
    return { code: 200, message: '', data };
  }, [agentId, batchId, clusterId]);
  const { result, retry } = useRuleQuery(load);
  const recorded = result?.data;
  return <Modal open
    footer={<Space>
      {batch && <Button onClick={() => onReceipt(batch)}>{t('ruleCluster.actualReceipt')}</Button>}
      <Button type="primary" onClick={onClose}>{t('common.close')}</Button>
    </Space>}
    title={t('ruleCluster.evidenceFor', { host: pickedHost.hostname || agentId })}
    onCancel={onClose} width="min(560px, calc(100vw - 24px))">
    <div className="cluster-rule-stack" style={{ marginTop: 8 }}>
      <Space wrap size={6}>
        {host && <HostConnection host={host} />}
        <Tag style={{ marginInlineEnd: 0 }}>{t(host ? 'ruleCluster.currentMember' : 'ruleCluster.unknownOutside')}</Tag>
        {pinned && <Tag icon={<PushpinOutlined />} color="blue" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.pinned')}</Tag>}
      </Space>
      {!result && <div role="status" className="cluster-workspace-muted">{t('common.loading')}</div>}
      {result?.error !== undefined && <Alert type="warning" showIcon title={ruleErrorText(t, result.error)}
        action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
      {recorded ? (
        <div className="cluster-result-card">
          <div className="cluster-result-card-head">
            <Typography.Text strong>{t('ruleCluster.recordedEvidence')}</Typography.Text>
            <Space wrap size={4}>
              <Tag color={recorded.decision === 'UNKNOWN' ? 'warning' : recorded.decision === 'MATCH' ? 'success' : undefined} style={{ marginInlineEnd: 0 }}>
                {t(`classification.decision.${recorded.decision}`)}
              </Tag>
              {recorded.impact === 'UNKNOWN' && recorded.member && (
                <Tag color="warning" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.unknownRetained')}</Tag>
              )}
            </Space>
          </div>
          {recorded.reason && <div className="cluster-result-reason"><RuleReason code={recorded.reason} /></div>}
          {(recorded.source || recorded.observedAt) && (
            <div className="cluster-result-meta">
              {recorded.source && <RuleEvidenceSource source={recorded.source} />}
              {recorded.source && recorded.observedAt ? ' · ' : ''}
              {recorded.observedAt && `${t('hostFacts.observed')}: ${formatRuleTime(recorded.observedAt, i18n.language)}`}
            </div>
          )}
        </div>
      ) : result?.data === null && (
        <div className="cluster-workspace-note">{t('ruleCluster.noRecordedEvidence')}</div>
      )}
      <div>
        <Link to={`/host/${encodeURIComponent(agentId)}`}>{t('ruleCluster.viewCurrentFacts')}</Link>
      </div>
    </div>
  </Modal>;
}
