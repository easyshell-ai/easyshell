import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Dropdown, Modal, Space, Tabs, Tag } from 'antd';
import {
  ArrowLeftOutlined,
  ClockCircleOutlined,
  DeleteOutlined,
  EditOutlined,
  HistoryOutlined,
  MoreOutlined,
  PauseOutlined,
  ReloadOutlined,
  TagsOutlined,
  TeamOutlined,
  ThunderboltOutlined,
  UserOutlined,
} from '@ant-design/icons';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { deleteCluster, getClusterDetail } from '../../api/cluster';
import {
  getClusterRule, getClusterRuleBatches, pauseClusterRule, refreshClusterRule, resumeClusterRule, retryClusterRule,
} from '../../api/clusterRules';
import { getTagList } from '../../api/tag';
import { getUserDirectory } from '../../api/system';
import PageShell from '../../layouts/PageShell';
import { AssetAppearanceEditModal, AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import { MiniBars } from '../../components/common/MiniCharts';
import HelpTip from '../../components/common/HelpTip';
import type { ApiResponse, ClusterDetailVO, TagVO } from '../../types';
import type { ClusterRule, RuleBatch } from '../../types/clusterRules';
import RuleRefreshHistory from './RuleRefreshHistory';
import RuleClusterMembers from './RuleClusterMembers';
import { connectionOf } from './ClusterConnection';
import { RuleReason } from './RuleHostResults';
import { BatchStatusBadge, RuleConditions, RuleStatusBadge, RuleTypeBadge } from './RuleIndicators';
import {
  formatRuleTime, readRuleResponse, ruleErrorCode, ruleErrorText, scheduleLabel,
} from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';
import { useClusterOwner } from './useClusterOwner';

type RuleTab = 'members' | 'rule' | 'history';
type Snapshot = { rule: ClusterRule; detail: ClusterDetailVO; latest: RuleBatch | null; historyAvailable: boolean };

function isRunning(batch?: RuleBatch | null) {
  return batch?.status === 'QUEUED' || batch?.status === 'SYNCING' || batch?.status === 'APPLYING';
}

function useRuleSnapshot(id: number, initialRevision?: number) {
  const acceptedRevision = useRef({ membership: initialRevision, version: 0 });
  const [revision, setRevision] = useState(0);
  const [snapshot, setSnapshot] = useState<Snapshot>();
  const [failure, setFailure] = useState<string | null>();
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    async function load() {
      let nextDelay = 12000;
      try {
        const [ruleResponse, detailResponse, batchesResponse] = await Promise.all([
          getClusterRule(id, controller.signal),
          getClusterDetail(id, controller.signal),
          getClusterRuleBatches(id, 1, 1, controller.signal).catch(() => undefined),
        ]);
        if (controller.signal.aborted) return;
        const rule = readRuleResponse(ruleResponse);
        const detail = readRuleResponse(detailResponse);
        if (rule.clusterId !== id || detail.id !== id || detail.ruleSummary?.type !== 'RULE'
          || (detail.membershipRevision != null && detail.membershipRevision !== rule.membershipRevision)
          || (acceptedRevision.current.membership != null && rule.membershipRevision < acceptedRevision.current.membership)
          || rule.ruleVersion < acceptedRevision.current.version) throw new Error('cluster');
        acceptedRevision.current = { membership: rule.membershipRevision, version: rule.ruleVersion };
        const historyAvailable = batchesResponse?.code === 200 && Array.isArray(batchesResponse.data?.items);
        const recent = historyAvailable ? batchesResponse.data.items[0] : null;
        const latest = [recent, rule.activeBatch, rule.latestSuccessfulBatch]
          .reduce<RuleBatch | null>((newest, batch) => batch && (!newest || batch.id > newest.id) ? batch : newest, null);
        setSnapshot({ rule, detail, latest, historyAvailable });
        setFailure(undefined);
        if (rule.activeBatch || isRunning(latest)) nextDelay = 2000;
      } catch (error) {
        if (!controller.signal.aborted) setFailure(ruleErrorCode(error));
      } finally {
        if (!controller.signal.aborted) timer = setTimeout(() => void load(), nextDelay);
      }
    }
    void load();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [id, revision]);
  return { snapshot, failure, reload: () => setRevision(next => next + 1) };
}

