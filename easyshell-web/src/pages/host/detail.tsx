import { useEffect, useState, useCallback, useRef } from 'react';
import { useLocation, useParams, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  Card, Descriptions, Tag, Progress, Row, Col, Table, Button, Space, Spin, Typography, theme, Segmented, Empty, message, Tabs, Input, Alert, Dropdown,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  ArrowLeftOutlined, DesktopOutlined, InfoCircleOutlined,
  HistoryOutlined, CodeOutlined, ReloadOutlined,
  LineChartOutlined, SearchOutlined, CloudServerOutlined, ClusterOutlined, EditOutlined,
} from '@ant-design/icons';
import { Line } from '@ant-design/charts';
import dayjs from 'dayjs';
import {
  getHostDetail, getAgentTags, getAgentJobs, getAgentMetrics,
  triggerDetection, parseDetection, getHostSoftware, getDockerContainers,
} from '../../api/host';
import type { Agent, TagVO, Job, MetricSnapshot, HostSoftwareInventory, ClusterVO } from '../../types';
import { jobStatusMap } from '../../utils/status';
import { getAgentClusters } from '../../api/cluster';
import PageShell from '../../layouts/PageShell';
import ClusterFormModal from '../cluster/ClusterFormModal';
import { HostFactsCard } from './HostFactsPanel';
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

