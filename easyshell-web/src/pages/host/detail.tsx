import { useEffect, useState, useCallback, useRef } from 'react';
import { Link, useLocation, useParams, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  Card, Descriptions, Tag, Progress, Row, Col, Table, Button, Space, Spin, Typography, theme, Segmented, Empty, message, Input, Alert, Dropdown,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  ArrowLeftOutlined, InfoCircleOutlined,
  HistoryOutlined, CodeOutlined, ReloadOutlined,
  LineChartOutlined, ClusterOutlined, EditOutlined,
} from '@ant-design/icons';
import { Line } from '@ant-design/charts';
import dayjs from 'dayjs';
import { useListTools } from '../../components/common/useListTools';
import { getHostDetail, getAgentTags, getAgentJobs, getAgentMetrics } from '../../api/host';
import type { Agent, TagVO, Job, ClusterVO } from '../../types';
import { useHostKey, useHostOwner } from './useHostOwner';
import { jobStatusMap } from '../../utils/status';
import { getAgentClusters } from '../../api/cluster';
import { listOpsPlans } from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import { opsPlanPath } from '../../router/paths';
import { AssetAppearanceEditButton, AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import { useAssetAppearance } from '../../hooks/useInventoryAppearance';
import PageShell from '../../layouts/PageShell';
import ClusterFormModal from '../cluster/ClusterFormModal';
import { HostInventoryPanel, type InventoryOperatingSystem } from './HostInventoryPanel';
import ManualHostTag from './ManualHostTag';
import { hasHostRegistrationEvidence } from './hostInventory';
import HostLifecycleMenu from './lifecycle/HostLifecycleMenu';
import HostRecentActions from './lifecycle/HostRecentActions';
import { lifecycleHostFromAgent } from './lifecycle/actionAvailability';
import './host.css';

const statusMap: Record<number, { color: string; text: string }> = {
  0: { color: 'red', text: 'offline' },
  1: { color: 'green', text: 'online' },
  2: { color: 'orange', text: 'unstable' },
};

const distributionLabels: Record<string, string> = {
  almalinux: 'AlmaLinux', alpine: 'Alpine Linux', amzn: 'Amazon Linux', arch: 'Arch Linux',
  centos: 'CentOS', debian: 'Debian', fedora: 'Fedora', linuxmint: 'Linux Mint', ol: 'Oracle Linux',
  'opensuse-leap': 'openSUSE Leap', 'opensuse-tumbleweed': 'openSUSE Tumbleweed', raspbian: 'Raspbian',
  rhel: 'Red Hat Enterprise Linux', rocky: 'Rocky Linux', sles: 'SUSE Linux Enterprise', ubuntu: 'Ubuntu',
};

const formatBytes = (bytes: number) => {
  if (!bytes) return '-';
  const gb = bytes / (1024 * 1024 * 1024);
  return `${gb.toFixed(2)} GB`;
};

const MetricCard: React.FC<{ title: string; value: number; color: string; history: number[] }> = ({ title, value, color, history }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const current = value ?? 0;
  const peak = history.length ? Math.max(...history) : current;
  return <Card size="small" styles={{ body: { padding: 16 } }} style={{ height: '100%' }}>
    <Typography.Text type="secondary" style={{ fontSize: 12 }}>{title}</Typography.Text>
    <div style={{ display: 'flex', alignItems: 'baseline', gap: 4, margin: '6px 0 10px' }}><Typography.Title level={3} style={{ margin: 0 }}>{current.toFixed(1)}</Typography.Title><Typography.Text type="secondary">%</Typography.Text></div>
    <Progress percent={Number(current.toFixed(1))} showInfo={false} strokeColor={current > 80 ? token.colorError : current > 60 ? token.colorWarning : color} />
    <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('hostDetail.peak')}: {peak.toFixed(1)}%</Typography.Text>
  </Card>;
};