export default function RuleClusterDetail({ initial }: { initial: ClusterDetailVO }) {
  const { t } = useTranslation();
  const [modal, modalContext] = Modal.useModal();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const { id } = initial;
  const { snapshot, failure, reload } = useRuleSnapshot(id, initial.membershipRevision);
  const current = useClusterOwner();
  const { result: tagResult } = useRuleQuery(getTagList);
  const [pending, setPending] = useState<string | null>(null);
  const [editAppearance, setEditAppearance] = useState(false);
  const [error, setError] = useState<string | null>();
  const [requestedBatch, setRequestedBatch] = useState<number>();
  const request = useRef<AbortController | null>(null);
  const rule = snapshot?.rule;
  const ruleSummary = rule ?? initial.ruleSummary;
  const detail = snapshot?.detail ?? initial;
  const latest = snapshot?.latest ?? null;
  const active = rule?.activeBatch;
  const tab = params.get('tab');
  const currentTab: RuleTab = tab === 'rule' || tab === 'history' ? tab : 'members';
  const batchId = Number(params.get('batch')) || undefined;
  const page = Math.max(1, Math.floor(Number(params.get('page')) || 1));
  const canRefresh = rule?.status === 'ENABLED' && !active && !isRunning(latest) && failure === undefined;
  const awaitingRead = requestedBatch !== undefined
    && Math.max(active?.id ?? 0, latest?.id ?? 0, rule?.latestSuccessfulBatch?.id ?? 0) < requestedBatch;
  const editUrl = `/cluster/${id}/rule/edit`;
  useEffect(() => () => request.current?.abort(), []);

  const resourceStats = useMemo(() => {
    const online = (detail.agents ?? []).filter(agent => connectionOf(agent) === 'online');
    if (!online.length) return null;
    const avg = (key: 'cpuUsage' | 'memUsage' | 'diskUsage') => {
      const vals = online.map(a => a[key]).filter((v): v is number => typeof v === 'number' && Number.isFinite(v));
      return vals.length ? Math.round((vals.reduce((s, v) => s + v, 0) / vals.length) * 10) / 10 : null;
    };
    return { cpu: avg('cpuUsage'), mem: avg('memUsage'), disk: avg('diskUsage') };
  }, [detail.agents]);

  const perform = async <T,>(action: string, send: (signal: AbortSignal) => Promise<ApiResponse<T>>, done?: (result: T) => void) => {
    if (!current() || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setPending(action);
    setError(undefined);
    try {
      const payload = readRuleResponse(await send(controller.signal));
      if (current() && !controller.signal.aborted) done?.(payload);
    } catch (failure) {
      if (!controller.signal.aborted) setError(ruleErrorCode(failure));
    } finally {
      if (!controller.signal.aborted) {
        request.current = null;
        setPending(null);
        if (action !== 'delete') reload();
      }
    }
  };

  const setTab = (next: RuleTab) => setParams(next === 'members' ? {} : { tab: next });
  const viewBatch = (batch: RuleBatch, keepPage = false) => {
    setParams({ tab: 'history', batch: String(batch.id), ...(keepPage && page > 1 ? { page: String(page) } : {}) });
  };
  const canRetry = (batch: RuleBatch) => !!canRefresh && !awaitingRead
    && batch.status === 'FAILED' && batch.ruleVersion === rule?.ruleVersion;
  const retry = (batch: RuleBatch) => void perform('retry', signal => retryClusterRule(id, batch.id, signal),
    payload => setRequestedBatch(payload.batchId));
  const confirmPause = () => modal.confirm({
    title: t('ruleCluster.pauseQuestion'),
    content: t('ruleCluster.pauseHint'),
    okText: t('ruleCluster.pause'),
    cancelText: t('common.cancel'),
    onOk: () => perform('pause', signal => pauseClusterRule(id, signal)),
  });
  const confirmDelete = () => modal.confirm({
    title: t('cluster.confirmDelete'),
    okText: t('common.confirm'),
    cancelText: t('common.cancel'),
    okButtonProps: { danger: true },
    onOk: () => perform('delete', () => deleteCluster(id), () => navigate('/cluster', { replace: true })),
  });

  return <PageShell
    title={<span className="cluster-workspace-title">
      <Link className="cluster-workspace-back" to="/cluster" aria-label={t('cluster.detail.back')}>
        <ArrowLeftOutlined aria-hidden />
      </Link>
      <AssetAppearanceGlyph kind="ruleCluster" appearance={detail.appearance} />
      <span>{detail.name}</span>
    </span>}
    description={<span className="cluster-workspace-meta">
      <RuleTypeBadge rule />
      {detail.description && <span className="cluster-workspace-meta-desc">{detail.description}</span>}
    </span>}
    extra={rule && <Space wrap>
      <Button className="cluster-rule-quick-edit" icon={<EditOutlined aria-hidden />} onClick={() => navigate(editUrl)} disabled={pending !== null}>
        {t('ruleCluster.editTitle')}
      </Button>
      {rule.status === 'PAUSED'
        ? <Button type="primary" loading={pending === 'resume'} disabled={pending !== null || failure !== undefined}
            onClick={() => void perform('resume', signal => resumeClusterRule(id, signal))}>{t('ruleCluster.resume')}</Button>
        : <Button type={latest && canRetry(latest) ? 'default' : 'primary'} icon={<ReloadOutlined aria-hidden />}
            disabled={!canRefresh || awaitingRead || pending !== null}
            loading={pending === 'refresh'}
            onClick={() => void perform('refresh', signal => refreshClusterRule(id, signal), response => setRequestedBatch(response.batchId))}>
            {t('ruleCluster.refreshNow')}
          </Button>}
      <Dropdown trigger={['click']} menu={{
        items: [
          { key: 'edit', label: t('ruleCluster.editTitle'), icon: <EditOutlined aria-hidden /> },
          { key: 'appearance', label: t('inventoryAppearance.edit') },
          ...(rule.status === 'ENABLED' ? [{ key: 'pause', label: t('ruleCluster.pause'),
            icon: <PauseOutlined aria-hidden />, disabled: failure !== undefined }] : []),
          { type: 'divider' },
          { key: 'delete', label: t('cluster.detail.delete'), danger: true, icon: <DeleteOutlined aria-hidden /> },
        ],
        onClick: ({ key }) => {
          if (key === 'edit') navigate(editUrl);
          if (key === 'appearance') setEditAppearance(true);
          if (key === 'pause') confirmPause();
          if (key === 'delete') confirmDelete();
        },
      }}>
        <Button icon={<MoreOutlined aria-hidden />} aria-haspopup="menu" aria-label={t('common.actions')} disabled={pending !== null} />
      </Dropdown>
    </Space>}
  >
    {modalContext}
    {editAppearance && <AssetAppearanceEditModal open kind="ruleCluster" target={{ kind: 'clusters', id }}
      name={detail.name} onClose={() => setEditAppearance(false)} onSaved={reload} />}
    <div className="cluster-rule-stack">
      {ruleSummary && <RuleOverview rule={ruleSummary} latest={latest}
        historyAvailable={snapshot?.historyAvailable ?? (failure === undefined ? undefined : false)}
        awaitingRead={awaitingRead} busy={pending !== null}
         onEdit={rule ? () => navigate(editUrl) : undefined} canRetry={canRetry} onRetry={retry} />}
      {failure !== undefined && <Alert type="warning" showIcon title={t('ruleCluster.stateUnavailable')}
        description={failure ? ruleErrorText(t, failure) : undefined}
        action={<Button size="small" onClick={reload}>{t('common.retry')}</Button>} />}
      {error !== undefined && <Alert type="error" showIcon title={ruleErrorText(t, error)} />}
      <Tabs
        className="cluster-workspace-tabs"
        activeKey={rule ? currentTab : 'members'}
        onChange={key => setTab(key as RuleTab)}
        items={[
          {
            key: 'members',
            icon: <TeamOutlined aria-hidden />,
            label: t('clusterWorkspace.memberTab'),
            children: <div className="cluster-workspace-grid">
              <RuleClusterMembers detail={detail} rule={rule} reload={reload} mutationsDisabled={!rule || failure !== undefined}
                openPin={params.get('action') === 'pin'}
                onCloseEntry={() => setParams({ tab: 'members' }, { replace: true })}
                onReceipt={viewBatch} />
              <aside className="cluster-workspace-aside-stack">
                {resourceStats && (
                  <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="rule-cluster-resources">
                    <h4 id="rule-cluster-resources">{t('clusterWorkspace.onlineResources')}</h4>
                    <MiniBars items={[
                      { key: 'cpu', label: 'CPU', value: resourceStats.cpu, color: 'var(--es-color-primary)' },
                      { key: 'mem', label: t('host.memory'), value: resourceStats.mem, color: 'var(--es-color-primary)' },
                      { key: 'disk', label: t('host.disk'), value: resourceStats.disk, color: 'var(--es-color-primary)' },
                    ]} />
                  </section>
                )}
              </aside>
            </div>,
          },
          {
            key: 'rule',
            icon: <ThunderboltOutlined aria-hidden />,
            label: t('ruleCluster.ruleTab'),
            disabled: !rule,
            destroyOnHidden: true,
            children: rule && <SavedRule detail={detail} rule={rule} tags={tagResult?.data ?? []} editUrl={editUrl} />,
          },
          {
            key: 'history',
            icon: <HistoryOutlined aria-hidden />,
            label: t('ruleCluster.history'),
            disabled: !rule,
            destroyOnHidden: true,
            children: rule && <RuleRefreshHistory
              clusterId={id} page={page} batchId={batchId} latest={latest}
              active={active ?? null} successful={rule.latestSuccessfulBatch} canRetry={canRetry} busy={pending !== null}
              onPage={next => setParams({ tab: 'history', page: String(next) })}
              onOpen={batch => viewBatch(batch, true)}
              onClose={() => setParams({ tab: 'history', ...(page > 1 ? { page: String(page) } : {}) })}
              onRetry={retry} />,
          },
        ]}
      />
    </div>
  </PageShell>;
}

function SavedRule({ detail, rule, tags, editUrl }: {
  detail: ClusterDetailVO;
  rule: ClusterRule;
  tags: TagVO[];
  editUrl: string;
}) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const { result: directory } = useRuleQuery(getUserDirectory);
  const executorName = directory?.data?.find(account => account.id === rule.executorId)?.username?.trim();
  const customFields = detail.customFields ?? [];

  return <div className="cluster-workspace-grid">
    <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="cluster-saved-rule">
      <div className="cluster-workspace-panel-head">
        <Space wrap size={8}>
          <h4 id="cluster-saved-rule">{t('ruleCluster.savedRule')}</h4>
          <Tag color="blue" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.version', { version: rule.ruleVersion })}</Tag>
          <HelpTip title={t('ruleCluster.unknownPolicy')} />
        </Space>
        <Button type="primary" ghost size="small" icon={<EditOutlined aria-hidden />} onClick={() => navigate(editUrl)}>
          {t('ruleCluster.editTitle')}
        </Button>
      </div>
      <RuleConditions rule={rule.rule} tags={tags} />
    </section>

    <aside className="cluster-workspace-aside-stack cluster-rule-settings">
      <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="cluster-rule-schedule">
        <h4 id="cluster-rule-schedule">{t('ruleCluster.schedule.title')}</h4>
        <dl className="cluster-meta-list">
          <div className="cluster-meta-item">
            <span className="cluster-meta-icon" aria-hidden><ClockCircleOutlined /></span>
            <div className="cluster-meta-content">
              <dt>{t('ruleCluster.schedule.frequency')}</dt>
              <dd>{scheduleLabel(t, rule.schedule, i18n.language)}</dd>
            </div>
          </div>
          <div className="cluster-meta-item">
            <span className="cluster-meta-icon" aria-hidden><UserOutlined /></span>
            <div className="cluster-meta-content">
              <dt>{t('ruleCluster.executor')}</dt>
              <dd>{executorName || t('inventoryDetailExperience.executorId', { id: rule.executorId })}</dd>
            </div>
          </div>
        </dl>
      </section>

      {customFields.length > 0 && (
        <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="cluster-rule-defaults">
          <h4 id="cluster-rule-defaults">{t('ruleCluster.joinDefaults')}</h4>
          <dl className="cluster-meta-list">
            {customFields.map(field => {
              const value = rule.autoAddFieldValues?.[String(field.id)];
              const display = Array.isArray(value) ? value.join(', ') : value;
              return (
                <div key={field.id} className="cluster-meta-item">
                  <span className="cluster-meta-icon" aria-hidden><TagsOutlined /></span>
                  <div className="cluster-meta-content">
                    <dt>{field.label}</dt>
                    <dd>{display || '—'}</dd>
                  </div>
                </div>
              );
            })}
          </dl>
        </section>
      )}
    </aside>
  </div>;
}