const softwareTypeMap: Record<string, { color: string; text: string }> = {
  database: { color: 'blue', text: 'database' },
  service: { color: 'green', text: 'service' },
  runtime: { color: 'purple', text: 'runtime' },
  container_engine: { color: 'cyan', text: 'containerEngine' },
  container: { color: 'orange', text: 'container' },
  other: { color: 'default', text: 'other' },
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
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { agentId } = useParams<{ agentId: string }>();
  const { hash } = useLocation();
  const navigate = useNavigate();
  const [agent, setAgent] = useState<Agent | null>(null);
  const [tags, setTags] = useState<TagVO[]>([]);
  const [jobs, setJobs] = useState<Job[]>([]);
  const [jobSearch, setJobSearch] = useState('');
  const [softwareSearch, setSoftwareSearch] = useState('');
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [metricsRange, setMetricsRange] = useState('1h');
  const [metrics, setMetrics] = useState<MetricSnapshot[]>([]);
  const [metricsLoading, setMetricsLoading] = useState(false);
  const [actionsRefresh, setActionsRefresh] = useState(0);
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const [clusterModalOpen, setClusterModalOpen] = useState(false);

  // Software inventory state
  const [software, setSoftware] = useState<HostSoftwareInventory[]>([]);
  const [containers, setContainers] = useState<HostSoftwareInventory[]>([]);
  const [softwareLoading, setSoftwareLoading] = useState(false);
  const [detecting, setDetecting] = useState(false);
  const pollTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const hostRequestRef = useRef(0);
  const clusterRequestRef = useRef(0);

  const fetchData = useCallback((manual = false) => {
    if (!agentId) return;
    const requestId = ++hostRequestRef.current;
    if (manual) setRefreshing(true);
    else setLoading(true);
    Promise.all([
      getHostDetail(agentId),
      getAgentTags(agentId),
      getAgentJobs(agentId),
    ])
      .then(([agentRes, tagsRes, jobsRes]) => {
        if (requestId !== hostRequestRef.current) return;
        if (agentRes.code === 200) setAgent(agentRes.data);
        if (tagsRes.code === 200) setTags(tagsRes.data || []);
        if (jobsRes.code === 200) setJobs(jobsRes.data || []);
      })
      .catch(() => { if (requestId === hostRequestRef.current) message.error(t('common.error')); })
      .finally(() => {
        if (requestId !== hostRequestRef.current) return;
        setLoading(false);
        if (manual) setRefreshing(false);
      });
  }, [agentId, t]);

  const fetchClusters = useCallback(() => {
    if (!agentId) return;
    const requestId = ++clusterRequestRef.current;
    getAgentClusters(agentId)
      .then((response) => {
        if (requestId === clusterRequestRef.current && response.code === 200) {
          setClusters(response.data || []);
        }
      })
      .catch(() => {
        // Cluster membership is supplementary; keep the host page usable if it is unavailable.
      });
  }, [agentId]);

  const fetchMetrics = useCallback((range: string) => {
    if (!agentId) return;
    setMetricsLoading(true);
    getAgentMetrics(agentId, range)
      .then((res) => {
        if (res.code === 200) setMetrics(res.data || []);
      })
      .catch(() => message.error(t('common.error')))
      .finally(() => setMetricsLoading(false));
  }, [agentId, t]);

  const fetchSoftwareInventory = useCallback(() => {
    if (!agentId) return;
    setSoftwareLoading(true);
    Promise.all([
      getHostSoftware(agentId),
      getDockerContainers(agentId),
    ])
      .then(([swRes, dockerRes]) => {
        if (swRes.code === 200) setSoftware(swRes.data || []);
        if (dockerRes.code === 200) setContainers(dockerRes.data || []);
      })
      .catch(() => message.error(t('common.error')))
      .finally(() => setSoftwareLoading(false));
  }, [agentId, t]);

  const handleDetect = useCallback(async () => {
    if (!agentId) return;
    setDetecting(true);
    try {
      const res = await triggerDetection(agentId);
      if (res.code !== 200) {
        message.error(res.message || t('hostDetail.detectFailed'));
        setDetecting(false);
        return;
      }
      const taskId = res.data;
      message.info(t('hostDetail.detectTaskSubmitted'));

      let attempts = 0;
      const maxAttempts = 30;
      if (pollTimerRef.current) clearInterval(pollTimerRef.current);

      pollTimerRef.current = setInterval(async () => {
        attempts++;
        if (attempts >= maxAttempts) {
          if (pollTimerRef.current) clearInterval(pollTimerRef.current);
          setDetecting(false);
          message.warning(t('hostDetail.detectTimeout'));
          return;
        }
        try {
          const parseRes = await parseDetection(agentId, taskId);
          if (parseRes.code === 200) {
            if (pollTimerRef.current) clearInterval(pollTimerRef.current);
            setDetecting(false);
            message.success(t('hostDetail.detectComplete', { count: parseRes.data.length }));
            fetchSoftwareInventory();
          }
        } catch {
          // Task not done yet
        }
      }, 2000);
    } catch {
      message.error(t('hostDetail.detectRequestFailed'));
      setDetecting(false);
    }
  }, [agentId, fetchSoftwareInventory, t]);

  useEffect(() => {
    fetchData();
    fetchClusters();
    const timer = setInterval(() => {
      fetchData();
      fetchClusters();
    }, 10000);
    return () => {
      ++hostRequestRef.current;
      ++clusterRequestRef.current;
      clearInterval(timer);
    };
  }, [fetchClusters, fetchData]);


  useEffect(() => {
    fetchMetrics(metricsRange);
  }, [fetchMetrics, metricsRange]);

  useEffect(() => {
    fetchSoftwareInventory();
  }, [fetchSoftwareInventory]);

  useEffect(() => {
    return () => {
      if (pollTimerRef.current) clearInterval(pollTimerRef.current);
    };
  }, []);

  if (loading && !agent) {
    return <Spin size="large" style={{ display: 'flex', justifyContent: 'center', marginTop: 100 }} />;
  }

  if (!agent) {
    return <div style={{ textAlign: 'center', padding: 16, color: token.colorTextTertiary }}>{t('hostDetail.notFound')}</div>;
  }

  const status = agent.connected === false ? 0 : agent.status;
  const s = statusMap[status] || statusMap[0];
  const terminalEnabled = agent.id === agentId && status === 1 && !agent.lifecyclePending && agent.lifecycleState !== 'DELETING';
  const terminalHint = status !== 1 ? t('hostDetail.terminalOffline') : undefined;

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

  const softwareColumns: ColumnsType<HostSoftwareInventory> = [
    {
      title: t('hostDetail.softwareName'), dataIndex: 'softwareName', key: 'softwareName', width: 140,
      render: (val: string) => <Typography.Text strong>{val}</Typography.Text>,
    },
    {
      title: t('hostDetail.version'), dataIndex: 'softwareVersion', key: 'softwareVersion', width: 160, ellipsis: true,
      render: (val: string | null) => val || '-',
    },
    {
      title: t('hostDetail.softwareType'), dataIndex: 'softwareType', key: 'softwareType', width: 120,
      render: (val: string) => {
        const st = softwareTypeMap[val] || softwareTypeMap.other;
        return <Tag color={st.color}>{t(`hostDetail.softwareTypes.${st.text}`)}</Tag>;
      },
    },
    {
      title: 'PID', dataIndex: 'processId', key: 'processId', width: 80,
      render: (val: number | null) => val || '-',
    },
    {
      title: t('hostDetail.listeningPorts'), dataIndex: 'listeningPorts', key: 'listeningPorts', width: 140,
      render: (val: string | null) => val ? (
        <Space size={4} wrap>
          {val.split(',').map((p) => <Tag key={p} color="blue">{p}</Tag>)}
        </Space>
      ) : '-',
    },
    {
      title: t('hostDetail.detectTime'), dataIndex: 'detectedAt', key: 'detectedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
  ];

  const containerColumns: ColumnsType<HostSoftwareInventory> = [
    {
      title: t('hostDetail.containerName'), dataIndex: 'dockerContainerName', key: 'dockerContainerName', width: 180, ellipsis: true,
      render: (val: string | null) => <Typography.Text strong ellipsis={{ tooltip: val || undefined }}>{val || '-'}</Typography.Text>,
    },
    {
      title: t('hostDetail.image'), dataIndex: 'dockerImage', key: 'dockerImage', width: 240, ellipsis: true,
      render: (val: string | null) => <Typography.Text code ellipsis={{ tooltip: val || undefined }}>{val || '-'}</Typography.Text>,
    },
    {
      title: t('hostDetail.portMapping'), dataIndex: 'dockerPorts', key: 'dockerPorts', ellipsis: true,
      render: (val: string | null) => val || '-',
    },
    {
      title: t('host.status'), dataIndex: 'dockerContainerStatus', key: 'dockerContainerStatus', width: 160,
      render: (val: string | null) => {
        if (!val) return '-';
        const isUp = val.toLowerCase().startsWith('up');
        return <Tag color={isUp ? 'green' : 'red'}>{val}</Tag>;
      },
    },
    {
      title: t('hostDetail.detectTime'), dataIndex: 'detectedAt', key: 'detectedAt', width: 170,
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
        <DesktopOutlined style={{ marginRight: 8, color: token.colorPrimary }} />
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
            fetchData(true);
          }}
        />
        <Button type="primary" icon={<CodeOutlined />} onClick={() => navigate(`/terminal/${agentId}`)} disabled={!terminalEnabled} title={terminalHint}>
          {t('hostDetail.webTerminal')}
        </Button>
        <Button icon={<ReloadOutlined />} loading={refreshing} onClick={() => fetchData(true)} aria-label={t('common.refresh')} />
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
          <Descriptions.Item label={t('hostDetail.cluster')}>
            {clusters.length > 0 ? (
              <Space wrap size={4}>
                {clusters.map(cluster => (
                  <Button
                    key={cluster.id}
                    type="link"
                    size="small"
                    icon={<ClusterOutlined />}
                    style={{ padding: 0, height: 'auto' }}
                    onClick={() => navigate(`/cluster/${cluster.id}`)}
                  >
                    {cluster.name}
                  </Button>
                ))}
              </Space>
            ) : <Typography.Text type="secondary">{t('hostDetail.noCluster')}</Typography.Text>}
          </Descriptions.Item>
          <Descriptions.Item label={t('host.os')}>{agent.os}</Descriptions.Item>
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
                onAdded={tag => setTags(previous => previous.some(item => item.id === tag.id) ? previous : [...previous, tag])} />}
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

      {agent.id === agentId && (
        <HostFactsCard key={`${agentId}:${agent.generation ?? ''}`} agentId={agentId} generation={agent.generation} canDetect={terminalEnabled} />
      )}

      {/* Software Inventory */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><CloudServerOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.softwareInventory')}</span>}
        extra={
          <Space>
            <Button
              icon={<SearchOutlined />}
              type="primary"
              size="small"
              loading={detecting}
              onClick={handleDetect}
              disabled={!terminalEnabled}
            >
              {detecting ? t('hostDetail.detecting') : t('hostDetail.startDetect')}
            </Button>
            <Button type="text" icon={<ReloadOutlined />} onClick={fetchSoftwareInventory} aria-label={t('common.refresh')} />
          </Space>
        }
        style={{ marginBottom: 16 }}
      >
        <Typography.Paragraph type="secondary">{t('hostFacts.legacyHint')}</Typography.Paragraph>
        <Spin spinning={softwareLoading}>
          <Input.Search allowClear value={softwareSearch} onChange={event => setSoftwareSearch(event.target.value)} placeholder={t('hostDetail.searchSoftware')} style={{ maxWidth: 360, marginBottom: 16 }} />
          <Tabs
            defaultActiveKey="software"
            items={[
              {
                key: 'software',
                label: `${t('hostDetail.runningSoftware')} (${software.length})`,
                children: software.length === 0 ? (
                  <Empty description={t('hostDetail.noSoftwareData')} style={{ padding: '16px 0' }} />
                ) : (
                  <Table<HostSoftwareInventory>
                    columns={softwareColumns}
                    dataSource={software.filter(item => `${item.softwareName} ${item.softwareVersion}`.toLowerCase().includes(softwareSearch.toLowerCase()))}
                    rowKey="id"
                    size="small"
                    pagination={false}
                    scroll={{ x: 800 }}
                  />
                ),
              },
              {
                key: 'docker',
                label: `${t('hostDetail.dockerContainers')} (${containers.length})`,
                children: containers.length === 0 ? (
                  <Empty description={t('hostDetail.noContainers')} style={{ padding: '16px 0' }} />
                ) : (
                  <Table<HostSoftwareInventory>
                    columns={containerColumns}
                    dataSource={containers.filter(item => `${item.dockerContainerName} ${item.dockerImage}`.toLowerCase().includes(softwareSearch.toLowerCase()))}
                    rowKey="id"
                    size="small"
                    pagination={false}
                    scroll={{ x: 900 }}
                  />
                ),
              },
            ]}
          />
        </Spin>
      </Card>

      {/* Recent host lifecycle actions */}
      <div style={{ marginBottom: 16 }}>
        <HostRecentActions agentId={agent.id} refreshKey={actionsRefresh} />
      </div>

      {/* Operation History */}
      <Card
        size="small"
        title={<span style={{ color: token.colorText }}><HistoryOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('hostDetail.executionHistory')}</span>}
      >
        <Input.Search allowClear value={jobSearch} onChange={event => setJobSearch(event.target.value)} placeholder={t('hostDetail.searchExecutions')} style={{ maxWidth: 360, marginBottom: 16 }} />
        <Table<Job>
          columns={jobColumns}
          dataSource={jobs.filter(job => `${job.taskId} ${job.output || ''}`.toLowerCase().includes(jobSearch.toLowerCase()))}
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
};

export default HostDetail;
