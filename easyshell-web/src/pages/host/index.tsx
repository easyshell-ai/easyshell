import { useRef, useState, useCallback, useEffect, useMemo } from 'react';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  Tag, Progress, Space, Button, message, theme, Alert,
  Modal, Form, Input, InputNumber, Drawer, Badge, Popconfirm, Typography, Empty,
  Radio, Checkbox, Tooltip, Upload, Spin, Tabs, Table, Card, Segmented, Row, Col, Select, Dropdown,
} from 'antd';
import type { UploadFile } from 'antd';
import {
  DesktopOutlined, EyeOutlined, CodeOutlined, DownloadOutlined,
  PlusOutlined, HistoryOutlined, ReloadOutlined, DeleteOutlined, SettingOutlined, EllipsisOutlined,
  ImportOutlined, CloudUploadOutlined, WarningOutlined, KeyOutlined, CopyOutlined,
  SearchOutlined, FilterOutlined, LineChartOutlined,
} from '@ant-design/icons';
import { ProTable } from '@ant-design/pro-components';
import type { ProColumns, ActionType } from '@ant-design/pro-components';
import dayjs from 'dayjs';
import { getAgentTags, getAgentMetrics, getHostList, recoverHostIdentity } from '../../api/host';
import type { HostRecoveryResult } from '../../api/host';
import { getServerInfo } from '../../api/system';
import {
  provisionHost, getProvisionList, getProvisionById, deleteProvision, retryProvision,
   resetProvisionHostKey, batchDeploy, importCsv, downloadTemplate,
} from '../../api/provision';
import { hostStatusMap, provisionStatusMap, getResourceColor } from '../../utils/status';
import { formatBytes } from '../../utils/format';
import type { TagVO, HostCredentialVO, MetricSnapshot } from '../../types';
import { useVersion } from '../../hooks/useVersion';
import { useClusterFilter } from '../../hooks/useClusterFilter';
import { Sparkline } from '../../components/common/MiniCharts';
import { buildFleetTrend, currentFleetAverage } from './hostTrend';
import ConnectionActions from './ConnectionActions';
import HostLifecycleMenu from './lifecycle/HostLifecycleMenu';
import ManualInstallModal from './lifecycle/ManualInstallModal';
import { lifecycleHostFromRecord } from './lifecycle/actionAvailability';
import { ACTIVE_PROVISION_STATES, CURRENT_PROVISION_STATES, isActiveProvision, canDeployProvision } from './provisionState';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import HelpTip from '../../components/common/HelpTip';
import { requestSettings } from '../../utils/settingsNavigation';
import './host.css';

const { Text } = Typography;

/** Public provision failure codes are translated; unknown codes stay verbatim for support. */
const PROVISION_CODE_KEYS: Record<string, string> = {
  SSH_HOST_KEY_CHANGED: 'host.provisionCodes.hostKeyChanged',
  SSH_HOST_KEY_UNTRUSTED: 'host.provisionCodes.hostKeyUntrusted',
  SSH_HOST_KEY_PIN_INVALID: 'host.provisionCodes.hostKeyPinInvalid',
  SSH_HOST_KEY_PERSIST_FAILED: 'host.provisionCodes.hostKeyPersistFailed',
  AGENT_SERVICE_UNVERIFIED: 'host.provisionCodes.agentServiceUnverified',
  PROVISION_STEP_FAILED: 'host.provisionCodes.stepFailed',
  EXISTING_INSTALLATION: 'host.provisionStates.EXISTING_INSTALLATION',
  BLOCKED_EXISTING_INSTALLATION: 'host.provisionStates.BLOCKED_EXISTING_INSTALLATION',
  FRESH_INSTALL_ELIGIBLE: 'host.provisionStates.FRESH_INSTALL_ELIGIBLE',
  RECONCILIATION_INCONCLUSIVE: 'host.provisionStates.RECONCILIATION_INCONCLUSIVE',
  INSTALLED_UNVERIFIED: 'host.provisionStates.INSTALLED_UNVERIFIED',
  INTERRUPTED_UNKNOWN: 'host.provisionStates.INTERRUPTED_UNKNOWN',
};

const PROVISION_MESSAGE_KEYS: Record<string, string> = {
  TARGET_ALREADY_SAVED: 'host.provisionMessages.targetAlreadySaved',
  TARGET_ARCHIVED: 'host.provisionMessages.targetArchived',
  TARGET_RECONCILIATION_REQUIRED: 'host.provisionMessages.targetReconciliationRequired',
  PROVISION_ALREADY_ACTIVE: 'host.provisionMessages.provisionAlreadyActive',
  PROVISION_ACTIVE: 'host.provisionMessages.provisionAlreadyActive',
  SERVER_URL_NOT_CONFIGURED: 'host.provisionMessages.serverUrlNotConfigured',
  TARGET_NOT_FOUND: 'host.provisionMessages.targetNotFound',
  TAKEOVER_NOT_ELIGIBLE: 'host.provisionMessages.takeoverNotEligible',
  TAKEOVER_INCOMPLETE: 'host.provisionMessages.takeoverIncomplete',
  TAKEOVER_UNSUPPORTED_INSTALLATION: 'host.provisionMessages.takeoverUnsupported',
};

function provisionSummaryLabel(t: (key: string, options?: Record<string, unknown>) => string, raw: string | null | undefined): string {
  if (!raw) return '—';
  if (PROVISION_CODE_KEYS[raw]) return t(PROVISION_CODE_KEYS[raw]);
  if (PROVISION_MESSAGE_KEYS[raw]) return t(PROVISION_MESSAGE_KEYS[raw]);
  return raw;
}

function provisionMessage(t: (key: string, options?: Record<string, unknown>) => string, raw: string | null | undefined): string | null {
  if (!raw) return null;
  const code = raw.startsWith('DEPLOY_NOT_ACCEPTED_') ? raw.slice('DEPLOY_NOT_ACCEPTED_'.length) : raw;
  const key = PROVISION_MESSAGE_KEYS[code];
  if (key) return t(key);
  if (raw.startsWith('DEPLOY_NOT_ACCEPTED_')) {
    return `${t('host.provisionMessages.deployNotAccepted')} ${code}`;
  }
  if (/^[A-Z][A-Z0-9_]{3,}$/.test(code)) return t('host.provisionMessages.unknownCode', { code });
  return raw;
}

/* ── Agent version checking ── */

function normalizeVersion(v: string): string {
  return v.replace(/^v/i, '');
}

function compareVersions(v1: string, v2: string): number {
  const parts1 = normalizeVersion(v1).split('.').map(Number);
  const parts2 = normalizeVersion(v2).split('.').map(Number);
  for (let i = 0; i < Math.max(parts1.length, parts2.length); i++) {
    const p1 = parts1[i] || 0;
    const p2 = parts2[i] || 0;
    if (p1 < p2) return -1;
    if (p1 > p2) return 1;
  }
  return 0;
}

function isAgentOutdated(version: string | undefined, latestVersion: string | undefined): boolean {
  if (!version || !latestVersion) return false;
  return compareVersions(version, latestVersion) < 0;
}