function RuleOverview({ rule, latest, historyAvailable, awaitingRead, onEdit, canRetry, onRetry, busy }: {
  rule: Pick<ClusterRule, 'status' | 'nextRefreshAt' | 'schedule' | 'reason'>;
  latest: RuleBatch | null;
  historyAvailable?: boolean;
  awaitingRead: boolean;
  onEdit?: () => void;
  canRetry: (batch: RuleBatch) => boolean;
  onRetry: (batch: RuleBatch) => void;
  busy: boolean;
}) {
  const { t, i18n } = useTranslation();
  const { zone } = rule.schedule;
  const next = rule.status === 'ENABLED' ? rule.nextRefreshAt : null;
  const recent = awaitingRead ? null : latest;
  const running = awaitingRead || isRunning(recent);
  const recentAt = recent?.finishedAt ?? recent?.queuedAt;
  const counts = recent?.status === 'APPLIED' ? recent.counts : null;
  const historyHint = t('inventoryDetailExperience.historyUnavailable');
  return <section className="cluster-workspace-panel cluster-rule-overview" aria-label={t('ruleCluster.overview')}>
    <div className="cluster-rule-overview-grid">
      <div className="cluster-rule-overview-item">
        <h4>{t('inventoryDetailExperience.ruleStatus')}</h4>
        <div><RuleStatusBadge status={rule.status} /></div>
      </div>
      <div className="cluster-rule-overview-item">
        <h4>{t('ruleCluster.nextRefresh')}</h4>
        {next
          ? <time className="cluster-rule-overview-value" dateTime={next} aria-describedby="cluster-rule-overview-zone">
              {formatRuleTime(next, i18n.language, zone)}
            </time>
          : <strong className="cluster-rule-overview-value">{t('inventoryDetailExperience.notScheduled')}</strong>}
        {next && <span id="cluster-rule-overview-zone" className="cluster-rule-overview-muted">
          {t('inventoryDetailExperience.timeZone', { zone })}
        </span>}
      </div>
      <div className="cluster-rule-overview-item cluster-rule-overview-recent" aria-live="polite">
        <h4>{t('ruleCluster.latestRefresh')}</h4>
        <div className="cluster-rule-overview-result">
          {recent ? <BatchStatusBadge batch={recent} />
            : awaitingRead ? <Tag color="processing">{t('ruleCluster.batch.QUEUED')}</Tag>
              : <span>{historyAvailable === undefined ? t('common.loading')
                : historyAvailable ? t('ruleCluster.noHistory') : historyHint}</span>}
          {recentAt && <time dateTime={recentAt} className="cluster-rule-overview-muted">
            {formatRuleTime(recentAt, i18n.language)}
          </time>}
        </div>
        {running && <strong className="cluster-rule-overview-value">
          {t(recent?.trigger === 'PUBLISH' ? 'ruleCluster.publishedProgress' : 'ruleCluster.refreshProgress')}
        </strong>}
        {!historyAvailable && recent && !running && <span className="cluster-rule-overview-muted">{historyHint}</span>}
        {counts && <ul className="cluster-rule-overview-counts">
          <li>{t('ruleCluster.actual.ADD')} <strong>{counts.add}</strong></li>
          <li>{t('ruleCluster.actual.REMOVE')} <strong>{counts.remove}</strong></li>
          <li className={counts.unknown ? 'cluster-rule-overview-needs-review' : undefined}>
            {t('ruleCluster.actual.UNKNOWN')} <strong>{counts.unknown}</strong>
          </li>
        </ul>}
        {recent?.status === 'FAILED' && recent.reason && <div><RuleReason code={recent.reason} /></div>}
         {recent && canRetry(recent) && <div className="cluster-rule-overview-actions">
           <Button size="small" type="primary" disabled={busy} onClick={() => onRetry(recent)}>
             {t('ruleCluster.retryRefresh')}
           </Button>
         </div>}
      </div>
    </div>
    {(rule.status !== 'ENABLED' || running) && <div role="status" className="cluster-rule-overview-note">
      {rule.status === 'PAUSED' ? t('ruleCluster.pausedHint') : <>
        {rule.status === 'NEEDS_ATTENTION' && <RuleReason code={rule.reason} />}
        {t('ruleCluster.currentRosterHint')}
        {rule.status === 'NEEDS_ATTENTION' && onEdit && <Button size="small" onClick={onEdit}>{t('ruleCluster.editTitle')}</Button>}
      </>}
    </div>}
  </section>;
}
