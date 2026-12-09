import { useRef, useState, useCallback, useEffect, useMemo } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  Tag, Progress, Space, Button, message, theme, Alert,
  Modal, Form, Input, InputNumber, Typography, Empty,
  Radio, Checkbox, Tooltip, Upload, Card, Segmented, Row, Col, Select, Dropdown, Pagination,
} from 'antd';
import type { UploadFile } from 'antd';
import {
  DesktopOutlined, EyeOutlined, CodeOutlined, DownloadOutlined,
  PlusOutlined, ReloadOutlined, SettingOutlined, EllipsisOutlined,
  ImportOutlined, CloudUploadOutlined, WarningOutlined, KeyOutlined,
  SearchOutlined, FilterOutlined, LineChartOutlined, AppstoreOutlined, UnorderedListOutlined, ClearOutlined,
} from '@ant-design/icons';
import { ProTable } from '@ant-design/pro-components';
import type { ProColumns } from '@ant-design/pro-components';
import dayjs from 'dayjs';
import { getAgentTags, getAgentMetrics, getHostList } from '../../api/host';
import { MAX_SUGGESTION_HOSTS } from '../../api/tagSuggestions';
import { prepareHostRecovery } from '../../api/agentLifecycle';
import { getServerInfo } from '../../api/system';
import {
  provisionHost, getProvisionList, getProvisionById, deleteProvision, retryProvision,
   batchDeploy, importCsv, downloadTemplate,
} from '../../api/provision';
import { hostStatusMap, provisionStatusMap, getResourceColor } from '../../utils/status';
import { formatBytes } from '../../utils/format';
import type { TagVO, HostCredentialVO, HostBootstrapSession, MetricSnapshot } from '../../types';
import { useVersion } from '../../hooks/useVersion';
import { useClusterFilter } from '../../hooks/useClusterFilter';
import { Sparkline } from '../../components/common/MiniCharts';
import { buildFleetTrend, currentFleetAverage } from './hostTrend';
import { buildHostInventory, hasHostRegistrationEvidence, isRegisteredHost } from './hostInventory';
import ConnectionActions from './ConnectionActions';
import TagSuggestionReview from './TagSuggestionReview';
import BatchHostTagModal, { type BatchTagHost } from './BatchHostTagModal';
import ProvisionHistory from './ProvisionHistory';
import { provisionSummaryKey } from './provisionHistoryPresentation';
import HostLifecycleMenu from './lifecycle/HostLifecycleMenu';
import ManualInstallModal from './lifecycle/ManualInstallModal';
import CommandResult from './lifecycle/CommandResult';
import { lifecycleHostFromRecord } from './lifecycle/actionAvailability';
import { ACTIVE_PROVISION_STATES, CURRENT_PROVISION_STATES, isActiveProvision, canDeployProvision } from './provisionState';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import HelpTip from '../../components/common/HelpTip';
import {
  compareInventoryDates, displayInventoryDate, InventoryColumnPicker, InventoryDateFilter,
  matchesInventoryRange, useInventoryColumns, type InventoryDateRange,
} from '../../components/common/InventoryTableControls';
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
  MANAGED_AGENT_CONFIG_CHANGED: 'host.provisionCodes.managedConfigChanged',
  MANAGED_INSTALL_PROOF_FAILED: 'host.provisionCodes.managedProofFailed',
  PROVISION_STEP_FAILED: 'host.provisionCodes.stepFailed',
  EXISTING_INSTALLATION: 'host.provisionStates.EXISTING_INSTALLATION',
  BLOCKED_EXISTING_INSTALLATION: 'host.provisionStates.BLOCKED_EXISTING_INSTALLATION',
  FRESH_INSTALL_ELIGIBLE: 'host.provisionStates.FRESH_INSTALL_ELIGIBLE',
  RECONCILIATION_INCONCLUSIVE: 'host.provisionStates.RECONCILIATION_INCONCLUSIVE',
  INSTALLED_UNVERIFIED: 'host.provisionStates.INSTALLED_UNVERIFIED',
  INSTALLED_VERIFIED: 'host.provisionStates.INSTALLED_VERIFIED',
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
  RESIDUAL_PATH_REQUIRES_MANUAL_CLEANUP: 'host.provisionMessages.residualPathRequiresManualCleanup',
  UNINSTALLED_CLEAN: 'host.provisionMessages.uninstalledClean',
  UNINSTALLED_WITH_RETAINED_RESIDUALS: 'host.provisionMessages.uninstalledRetainedResiduals',
};

function provisionSummaryLabel(t: (key: string, options?: Record<string, unknown>) => string, raw: string | null | undefined): string {
  if (!raw) return '—';
  const key = provisionSummaryKey(raw) ?? PROVISION_CODE_KEYS[raw] ?? PROVISION_MESSAGE_KEYS[raw];
  if (key) return t(key);
  if (Object.hasOwn(provisionStatusMap, raw)) return t(provisionStatusMap[raw].text);
  return '';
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
  const headers = [t('host.hostname'), t('host.ipAddress'), t('host.status'), t('host.tags'), t('host.os'), t('host.arch'), 'CPU(%)', t('host.memory') + '(%)', t('host.disk') + '(%)', t('host.totalMemory') + '(GB)', t('host.agentVersion'), t('host.lastHeartbeat'), t('inventoryTable.createdAt'), t('inventoryTable.updatedAt')];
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
    (a.lastHeartbeatEpochMs ?? a.lastHeartbeat) != null ? dayjs(a.lastHeartbeatEpochMs ?? a.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '',
    displayInventoryDate(a.createdAt), displayInventoryDate(a.updatedAt),
  ]);

  const BOM = '\uFEFF';
  const cell = (value: unknown) => {
    const text = String(value ?? '');
    // Spreadsheet formula injection: quote the value and neutralize leading formula chars.
    const safe = /^[=+\-@\t\r]/.test(text) ? `'${text}` : text;
    return `"${safe.replace(/"/g, '""')}"`;
  };
  const csv = BOM + [headers, ...rows].map((r) => r.map(cell).join(',')).join('\n');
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
  return isRegisteredHost(record) ? `a-${record.agentId}` : `c-${record.id}`;
}