const timeRangeOptions = [
  { label: '1h', value: '1h' },
  { label: '6h', value: '6h' },
  { label: '24h', value: '24h' },
  { label: '7d', value: '7d' },
  { label: '30d', value: '30d' },
];

const HostDetail: React.FC = () => {
  const { agentId } = useParams<{ agentId: string }>();
  const key = useHostKey(agentId);
  return <HostReader key={key} agentId={agentId ?? ''} />;
};

function HostReader({ agentId }: { agentId: string }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const current = useHostOwner();
  const [agent, setAgent] = useState<Agent | null>(null);
  const [loading, setLoading] = useState(Boolean(agentId));
  const [refreshing, setRefreshing] = useState(false);
  const [revision, setRevision] = useState(0);
  const refresh = () => {
    setRefreshing(true);
    setRevision(value => value + 1);
  };

  useEffect(() => {
    if (!agentId) return;
    const controller = new AbortController();
    let pending = false;
    const live = () => current() && !controller.signal.aborted;
    const read = async () => {
      if (!live() || pending) return;
      pending = true;
      try {
        const response = await getHostDetail(agentId, controller.signal);
        if (!live()) return;
        setAgent(response.code === 200 && response.data?.id === agentId ? response.data : null);
      } catch {
        if (live()) message.error(t('common.error'));
      } finally {
        pending = false;
        if (live()) { setLoading(false); setRefreshing(false); }
      }
    };
    void read();
    const timer = window.setInterval(() => { if (!document.hidden) void read(); }, 10000);
    return () => { controller.abort(); window.clearInterval(timer); };
  }, [agentId, current, revision, t]);

  if (loading) return <Spin size="large" style={{ display: 'flex', justifyContent: 'center', marginTop: 100 }} />;
  if (!agent) return <div style={{ textAlign: 'center', padding: 16, color: token.colorTextTertiary }}>{t('hostDetail.notFound')}</div>;
  return <HostView key={agent.generation ?? 'legacy'} agent={agent} refreshing={refreshing} refresh={refresh} />;
}