/* ── CSV Export Utility ── */
function exportCSV(hosts: HostCredentialVO[], agentTags: Record<string, TagVO[]>, t: (key: string) => string) {
  const headers = [t('host.hostname'), t('host.ipAddress'), t('host.status'), t('host.tags'), t('host.os'), t('host.arch'), 'CPU(%)', t('host.memory') + '(%)', t('host.disk') + '(%)', t('host.totalMemory') + '(GB)', t('host.agentVersion'), t('host.lastHeartbeat')];
  const rows = hosts.map((a) => [
    a.hostname || a.hostName || '',
    a.ip,
    a.agentStatus != null ? t((hostStatusMap[a.agentStatus] || hostStatusMap[0]).text) : t(provisionStatusMap[a.provisionStatus]?.text || 'status.provision.pending'),
    a.agentId ? (agentTags[a.agentId] || []).map((tag) => tag.name).join('; ') : '',
    a.os || '',
    a.arch || '',
    a.cpuUsage != null ? a.cpuUsage.toFixed(1) : '',
    a.memUsage != null ? a.memUsage.toFixed(1) : '',
    a.diskUsage != null ? a.diskUsage.toFixed(1) : '',
    a.memTotal ? (a.memTotal / (1024 * 1024 * 1024)).toFixed(1) : '',
    a.agentVersion || '',
    a.lastHeartbeat ? dayjs(a.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '',
  ]);

  const BOM = '\uFEFF';
  const csv = BOM + [headers, ...rows].map((r) => r.map((c) => `"${String(c).replace(/"/g, '""')}"`).join(',')).join('\n');
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8;' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `easyshell-hosts-${dayjs().format('YYYYMMDD-HHmmss')}.csv`;
  a.click();
  URL.revokeObjectURL(url);
}

/** Compute a stable row key for unified list entries */
function getRowKey(record: HostCredentialVO): string {
  return record.id ? `c-${record.id}` : `a-${record.agentId}`;
}

/* ── Component ── */
const Host: React.FC = () => {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { token } = theme.useToken();
  const actionRef = useRef<ActionType>(null);
  const versionInfo = useVersion();
  const latestAgentVersion = versionInfo?.agentVersion;
  const [agentTags, setAgentTags] = useState<Record<string, TagVO[]>>({});
  const [dataSource, setDataSource] = useState<HostCredentialVO[]>([]);
  const [metricsByHost, setMetricsByHost] = useState<Record<string, MetricSnapshot[]>>({});
  const [dataset, setDataset] = useState('agents');
  const [cardView, setCardView] = useState(true);
  const [hostSearch, setHostSearch] = useState('');
  const [hostFilter, setHostFilter] = useState<'all' | 'online' | 'offline' | 'attention'>('all');
  const clusterFilter = useClusterFilter();
  const clusterFilterReady = useRef(false);
  const recordsRef = useRef<HostCredentialVO[]>([]);
  const hostRequest = useRef(0);
  const recordRevisions = useRef(new Map<number, number>());
  const [pollUnknown, setPollUnknown] = useState(false);
  const mounted = useRef(true);
  const pendingWrites = useRef(new Set<number>());
  const createPending = useRef(false);
  const [importErrors, setImportErrors] = useState<{ row: number; code: string }[]>([]);
  const [importSavedCount, setImportSavedCount] = useState(0);
  const importPending = useRef(false);
  const [agentState, setAgentState] = useState<'loading' | 'ready' | 'error'>('loading');
  const [writeUncertain, setWriteUncertain] = useState(false);
  const [selectedCredentials, setSelectedCredentials] = useState<React.Key[]>([]);
  const batchPending = useRef(false);
  const [serverUrlConfigured, setServerUrlConfigured] = useState(true);
  const [recoveryTarget, setRecoveryTarget] = useState<HostCredentialVO | null>(null);
  const [recoveryResult, setRecoveryResult] = useState<HostRecoveryResult | null>(null);
  const [recoveryLoading, setRecoveryLoading] = useState(false);
  const [recoveryError, setRecoveryError] = useState<string | null>(null);
  const hostSummary = useMemo(() => {
    const total = dataSource.length;
    const online = dataSource.filter(record => record.agentStatus === 1).length;
    const offline = dataSource.filter(record => record.agentId && record.agentStatus !== 1).length;
    const attention = dataSource.filter(record => record.agentId && (
      record.agentStatus !== 1
      || (record.cpuUsage ?? 0) >= 85 || (record.memUsage ?? 0) >= 85 || (record.diskUsage ?? 0) >= 90
    )).length;
    return { total, online, offline, attention };
  }, [dataSource]);

  const onlineMetricsHostKey = useMemo(() => [...new Set(dataSource
    .filter(record => Boolean(record.agentId) && record.agentStatus === 1)
    .map(record => record.agentId as string))]
    .sort()
    .slice(0, 24)
    .join(','), [dataSource]);
  const onlineHosts = useMemo(() => dataSource.filter(record => record.agentStatus === 1), [dataSource]);
  const fleetTrend = useMemo(() => buildFleetTrend(metricsByHost), [metricsByHost]);
  const fleetCurrent = useMemo(() => currentFleetAverage(onlineHosts), [onlineHosts]);

  useEffect(() => {
    const ids = onlineMetricsHostKey ? onlineMetricsHostKey.split(',') : [];
    if (ids.length === 0) {
      setMetricsByHost({});
      return undefined;
    }
    let cancelled = false;
    const load = () => {
      void Promise.allSettled(ids.map(async agentId => {
        const response = await getAgentMetrics(agentId, '1h');
        return { agentId, points: response.code === 200 ? (response.data ?? []) : [] };
      })).then(results => {
        if (cancelled) return;
        const next: Record<string, MetricSnapshot[]> = {};
        for (const result of results) {
          if (result.status === 'fulfilled' && result.value.points.length > 0) {
            next[result.value.agentId] = result.value.points;
          }
        }
        setMetricsByHost(next);
      });
    };
    load();
    const timer = window.setInterval(load, 60000);
    return () => { cancelled = true; window.clearInterval(timer); };
  }, [onlineMetricsHostKey]);

  const matchesHost = useCallback((record: HostCredentialVO) => {
    const search = hostSearch.trim().toLowerCase();
    if (search && !`${record.hostname || record.hostName || ''} ${record.ip || ''} ${record.agentId || ''}`.toLowerCase().includes(search)) {
      return false;
    }
    if (!clusterFilter.matches(record.agentId)) return false;
    if (hostFilter === 'all') return true;
    if (hostFilter === 'online') return record.agentStatus === 1;
    if (hostFilter === 'offline') return Boolean(record.agentId) && record.agentStatus !== 1;
    return Boolean(record.agentId) && (
      record.agentStatus !== 1
      || (record.cpuUsage ?? 0) >= 85 || (record.memUsage ?? 0) >= 85 || (record.diskUsage ?? 0) >= 90
    );
  }, [clusterFilter.matches, hostFilter, hostSearch]);

  useEffect(() => {
    if (!clusterFilterReady.current) {
      clusterFilterReady.current = true;
      return;
    }
    actionRef.current?.reload();
  }, [clusterFilter.clusterId, clusterFilter.memberIds]);

  // Provision states
  const [addModalVisible, setAddModalVisible] = useState(false);
  const [manualInstallVisible, setManualInstallVisible] = useState(false);
  const [historyDrawerVisible, setHistoryDrawerVisible] = useState(false);
  const [provisionRecords, setProvisionRecords] = useState<HostCredentialVO[]>([]);
  const [historyState, setHistoryState] = useState<'idle' | 'loading' | 'success' | 'error'>('idle');
  const historyRequest = useRef(0);
  const [submitting, setSubmitting] = useState(false);
  const pollingTimers = useRef<Record<number, ReturnType<typeof setTimeout>>>({});
  const pollingAttempts = useRef<Record<number, string>>({});
  const [form] = Form.useForm();
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);

  // Import states
  const [importModalVisible, setImportModalVisible] = useState(false);
  const [importFileList, setImportFileList] = useState<UploadFile[]>([]);
  const [importing, setImporting] = useState(false);

  // Watch form fields
  const authType = Form.useWatch('authType', form);
  const authMode = Form.useWatch('authMode', form);
  const deployNow = Form.useWatch('deployNow', form);
  const mergeRecord = useCallback((record: HostCredentialVO) => {
    if (record.id != null) recordRevisions.current.set(record.id, (recordRevisions.current.get(record.id) || 0) + 1);
    recordsRef.current = [record, ...recordsRef.current.filter(item => item.id !== record.id)];
    setProvisionRecords(recordsRef.current);
  }, []);

  // Auto-refresh every 30s
  useEffect(() => {
    const timer = setInterval(() => {
      actionRef.current?.reload();
    }, 30000);
    return () => clearInterval(timer);
  }, []);

  // Check the advertised address, including an environment-provided fallback.
  useEffect(() => {
    getServerInfo().then((res) => {
      if (res.code === 200) {
        setServerUrlConfigured(!!res.data?.effectiveUrl?.trim());
      }
    }).catch(() => { /* ignore */ });
  }, []);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      historyRequest.current += 1;
      ++hostRequest.current;
      Object.values(pollingTimers.current).forEach(clearTimeout);
    };
  }, []);

  const pollStatus = useCallback((id: number, attemptId?: string | null) => {
    if (!attemptId) { setPollUnknown(true); return; }
    if (pollingAttempts.current[id] === attemptId) return;
    if (pollingTimers.current[id]) clearTimeout(pollingTimers.current[id]);
    pollingAttempts.current[id] = attemptId;
    const startTime = Date.now();
    const maxDuration = 5 * 60 * 1000;

    const tick = async () => {
      if (!mounted.current || pollingAttempts.current[id] !== attemptId) return;
      if (Date.now() - startTime > maxDuration) {
        delete pollingTimers.current[id];
        delete pollingAttempts.current[id];
        setPollUnknown(true);
        return;
      }
      try {
        const revision = recordRevisions.current.get(id);
        const res = await getProvisionById(id);
        if (!mounted.current || pollingAttempts.current[id] !== attemptId) return;
        if (revision !== recordRevisions.current.get(id)) { pollingTimers.current[id] = setTimeout(tick, 3000); return; }
        if (res.code === 200 && res.data?.id === id) {
          const current = recordsRef.current.find(record => record.id === id);
          if (current?.latestAttemptId !== attemptId || res.data.latestAttemptId !== attemptId) { delete pollingTimers.current[id]; delete pollingAttempts.current[id]; return; }
          mergeRecord(res.data);
          const status = res.data.provisionStatus;
          if (res.data.archived || !ACTIVE_PROVISION_STATES.has(status)) {
            delete pollingTimers.current[id];
            delete pollingAttempts.current[id];
            return;
          }
        } else throw new Error('poll');
      } catch {
        if (!mounted.current) return;
        setPollUnknown(true);
        delete pollingTimers.current[id];
        delete pollingAttempts.current[id];
        return;
      }
      pollingTimers.current[id] = setTimeout(tick, 3000);
    };
    pollingTimers.current[id] = setTimeout(tick, 3000);
  }, [mergeRecord]);
  const handleUpdatedRecord = useCallback((record: HostCredentialVO) => {
    mergeRecord(record);
    if (record.id && isActiveProvision(record)) pollStatus(record.id, record.latestAttemptId);
  }, [mergeRecord, pollStatus]);

  const loadProvisionHistory = useCallback(async () => {
    const request = ++historyRequest.current;
    const revisions = new Map(recordRevisions.current);
    setHistoryState('loading');
    try {
      const res = await getProvisionList();
      if (request !== historyRequest.current) return;
      if (res.code === 200 && Array.isArray(res.data)) {
        const changed = recordsRef.current.filter(record => record.id != null && recordRevisions.current.get(record.id) !== revisions.get(record.id));
        const changedIds = new Set(changed.map(record => record.id));
        const merged = [...changed, ...res.data.filter(record => !changedIds.has(record.id))];
        recordsRef.current = merged;
        setProvisionRecords(merged);
        setHistoryState('success');
        setWriteUncertain(false);
        merged.forEach((r) => {
          if (isActiveProvision(r) && !r.archived && r.id) {
            pollStatus(r.id, r.latestAttemptId);
          } else if (r.id) {
            clearTimeout(pollingTimers.current[r.id]); delete pollingTimers.current[r.id]; delete pollingAttempts.current[r.id];
          }
        });
      } else {
        setProvisionRecords([]);
        setHistoryState('error');
      }
    } catch {
      if (request !== historyRequest.current) return;
      setProvisionRecords([]);
      setHistoryState('error');
    }
  }, [pollStatus]);

  const handleAddServer = useCallback(async () => {
    if (createPending.current || writeUncertain) return;
    createPending.current = true;
    setSubmitting(true);
    let posted = false;
    try {
      const values = await form.validateFields();
      setSubmitting(true);
      posted = true;
      const res = await provisionHost({
        ip: values.ip,
        sshPort: values.sshPort,
        sshUsername: values.sshUsername,
        sshPassword: values.authType === 'key' ? undefined : values.sshPassword,
        authType: values.authType,
        sshPrivateKey: values.authType === 'key' ? values.sshPrivateKey : undefined,
        hostName: values.hostName,
        authMode: values.authMode === 'bound' ? 'bound' : 'legacy',
        deployNow: values.deployNow === true,
      });
      if (res.code === 200 && res.data) {
        message.info(res.data.queueErrorCode ? `${t('host.addHostSuccess')} · ${res.data.queueErrorCode}` : values.deployNow && res.data.latestAttemptId ? t('host.deployTaskSubmitted') : t('host.addHostSuccess'));
        mergeRecord(res.data);
        setHistoryState('success');
        setDataset('provision');
        // A successful create must never remain a resubmittable creation draft.
        setAddModalVisible(false);
        form.resetFields();
        if (values.deployNow && res.data.id) {
          const current = await getProvisionById(res.data.id);
          if (current.code !== 200 || current.data?.id !== res.data.id) throw new Error('reconcile');
          mergeRecord(current.data);
          if (isActiveProvision(current.data)) pollStatus(current.data.id!, current.data.latestAttemptId);
        }
        setAddModalVisible(false);
        form.resetFields();
        actionRef.current?.reload();
        if (values.deployNow) {
          setHistoryDrawerVisible(true);
        }
      } else {
        message.error(provisionMessage(t, res.message) || t('common.submitFailed'));
      }
    } catch {
      if (posted) { setWriteUncertain(true); message.error(t('host.writeUncertain')); await loadProvisionHistory(); }
    } finally {
      createPending.current = false;
      setSubmitting(false);
    }
  }, [form, pollStatus, mergeRecord, t, writeUncertain, loadProvisionHistory]);

  const handleRetry = useCallback(async (id: number) => {
    if (pendingWrites.current.has(id)) return;
    pendingWrites.current.add(id);
    try {
      const res = await retryProvision(id);
      if (res.code === 200 && res.data) {
        message.success(t('host.retrySubmitted'));
        mergeRecord(res.data);
        if (res.data.id) pollStatus(res.data.id, res.data.latestAttemptId);
        actionRef.current?.reload();
      } else {
        message.error(provisionMessage(t, res.message) || t('host.retryFailed'));
      }
    } catch {
      message.error(t('host.retryFailed'));
    } finally {
      pendingWrites.current.delete(id);
    }
  }, [pollStatus, mergeRecord, t]);

  const handleResetHostKey = useCallback(async (id: number) => {
    if (pendingWrites.current.has(id)) return;
    pendingWrites.current.add(id);
    try {
      const res = await resetProvisionHostKey(id);
      if (res.code === 200 && res.data) {
        message.success(t('host.hostKeyResetSuccess'));
        mergeRecord(res.data);
        await loadProvisionHistory();
      } else {
        message.error(provisionMessage(t, res.message) || t('host.hostKeyResetFailed'));
      }
    } catch {
      message.error(t('host.hostKeyResetFailed'));
    } finally {
      pendingWrites.current.delete(id);
    }
  }, [loadProvisionHistory, mergeRecord, t]);

  const handleDelete = useCallback(async (id: number) => {
    try {
      const res = await deleteProvision(id);
      if (res.code === 200) {
        message.success(t('common.deleted'));
        const record = recordsRef.current.find(item => item.id === id);
        if (record) mergeRecord({ ...record, archived: true });
        if (pollingTimers.current[id]) {
          clearTimeout(pollingTimers.current[id]);
          delete pollingTimers.current[id];
        }
      } else {
        message.error(provisionMessage(t, res.message) || t('common.deleteFailed'));
      }
    } catch {
      message.error(t('common.deleteFailed'));
    }
  }, [t, mergeRecord]);

  const openRecovery = useCallback((record: HostCredentialVO) => {
    setRecoveryTarget(record);
    setRecoveryResult(null);
    setRecoveryError(null);
  }, []);

  const closeRecovery = useCallback(() => {
    if (recoveryLoading) return;
    setRecoveryTarget(null);
    setRecoveryResult(null);
    setRecoveryError(null);
  }, [recoveryLoading]);

  const handleRecoverIdentity = useCallback(async () => {
    if (!recoveryTarget?.agentId || recoveryLoading) return;
    setRecoveryLoading(true);
    setRecoveryError(null);
    try {
      const res = await recoverHostIdentity(recoveryTarget.agentId);
      if (res.code === 200 && res.data) {
        setRecoveryResult(res.data);
      } else {
        setRecoveryError(provisionMessage(t, res.message) || t('host.recoverFailed'));
      }
    } catch {
      setRecoveryError(t('host.recoverFailed'));
    } finally {
      setRecoveryLoading(false);
    }
  }, [recoveryLoading, recoveryTarget, t]);

  const copyRecoveryToken = useCallback(async () => {
    if (!recoveryResult?.enrollmentToken) return;
    try {
      await navigator.clipboard.writeText(recoveryResult.enrollmentToken);
      message.success(t('host.tokenCopied'));
    } catch {
      message.error(t('common.copyFailed'));
    }
  }, [recoveryResult, t]);

  const handleBatchDeploy = useCallback(async () => {
    if (batchPending.current) return;
    // Filter selected rows to get credential IDs where status is PENDING, FAILED, or UNINSTALLED
    const credentialIds = selectedCredentials.map(Number)
      .filter((id) => {
        const record = provisionRecords.find((r) => r.id === id);
        return record && canDeployProvision(record);
      });
    if (credentialIds.length === 0) return;
    batchPending.current = true;
    try {
      const res = await batchDeploy(credentialIds);
      if (res.code === 200 && res.data) {
        const accepted = res.data.filter(result => result.accepted === true);
        message.info(t('host.batchResult', { accepted: accepted.length, rejected: res.data.length - accepted.length }));
        setSelectedRowKeys([]);
        setSelectedCredentials([]);
        res.data.forEach(result => {
          if (result.target?.id !== result.credentialId) return;
          mergeRecord(result.target);
          if (result.accepted && isActiveProvision(result.target)) pollStatus(result.credentialId, result.attemptId);
        });
        actionRef.current?.reload();
        setHistoryDrawerVisible(true);
        void loadProvisionHistory();
      } else {
        message.error(provisionMessage(t, res.message) || t('host.batchDeployFailed'));
        void loadProvisionHistory();
      }
    } catch {
      message.error(t('host.batchDeployFailed'));
      // A batch can commit independently per row; reload rather than resubmitting.
      void loadProvisionHistory();
    } finally {
      batchPending.current = false;
    }
  }, [selectedCredentials, provisionRecords, pollStatus, loadProvisionHistory, mergeRecord, t]);

  const handleImportCsv = useCallback(async () => {
    if (importPending.current || writeUncertain || importFileList.length === 0 || !importFileList[0].originFileObj) return;
    importPending.current = true;
    setImporting(true);
    try {
      const res = await importCsv(importFileList[0].originFileObj);
      if (res.code === 200 && res.data) {
        res.data.saved.forEach(mergeRecord);
        setImportErrors(res.data.errors);
        setImportSavedCount(res.data.saved.length);
        setImportFileList([]);
        setHistoryState('success');
        setDataset('provision');
        message.info(t('host.importSaved', { count: res.data.saved.length, errors: res.data.errors.length }));
        if (!res.data.errors.length) { setImportModalVisible(false); setImportFileList([]); }
        actionRef.current?.reload();
      } else {
        message.error(provisionMessage(t, res.message) || t('host.importFailed'));
      }
    } catch {
      setWriteUncertain(true);
      setImportFileList([]);
      message.error(t('host.writeUncertain'));
      await loadProvisionHistory();
    } finally {
      importPending.current = false;
      setImporting(false);
    }
  }, [importFileList, t, mergeRecord, writeUncertain, loadProvisionHistory]);

  const columns: ProColumns<HostCredentialVO>[] = [
    {
      title: t('host.hostname'),
      dataIndex: 'hostname',
      key: 'hostname',
      width: 200,
      fixed: 'left',
      ellipsis: true,
      sorter: (a, b) => (a.hostname || a.hostName || '').localeCompare(b.hostname || b.hostName || ''),
      render: (_, record) => {
        const displayName = record.hostName || record.hostname || record.ip || '—';
        if (record.agentId) {
          return (
            <Tooltip title={displayName}>
              <a className="es-table-anchor-link" onClick={() => navigate(`/host/${record.agentId}`)} style={{ fontWeight: 500 }}>
                <DesktopOutlined style={{ flexShrink: 0 }} />
                <span>{displayName}</span>
              </a>
            </Tooltip>
          );
        }
        return (
          <Tooltip title={displayName}>
            <span className="es-table-anchor-link" style={{ fontWeight: 500 }}>
              <DesktopOutlined style={{ flexShrink: 0 }} />
              <span>{displayName}</span>
            </span>
          </Tooltip>
        );
      },
    },
    {
      title: t('host.ipAddress'),
      dataIndex: 'ip',
      key: 'ip',
      width: 145,
      ellipsis: true,
      sorter: (a, b) => (a.ip || '').localeCompare(b.ip || ''),
    },
    {
      title: t('host.status'),
      key: 'status',
      width: 170,
      render: (_, record) => {
        if (record.agentStatus != null) {
          const s = hostStatusMap[record.agentStatus] || hostStatusMap[0];
          const mode = <Tag color={record.authMode === 'bound' ? 'green' : 'default'}>{record.authMode === 'bound' ? 'bound' : 'legacy'}</Tag>;
          if (record.agentStatus === 0) {
            return (
              <Space direction="vertical" size={0}>
                <Space size={4} wrap><Tag color={s.color}>{t(s.text)}</Tag>{mode}</Space>
                {record.authMode === 'bound' && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion) && <Tooltip title={t('host.keyExpiredTooltip')}>
                  <Text type="warning" style={{ fontSize: 12 }}>{t('host.keyExpiredReinstall')}</Text>
                </Tooltip>}
              </Space>
            );
          }
          return <Space size={4} wrap><Tag color={s.color}>{t(s.text)}</Tag>{mode}</Space>;
        }
        const ps = provisionStatusMap[record.provisionStatus] || provisionStatusMap.PENDING;
        return (
          <Tag color={ps.color} icon={ps.icon}>
            {t(ps.text)}
          </Tag>
        );
      },
    },
    {
      title: t('host.provisionStatus'),
      dataIndex: 'provisionStatus',
      key: 'provisionStatus',
      width: 110,
      filters: [
        { text: t('host.statusPending'), value: 'PENDING' },
        { text: t('host.statusDeployed'), value: 'SUCCESS' },
        { text: t('host.statusFailed'), value: 'FAILED' },
      ],
      onFilter: (value, record) => record.provisionStatus === value,
      render: (_, record) => {
        if (!record.provisionStatus) return '-';
        const ps = provisionStatusMap[record.provisionStatus] || provisionStatusMap.PENDING;
        return (
          <Tag color={ps.color} icon={ps.icon}>
            {t(ps.text)}
          </Tag>
        );
      },
    },
    {
      title: t('host.tags'),
      key: 'tags',
      width: 200,
      search: false,
      render: (_, record) => {
        if (!record.agentId) return '-';
        const tags = agentTags[record.agentId];
        if (!tags || tags.length === 0) return '-';
        return (
          <Space size={[0, 4]} wrap>
            {tags.map((tag) => <Tag key={tag.id} color={tag.color || 'blue'}>{tag.name}</Tag>)}
          </Space>
        );
      },
    },
    {
      title: t('host.os'),
      dataIndex: 'os',
      key: 'os',
      width: 100,
      render: (_, record) => record.os || '-',
    },
    {
      title: t('host.arch'),
      dataIndex: 'arch',
      key: 'arch',
      width: 90,
      render: (_, record) => record.arch || '-',
    },
    {
      title: 'CPU',
      dataIndex: 'cpuUsage',
      key: 'cpuUsage',
      width: 120,
      search: false,
      sorter: (a, b) => (a.cpuUsage ?? 0) - (b.cpuUsage ?? 0),
      render: (_, record) => {
        if (record.cpuUsage == null) return '-';
        const val = record.cpuUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.memory'),
      dataIndex: 'memUsage',
      key: 'memUsage',
      width: 120,
      search: false,
      sorter: (a, b) => (a.memUsage ?? 0) - (b.memUsage ?? 0),
      render: (_, record) => {
        if (record.memUsage == null) return '-';
        const val = record.memUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.disk'),
      dataIndex: 'diskUsage',
      key: 'diskUsage',
      width: 120,
      search: false,
      sorter: (a, b) => (a.diskUsage ?? 0) - (b.diskUsage ?? 0),
      render: (_, record) => {
        if (record.diskUsage == null) return '-';
        const val = record.diskUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.totalMemory'),
      dataIndex: 'memTotal',
      key: 'memTotal',
      width: 100,
      search: false,
      sorter: (a, b) => (a.memTotal ?? 0) - (b.memTotal ?? 0),
      render: (_, record) => record.memTotal ? formatBytes(record.memTotal) : '-',
    },
    {
      title: t('host.agentVersion'),
      dataIndex: 'agentVersion',
      key: 'agentVersion',
      width: 130,
      render: (_, record) => {
        if (!record.agentVersion) return '-';
        const outdated = isAgentOutdated(record.agentVersion, latestAgentVersion);
        if (outdated) {
          return (
            <Tooltip title={t('host.agentOutdated', { current: record.agentVersion, latest: latestAgentVersion })}>
              <Space size={4}>
                <Text type="warning">{record.agentVersion}</Text>
                <WarningOutlined style={{ color: token.colorWarning }} />
              </Space>
            </Tooltip>
          );
        }
        return <Text type="success">{record.agentVersion}</Text>;
      },
    },
    {
      title: t('host.lastHeartbeat'),
      dataIndex: 'lastHeartbeat',
      key: 'lastHeartbeat',
      width: 170,
      search: false,
      sorter: (a, b) => new Date(a.lastHeartbeat || 0).getTime() - new Date(b.lastHeartbeat || 0).getTime(),
      render: (_, record) => record.lastHeartbeat ? dayjs(record.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('common.actions'),
      key: 'action',
      width: 220,
      fixed: 'right',
      search: false,
      render: (_, record) => {
        // 1. Deployed host (has agent) — always show full actions
        if (record.agentId) {
          const lifecycleHost = lifecycleHostFromRecord(record);
          return (
            <Space size={4} wrap>
              <Button type="link" size="small" icon={<CodeOutlined />} onClick={() => navigate(`/terminal/${record.agentId}`)} disabled={record.agentStatus !== 1}>{t('host.terminal')}</Button>
              <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => navigate(`/host/${record.agentId}`)}>{t('common.detail')}</Button>
              {record.agentStatus === 0 && record.authMode === 'bound' && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion) && (
                <Button type="link" size="small" icon={<KeyOutlined />} onClick={() => openRecovery(record)}>{t('host.updateAgent')}</Button>
              )}
              {lifecycleHost && <HostLifecycleMenu
                compact
                host={lifecycleHost}
                onChanged={() => actionRef.current?.reload()}
              />}
            </Space>
          );
        }

        return '—';
      },
    },
  ];

  const fetchHostData = useCallback(async (params: { current?: number; pageSize?: number }) => {
    const request = ++hostRequest.current;
    setAgentState('loading');
    try {
    const res = await getHostList();
    if (request !== hostRequest.current) return { data: [], success: false, total: 0 };
    if (res.code === 200) {
      const entries: HostCredentialVO[] = (res.data || []).map((agent) => ({
        ...agent, id: null, agentId: agent.id, agentStatus: agent.status,
        sshPort: 0, sshUsername: '', authType: '', hostName: null,
        provisionStatus: '', provisionLog: '', errorMessage: null,
      }));
      setDataSource(entries);
      setAgentState('ready');
      // Fetch tags for entries that have agents
      entries.forEach((entry) => {
        if (entry.agentId) {
          getAgentTags(entry.agentId).then((tagRes) => {
            if (tagRes.code === 200) {
              setAgentTags((prev) => ({ ...prev, [entry.agentId!]: tagRes.data || [] }));
            }
          }).catch(() => {});
        }
      });
      const filtered = entries.filter(matchesHost);
      return {
        data: filtered.slice(((params.current || 1) - 1) * (params.pageSize || 20), (params.current || 1) * (params.pageSize || 20)),
        success: true,
        total: filtered.length,
      };
    }
    throw new Error('agents');
    } catch {
      if (request === hostRequest.current) setAgentState('error');
      return { data: [], success: false, total: 0 };
    }
  }, [matchesHost]);

  return (
    <PageShell
      title={<><DesktopOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('host.management')}</>}
      extra={
        <Space wrap>
          <HelpTip title={t('host.summaryHint')} ariaLabel={t('host.summaryHintAria')} />
          <Button icon={<KeyOutlined />} onClick={() => setManualInstallVisible(true)}>{t('hostLifecycle.manualInstall.button')}</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setAddModalVisible(true)}>{t('host.addServer')}</Button>
          <Button icon={<ImportOutlined />} onClick={() => setImportModalVisible(true)}>{t('host.importCSV')}</Button>
          <Dropdown trigger={['click']} menu={{
            items: [
              { key: 'history', icon: <HistoryOutlined />, label: t('host.deployHistory'), onClick: () => { setHistoryDrawerVisible(true); void loadProvisionHistory(); } },
              { key: 'export', icon: <DownloadOutlined />, label: t('host.exportCSV'), disabled: !dataSource.length, onClick: () => exportCSV(dataSource, agentTags, t) },
            ],
          }}>
            <Button aria-label={t('common.actions')} icon={<EllipsisOutlined />} />
          </Dropdown>
        </Space>
      }
    >
      <PageStats items={[
        { key: 'total', label: t('host.summaryTotal'), value: hostSummary.total, hint: t('host.summaryTotalHint') },
        { key: 'online', label: t('host.summaryOnline'), value: hostSummary.online, tone: 'success', hint: t('host.summaryOnlineHint') },
        { key: 'offline', label: t('host.summaryOffline'), value: hostSummary.offline, tone: 'error', hint: t('host.summaryOfflineHint') },
        { key: 'attention', label: t('host.summaryAttention'), value: hostSummary.attention, tone: 'warning', hint: t('host.summaryAttentionHint') },
      ]} />
      <Card size="small" className="host-filter-card" styles={{ body: { padding: 12 } }}>
        <div className="host-page-toolbar">
          <div className="host-page-toolbar-main">
            <Input allowClear prefix={<SearchOutlined />} value={hostSearch} onChange={event => setHostSearch(event.target.value)} placeholder={t('host.searchRecords')} style={{ width: 260 }} />
            <Select
              value={hostFilter}
              onChange={setHostFilter}
              style={{ minWidth: 140, width: 'auto', maxWidth: '100%' }} popupMatchSelectWidth={false}
              prefix={<FilterOutlined />}
              options={[
                { value: 'all', label: t('host.filterAll') },
                { value: 'online', label: t('host.filterOnline') },
                { value: 'offline', label: t('host.filterOffline') },
                { value: 'attention', label: t('host.filterAttention') },
              ]}
            />
            <Select<number>
              allowClear
              value={clusterFilter.clusterId}
              onChange={(value) => {
                clusterFilter.setClusterId(value);
                actionRef.current?.reload();
              }}
              loading={clusterFilter.loading}
              style={{ width: 190 }}
              placeholder={t('host.filterCluster')}
              aria-label={t('host.filterCluster')}
              options={clusterFilter.clusters.map(cluster => ({
                value: cluster.id,
                label: cluster.name,
              }))}
            />
            <Segmented value={cardView ? 'cards' : 'table'} onChange={value => setCardView(value === 'cards')} options={[{ value: 'table', label: t('cluster.tableView') }, { value: 'cards', label: t('cluster.cardView') }]} />
          </div>
          <div className="host-page-toolbar-side">
            <Button icon={<ReloadOutlined />} onClick={() => { actionRef.current?.reload(); if (dataset === 'provision') void loadProvisionHistory(); }}>{t('host.refreshHosts')}</Button>
          </div>
        </div>
      </Card>
      <Card
        size="small"
        className="host-trend-card"
        title={<span className="host-trend-title"><LineChartOutlined />{t('hostDetail.resourceHistory')}</span>}
        extra={<Tag>{t('host.summaryOnline')}: {hostSummary.online}</Tag>}
      >
        {fleetTrend.length < 2 ? (
          <div className="host-trend-current">
            {([
              ['cpuUsage', t('hostDetail.cpuUsage')],
              ['memUsage', t('hostDetail.memoryUsage')],
              ['diskUsage', t('hostDetail.diskUsage')],
            ] as const).map(([key, label]) => {
              const current = fleetTrend.at(-1)?.[key] ?? fleetCurrent[key];
              return <span key={key}><i>{label}</i><strong>{current == null ? '—' : `${current.toFixed(1)}%`}</strong></span>;
            })}
          </div>
        ) : (
        <Row gutter={[16, 12]}>
          {([
            ['cpuUsage', t('hostDetail.cpuUsage'), 'primary'],
            ['memUsage', t('hostDetail.memoryUsage'), 'success'],
            ['diskUsage', t('hostDetail.diskUsage'), 'warning'],
          ] as const).map(([key, label, tone]) => {
            const history = fleetTrend.map(point => point[key]);
            const current = fleetTrend.at(-1)?.[key] ?? fleetCurrent[key];
            return <Col xs={24} md={8} key={key}>
              <div className="host-trend-metric">
                <div className="host-trend-metric-head">
                  <span>{label}</span>
                  <strong>{current == null ? '—' : `${current.toFixed(1)}%`}</strong>
                </div>
                <Sparkline values={history} width={200} height={34} tone={tone} ariaLabel={label} />
              </div>
            </Col>;
          })}
        </Row>
        )}
      </Card>
      <Tabs activeKey={dataset} onChange={key => { setDataset(key); if (key === 'provision') void loadProvisionHistory(); }} items={[{ key: 'agents', label: t('host.registeredAgents') }, { key: 'provision', label: t('host.connectionRecords') }]} />
      {dataset === 'agents' && agentState === 'error' && <Alert type="error" title={t('host.agentsLoadFailed')} action={<Button onClick={() => { void fetchHostData({ current: 1, pageSize: 20 }); }}>{t('common.refresh')}</Button>} />}
      {writeUncertain && <Alert type="warning" title={t('host.writeUncertain')} action={<Button onClick={() => void loadProvisionHistory()}>{t('common.refresh')}</Button>} />}
      {pollUnknown && <Alert type="warning" message={t('host.pollUnknown')} action={<Button onClick={() => { setPollUnknown(false); void loadProvisionHistory(); }}>{t('common.refresh')}</Button>} />}
      {!serverUrlConfigured && !manualInstallVisible && (
        <Alert
          message={t('host.serverUrlNotConfiguredTitle')}
          description={t('host.serverUrlAdvisory')}
          type="warning"
          showIcon
          banner
          action={
            <Button size="small" type="primary" icon={<SettingOutlined />} onClick={() => requestSettings('system')}>
              {t('nav.system_config')}
            </Button>
          }
          style={{ marginBottom: 16 }}
        />
      )}
      <div style={{ display: dataset === 'agents' && !cardView ? undefined : 'none' }}><ProTable<HostCredentialVO>
      columns={columns}
      actionRef={actionRef}
      request={fetchHostData}
      rowKey={getRowKey}
      search={false}
      scroll={{ x: 1100 }}
      rowSelection={{
        selectedRowKeys,
        onChange: (keys) => setSelectedRowKeys(keys),
      }}
      headerTitle={false}
      toolBarRender={() => []}
      postData={(records: HostCredentialVO[]) => records.filter(matchesHost)}
      options={{
        density: true,
        setting: {
          listsHeight: 400,
        },
        reload: false,
      }}

      columnsState={{
        persistenceKey: 'easyshell-host-table-v2',
        persistenceType: 'localStorage',
      }}
      pagination={{
        pageSize: 20,
        showSizeChanger: true,
        pageSizeOptions: ['10', '20', '50', '100'],
        showTotal: (total, range) => `${range[0]}-${range[1]} / ${total} ${t('host.units')}`,
      }}
      cardBordered
      /></div>
      {(dataset === 'provision' || cardView) && <>
        {dataset === 'provision' && <Space wrap style={{ marginBottom: 16 }}><Button disabled={!selectedCredentials.length} onClick={() => void handleBatchDeploy()}>{t('host.batchDeploy')}</Button></Space>}
        {dataset === 'provision' && historyState === 'error' ? <Alert type="error" message={t('host.loadHistoryFailed')} /> : (() => {
          const records = (dataset === 'provision' ? provisionRecords : dataSource).filter(matchesHost);
          const actions = (record: HostCredentialVO) => record.agentId ? (() => {
            const lifecycleHost = lifecycleHostFromRecord(record);
            return <Space wrap>
              <Button onClick={() => navigate(`/host/${record.agentId}`)}>{t('common.detail')}</Button>
              <Button disabled={record.agentStatus !== 1} onClick={() => navigate(`/terminal/${record.agentId}`)}>{t('host.terminal')}</Button>
              {record.agentStatus === 0 && record.authMode === 'bound' && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion) && <Button icon={<KeyOutlined />} onClick={() => openRecovery(record)}>{t('host.updateAgent')}</Button>}
              {lifecycleHost && <HostLifecycleMenu host={lifecycleHost} onChanged={() => actionRef.current?.reload()} />}
            </Space>;
          })() : <ConnectionActions record={record} onDeploy={handleRetry} onArchive={handleDelete} onUpdated={handleUpdatedRecord} />;
          const status = (record: HostCredentialVO) => record.agentId ? t((hostStatusMap[record.agentStatus ?? 0] || hostStatusMap[0]).text) : record.provisionStatus === 'UNINSTALLED' ? t('status.provision.uninstalled') : record.archived ? t('host.archived') : t(CURRENT_PROVISION_STATES.has(record.provisionStatus) ? provisionStatusMap[record.provisionStatus].text : 'host.legacyUnverified');
           return cardView ? <Row gutter={[16, 16]}>{!records.length && <Col span={24}><Empty description={t(dataset === 'agents' && agentState === 'loading' ? 'common.loading' : 'host.noMatchingRecords')} /></Col>}{records.map(record => <Col xs={24} md={12} xl={8} key={getRowKey(record)}><Card className="host-card" styles={{ body: { padding: 20 } }}>
             <div className="host-card-head"><span className="host-card-icon"><DesktopOutlined /></span><div className="host-card-title"><strong>{record.hostname || record.hostName || record.ip || '—'}</strong>{(record.hostname || record.hostName) && <span>{record.ip || '—'}</span>}</div><Space size={4} wrap><Tag color={record.agentStatus === 1 ? 'success' : record.agentId ? 'error' : 'default'}>{status(record)}</Tag>{record.agentId && <Tag color={record.authMode === 'bound' ? 'green' : 'default'}>{record.authMode === 'bound' ? 'bound' : 'legacy'}</Tag>}</Space></div>
             {record.agentId && record.agentStatus === 0 && record.authMode === 'bound' && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion) && (
               <Alert type="warning" showIcon style={{ marginBottom: 12 }}
                 message={t('host.keyExpiredReinstall')} description={t('host.keyExpiredTooltip')} />
             )}
             {record.agentId ? <>
               <Text type="secondary">{[record.os, record.arch, record.memTotal ? formatBytes(record.memTotal) : null].filter(Boolean).join(' · ') || '—'}</Text>
               <div className="host-card-metrics">{[['cpuUsage', 'CPU', record.cpuUsage, 'primary'], ['memUsage', t('host.memory'), record.memUsage, 'success'], ['diskUsage', t('host.disk'), record.diskUsage, 'warning']].map(([key, label, value, tone]) => <div className="host-card-metric" key={String(key)}><span title={String(label)}>{label}</span>{typeof value === 'number' ? <Progress percent={Number(value.toFixed(1))} size="small" strokeColor={getResourceColor(value)} style={{ margin: 0 }} /> : <Text type="secondary">—</Text>}<Sparkline values={(metricsByHost[record.agentId!] || []).map(point => point[key as 'cpuUsage' | 'memUsage' | 'diskUsage'])} width={54} height={18} tone={tone as 'primary' | 'success' | 'warning'} ariaLabel={`${label} ${t('hostDetail.resourceHistory')}`} /></div>)}</div>
               <Space size={[0, 4]} wrap>{(agentTags[record.agentId] || []).map(tag => <Tag key={tag.id} color={tag.color || 'blue'}>{tag.name}</Tag>)}</Space>
               <div className="host-card-meta">{t('host.lastHeartbeat')}: {record.lastHeartbeat ? dayjs(record.lastHeartbeat).format('MM-DD HH:mm:ss') : '—'}</div>
             </> : <><div style={{ marginBottom: 12 }}><Checkbox disabled={!canDeployProvision(record)} checked={selectedCredentials.includes(record.id!)} onChange={event => setSelectedCredentials(previous => event.target.checked ? [...previous, record.id!] : previous.filter(id => id !== record.id))}>{t('host.batchDeploy')}</Checkbox></div><p style={{ overflowWrap: 'anywhere' }}>{t('host.attempt')}: {record.latestAttemptId || '—'}</p><p>{provisionSummaryLabel(t, record.attemptSummary)}</p></>}
             <div className="host-card-footer">{actions(record)}</div>
           </Card></Col>)}</Row>
             : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}><Table className="ops-table" rowKey="id" rowSelection={{ selectedRowKeys: selectedCredentials, onChange: setSelectedCredentials, getCheckboxProps: record => ({ disabled: !canDeployProvision(record) }) }} dataSource={records} loading={historyState === 'loading'} scroll={{ x: 960 }} columns={[
               { title: t('host.hostname'), width: 190, ellipsis: true, render: (_, record) => record.hostName || '—' },
               { title: t('host.ipAddress'), dataIndex: 'ip', width: 145, ellipsis: true },
               { title: t('host.status'), width: 150, render: (_, record) => status(record) },
               { title: t('host.attempt'), width: 150, ellipsis: true, render: (_, record) => record.latestAttemptId || '—' },
               { title: t('host.attemptSummary'), ellipsis: true, render: (_, record) => provisionSummaryLabel(t, record.attemptSummary) },
               { title: t('common.actions'), width: 360, render: (_, record) => actions(record) },
             ]} /></Card>;
        })()}
      </>}

      {/* Add Server Modal */}
      <Modal
        title={t('host.addServer')}
        open={addModalVisible}
        onOk={handleAddServer}
        onCancel={() => {
          if (createPending.current) return;
          setAddModalVisible(false);
          form.resetFields();
        }}
        confirmLoading={submitting}
        closable={!submitting} keyboard={!submitting} mask={{ closable: !submitting }} cancelButtonProps={{ disabled: submitting }} okButtonProps={{ disabled: writeUncertain }}
        okText={deployNow ? t('host.addAndDeploy') : t('host.addOnly')}
        cancelText={t('common.cancel')}
        destroyOnClose
      >
        <Form
          form={form}
          disabled={submitting}
          layout="vertical"
          initialValues={{ sshPort: 22, sshUsername: 'root', authType: 'password', authMode: 'legacy', deployNow: false }}
        >
          <Form.Item
            name="ip"
            label={t('host.ipAddress')}
            rules={[
              { required: true, message: t('host.pleaseInputIP') },
              { pattern: /^(\d{1,3}\.){3}\d{1,3}$/, message: t('host.invalidIP') },
            ]}
          >
            <Input placeholder={t('host.ipPlaceholder')} />
          </Form.Item>
          <Form.Item
            name="hostName"
            label={t('host.hostName')}
          >
            <Input placeholder={t('host.hostNamePlaceholder')} />
          </Form.Item>
          <Form.Item
            name="sshPort"
            label={t('host.sshPort')}
            rules={[{ required: true, message: t('host.pleaseInputPort') }]}
          >
            <InputNumber min={1} max={65535} style={{ width: '100%' }} />
          </Form.Item>
          <Form.Item
            name="sshUsername"
            label={t('host.username')}
            rules={[{ required: true, message: t('host.pleaseInputUsername') }]}
          >
            <Input placeholder="root" />
          </Form.Item>
          <Form.Item
            name="authType"
            label={t('host.authType')}
          >
            <Radio.Group>
              <Radio value="password">{t('host.authTypePassword')}</Radio>
              <Radio value="key">{t('host.authTypeKey')}</Radio>
            </Radio.Group>
          </Form.Item>
          {authType !== 'key' && (
            <Form.Item
              name="sshPassword"
              label={t('host.password')}
              rules={[{ required: authType !== 'key', message: t('host.pleaseInputPassword') }]}
            >
              <Input.Password placeholder={t('host.passwordPlaceholder')} />
            </Form.Item>
          )}
          {authType === 'key' && (
            <Form.Item
              name="sshPrivateKey"
              label={t('host.sshPrivateKey')}
              rules={[{ required: authType === 'key', message: t('host.pleaseInputPrivateKey') }]}
            >
              <Input.TextArea rows={6} placeholder={t('host.privateKeyPlaceholder')} />
            </Form.Item>
          )}
          <Form.Item name="authMode" label={t('hostLifecycle.manualInstall.mode')} extra={authMode === 'bound' ? t('hostLifecycle.manualInstall.modeBoundHint') : t('hostLifecycle.manualInstall.modeLegacyHint')}>
            <Radio.Group>
              <Radio value="legacy">{t('hostLifecycle.manualInstall.modeLegacy')}</Radio>
              <Radio value="bound">{t('hostLifecycle.manualInstall.modeBound')}</Radio>
            </Radio.Group>
          </Form.Item>
          <Form.Item name="deployNow" valuePropName="checked">
            <Checkbox>
              <Tooltip title={t('host.deployNowTip')}>{t('host.deployNow')}</Tooltip>
            </Checkbox>
          </Form.Item>
          {deployNow && (
            <Alert
              type="info"
              showIcon
              style={{ marginTop: -4, marginBottom: 8 }}
              message={t('host.tofuHint')}
              description={t('host.tofuHintDetail')}
            />
          )}
        </Form>
      </Modal>

      {/* CSV Import Modal */}
      <Modal
        title={t('host.importTitle')}
        open={importModalVisible}
        onOk={handleImportCsv}
        onCancel={() => {
          if (importPending.current) return;
          setImportModalVisible(false);
          setImportFileList([]);
          setImportErrors([]); setImportSavedCount(0);
        }}
        confirmLoading={importing}
        closable={!importing} keyboard={!importing} mask={{ closable: !importing }} cancelButtonProps={{ disabled: importing }}
        okText={t('host.importCSV')}
        cancelText={t('common.cancel')}
        okButtonProps={{ disabled: importFileList.length === 0 || writeUncertain }}
      >
        <p style={{ marginBottom: 16 }}>{t('host.importDescription')}</p>
        {importErrors.length > 0 && <Alert type="warning" message={t('host.importSaved', { count: importSavedCount, errors: importErrors.length })} description={importErrors.map(error => `${error.row}: ${error.code}`).join(' · ')} />}
        <Space direction="vertical" style={{ width: '100%' }} size={16}>
          <Button icon={<DownloadOutlined />} onClick={() => downloadTemplate()}>
            {t('host.downloadTemplate')}
          </Button>
          <Upload
            disabled={importing}
            accept=".csv"
            maxCount={1}
            fileList={importFileList}
            beforeUpload={() => false}
            onChange={({ fileList }) => { setImportFileList(fileList); setImportErrors([]); setImportSavedCount(0); }}
          >
            <Button icon={<CloudUploadOutlined />}>{t('host.selectCsvFile')}</Button>
          </Upload>
        </Space>
      </Modal>

      {/* Manual installation command */}
      <ManualInstallModal
        open={manualInstallVisible}
        onClose={() => setManualInstallVisible(false)}
        onRefreshHosts={() => actionRef.current?.reload()}
      />

      {/* Deploy History Drawer */}
      <Drawer
        title={t('host.deployHistory')}
        open={historyDrawerVisible}
        onClose={() => setHistoryDrawerVisible(false)}
        width="min(640px, 100vw)"
        extra={
          <Button
            icon={<ReloadOutlined />}
            onClick={loadProvisionHistory}
            size="small"
          >
            {t('common.refresh')}
          </Button>
        }
      >
        <Alert type="warning" showIcon style={{ marginBottom: 16 }} message={t('host.credentialOwnershipUnknown')} />
        {historyState === 'loading' ? (
          <Spin tip={t('host.loadingHistory')}><div style={{ minHeight: 80 }} /></Spin>
        ) : historyState === 'error' ? (
          <Alert type="error" showIcon message={t('host.loadHistoryFailed')} action={<Button size="small" onClick={loadProvisionHistory}>{t('common.retry')}</Button>} />
        ) : historyState === 'success' && provisionRecords.length === 0 ? (
          <Empty description={t('host.noDeployRecords')} />
        ) : historyState === 'success' ? (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            {provisionRecords.map((record) => {
                const statusInfo = CURRENT_PROVISION_STATES.has(record.provisionStatus) ? provisionStatusMap[record.provisionStatus] : { color: 'default', text: 'host.legacyUnverified', icon: undefined };
              return (
                <div
                  key={record.id}
                  style={{
                    border: `1px solid ${token.colorBorderSecondary}`,
                    borderRadius: token.borderRadiusLG,
                    padding: 16,
                  }}
                >
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
                    <Space>
                      <Text strong>{record.ip}</Text>
                      <Text type="secondary">:{record.sshPort}</Text>
                      <Text type="secondary">({record.sshUsername})</Text>
                    </Space>
                    <Badge
                      status={statusInfo.color as 'default' | 'processing' | 'success' | 'error'}
                      text={
                        <Space size={4}>
                          {statusInfo.icon}
                          <span>{t(statusInfo.text)}</span>
                        </Space>
                      }
                    />
                  </div>

                  <p>{t('host.attempt')}: {record.latestAttemptId || '—'} · {provisionSummaryLabel(t, record.attemptSummary)}</p>

                  {record.hostKeySha256 && (
                    <div style={{ margin: '8px 0', overflowWrap: 'anywhere' }}>
                      <Text type="secondary">{t('host.hostKeyFingerprint')}: </Text>
                      <Text code copyable={{ text: record.hostKeySha256 }}>{record.hostKeySha256}</Text>
                    </div>
                  )}

                  {record.attemptSummary === 'SSH_HOST_KEY_CHANGED' && (
                    <Alert
                      type="warning"
                      showIcon
                      style={{ margin: '8px 0' }}
                      message={t('host.provisionCodes.hostKeyChanged')}
                      description={t('host.hostKeyChangedHint')}
                    />
                  )}

                  {record.provisionLog && (
                    <pre
                      style={{
                        background: token.colorBgLayout,
                        padding: 12,
                        borderRadius: token.borderRadius,
                        fontSize: 12,
                        lineHeight: 1.6,
                        maxHeight: 200,
                        overflow: 'auto',
                        whiteSpace: 'pre-wrap',
                        wordBreak: 'break-all',
                        margin: '8px 0',
                      }}
                    >
                      {record.provisionLog}
                    </pre>
                  )}

                  {record.errorMessage && (
                    <Text type="danger" style={{ fontSize: 12, display: 'block', margin: '8px 0' }}>
                      {record.errorMessage}
                    </Text>
                  )}

                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 8 }}>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      {record.createdAt}
                    </Text>
                    <Space size={8}>
                      {canDeployProvision(record) && record.id && (
                        <Button
                          type="link"
                          size="small"
                          icon={<ReloadOutlined />}
                          onClick={() => handleRetry(record.id!)}
                        >
                          {t('common.retry')}
                        </Button>
                      )}
                      {record.id && record.hostKeySha256 && !record.archived && !ACTIVE_PROVISION_STATES.has(record.provisionStatus) && (
                        <Popconfirm
                          title={t('host.hostKeyResetConfirm')}
                          onConfirm={() => void handleResetHostKey(record.id!)}
                          okText={t('common.confirm')}
                          cancelText={t('common.cancel')}
                        >
                          <Button type="link" size="small" icon={<KeyOutlined />}>{t('host.hostKeyReset')}</Button>
                        </Popconfirm>
                      )}
                      {!record.archived && !ACTIVE_PROVISION_STATES.has(record.provisionStatus) && record.id && (
                        <Popconfirm
                          title={t('host.confirmDeleteRecord')}
                          description={t('host.deleteDoesNotUninstall')}
                          onConfirm={() => handleDelete(record.id!)}
                          okText={t('common.confirm')}
                          cancelText={t('common.cancel')}
                        >
                          <Button type="link" size="small" danger icon={<DeleteOutlined />}>
                            {t('common.delete')}
                          </Button>
                        </Popconfirm>
                      )}
                    </Space>
                  </div>
                </div>
              );
            })}
          </div>
        ) : null}
      </Drawer>

      <Modal
        title={t('host.updateAgentTitle')}
        open={!!recoveryTarget}
        onCancel={closeRecovery}
        footer={recoveryResult ? [
          <Button key="close" onClick={closeRecovery}>{t('common.close')}</Button>,
        ] : [
          <Button key="cancel" onClick={closeRecovery} disabled={recoveryLoading}>{t('common.cancel')}</Button>,
          <Button key="recover" type="primary" loading={recoveryLoading}
            onClick={() => void handleRecoverIdentity()}>{t('host.generateReinstallToken')}</Button>,
        ]}
        destroyOnClose
      >
        {!recoveryResult ? <>
          <Alert type="warning" showIcon message={t('host.keyExpiredReinstall')}
            description={t('host.updateAgentWarning')} style={{ marginBottom: 16 }} />
          <p>{t('host.updateAgentDescription')}</p>
          <Text type="secondary">{t('host.recoveryTarget')}: {recoveryTarget?.hostname || recoveryTarget?.ip || recoveryTarget?.agentId}</Text>
          {recoveryError && <Alert type="error" showIcon message={recoveryError} style={{ marginTop: 12 }} />}
        </> : <>
          <Alert type="success" showIcon message={t('host.reinstallTokenGenerated')}
            description={t('host.reinstallTokenWarning')} style={{ marginBottom: 16 }} />
          <Text strong>{t('host.reinstallGeneration')}: {recoveryResult.generation}</Text>
          <div style={{ marginTop: 4 }}><Text type="secondary">{t('host.reinstallExpiresAt')}: {dayjs(recoveryResult.expiresAt).format('YYYY-MM-DD HH:mm:ss')}</Text></div>
          <Input.TextArea readOnly value={recoveryResult.enrollmentToken} autoSize={{ minRows: 2, maxRows: 4 }}
            style={{ marginTop: 12, fontFamily: 'monospace' }} />
          <Button icon={<CopyOutlined />} onClick={() => void copyRecoveryToken()} style={{ marginTop: 8 }}>{t('host.copyToken')}</Button>
          <p style={{ marginTop: 12 }}>{t('host.reinstallInstructions')}</p>
        </>}
      </Modal>
    </PageShell>
  );
};

export default Host;