const hostName = (record: HostCredentialVO) => record.hostName || record.hostname || record.ip || '—';
const selectableForDeploy = (record: HostCredentialVO) => !record.agentId && record.id != null && canDeployProvision(record);

function canSuggestTags(record: HostCredentialVO): record is HostCredentialVO & { agentId: string } {
  return isRegisteredHost(record) && !record.archived && record.lifecycleState !== 'DELETING' && hasHostRegistrationEvidence(record);
}

/* ── Component ── */
const Host: React.FC = () => {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [query, setQuery] = useSearchParams();
  const { token } = theme.useToken();
  const versionInfo = useVersion();
  const latestAgentVersion = versionInfo?.agentVersion;
  const [agentTags, setAgentTags] = useState<Record<string, TagVO[]>>({});
  const [dataSource, setDataSource] = useState<HostCredentialVO[]>([]);
  const [metricsByHost, setMetricsByHost] = useState<Record<string, MetricSnapshot[]>>({});
  const [cardView, setCardView] = useState(true);
  const [hostSearch, setHostSearch] = useState('');
  const [hostFilter, setHostFilter] = useState<'all' | 'online' | 'offline' | 'attention' | 'setup' | 'archived'>('all');
  const [tagFilters, setTagFilters] = useState<string[]>([]);
  const [osFilter, setOsFilter] = useState<string | undefined>();
  const [resourceFilter, setResourceFilter] = useState<'high' | 'cpu' | 'mem' | 'disk' | undefined>();
  const [createdRange, setCreatedRange] = useState<InventoryDateRange>(null);
  const [updatedRange, setUpdatedRange] = useState<InventoryDateRange>(null);
  const [versionFilter, setVersionFilter] = useState<string[]>([]);
  const [hiddenColumns, setHiddenColumns] = useInventoryColumns('easyshell-host-visible-columns');
  const [sortBy, setSortBy] = useState<'default' | 'name' | 'cpu' | 'mem' | 'disk' | 'heartbeat'>('default');
  const [advancedFiltersOpen, setAdvancedFiltersOpen] = useState(false);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const credentialParam = Number(query.get('credentialId'));
  const historyCredential = Number.isSafeInteger(credentialParam) && credentialParam > 0 ? credentialParam : null;
  const attemptParam = query.get('attemptId');
  const openHistory = (id: number, attemptId?: string) => {
    setQuery(previous => {
      const next = new URLSearchParams(previous);
      next.set('credentialId', String(id));
      if (attemptId) next.set('attemptId', attemptId);
      else next.delete('attemptId');
      return next;
    });
  };
  const closeHistory = () => setQuery(previous => {
    const next = new URLSearchParams(previous);
    next.delete('credentialId');
    next.delete('attemptId');
    return next;
  }, { replace: true });
  const clusterFilter = useClusterFilter();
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
  const [inventoryRefreshing, setInventoryRefreshing] = useState(false);
  const inventoryRefresh = useRef<Promise<boolean> | null>(null);
  const [writeUncertain, setWriteUncertain] = useState(false);
  const [selectedKeys, setSelectedKeys] = useState<string[]>([]);
  const [batchTagHosts, setBatchTagHosts] = useState<BatchTagHost[] | null>(null);
  const batchPending = useRef(false);
  const [serverUrlConfigured, setServerUrlConfigured] = useState(true);
  const [recoveryTarget, setRecoveryTarget] = useState<HostCredentialVO | null>(null);
  const [recoveryResult, setRecoveryResult] = useState<HostBootstrapSession | null>(null);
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
    const registered = isRegisteredHost(record);
    if (!matchesInventoryRange(record.createdAt, createdRange) || !matchesInventoryRange(record.updatedAt, updatedRange)) return false;
    if (versionFilter.length && !versionFilter.includes(record.agentVersion ?? '')) return false;
    const terms = hostSearch.trim().toLowerCase().split(/\s+/).filter(Boolean);
    const fields = [record.hostname, record.hostName, record.ip, record.agentId, record.id,
      record.sshUsername, record.sshPort || null, record.os, record.arch, record.agentVersion,
      record.authMode, ...(registered ? (agentTags[record.agentId!] ?? []).map(tag => tag.name) : [])];
    if (!terms.every(term => fields.some(field => field != null && String(field).toLowerCase().includes(term)))) return false;
    if (tagFilters.length > 0) {
      const hostTagNames = registered ? (agentTags[record.agentId!] ?? []).map(tag => tag.name) : [];
      if (!tagFilters.every(name => hostTagNames.includes(name))) return false;
    }
    if (osFilter && (record.os || '') !== osFilter) return false;
    if (resourceFilter === 'cpu' && (record.cpuUsage ?? -1) < 80) return false;
    if (resourceFilter === 'mem' && (record.memUsage ?? -1) < 80) return false;
    if (resourceFilter === 'disk' && (record.diskUsage ?? -1) < 85) return false;
    if (resourceFilter === 'high' && (record.cpuUsage ?? -1) < 80 && (record.memUsage ?? -1) < 80 && (record.diskUsage ?? -1) < 85) return false;
    if (hostFilter !== 'setup' && hostFilter !== 'archived' && clusterFilter.clusterId != null
      && (!registered || clusterFilter.loading || !clusterFilter.matches(record.agentId))) return false;
    if (hostFilter === 'archived') return Boolean(record.archived);
    if (record.archived) return false;
    if (hostFilter === 'all') return true;
    if (hostFilter === 'setup') return !registered;
    if (hostFilter === 'online') return record.agentStatus === 1;
    if (hostFilter === 'offline') return registered && record.agentStatus !== 1;
    return registered ? (
      record.agentStatus !== 1
      || (record.latestAttemptOperation === 'UNINSTALL' && ['FAILED', 'INTERRUPTED_UNKNOWN', 'CANCELLED'].includes(record.provisionStatus))
      || (record.cpuUsage ?? 0) >= 85 || (record.memUsage ?? 0) >= 85 || (record.diskUsage ?? 0) >= 90
    ) : ['FAILED', 'INTERRUPTED_UNKNOWN', 'BLOCKED_EXISTING_INSTALLATION', 'EXISTING_INSTALLATION', 'RECONCILIATION_INCONCLUSIVE'].includes(record.provisionStatus);
  }, [agentTags, clusterFilter.clusterId, clusterFilter.loading, clusterFilter.matches, hostFilter, hostSearch, osFilter, resourceFilter, tagFilters, createdRange, updatedRange, versionFilter]);

  useEffect(() => {
    setPage(1);
  }, [clusterFilter.clusterId, hostFilter, hostSearch, osFilter, resourceFilter, sortBy, tagFilters, createdRange, updatedRange, versionFilter]);

  // Provision states
  const [addModalVisible, setAddModalVisible] = useState(false);
  const [manualInstallVisible, setManualInstallVisible] = useState(false);
  const [provisionRecords, setProvisionRecords] = useState<HostCredentialVO[]>([]);
  const [historyState, setHistoryState] = useState<'idle' | 'loading' | 'success' | 'error'>('idle');
  const historyRequest = useRef(0);
  const [submitting, setSubmitting] = useState(false);
  const pollingTimers = useRef<Record<number, ReturnType<typeof setTimeout>>>({});
  const pollingAttempts = useRef<Record<number, string>>({});
  const [form] = Form.useForm();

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
      pollingTimers.current = {};
      pollingAttempts.current = {};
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
        if (!mounted.current || pollingAttempts.current[id] !== attemptId) return;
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
        return true;
      }
      setHistoryState('error');
    } catch {
      if (request !== historyRequest.current) return;
      setHistoryState('error');
    }
    return false;
  }, [pollStatus]);

  const loadAgents = useCallback(async () => {
    const request = ++hostRequest.current;
    try {
      const response = await getHostList();
      if (request !== hostRequest.current) return;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('agents');
      const entries: HostCredentialVO[] = response.data.map(agent => ({
        ...agent, id: null, agentId: agent.id, agentStatus: agent.connected === false ? 0 : agent.status ?? 0,
        sshPort: 0, sshUsername: '', authType: '', hostName: null,
        provisionStatus: '', provisionLog: '', errorMessage: null,
      }));
      setDataSource(entries);
      const latestKeys = new Set(entries.map(getRowKey));
      setSelectedKeys(previous => previous.filter(key => !key.startsWith('a-') || latestKeys.has(key)));
      setAgentState('ready');
      void Promise.allSettled(entries.flatMap(({ agentId }) => agentId ? [Promise.resolve().then(async () => {
        const tags = await getAgentTags(agentId);
        return [agentId, tags.code === 200 ? tags.data ?? [] : []] as const;
      })] : [])).then(results => {
        if (request !== hostRequest.current) return;
        setAgentTags(Object.fromEntries(results.flatMap(result => result.status === 'fulfilled' ? [result.value] : [])));
      });
      return true;
    } catch {
      if (request === hostRequest.current) setAgentState('error');
    }
    return false;
  }, []);

  const refreshInventory = useCallback(() => {
    inventoryRefresh.current ??= Promise.all([loadAgents(), loadProvisionHistory()])
      .then(results => results.every(Boolean))
      .finally(() => { inventoryRefresh.current = null; });
    return inventoryRefresh.current;
  }, [loadAgents, loadProvisionHistory]);

  const refreshFromButton = async () => {
    if (inventoryRefreshing) return;
    setInventoryRefreshing(true);
    try {
      const ok = await refreshInventory();
      if (!mounted.current) return;
      if (ok) message.success(t('host.refreshHostsDone'));
      else message.error(t('common.requestFailed'));
    } finally {
      if (mounted.current) setInventoryRefreshing(false);
    }
  };

  useEffect(() => {
    refreshInventory();
    const timer = window.setInterval(() => refreshInventory(), 30000);
    return () => window.clearInterval(timer);
  }, [refreshInventory]);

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
        setHostFilter('all');
        setHostSearch('');
        clusterFilter.setClusterId(undefined);
        setPage(1);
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
        void loadAgents();
      } else {
        message.error(provisionMessage(t, res.message) || t('common.submitFailed'));
      }
    } catch {
      if (posted) { setWriteUncertain(true); message.error(t('host.writeUncertain')); await loadProvisionHistory(); }
    } finally {
      createPending.current = false;
      setSubmitting(false);
    }
  }, [form, pollStatus, mergeRecord, t, writeUncertain, loadProvisionHistory, loadAgents, clusterFilter.setClusterId]);

  const handleRetry = useCallback(async (id: number) => {
    if (pendingWrites.current.has(id)) return;
    pendingWrites.current.add(id);
    try {
      const res = await retryProvision(id);
      if (res.code === 200 && res.data) {
        message.success(t('host.retrySubmitted'));
        mergeRecord(res.data);
        if (res.data.id) pollStatus(res.data.id, res.data.latestAttemptId);
        void loadAgents();
      } else {
        message.error(provisionMessage(t, res.message) || t('host.retryFailed'));
      }
    } catch {
      message.error(t('host.retryFailed'));
    } finally {
      pendingWrites.current.delete(id);
    }
  }, [pollStatus, mergeRecord, t, loadAgents]);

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
      const res = await prepareHostRecovery(recoveryTarget.agentId);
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

  const handleBatchDeploy = useCallback(async (credentialIds: number[]) => {
    if (batchPending.current) return;
    const current = recordsRef.current.filter(record => selectableForDeploy(record) && credentialIds.includes(record.id!));
    if (!current.length) return;
    batchPending.current = true;
    try {
      const res = await batchDeploy(current.map(record => record.id!));
      if (res.code === 200 && res.data) {
        const accepted = res.data.filter(result => result.accepted === true);
        message.info(t('host.batchResult', { accepted: accepted.length, rejected: res.data.length - accepted.length }));
        const completed = new Set(accepted.map(result => `c-${result.credentialId}`));
        setSelectedKeys(previous => previous.filter(key => !completed.has(key)));
        res.data.forEach(result => {
          if (result.target?.id !== result.credentialId) return;
          mergeRecord(result.target);
          if (result.accepted && isActiveProvision(result.target)) pollStatus(result.credentialId, result.attemptId);
        });
        void loadAgents();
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
  }, [pollStatus, loadProvisionHistory, mergeRecord, t, loadAgents]);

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
        setHostFilter('setup');
        setHostSearch('');
        setPage(1);
        message.info(t('host.importSaved', { count: res.data.saved.length, errors: res.data.errors.length }));
        if (!res.data.errors.length) { setImportModalVisible(false); setImportFileList([]); }
        void loadAgents();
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
  }, [importFileList, t, mergeRecord, writeUncertain, loadProvisionHistory, loadAgents]);

  const inventory = useMemo(() => buildHostInventory(dataSource, provisionRecords), [dataSource, provisionRecords]);
  const availableTags = useMemo(() => {
    const names = new Set<string>();
    Object.values(agentTags).forEach(list => list.forEach(tag => { if (tag.name) names.add(tag.name); }));
    return [...names].sort((a, b) => a.localeCompare(b));
  }, [agentTags]);
  const availableOs = useMemo(() => {
    const values = new Set<string>();
    inventory.forEach(item => { if (item.os) values.add(item.os); });
    return [...values].sort((a, b) => a.localeCompare(b));
  }, [inventory]);
  const availableVersions = [...new Set(inventory.flatMap(record => record.agentVersion ? [record.agentVersion] : []))].sort(compareVersions);
  const statusOptions = [
    { value: 'online', label: t('host.filterOnline') },
    { value: 'offline', label: t('host.filterOffline') },
    { value: 'setup', label: t('host.filterSetup') },
    { value: 'attention', label: t('host.filterAttention') },
    { value: 'archived', label: t('host.archived') },
  ] as const;
  const activeAdvancedCount = [tagFilters.length, osFilter, resourceFilter, sortBy !== 'default',
    createdRange, updatedRange, versionFilter.length].filter(Boolean).length;
  const resetAdvancedFilters = () => {
    setTagFilters([]);
    setOsFilter(undefined);
    setResourceFilter(undefined);
    setSortBy('default');
    setCreatedRange(null);
    setUpdatedRange(null);
    setVersionFilter([]);
  };
  const records = useMemo(() => {
    const list = inventory.filter(matchesHost);
    if (sortBy === 'default') return list;
    return [...list].sort((a, b) => {
      if (sortBy === 'name') return (a.hostName || a.hostname || a.ip || '').localeCompare(b.hostName || b.hostname || b.ip || '');
      if (sortBy === 'cpu') return (b.cpuUsage ?? -1) - (a.cpuUsage ?? -1);
      if (sortBy === 'mem') return (b.memUsage ?? -1) - (a.memUsage ?? -1);
      if (sortBy === 'disk') return (b.diskUsage ?? -1) - (a.diskUsage ?? -1);
      return dayjs(b.lastHeartbeatEpochMs ?? b.lastHeartbeat ?? 0).valueOf() - dayjs(a.lastHeartbeatEpochMs ?? a.lastHeartbeat ?? 0).valueOf();
    });
  }, [inventory, matchesHost, sortBy]);
  const selection = new Set(selectedKeys);
  const selected = inventory.filter(record => selection.has(getRowKey(record)));
  const selectedHidden = selected.length - records.filter(record => selection.has(getRowKey(record))).length;
  const tagScope = agentState === 'ready' ? selected.filter(canSuggestTags)
    .map(record => ({ agentId: record.agentId, name: hostName(record) })) : [];
  const onlineTargets = selected.filter(record => isRegisteredHost(record) && !record.lifecyclePending
    && record.lifecycleState !== 'DELETING' && record.agentStatus === 1 && !isActiveProvision(record))
    .map(record => record.agentId!);
  const deployTargets = selected.filter(selectableForDeploy).map(record => record.id!);
  const updateChecks = (records: HostCredentialVO[], checked: boolean) => {
    const keys = new Set(records.map(getRowKey));
    setSelectedKeys(previous => checked ? [...new Set([...previous, ...keys])] : previous.filter(key => !keys.has(key)));
  };
  const currentPage = Math.min(page, Math.max(1, Math.ceil(records.length / pageSize)));
  const selectPage = (next: number, size: number) => {
    setPage(size === pageSize ? next : 1);
    setPageSize(size);
  };
  const pageRows = records.slice((currentPage - 1) * pageSize, currentPage * pageSize);
  const loadingInventory = agentState === 'loading' || (historyState === 'loading' && !provisionRecords.length);
  const emptyDescription = t(loadingInventory ? 'common.loading' : 'host.noMatchingRecords');
  const uninstallNeedsAttention = (record: HostCredentialVO) => record.latestAttemptOperation === 'UNINSTALL'
    && ['FAILED', 'INTERRUPTED_UNKNOWN', 'CANCELLED'].includes(record.provisionStatus);
  const renderActions = (record: HostCredentialVO, compact = false) => {
    if (!isRegisteredHost(record)) {
      return <ConnectionActions record={record} onDeploy={handleRetry} onArchive={handleDelete} onUpdated={handleUpdatedRecord}
        onHistory={openHistory} />;
    }
    const lifecycleHost = lifecycleHostFromRecord(record);
    const blocked = record.lifecycleState === 'DELETING' || isActiveProvision(record);
    return <Space size={compact ? 4 : 8} wrap>
      <Button size={compact ? 'small' : 'middle'} icon={<EyeOutlined />} onClick={() => navigate(`/host/${record.agentId}`)}>{t('common.detail')}</Button>
      <Button size={compact ? 'small' : 'middle'} icon={<CodeOutlined />} disabled={blocked || !!record.lifecyclePending || record.agentStatus !== 1} onClick={() => navigate(`/terminal/${record.agentId}`)}>{t('host.terminal')}</Button>
      {!blocked && !record.lifecyclePending && record.agentStatus === 0 && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion) && (
        <Button size={compact ? 'small' : 'middle'} icon={<KeyOutlined />} onClick={() => openRecovery(record)}>{t('host.updateAgent')}</Button>
      )}
      {lifecycleHost && <HostLifecycleMenu compact={compact} host={{ ...lifecycleHost, pending: lifecycleHost.pending || blocked }} onChanged={refreshInventory} onUninstallQueued={openHistory} />}
      {record.id != null && <Button size={compact ? 'small' : 'middle'} type="link" onClick={() => {
        if (record.id != null) openHistory(record.id, (uninstallNeedsAttention(record) || record.lifecycleState === 'DELETING') ? record.latestAttemptId ?? undefined : undefined);
      }}>{t('host.attemptHistory')}</Button>}
    </Space>;
  };
  const columns: ProColumns<HostCredentialVO>[] = [
    {
      title: t('host.hostname'),
      dataIndex: 'hostname',
      key: 'hostname',
      width: 200,
      fixed: 'left',
      ellipsis: true,
      sorter: (a, b) => hostName(a).localeCompare(hostName(b)),
      render: (_, record) => {
        const displayName = record.hostName || record.hostname || record.ip || '—';
        if (isRegisteredHost(record)) {
          return (
            <Tooltip title={displayName}>
              <Link className="es-table-anchor-link" to={`/host/${encodeURIComponent(record.agentId!)}`} style={{ fontWeight: 500 }}>
                <DesktopOutlined style={{ flexShrink: 0 }} />
                <span>{displayName}</span>
              </Link>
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
      width: 116,
      filters: statusOptions.map(option => ({ text: option.label, value: option.value })),
      filterMultiple: false,
      filteredValue: hostFilter === 'all' ? null : [hostFilter],
      sorter: (a, b) => (a.agentStatus ?? -1) - (b.agentStatus ?? -1),
      render: (_, record) => {
        if (record.archived) return <Tag>{t('host.archived')}</Tag>;
        const operation = record.lifecycleState === 'DELETING'
          ? <Tag color="warning">{t('host.deleting')}</Tag>
          : uninstallNeedsAttention(record)
            ? <Tag color="warning">{t('hostLifecycle.delete.uninstallFailedTitle')}</Tag>
            : record.lifecyclePending && <Tag color="processing">{t('host.lifecycleInProgress')}</Tag>;
        if (record.agentStatus != null) {
          const s = hostStatusMap[record.agentStatus] || hostStatusMap[0];
          return <Space size={4} wrap><Tag color={s.color} style={{ marginInlineEnd: 0 }}>{t(s.text)}</Tag>{operation}</Space>;
        }
        if (operation) return operation;
        const ps = CURRENT_PROVISION_STATES.has(record.provisionStatus) ? provisionStatusMap[record.provisionStatus] : undefined;
        if (!ps) return <Tag>{t('host.legacyUnverified')}</Tag>;
        return (
          <Tag color={ps.color} icon={ps.icon}>
            {t(ps.text)}
          </Tag>
        );
      },
    },
    {
      title: 'CPU',
      dataIndex: 'cpuUsage',
      key: 'cpuUsage',
      width: 116,
      search: false,
      sorter: (a, b) => (a.cpuUsage ?? 0) - (b.cpuUsage ?? 0),
      render: (_, record) => {
        if (record.agentStatus !== 1 || record.cpuUsage == null) return '—';
        const val = record.cpuUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.memory'),
      dataIndex: 'memUsage',
      key: 'memUsage',
      width: 116,
      search: false,
      sorter: (a, b) => (a.memUsage ?? 0) - (b.memUsage ?? 0),
      render: (_, record) => {
        if (record.agentStatus !== 1 || record.memUsage == null) return '—';
        const val = record.memUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.disk'),
      dataIndex: 'diskUsage',
      key: 'diskUsage',
      width: 116,
      search: false,
      sorter: (a, b) => (a.diskUsage ?? 0) - (b.diskUsage ?? 0),
      render: (_, record) => {
        if (record.agentStatus !== 1 || record.diskUsage == null) return '—';
        const val = record.diskUsage;
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: t('host.tags'),
      key: 'tags',
      width: 168,
      search: false,
      filters: availableTags.map(name => ({ text: name, value: name })),
      filterSearch: true,
      filteredValue: tagFilters,
      render: (_, record) => {
        if (!record.agentId) return '—';
        const tags = agentTags[record.agentId];
        if (!tags || tags.length === 0) return '—';
        return (
          <Space size={[4, 4]} wrap>
            {tags.map((tag) => <Tag key={tag.id} color={tag.color || 'blue'} style={{ marginInlineEnd: 0 }}>{tag.name}</Tag>)}
          </Space>
        );
      },
    },
    {
      title: t('host.os'),
      dataIndex: 'os',
      key: 'os',
      width: 148,
      filters: availableOs.map(name => ({ text: name, value: name })),
      filterSearch: true,
      filterMultiple: false,
      filteredValue: osFilter ? [osFilter] : null,
      sorter: (a, b) => (a.os || '').localeCompare(b.os || ''),
      render: (_, record) => [record.os, record.arch, record.memTotal ? formatBytes(record.memTotal) : null].filter(Boolean).join(' · ') || '—',
    },
    {
      title: t('host.agentVersion'),
      dataIndex: 'agentVersion',
      key: 'agentVersion',
      width: 130,
      filters: availableVersions.map(version => ({ text: version, value: version })),
      filteredValue: versionFilter,
      sorter: (a, b) => compareVersions(a.agentVersion || '', b.agentVersion || ''),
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
      sorter: (a, b) => dayjs(a.lastHeartbeatEpochMs ?? a.lastHeartbeat ?? 0).valueOf() - dayjs(b.lastHeartbeatEpochMs ?? b.lastHeartbeat ?? 0).valueOf(),
      render: (_, record) => (record.lastHeartbeatEpochMs ?? record.lastHeartbeat) != null ? dayjs(record.lastHeartbeatEpochMs ?? record.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    ...(['createdAt', 'updatedAt'] as const).map(key => ({
      title: t(`inventoryTable.${key}`),
      dataIndex: key,
      key,
      width: 156,
      sorter: (a: HostCredentialVO, b: HostCredentialVO) => compareInventoryDates(a[key], b[key]),
      render: (_: unknown, record: HostCredentialVO) => displayInventoryDate(record[key]),
    })),
    {
      title: t('common.actions'),
      key: 'action',
      width: 220,
      fixed: 'right',
      search: false,
      render: (_, record) => renderActions(record, true),
    },
  ];
  const columnChoices = columns.flatMap(column => typeof column.key === 'string' && typeof column.title === 'string'
    && !['hostname', 'action'].includes(column.key) ? [{ key: column.key, label: column.title }] : []);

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
      <div className="host-filter-panel">
        <div className="host-page-toolbar">
          <div className="host-page-toolbar-main">
            <Input allowClear prefix={<SearchOutlined />} value={hostSearch}
              onChange={event => setHostSearch(event.target.value)} aria-label={t('host.searchRecords')}
              placeholder={t('host.searchRecords')} style={{ width: 280 }} />
            <Select value={hostFilter} onChange={setHostFilter} aria-label={t('host.status')}
              style={{ minWidth: 124 }} popupMatchSelectWidth={false} prefix={<FilterOutlined />}
              options={[
                { value: 'all', label: t('host.filterAll') },
                ...statusOptions,
              ]} />
            <Select<number> allowClear value={clusterFilter.clusterId} onChange={clusterFilter.setClusterId}
              disabled={hostFilter === 'archived' || hostFilter === 'setup'} loading={clusterFilter.loading}
              style={{ width: 156 }} placeholder={t('host.filterCluster')} aria-label={t('host.filterCluster')}
              options={clusterFilter.clusters.map(cluster => ({ value: cluster.id, label: cluster.name }))} />
            <Button
              icon={<FilterOutlined />}
              type={advancedFiltersOpen || activeAdvancedCount > 0 ? 'primary' : 'default'}
              ghost={advancedFiltersOpen || activeAdvancedCount > 0}
              aria-expanded={advancedFiltersOpen}
              onClick={() => setAdvancedFiltersOpen(open => !open)}
            >
              {t('security.console.filters')}{activeAdvancedCount > 0 ? ` (${activeAdvancedCount})` : ''}
            </Button>
          </div>
          <div className="host-page-toolbar-side">
            {!cardView && <InventoryColumnPicker columns={columnChoices} hidden={hiddenColumns} onChange={setHiddenColumns} />}
            <Segmented value={cardView ? 'cards' : 'table'} onChange={value => setCardView(value === 'cards')}
              options={[
                { value: 'cards', icon: <AppstoreOutlined />, label: t('cluster.cardView') },
                { value: 'table', icon: <UnorderedListOutlined />, label: t('cluster.tableView') },
              ]} />
            <Button icon={<ReloadOutlined />} loading={inventoryRefreshing} disabled={inventoryRefreshing}
              aria-label={t('host.refreshHosts')} onClick={() => void refreshFromButton()} />
          </div>
        </div>
        {advancedFiltersOpen && (
          <div className="host-advanced-filters">
            <label className="host-advanced-filter-field">
              <span>{t('host.tags')}</span>
              <Select<string[]>
                mode="multiple"
                allowClear
                maxTagCount="responsive"
                aria-label={t('host.tags')}
                placeholder={t('host.tags')}
                value={tagFilters}
                onChange={setTagFilters}
                options={availableTags.map(name => ({ value: name, label: name }))}
              />
            </label>
            <InventoryDateFilter label={t('inventoryTable.createdAt')} value={createdRange} onChange={setCreatedRange} />
            <InventoryDateFilter label={t('inventoryTable.updatedAt')} value={updatedRange} onChange={setUpdatedRange} />
            <label className="host-advanced-filter-field">
              <span>{t('host.os')}</span>
              <Select<string>
                allowClear
                showSearch
                aria-label={t('host.os')}
                placeholder={t('host.os')}
                value={osFilter}
                onChange={setOsFilter}
                options={availableOs.map(value => ({ value, label: value }))}
              />
            </label>
            <label className="host-advanced-filter-field">
              <span>{t('cluster.detail.resources')}</span>
              <Select<'high' | 'cpu' | 'mem' | 'disk'>
                allowClear
                aria-label={t('cluster.detail.resources')}
                placeholder={t('host.filterAll')}
                value={resourceFilter}
                onChange={setResourceFilter}
                options={[
                  { value: 'high', label: `${t('host.filterAttention')} (≥80%)` },
                  { value: 'cpu', label: 'CPU ≥ 80%' },
                  { value: 'mem', label: `${t('host.memory')} ≥ 80%` },
                  { value: 'disk', label: `${t('host.disk')} ≥ 85%` },
                ]}
              />
            </label>
            <label className="host-advanced-filter-field">
              <span>{t('security.findingUx.filters.sort')}</span>
              <Select<'default' | 'name' | 'cpu' | 'mem' | 'disk' | 'heartbeat'>
                value={sortBy}
                onChange={setSortBy}
                options={[
                  { value: 'default', label: t('host.filterAll') },
                  { value: 'name', label: `${t('host.hostname')} A→Z` },
                  { value: 'cpu', label: 'CPU ↓' },
                  { value: 'mem', label: `${t('host.memory')} ↓` },
                  { value: 'disk', label: `${t('host.disk')} ↓` },
                  { value: 'heartbeat', label: `${t('host.lastHeartbeat')} ↓` },
                ]}
              />
            </label>
          </div>
        )}
        {activeAdvancedCount > 0 && (
          <div className="host-active-filters">
            <Space wrap size={6}>
              {tagFilters.map(tag => (
                <Tag key={tag} closable onClose={() => setTagFilters(prev => prev.filter(item => item !== tag))}>
                  {t('host.tags')}: {tag}
                </Tag>
              ))}
              {osFilter && (
                <Tag closable onClose={() => setOsFilter(undefined)}>
                  {t('host.os')}: {osFilter}
                </Tag>
              )}
              {resourceFilter && (
                <Tag color="warning" closable onClose={() => setResourceFilter(undefined)}>
                  {resourceFilter === 'cpu' ? 'CPU ≥ 80%' : resourceFilter === 'mem' ? `${t('host.memory')} ≥ 80%` : resourceFilter === 'disk' ? `${t('host.disk')} ≥ 85%` : `${t('host.filterAttention')} (≥80%)`}
                </Tag>
              )}
               {sortBy !== 'default' && (
                <Tag closable onClose={() => setSortBy('default')}>
                  {sortBy === 'name' ? `${t('host.hostname')} A→Z` : sortBy === 'cpu' ? 'CPU ↓' : sortBy === 'mem' ? `${t('host.memory')} ↓` : sortBy === 'disk' ? `${t('host.disk')} ↓` : `${t('host.lastHeartbeat')} ↓`}
                </Tag>
               )}
               {createdRange && <Tag closable onClose={() => setCreatedRange(null)}>{t('inventoryTable.createdAt')}: {createdRange.map(date => date?.format('YYYY-MM-DD')).join(' – ')}</Tag>}
               {updatedRange && <Tag closable onClose={() => setUpdatedRange(null)}>{t('inventoryTable.updatedAt')}: {updatedRange.map(date => date?.format('YYYY-MM-DD')).join(' – ')}</Tag>}
               {versionFilter.length > 0 && <Tag closable onClose={() => setVersionFilter([])}>{t('host.agentVersion')}: {versionFilter.join(', ')}</Tag>}
            </Space>
            <Button size="small" type="link" icon={<ClearOutlined />} onClick={resetAdvancedFilters}>
              {t('common.reset')}
            </Button>
          </div>
        )}
      </div>
      {agentState === 'error' && <Alert type="error" title={t('host.agentsLoadFailed')} action={<Button onClick={() => void loadAgents()}>{t('common.refresh')}</Button>} />}
      {historyState === 'error' && <Alert type="warning" title={t('host.loadHistoryFailed')} action={<Button onClick={() => void loadProvisionHistory()}>{t('common.refresh')}</Button>} />}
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
      <div className={`host-batch-bar${selected.length ? ' is-active' : ''}`}>
        {cardView && pageRows.length > 0 && <Checkbox checked={pageRows.every(record => selection.has(getRowKey(record)))}
          indeterminate={pageRows.some(record => selection.has(getRowKey(record))) && !pageRows.every(record => selection.has(getRowKey(record)))}
          onChange={event => updateChecks(pageRows, event.target.checked)}>{t('inventoryTable.selectPage')}</Checkbox>}
        {selected.length > 0 && <>
          <span role="status">{t('inventoryTable.selected', { count: selected.length })}
            {selectedHidden > 0 && ` · ${t('inventoryTable.filteredOut', { count: selectedHidden })}`}
          </span>
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'export', label: t('inventoryTable.exportSelection') },
            { key: 'tag', label: t('inventoryTable.addTag', { count: tagScope.length }), disabled: !tagScope.length },
            { key: 'terminal', label: `${t('cluster.detail.openTerminals')} (${onlineTargets.length})`, disabled: !onlineTargets.length || onlineTargets.length > 10 },
            { key: 'files', label: `${t('cluster.detail.openFiles')} (${onlineTargets.length})`, disabled: !onlineTargets.length || onlineTargets.length > 10 },
            { key: 'deploy', label: `${t('host.batchDeploy')} (${deployTargets.length})`, disabled: !deployTargets.length || writeUncertain },
          ], onClick: ({ key }) => {
            if (key === 'export') exportCSV(selected, agentTags, t);
            if (key === 'tag') setBatchTagHosts(tagScope);
            if (key === 'terminal' || key === 'files') navigate(`/${key}?hosts=${onlineTargets.map(encodeURIComponent).join(',')}`);
            if (key === 'deploy') Modal.confirm({
              title: t('inventoryTable.deployConfirm', { count: deployTargets.length }),
              okText: t('common.confirm'), cancelText: t('common.cancel'),
              onOk: () => handleBatchDeploy(deployTargets),
            });
          } }}>
            <Button aria-haspopup="menu">{t('inventoryTable.batchActions')}</Button>
          </Dropdown>
          <Button size="small" type="link" onClick={() => setSelectedKeys([])}>{t('cluster.detail.clearSelection')}</Button>
          {onlineTargets.length > 10 && <Text type="secondary">{t('inventoryTable.workspaceLimit', { max: 10 })}</Text>}
          {tagScope.length > MAX_SUGGESTION_HOSTS && <Text type="secondary">{t('inventoryTable.suggestionLimit', { max: MAX_SUGGESTION_HOSTS })}</Text>}
        </>}
        <TagSuggestionReview scope={tagScope} onChanged={() => { if (mounted.current) void loadAgents(); }} />
      </div>
      {batchTagHosts && <BatchHostTagModal hosts={batchTagHosts}
        onClose={() => setBatchTagHosts(null)} onChanged={() => { if (mounted.current) void loadAgents(); }} />}
      {!cardView && <ProTable<HostCredentialVO>
      columns={columns.filter(column => !columnChoices.some(choice => choice.key === column.key && hiddenColumns.includes(choice.key)))}
      dataSource={records}
      loading={loadingInventory}
      rowKey={getRowKey}
      search={false}
      scroll={{ x: 'max-content' }}
      rowSelection={{
        fixed: true, columnWidth: 44, preserveSelectedRowKeys: true,
        selectedRowKeys: selected.map(getRowKey),
        onChange: keys => setSelectedKeys(keys.map(String)),
        getCheckboxProps: record => ({ 'aria-label': t('inventoryTable.selectHost', { host: hostName(record) }) }),
        getTitleCheckboxProps: () => ({ 'aria-label': t('inventoryTable.selectPage') }),
      }}
      tableAlertRender={false}
      onChange={(_pagination, filters, _sorter, extra) => {
        if (extra.action !== 'filter') return;
        if ('status' in filters) setHostFilter(statusOptions.find(option => option.value === filters.status?.[0])?.value ?? 'all');
        if ('os' in filters) setOsFilter(filters.os?.[0] === undefined ? undefined : String(filters.os[0]));
        if ('tags' in filters) setTagFilters(filters.tags?.map(String) ?? []);
        if ('agentVersion' in filters) setVersionFilter(filters.agentVersion?.map(String) ?? []);
      }}
      headerTitle={false}
      toolBarRender={() => []}
      options={{
        density: true,
        setting: false,
        reload: false,
      }}

      pagination={{
        current: currentPage,
        pageSize,
        onChange: selectPage,
        showSizeChanger: true,
        pageSizeOptions: ['10', '20', '50', '100'],
        showTotal: (total, range) => `${range[0]}-${range[1]} / ${total} ${t('host.units')}`,
      }}
      cardBordered
      />}
      {cardView && <>
        <div className="inventory-card-grid">{!records.length && <Empty className="inventory-card-empty" description={emptyDescription} />}
          {pageRows.map(record => {
            const registered = isRegisteredHost(record);
            const summary = record.attemptSummary !== record.provisionStatus
              ? provisionSummaryLabel(t, record.attemptSummary) : '';
             const status = record.archived ? { text: 'host.archived', color: 'default' }
               : registered ? (hostStatusMap[record.agentStatus ?? 0] || hostStatusMap[0])
               : provisionStatusMap[record.provisionStatus] ?? { text: 'host.legacyUnverified', color: 'default' };
            return <Card key={getRowKey(record)} className="host-card" styles={{ body: { padding: 20 } }}>
              <div className="host-card-head">
                <div className="host-card-identity">
                  <Checkbox checked={selection.has(getRowKey(record))} aria-label={t('inventoryTable.selectHost', { host: hostName(record) })}
                    onChange={event => updateChecks([record], event.target.checked)} />
                  <span className={`host-card-icon${registered && record.agentStatus === 1 ? ' host-card-icon--online' : ''}`} aria-hidden>
                    <DesktopOutlined />
                  </span>
                  <div className="host-card-title">
                    <strong>{record.hostName || record.hostname || record.ip || '—'}</strong>
                    {(record.hostname || record.hostName) && <span>{record.ip || '—'}</span>}
                  </div>
                </div>
                <div className="host-card-head-right">
                  <Space size={4} wrap>
                    {!registered && !record.archived && <Tag>{t('host.filterSetup')}</Tag>}
                    <Tag color={status.color}>{t(status.text)}</Tag>
                    {record.lifecycleState === 'DELETING' && <Tag color="warning">{t('host.deleting')}</Tag>}
                    {uninstallNeedsAttention(record) && <Tag color="warning">{t('hostLifecycle.delete.uninstallFailedTitle')}</Tag>}
                    {registered && record.lifecyclePending && <Tag color="processing">{t('host.lifecycleInProgress')}</Tag>}
                  </Space>
                </div>
              </div>
              {registered && record.agentId ? <>
                <div className="host-card-specs">
                  {[record.os, record.arch, record.memTotal ? formatBytes(record.memTotal) : null].filter(Boolean).join(' · ') || '—'}
                </div>
                <div className="host-card-metrics">
                  {([
                    ['cpuUsage', 'CPU', record.cpuUsage, 'primary'],
                    ['memUsage', t('host.memory'), record.memUsage, 'success'],
                    ['diskUsage', t('host.disk'), record.diskUsage, 'warning'],
                  ] as const).map(([key, label, value, tone]) => (
                    <div className="host-card-metric" key={key}>
                      <span title={label}>{label}</span>
                      {record.agentStatus === 1 && typeof value === 'number'
                        ? <Progress percent={Number(value.toFixed(1))} size="small" strokeColor={getResourceColor(value)} style={{ margin: 0 }} />
                        : <Text type="secondary">—</Text>}
                      <Sparkline
                        values={(metricsByHost[record.agentId!] || []).map(point => point[key])}
                        width={54}
                        height={18}
                        tone={tone}
                        ariaLabel={`${label} ${t('hostDetail.resourceHistory')}`}
                      />
                    </div>
                  ))}
                </div>
                {(agentTags[record.agentId] || []).length > 0 && (
                  <Space size={[6, 6]} wrap>
                    {(agentTags[record.agentId] || []).map(tag => (
                      <Tag key={tag.id} color={tag.color || 'blue'} style={{ marginInlineEnd: 0 }}>{tag.name}</Tag>
                    ))}
                  </Space>
                )}
                <div className="host-card-meta">
                  {t('host.lastHeartbeat')}: {(record.lastHeartbeatEpochMs ?? record.lastHeartbeat) != null ? dayjs(record.lastHeartbeatEpochMs ?? record.lastHeartbeat).format('MM-DD HH:mm:ss') : '—'}
                </div>
                {isActiveProvision(record) && <div className="host-card-meta">{provisionSummaryLabel(t, record.attemptSummary || record.provisionStatus)}</div>}
              </> : <>
                {summary && <Text type="secondary">{summary}</Text>}
                {record.hostKeySha256 && (
                  <div className="host-card-meta" style={{ overflowWrap: 'anywhere' }}>
                    <Text type="secondary">{t('host.hostKeyFingerprint')}: </Text>
                    <HelpTip title={t('host.hostKeyFingerprintHelp')} ariaLabel={t('host.hostKeyFingerprintHelp')} />{' '}
                    <Text code copyable={{ text: record.hostKeySha256 }}>{record.hostKeySha256}</Text>
                  </div>
                )}
              </>}
              <div className="host-card-footer">{renderActions(record)}</div>
            </Card>;
          })}
        </div>
        {records.length > 10 && <Pagination className="host-inventory-pagination" current={currentPage} pageSize={pageSize}
          total={records.length} showSizeChanger pageSizeOptions={[10, 20, 50, 100]} onChange={selectPage} />}
      </>}
      {historyCredential != null && <ProvisionHistory credentialId={historyCredential} initialAttemptId={attemptParam} onClose={closeHistory} />}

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
        onRefreshHosts={refreshInventory}
      />

      <Modal
        title={t('host.updateAgentTitle')}
        open={!!recoveryTarget}
        onCancel={closeRecovery}
        footer={recoveryResult ? [
          <Button key="close" onClick={closeRecovery}>{t('common.close')}</Button>,
        ] : [
          <Button key="cancel" onClick={closeRecovery} disabled={recoveryLoading}>{t('common.cancel')}</Button>,
          <Button key="recover" type="primary" loading={recoveryLoading}
            onClick={() => void handleRecoverIdentity()}>{t('hostLifecycle.reinstall.prepare')}</Button>,
        ]}
        destroyOnClose
      >
        {!recoveryResult ? <>
          <Alert type="warning" showIcon message={t('hostLifecycle.reinstall.prepare')} style={{ marginBottom: 16 }} />
          <Text type="secondary">{t('host.recoveryTarget')}: {recoveryTarget?.hostname || recoveryTarget?.ip || recoveryTarget?.agentId}</Text>
          {recoveryError && <Alert type="error" showIcon message={recoveryError} style={{ marginTop: 12 }} />}
        </> : <CommandResult session={recoveryResult} />}
      </Modal>
    </PageShell>
  );
};

export default Host;