function HostView({ agent, refreshing, refresh }: { agent: Agent; refreshing: boolean; refresh: () => void }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { hash } = useLocation();
  const navigate = useNavigate();
  const agentId = agent.id;
  const appearance = useAssetAppearance({ kind: 'agents', id: agentId });
  const [tags, setTags] = useState<TagVO[]>([]);
  const tagRevision = useRef(0);
  const readJobs = useCallback(() => getAgentJobs(agentId), [agentId]);
  const { data: jobRows, reload: reloadJobs } = useOpsResource(readJobs, 10000);
  const jobs = (jobRows ?? []).filter(job => job.agentId === agentId);
  const [metricsRange, setMetricsRange] = useState('1h');
  const readMetrics = useCallback(() => getAgentMetrics(agentId, metricsRange), [agentId, metricsRange]);
  const { data: points, loading: metricsLoading } = useOpsResource(readMetrics);
  const metrics = (points ?? []).filter(point => point.agentId === agentId);
  const [actionsRefresh, setActionsRefresh] = useState(0);
  const readClusters = useCallback(() => getAgentClusters(agentId), [agentId]);
  const { data: clusters = [], reload: fetchClusters, error: membershipUnavailable, loading: clustersLoading } =
    useOpsResource(readClusters, 10000);
  const plans = useOpsResource(listOpsPlans, 30000);
  const clusterIds = new Set(clusters.map(cluster => String(cluster.id)));
  const relatedPlans = (plans.data ?? []).filter(plan =>
    (plan.targetType === 'agent' && plan.targetIds.includes(agentId))
    || (plan.targetType === 'cluster' && plan.targetIds.some(id => clusterIds.has(id)))
    || plan.networkProbes?.some(probe => probe.agentId === agentId));
  const [inventoryOs, setInventoryOs] = useState<InventoryOperatingSystem>();
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const [clusterModalOpen, setClusterModalOpen] = useState(false);

  const [tagRefresh, setTagRefresh] = useState(0);
  useEffect(() => {
    let active = true;
    let pending = false;
    const read = async () => {
      if (pending) return;
      pending = true;
      const revision = tagRevision.current;
      try {
        const response = await getAgentTags(agentId);
        if (active && revision === tagRevision.current && response.code === 200) setTags(response.data ?? []);
      } catch {
        if (active) message.error(t('common.error'));
      } finally { pending = false; }
    };
    void read();
    const timer = window.setInterval(() => { if (!document.hidden) void read(); }, 10000);
    return () => { active = false; window.clearInterval(timer); };
  }, [agentId, tagRefresh, t]);
  const fetchData = () => {
    refresh();
    reloadJobs();
    setTagRefresh(value => value + 1);
  };

  const status = agent.connected === false ? 0 : agent.status;
  const s = statusMap[status] || statusMap[0];
  const terminalEnabled = agent.id === agentId && status === 1 && !agent.lifecyclePending && agent.lifecycleState !== 'DELETING';
  const terminalHint = status !== 1 ? t('hostDetail.terminalOffline') : undefined;
  const currentInventoryOs = inventoryOs?.agentId === agent.id && (agent.generation == null || inventoryOs.generation === agent.generation)
    ? inventoryOs : undefined;
  const distributionId = currentInventoryOs?.distributionId;
  const distroName = distributionId && Object.hasOwn(distributionLabels, distributionId)
    ? distributionLabels[distributionId] : distributionId;
  const distribution = distroName ? [distroName, currentInventoryOs?.versionId].filter(Boolean).join(' ') : undefined;

  const tools = useListTools(jobs, [
    { key: 'taskId', label: t('hostDetail.taskId'), value: row => row.taskId },
    { key: 'status', label: t('host.status'), value: row => t(jobStatusMap[row.status]?.text ?? 'common.unknown') },
    { key: 'exitCode', label: t('hostDetail.exitCode'), value: row => row.exitCode },
    { key: 'output', label: t('hostDetail.output'), value: row => row.output },
    { key: 'startedAt', label: t('hostDetail.startTime'), value: row => row.startedAt, date: true },
    { key: 'finishedAt', label: t('hostDetail.finishTime'), value: row => row.finishedAt, date: true },
  ]);
  const jobColumns: ColumnsType<Job> = [
    { title: t('hostDetail.taskId'), dataIndex: 'taskId', key: 'taskId', width: 200, ellipsis: true, render: (id: string) => <Typography.Link href={`/task?taskId=${encodeURIComponent(id)}`}>{id}</Typography.Link> },
    {
      title: t('host.status'), dataIndex: 'status', key: 'status', width: 100,
      render: (status: number) => {
        const js = jobStatusMap[status] || { color: 'warning', text: 'common.unknown' };
        return <Tag color={js.color}>{t(js.text)}</Tag>;
      },
    },
    {
      title: t('hostDetail.exitCode'), dataIndex: 'exitCode', key: 'exitCode', width: 80,
      render: (val: number) => val !== null && val !== undefined ? (
        <Tag color={val === 0 ? 'green' : 'red'}>{val}</Tag>
      ) : '-',
    },
    {
      title: t('hostDetail.output'), dataIndex: 'output', key: 'output', ellipsis: true,
      render: (val: string) => val || '-',
    },
    {
      title: t('hostDetail.startTime'), dataIndex: 'startedAt', key: 'startedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('hostDetail.finishTime'), dataIndex: 'finishedAt', key: 'finishedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
  ];

  const openClusterEditor = (target: ClusterVO) => {
    if (target.ruleSummary?.type === 'RULE') {
      navigate(`/cluster/${target.id}/rule/edit`);
      return;
    }
    setEditingCluster(target);
    setClusterModalOpen(true);
  };

  return (
    <PageShell
      title={<>
        <Button type="text" size="small" icon={<ArrowLeftOutlined />} aria-label={t('common.back')} onClick={() => navigate('/host')} style={{ marginInlineEnd: 6 }} />
        <span style={{ marginInlineEnd: 8 }}><AssetAppearanceGlyph kind="host" appearance={appearance.data?.appearance} /></span>
        <span style={{ overflowWrap: 'anywhere' }}>{agent.hostname}</span>
        <Tag color={s.color} style={{ marginLeft: 10 }}>{t(`host.${s.text}`)}</Tag>
        {agent.lifecyclePending && <Tag color="processing">{t('host.lifecycleInProgress')}</Tag>}
        {clusters.map(cluster => (
          <Tag
            key={cluster.id}
            icon={<ClusterOutlined />}
            color="blue"
            style={{ marginLeft: 4, cursor: 'pointer' }}
            onClick={() => navigate(`/cluster/${cluster.id}`)}
          >
            {cluster.name}
          </Tag>
        ))}
      </>}
      description={agent.ip ? `${agent.ip}${agent.os ? ` · ${agent.os}` : ''}` : undefined}
      extra={<Space wrap>
        {!agent.lifecyclePending && <AssetAppearanceEditButton kind="host" target={{ kind: 'agents', id: agent.id }}
          name={agent.hostname} onSaved={appearance.reload} />}
        {clusters.length === 1 && (
          <Button icon={<EditOutlined />} onClick={() => openClusterEditor(clusters[0])}>
            {t('hostDetail.editCluster')}
          </Button>
        )}
        {clusters.length > 1 && (
          <Dropdown
            menu={{
              items: clusters.map(cluster => ({ key: String(cluster.id), label: cluster.name })),
              onClick: ({ key }) => {
                const target = clusters.find(cluster => String(cluster.id) === key);
                if (target) openClusterEditor(target);
              },
            }}
          >
            <Button icon={<EditOutlined />}>{t('hostDetail.editCluster')}</Button>
          </Dropdown>
        )}
        <HostLifecycleMenu
          host={lifecycleHostFromAgent(agent)}
          onUninstallQueued={(credentialId, attemptId) => navigate(`/host?credentialId=${credentialId}&attemptId=${encodeURIComponent(attemptId)}`)}
          onChanged={() => {
            setActionsRefresh(value => value + 1);
            fetchData();
          }}
        />
        <Button type="primary" icon={<CodeOutlined />} onClick={() => navigate(`/terminal/${encodeURIComponent(agentId)}`)} disabled={!terminalEnabled} title={terminalHint}>
          {t('hostDetail.webTerminal')}
        </Button>
        <Button icon={<ReloadOutlined />} loading={refreshing} onClick={fetchData} aria-label={t('common.refresh')} />
        {terminalHint && <Typography.Text type="secondary">{terminalHint}</Typography.Text>}
      </Space>}
    >
      {/* Resource Usage: three first-level cards, no nested bordered panel. */}
      <Row gutter={[16, 16]} style={{ marginBottom: 16 }}>
        <Col xs={24} md={8}><MetricCard title={t('hostDetail.cpuUsage')} value={agent.cpuUsage} color={token.colorPrimary} history={metrics.map(m => m.cpuUsage ?? 0)} /></Col>
        <Col xs={24} md={8}><MetricCard title={t('hostDetail.memoryUsage')} value={agent.memUsage} color={token.colorSuccess} history={metrics.map(m => m.memUsage ?? 0)} /></Col>
        <Col xs={24} md={8}><MetricCard title={t('hostDetail.diskUsage')} value={agent.diskUsage} color={token.colorWarning} history={metrics.map(m => m.diskUsage ?? 0)} /></Col>
      </Row>

      {/* Resource History Charts */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><LineChartOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.resourceHistory')}</span>}
        extra={
          <Segmented
            value={metricsRange}
            onChange={(value) => setMetricsRange(String(value))}
            size="small"
            options={timeRangeOptions}
          />
        }
        style={{ marginBottom: 16 }}
      >
        <Spin spinning={metricsLoading}>
          {metrics.length === 0 ? (
            <Empty description={t('hostDetail.noHistoryData')} style={{ padding: '16px 0' }} />
          ) : (
            <Row gutter={[24, 16]}>{([
              { key: 'cpuUsage', title: 'CPU', color: token.colorPrimary },
              { key: 'memUsage', title: t('host.memory'), color: token.colorSuccess },
              { key: 'diskUsage', title: t('host.disk'), color: token.colorWarning },
            ] as const).map(metric => <Col xs={24} xl={8} key={metric.key}><Typography.Text type="secondary">{metric.title}</Typography.Text><Line
              data={metrics.filter(m => m[metric.key] != null).map(m => ({ time: m.recordedAt, value: m[metric.key] }))}
              xField={(d: { time: string }) => new Date(d.time)}
              yField="value"
              smooth
              height={200}
              scale={{
                y: { nice: true, min: 0, max: 100 },
                color: { range: [metric.color] },
              }}
              axis={{
                x: { title: false },
                y: { title: t('hostDetail.usagePercent') },
              }}
              tooltip={{
                title: (d: { time: string }) => dayjs(d.time).format('YYYY-MM-DD HH:mm:ss'),
              }}
              style={{ lineWidth: 2 }}
              legend={false}
            /></Col>)}</Row>
          )}
        </Spin>
      </Card>

      {/* System Info */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><InfoCircleOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.systemInfo')}</span>}
        style={{ marginBottom: 16 }}
      >
        <Descriptions size="middle" column={{ xxl: 3, xl: 3, lg: 2, md: 2, sm: 1, xs: 1 }}>
          <Descriptions.Item label={t('host.hostname')}>{agent.hostname}</Descriptions.Item>
          <Descriptions.Item label={t('host.ipAddress')}>{agent.ip}</Descriptions.Item>
          <Descriptions.Item label={clusters.length > 0
            ? t('inventoryDetailExperience.clusterMembership', { count: clusters.length }) : t('hostDetail.cluster')}>
            {clusters.length > 0 && (
              <Space wrap size={4}>
                {clusters.map(cluster => {
                  const rule = cluster.ruleSummary?.type === 'RULE';
                  return (
                    <Button
                      key={cluster.id}
                      type="link"
                      size="small"
                      icon={<AssetAppearanceGlyph kind={rule ? 'ruleCluster' : 'cluster'} appearance={cluster.appearance} size={18} />}
                      style={{ padding: 0, height: 'auto', maxWidth: '100%', whiteSpace: 'normal', overflowWrap: 'anywhere' }}
                      onClick={() => navigate(`/cluster/${cluster.id}`)}
                    >
                      {cluster.name}
                      <Tag variant="filled" color={rule ? 'blue' : 'default'} style={{ marginInlineEnd: 0 }}>
                        {t(rule ? 'ruleCluster.type.RULE' : 'ruleCluster.type.MANUAL')}
                      </Tag>
                    </Button>
                  );
                })}
              </Space>
            )}
            {(membershipUnavailable || !clusters.length) && <Typography.Text type="secondary">
              {t(membershipUnavailable ? 'inventoryDetailExperience.membershipUnavailable'
                : clustersLoading ? 'inventoryDetailExperience.membershipLoading' : 'hostDetail.noCluster')}
            </Typography.Text>}
          </Descriptions.Item>
          <Descriptions.Item label={t('nav.ai_ops')} span="filled">
            <Space wrap size={[20, 6]}>
              {relatedPlans.map(plan => <span className="host-ops-link" key={plan.id}>
                <Link to={opsPlanPath(plan.id)}>{plan.name}</Link>
                <Typography.Text type="secondary">
                  {t(plans.stale ? 'common.unknown' : plan.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}
                </Typography.Text>
              </span>)}
              {plans.error || membershipUnavailable
                ? <Button size="small" type="link" onClick={() => { plans.reload(); fetchClusters(); }}>
                  {t('aiOps.plansUnavailable')} · {t('common.retry')}
                </Button>
                : !relatedPlans.length && <Typography.Text type="secondary">
                  {t(plans.loading || clustersLoading ? 'common.loading' : 'aiOps.noLinkedPlans')}
                </Typography.Text>}
            </Space>
          </Descriptions.Item>
          <Descriptions.Item label={t('host.os')}>
            <Space size={[6, 4]} wrap>
              <span>{distribution || agent.os || '—'}</span>
              {currentInventoryOs?.historical && <Tag>{t('inventoryDetailExperience.lastObservedDistro')}</Tag>}
              {!distribution && agent.os?.toLowerCase() === 'linux' && (
                <Button type="link" size="small" style={{ paddingInline: 0 }} onClick={() => {
                  document.getElementById('host-inventory')?.scrollIntoView?.({ block: 'start' });
                }}>{t('inventoryDetailExperience.distroUnobserved')}</Button>
              )}
            </Space>
          </Descriptions.Item>
          <Descriptions.Item label={t('host.arch')}>{agent.arch}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.kernel')}>{agent.kernel || '-'}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.cpuModel')}>{agent.cpuModel || '-'}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.cpuCores')}>{agent.cpuCores || '-'}</Descriptions.Item>
          <Descriptions.Item label={t('host.totalMemory')}>{formatBytes(agent.memTotal)}</Descriptions.Item>
          <Descriptions.Item label={t('host.agentVersion')}>{agent.agentVersion || '-'}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.registeredAt')}>
            {(agent.registeredEpochMs ?? agent.registeredAt) != null ? dayjs(agent.registeredEpochMs ?? agent.registeredAt).format('YYYY-MM-DD HH:mm:ss') : '-'}
          </Descriptions.Item>
          <Descriptions.Item label={t('host.lastHeartbeat')}>
            {(agent.lastHeartbeatEpochMs ?? agent.lastHeartbeat) != null ? dayjs(agent.lastHeartbeatEpochMs ?? agent.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '-'}
          </Descriptions.Item>
          <Descriptions.Item label={t('host.tags')}>
            <Space wrap size={6}>
              {tags.length > 0 ? tags.map(tag => (
                <Tag key={tag.id} color={tag.color || 'blue'}>{tag.name}</Tag>
              )) : <span style={{ color: token.colorTextTertiary }}>{t('hostDetail.noTags')}</span>}
              {agent.id === agentId && agent.lifecycleState !== 'DELETING' && hasHostRegistrationEvidence(agent) && <ManualHostTag key={agentId}
                agentId={agent.id} jumpToTags={hash === '#host-tags'} currentTags={tags}
                onAdded={tag => {
                  ++tagRevision.current;
                  setTags(previous => previous.some(item => item.id === tag.id) ? previous : [...previous, tag]);
                }} />}
            </Space>
          </Descriptions.Item>
        </Descriptions>
      </Card>

      {/* Agent runtime and build details */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><InfoCircleOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.agentInfo')}</span>}
        extra={<Typography.Text type="secondary">{t('hostDetail.agentInfoHint')}</Typography.Text>}
        style={{ marginBottom: 16 }}
      >
        {!agent.runtime && (
          <Alert type="info" showIcon title={t('hostDetail.agentInfoUpgrade')} style={{ marginBottom: 16 }} />
        )}
        <Descriptions size="middle" column={{ xxl: 3, xl: 3, lg: 2, md: 2, sm: 1, xs: 1 }}>
          <Descriptions.Item label={t('hostDetail.agentMode')}>
            <Tag color={agent.authMode === 'bound' ? 'green' : 'default'}>
              {agent.authMode === 'bound' ? t('hostDetail.modeBound') : t('hostDetail.modeLegacy')}
            </Tag>
          </Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.generation')}>{agent.generation ?? '-'}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.protocolVersion')}>{agent.runtime?.protocolVersion ?? t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.buildCommit')}><Typography.Text code>{agent.runtime?.buildCommit || t('hostDetail.notReported')}</Typography.Text></Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.buildTime')}>{agent.runtime?.buildTime || t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.goVersion')}>{agent.runtime?.goVersion || t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.heartbeatInterval')}>{agent.runtime?.heartbeatInterval != null ? `${agent.runtime.heartbeatInterval}s` : t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.metricsInterval')}>{agent.runtime?.metricsInterval != null ? `${agent.runtime.metricsInterval}s` : t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.logLevel')}>{agent.runtime?.logLevel || t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.fileRoot')}><Typography.Text code>{agent.runtime?.fileRoot || t('hostDetail.notReported')}</Typography.Text></Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.fileReadOnly')}>{agent.runtime?.fileReadOnly == null ? t('hostDetail.notReported') : (agent.runtime.fileReadOnly ? t('common.yes') : t('common.no'))}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.fileLimits')}>
            {agent.runtime?.fileMaxSizeMb != null || agent.runtime?.fileMaxListEntries != null
              ? `${agent.runtime?.fileMaxSizeMb ?? '-'} MB / ${agent.runtime?.fileMaxListEntries ?? '-'}`
              : t('hostDetail.notReported')}
          </Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.allowSystemRoot')}>{agent.runtime?.allowSystemRoot == null ? t('hostDetail.notReported') : (agent.runtime.allowSystemRoot ? t('common.yes') : t('common.no'))}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.uptime')}>{agent.runtime?.uptimeSeconds != null ? `${Math.floor(agent.runtime.uptimeSeconds / 3600)}h` : t('hostDetail.notReported')}</Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.effectiveServerUrl')}><Typography.Text code>{agent.runtime?.serverUrl || '-'}</Typography.Text></Descriptions.Item>
          <Descriptions.Item label={t('hostDetail.capabilities')}>
            {(agent.runtime?.capabilities?.length ?? 0) > 0
              ? <Space size={[0, 4]} wrap>{agent.runtime!.capabilities!.map(capability => <Tag key={capability}>{capability}</Tag>)}</Space>
              : t('hostDetail.notReported')}
          </Descriptions.Item>
        </Descriptions>
      </Card>

      <HostInventoryPanel key={JSON.stringify([agent.id, agent.generation])} agentId={agent.id}
        generation={agent.generation} canCollect={terminalEnabled} onOsRead={setInventoryOs}
        onInvestigate={() => navigate(`/ai/chat?targetHost=${encodeURIComponent(agent.id)}&inventory=investigate`)} />

      {/* Recent host lifecycle actions */}
      <div style={{ marginBottom: 16 }}>
        <HostRecentActions key={actionsRefresh} agentId={agent.id} />
      </div>

      {/* Operation History */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><HistoryOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.executionHistory')}</span>}
      >
        {tools.button}
        <Input.Search allowClear value={tools.query} onChange={event => tools.search(event.target.value)} placeholder={t('hostDetail.searchExecutions')} style={{ maxWidth: 360, marginBottom: 16 }} />
        <Table<Job>
          columns={jobColumns.map(column => ({ ...column, ...tools.column(String(column.key)) }))}
          dataSource={tools.rows}
          rowKey="id"
          size="small"
          scroll={{ x: 1000 }}
          pagination={{ pageSize: 10 }}
          expandable={{ rowExpandable: job => !!job.output, expandedRowRender: job => <pre style={{ margin: 0, padding: 16, maxHeight: 320, overflow: 'auto', whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', background: token.colorFillTertiary, borderRadius: 8 }}>{job.output}</pre> }}
        />
      </Card>

      <ClusterFormModal
        open={clusterModalOpen}
        cluster={editingCluster}
        onClose={() => setClusterModalOpen(false)}
        onSaved={fetchClusters}
      />
    </PageShell>
  );
}

export default HostDetail;
