import { useRef, useState, useCallback, useEffect, useLayoutEffect, useMemo } from 'react';
import { useHostKey, useHostOwner } from './useHostOwner';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { businessErrorCode, visibleError } from '../../i18n/visibleError';
import {
  Tag, Progress, Space, Button, message, theme, Alert,
  Modal, Form, Input, InputNumber, Typography, Empty,
  Radio, Checkbox, Tooltip, Upload, Card, Segmented, Row, Col, Select, Dropdown, Grid,
} from 'antd';
import type { UploadFile } from 'antd';
import {
  DesktopOutlined, CodeOutlined, DownloadOutlined,
  PlusOutlined, ReloadOutlined, SettingOutlined, EllipsisOutlined,
  ImportOutlined, CloudUploadOutlined, WarningOutlined, KeyOutlined, HistoryOutlined,
  SearchOutlined, FilterOutlined, LineChartOutlined, AppstoreOutlined, UnorderedListOutlined, ClearOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import dayjs from 'dayjs';
import { getHostInventoryTags, getAgentMetrics, getHostList } from '../../api/host';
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
import { buildHostInventory, failedUninstall, hasHostRegistrationEvidence, hostNeedsAttention,
  isRegisteredHost, liveHostMetric, liveMetricThresholds, type InventoryMetric } from './hostInventory';
import ConnectionActions from './ConnectionActions';
import TagSuggestionReview from './TagSuggestionReview';
import BatchHostTagModal, { type BatchTagHost } from './BatchHostTagModal';
import ProvisionHistory from './ProvisionHistory';
import { provisionSummaryKey } from './provisionHistoryPresentation';
import HostLifecycleMenu from './lifecycle/HostLifecycleMenu';
import { useHostBatchActions } from './lifecycle/HostBatchActions';
import HostManualClusterModal from './HostManualClusterModal';
import ManualInstallModal from './lifecycle/ManualInstallModal';
import CommandResult from './lifecycle/CommandResult';
import { lifecycleHostFromRecord } from './lifecycle/actionAvailability';
import { ACTIVE_PROVISION_STATES, CURRENT_PROVISION_STATES, isActiveProvision, canDeployProvision } from './provisionState';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { AssetAppearanceEditor, AssetAppearanceEditModal, AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import { useHostAppearances } from '../../hooks/useInventoryAppearance';
import type { AssetTarget } from '../../types/inventoryAppearance';
import { downloadInventoryCSV } from '../../components/common/downloadInventoryCSV';
import HelpTip from '../../components/common/HelpTip';
import {
  InventoryFieldButtons, InventoryFilterSelect, InventoryFilterTags, InventoryRangeFilter, inventoryDateFilter, inventoryField,
  inventoryFilterTitle, inventoryNumberFilter, inventorySelectFilter, inventoryTextFilter, useInventoryListCopy,
} from '../../components/common/InventoryTableControls';
import {
  compareInventoryDates, compareInventoryNumbers, displayInventoryDate, inventoryDateRange, inventoryNumberRange,
  inventoryPositiveInteger, inventoryRangeSummary, inventorySortOptions, inventorySortOrder, inventoryStrings,
  matchesInventoryNumber, matchesInventoryRange, useInventoryListWindow, useInventorySession, useInventorySessionValue,
  validRange, type InventoryNumberRange,
} from '../../components/common/inventoryListState';
import {
  InventoryAssetTable, InventoryCardFooter, inventoryActionColumn, inventoryPagination, useInventoryTablePreferences,
} from '../../components/common/InventoryAssetTable';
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

function provisionMessage(t: (key: string, options?: Record<string, unknown>) => string, raw: string | null | undefined,
  errorCode?: string | null): string | null {
  if (!raw) return null;
  const fullCode = businessErrorCode({ message: raw, errorCode }) ?? raw;
  const code = fullCode.replace(/^DEPLOY_NOT_ACCEPTED_/, '');
  const key = PROVISION_MESSAGE_KEYS[code];
  if (key) return t(key);
  return visibleError(t, raw, t('common.operationFailed'), code === raw ? undefined : code);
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
    hostName(a),
    a.ip,
    t(a.archived ? 'host.archived' : a.agentStatus != null
      ? (hostStatusMap[a.agentStatus] || hostStatusMap[0]).text : provisionStatusMap[a.provisionStatus]?.text || 'host.legacyUnverified'),
    a.agentId ? (agentTags[a.agentId] || []).map((tag) => tag.name).join('; ') : '',
    a.os || '',
    a.arch || '',
    liveHostMetric(a, 'cpuUsage')?.toFixed(1) ?? '',
    liveHostMetric(a, 'memUsage')?.toFixed(1) ?? '',
    liveHostMetric(a, 'diskUsage')?.toFixed(1) ?? '',
    a.memTotal ? (a.memTotal / (1024 * 1024 * 1024)).toFixed(1) : '',
    a.agentVersion || '',
    (a.lastHeartbeatEpochMs ?? a.lastHeartbeat) != null ? dayjs(a.lastHeartbeatEpochMs ?? a.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '',
    displayInventoryDate(a.createdAt), displayInventoryDate(a.updatedAt),
  ]);

  downloadInventoryCSV('easyshell-hosts', headers, rows);
}

/** Compute a stable row key for unified list entries */
function getRowKey(record: HostCredentialVO): string {
  return isRegisteredHost(record) ? `a-${record.agentId}` : `c-${record.id}`;
}

const hostName = (record: HostCredentialVO) => record.hostName || record.hostname || record.ip || '—';
const selectableForDeploy = (record: HostCredentialVO) => !record.agentId && record.id != null && canDeployProvision(record);
const metricByFilter = { cpu: 'cpuUsage', mem: 'memUsage', disk: 'diskUsage' } as const;
const hostStatuses = ['all', 'online', 'offline', 'attention', 'setup', 'archived'] as const;
const resourceFilters = ['', 'high', 'cpu', 'mem', 'disk'] as const;
const totalGiB = (record: HostCredentialVO) => record.memTotal && record.memTotal > 0 ? record.memTotal / (1024 ** 3) : null;
const exceedsLimit = (record: HostCredentialVO, metric: InventoryMetric) =>
  (liveHostMetric(record, metric) ?? -1) >= liveMetricThresholds[metric];
type BatchAction = 'tag' | 'suggest' | 'deploy' | 'terminal' | 'files';
const canOpenWorkspace = (record: HostCredentialVO) => isRegisteredHost(record) && !record.lifecyclePending
  && record.lifecycleState !== 'DELETING' && record.agentStatus === 1 && !isActiveProvision(record);
const batchEligibility = { tag: canSuggestTags, suggest: canSuggestTags, deploy: selectableForDeploy, terminal: canOpenWorkspace, files: canOpenWorkspace };
const batchReason = { tag: 'onlyRegistered', suggest: 'onlyRegistered', deploy: 'onlyDeployable', terminal: 'onlyOnline', files: 'onlyOnline' } as const;
const batchIdentity = (record: HostCredentialVO) => JSON.stringify([
  getRowKey(record), record.id, record.agentId, record.ip, hostName(record), record.generation,
  record.hostKeySha256, record.latestAttemptId, record.targetRevision, record.eligibleRevision,
]);

function canSuggestTags(record: HostCredentialVO): record is HostCredentialVO & { agentId: string } {
  return isRegisteredHost(record) && !record.archived && record.lifecycleState !== 'DELETING' && hasHostRegistrationEvidence(record);
}

/* ── Component ── */
const Host: React.FC = () => {
  const key = useHostKey();
  return <HostInventory key={key} />;
};

const HostInventory: React.FC = () => {
  const currentOwner = useHostOwner();
  const { appearances, reload: reloadAppearances } = useHostAppearances();
  const [editAppearance, setEditAppearance] = useState<{ target: AssetTarget; name: string } | null>(null);
  const [membershipMode, setMembershipMode] = useState<'ADD' | 'REMOVE' | null>(null);
  const { t } = useTranslation();
  const copy = useInventoryListCopy();
  const smallScreen = Grid.useBreakpoint().md === false;
  const navigate = useNavigate();
  const [query, setQuery] = useSearchParams();
  const { token } = theme.useToken();
  const versionInfo = useVersion();
  const latestAgentVersion = versionInfo?.agentVersion;
  const [agentTags, setAgentTags] = useState<Record<string, TagVO[]>>(() => Object.create(null));
  const liveAgents = useRef(new Map<string, number | null>());
  const [tagsSettled, setTagsSettled] = useState(false);
  const [tagsError, setTagsError] = useState(false);
  const [dataSource, setDataSource] = useState<HostCredentialVO[]>([]);
  const [metricSnapshot, setMetricSnapshot] = useState<{ scope: string; rows: Record<string, MetricSnapshot[]> }>();
  const [view, setView] = useInventorySession<'cards' | 'table'>('host-view', 'cards', ['cards', 'table']);
  const cardView = view === 'cards';
  const [hostSearch, setHostSearch] = useInventorySession<string>('host-search', '');
  const [nameFilter, setNameFilter] = useInventorySession<string>('host-name-filter', '');
  const [ipFilter, setIpFilter] = useInventorySession<string>('host-ip-filter', '');
  const [hostFilter, setHostFilter] = useInventorySession<(typeof hostStatuses)[number]>('host-status', 'all', hostStatuses);
  const [tagFilters, setTagFilters] = useInventorySessionValue('host-tags', [], inventoryStrings);
  const [osFilter, setOsFilter] = useInventorySession<string>('host-os', '');
  const [archFilter, setArchFilter] = useInventorySession<string>('host-arch', '');
  const [memoryTotalRange, setMemoryTotalRange] = useInventorySessionValue('host-total-memory', {}, inventoryNumberRange);
  const [resourceFilter, setResourceFilter] = useInventorySession<(typeof resourceFilters)[number]>('host-resource', '', resourceFilters);
  const [cpuRange, setCpuRange] = useInventorySessionValue('host-cpu', {}, inventoryNumberRange);
  const [memRange, setMemRange] = useInventorySessionValue('host-memory', {}, inventoryNumberRange);
  const [diskRange, setDiskRange] = useInventorySessionValue('host-disk', {}, inventoryNumberRange);
  const [createdRange, setCreatedRange] = useInventorySessionValue('host-created', {}, inventoryDateRange);
  const [updatedRange, setUpdatedRange] = useInventorySessionValue('host-updated', {}, inventoryDateRange);
  const [heartbeatRange, setHeartbeatRange] = useInventorySessionValue('host-heartbeat', {}, inventoryDateRange);
  const [versionFilter, setVersionFilter] = useInventorySessionValue('host-versions', [], inventoryStrings);
  const sortOptions = inventorySortOptions({
    hostname: t('host.hostname'), ip: t('host.ipAddress'), status: t('host.status'), cpuUsage: 'CPU',
    memUsage: t('host.memory'), diskUsage: t('host.disk'), os: t('host.os'), arch: t('host.arch'),
    memTotal: t('host.totalMemory'), agentVersion: t('host.agentVersion'), lastHeartbeat: t('host.lastHeartbeat'),
    createdAt: t('inventoryTable.createdAt'), updatedAt: t('inventoryTable.updatedAt'),
  });
  const [sortBy, setSortBy] = useInventorySession('host-sort', '', ['', ...sortOptions.map(option => option.value)]);
  const [advancedFiltersOpen, setAdvancedFiltersOpen] = useState(false);
  const [resetPosition, setResetPosition] = useState(0);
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
  const [clusterScope, setClusterScope] = useInventorySessionValue<number | null>('host-cluster-id', null,
    (value): value is number | null => value === null || inventoryPositiveInteger(value));
  const { setClusterId, matches: matchesCluster } = clusterFilter;
  useEffect(() => setClusterId(clusterScope ?? undefined), [clusterScope, setClusterId]);
  const clusterPending = clusterScope !== (clusterFilter.clusterId ?? null) || clusterFilter.loading;
  const recordsRef = useRef<HostCredentialVO[]>([]);
  const hostRequest = useRef<AbortController | null>(null);
  const recordRevisions = useRef(new Map<number, number>());
  const [pollUnknown, setPollUnknown] = useState(false);
  const mounted = useRef(true);
  const pendingWrites = useRef(new Set<number>());
  const createPending = useRef(false);
  const [importErrors, setImportErrors] = useState<{ row: number; code: string }[]>([]);
  const [importSavedCount, setImportSavedCount] = useState(0);
  const importPending = useRef(false);
  const [agentState, setAgentState] = useState<'loading' | 'ready' | 'error'>('loading');
  const [agentsReadAt, setAgentsReadAt] = useState<number>();
  const [connectionsReadAt, setConnectionsReadAt] = useState<number>();
  const [inventoryRefreshing, setInventoryRefreshing] = useState(false);
  const inventoryRefresh = useRef<Promise<boolean> | null>(null);
  const [writeUncertain, setWriteUncertain] = useState(false);
  const [selectedKeys, setSelectedKeys] = useState<string[]>([]);
  const [batchTagHosts, setBatchTagHosts] = useState<BatchTagHost[] | null>(null);
  const [selectionReview, setSelectionReview] = useState<'view' | BatchAction | null>(null);
  const [batchRange, setBatchRange] = useState<'matching' | 'all'>();
  const [batchSnapshot, setBatchSnapshot] = useState<HostCredentialVO[]>();
  const [approvedSuggestion, setApprovedSuggestion] = useState<{ identities: string[]; selection: string[] }>();
  const [batchChecking, setBatchChecking] = useState(false);
  const batchPending = useRef(false);
  const [serverUrlConfigured, setServerUrlConfigured] = useState(true);
  const [recoveryTarget, setRecoveryTarget] = useState<HostCredentialVO | null>(null);
  const recoveryRequest = useRef<symbol | null>(null);
  const [recoveryResult, setRecoveryResult] = useState<HostBootstrapSession | null>(null);
  const [recoveryLoading, setRecoveryLoading] = useState(false);
  const [recoveryError, setRecoveryError] = useState<string | null>(null);

  const onlineHosts = useMemo(() => dataSource.filter(record => record.agentStatus === 1), [dataSource]);
  const onlineMetricsHostKey = useMemo(() => {
    const identities = new Map<string, number | null>();
    for (const host of onlineHosts) {
      if (host.agentId) identities.set(host.agentId, host.generation ?? null);
    }
    return JSON.stringify([...identities.keys()].sort().slice(0, 24).map(id => [id, identities.get(id)]));
  }, [onlineHosts]);
  const metricsByHost = useMemo<Record<string, MetricSnapshot[]>>(() =>
    metricSnapshot?.scope === onlineMetricsHostKey ? metricSnapshot.rows : Object.create(null),
  [metricSnapshot, onlineMetricsHostKey]);
  const fleetTrend = useMemo(() => buildFleetTrend(metricsByHost), [metricsByHost]);
  const fleetCurrent = useMemo(() => currentFleetAverage(onlineHosts), [onlineHosts]);

  useEffect(() => {
    const identities: [string, number | null][] = JSON.parse(onlineMetricsHostKey);
    if (!identities.length) return;
    let cancelled = false;
    let pending = false;
    const load = () => {
      if (pending || cancelled || document.hidden || !currentOwner()) return;
      pending = true;
      void Promise.allSettled(identities.map(async ([agentId]) => {
        const response = await getAgentMetrics(agentId, '1h');
        return { agentId, points: response.code === 200 ? (response.data ?? []).filter(point => point.agentId === agentId) : [] };
      })).then(results => {
        pending = false;
        if (cancelled || !currentOwner()) return;
        const next: Record<string, MetricSnapshot[]> = Object.create(null);
        for (const result of results) {
          if (result.status === 'fulfilled' && result.value.points.length > 0) {
            next[result.value.agentId] = result.value.points;
          }
        }
        setMetricSnapshot({ scope: onlineMetricsHostKey, rows: next });
      });
    };
    load();
    const timer = window.setInterval(load, 60000);
    return () => { cancelled = true; window.clearInterval(timer); };
  }, [onlineMetricsHostKey, currentOwner]);

  const matchesHost = useCallback((record: HostCredentialVO) => {
    const registered = isRegisteredHost(record);
    if (!matchesInventoryRange(record.createdAt, createdRange) || !matchesInventoryRange(record.updatedAt, updatedRange)) return false;
    if (!matchesInventoryRange(record.lastHeartbeatEpochMs ?? record.lastHeartbeat, heartbeatRange)) return false;
    if (!hostName(record).toLowerCase().includes(nameFilter.trim().toLowerCase())
      || !(record.ip || '').toLowerCase().includes(ipFilter.trim().toLowerCase())) return false;
    if (!matchesInventoryNumber(liveHostMetric(record, 'cpuUsage'), cpuRange)
      || !matchesInventoryNumber(liveHostMetric(record, 'memUsage'), memRange)
      || !matchesInventoryNumber(liveHostMetric(record, 'diskUsage'), diskRange)
      || !matchesInventoryNumber(totalGiB(record), memoryTotalRange)) return false;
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
    if (archFilter && (record.arch || '') !== archFilter) return false;
    if (resourceFilter === 'high' && !Object.values(metricByFilter).some(metric => exceedsLimit(record, metric))) return false;
    if (resourceFilter && resourceFilter !== 'high' && !exceedsLimit(record, metricByFilter[resourceFilter])) return false;
    if (hostFilter !== 'setup' && hostFilter !== 'archived' && clusterScope != null
      && (!registered || clusterPending || !matchesCluster(record.agentId))) return false;
    if (hostFilter === 'archived') return Boolean(record.archived);
    if (record.archived) return false;
    if (hostFilter === 'all') return true;
    if (hostFilter === 'setup') return !registered;
    if (hostFilter === 'online') return record.agentStatus === 1;
    if (hostFilter === 'offline') return registered && record.agentStatus !== 1;
    return hostNeedsAttention(record);
  }, [agentTags, clusterScope, clusterPending, matchesCluster, hostFilter, hostSearch, osFilter, archFilter,
    resourceFilter, tagFilters, createdRange, updatedRange, versionFilter, heartbeatRange, nameFilter, ipFilter,
    cpuRange, memRange, diskRange, memoryTotalRange]);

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

  useLayoutEffect(() => {
    const reads = hostRequest;
    mounted.current = true;
    return () => {
      mounted.current = false;
      historyRequest.current += 1;
      reads.current?.abort();
      reads.current = null;
      inventoryRefresh.current = null;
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
    if (!currentOwner()) return;
    mergeRecord(record);
    if (record.id && isActiveProvision(record)) pollStatus(record.id, record.latestAttemptId);
  }, [currentOwner, mergeRecord, pollStatus]);

  const loadProvisionHistory = useCallback(async () => {
    if (!currentOwner()) return false;
    const request = ++historyRequest.current;
    const revisions = new Map(recordRevisions.current);
    setHistoryState('loading');
    try {
      const res = await getProvisionList();
      if (!currentOwner() || request !== historyRequest.current) return false;
      if (res.code === 200 && Array.isArray(res.data)) {
        const changed = recordsRef.current.filter(record => record.id != null && recordRevisions.current.get(record.id) !== revisions.get(record.id));
        const changedIds = new Set(changed.map(record => record.id));
        const merged = [...changed, ...res.data.filter(record => !changedIds.has(record.id))];
        recordsRef.current = merged;
        setProvisionRecords(merged);
        setConnectionsReadAt(Date.now());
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
      if (!currentOwner() || request !== historyRequest.current) return false;
      setHistoryState('error');
    }
    return false;
  }, [pollStatus, currentOwner]);

  const loadAgents = useCallback(async () => {
    if (!currentOwner()) return false;
    hostRequest.current?.abort();
    const controller = new AbortController();
    hostRequest.current = controller;
    const current = () => currentOwner() && !controller.signal.aborted;
    try {
      const response = await getHostList(controller.signal);
      if (!current()) return false;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('agents');
      const entries: HostCredentialVO[] = response.data.map(agent => ({
        ...agent, id: null, agentId: agent.id, agentStatus: agent.connected === false ? 0 : agent.status ?? 0,
        sshPort: 0, sshUsername: '', authType: '', hostName: null,
        provisionStatus: '', provisionLog: '', errorMessage: null,
      }));
      const previousIdentities = liveAgents.current;
      const identities = new Map(entries.map(agent => [agent.agentId!, agent.generation ?? null]));
      liveAgents.current = identities;
      const retained = (id: string) => identities.has(id) && previousIdentities.get(id) === identities.get(id);
      setAgentTags(previous => Object.assign(Object.create(null),
        Object.fromEntries(Object.entries(previous).filter(([id]) => retained(id)))));
      setDataSource(entries);
      setAgentsReadAt(Date.now());
      setSelectedKeys(previous => previous.filter(key => !key.startsWith('a-') || retained(key.slice(2))));
      setAgentState('ready');
      await getHostInventoryTags(controller.signal).then(tags => {
        if (!current()) return;
        if (tags.code !== 200 || !tags.data || typeof tags.data !== 'object' || Array.isArray(tags.data)
          || !Object.values(tags.data).every(Array.isArray)) throw new Error('tags');
        setAgentTags(Object.assign(Object.create(null), tags.data));
        setTagsError(false);
      }).catch(() => {
        if (current()) setTagsError(true);
      }).finally(() => {
        if (current()) setTagsSettled(true);
      });
      return current();
    } catch {
      if (current()) setAgentState('error');
    } finally {
      if (hostRequest.current === controller) hostRequest.current = null;
    }
    return false;
  }, [currentOwner]);

  const refreshInventory = useCallback(() => {
    if (!currentOwner()) return Promise.resolve(false);
    if (inventoryRefresh.current) return inventoryRefresh.current;
    const refresh = Promise.all([loadAgents(), loadProvisionHistory(), reloadAppearances()])
      .then(([agentsLoaded, recordsLoaded]) => agentsLoaded === true && recordsLoaded === true)
      .finally(() => { if (inventoryRefresh.current === refresh) inventoryRefresh.current = null; });
    inventoryRefresh.current = refresh;
    return refresh;
  }, [loadAgents, loadProvisionHistory, reloadAppearances, currentOwner]);

  const refreshAfterWrite = useCallback(() => {
    // A read started before this mutation committed cannot reconcile it.
    inventoryRefresh.current = null;
    return refreshInventory();
  }, [refreshInventory]);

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
    const timer = window.setInterval(() => {
      if (!document.hidden && !hostRequest.current) void refreshInventory();
    }, 30000);
    return () => window.clearInterval(timer);
  }, [refreshInventory]);

  const handleAddServer = useCallback(async () => {
    if (createPending.current || writeUncertain) return;
    createPending.current = true;
    setSubmitting(true);
    let posted = false;
    try {
      const values = await form.validateFields();
      if (!currentOwner()) return;
      posted = true;
      const res = await provisionHost({
        ip: values.ip,
        sshPort: values.sshPort,
        sshUsername: values.sshUsername,
        sshPassword: values.authType === 'key' ? undefined : values.sshPassword,
        authType: values.authType,
        sshPrivateKey: values.authType === 'key' ? values.sshPrivateKey : undefined,
        hostName: values.hostName,
        appearance: values.appearance,
        authMode: values.authMode === 'bound' ? 'bound' : 'legacy',
        deployNow: values.deployNow === true,
      });
      if (!currentOwner()) return;
      if (res.code === 200 && res.data) {
        message.info(res.data.queueErrorCode ? `${t('host.addHostSuccess')} · ${res.data.queueErrorCode}` : values.deployNow && res.data.latestAttemptId ? t('host.deployTaskSubmitted') : t('host.addHostSuccess'));
        mergeRecord(res.data);
        setHistoryState('success');
        setHostFilter('all');
        setHostSearch('');
        setClusterScope(null);
        setResetPosition(previous => previous + 1);
        // A successful create must never remain a resubmittable creation draft.
        setAddModalVisible(false);
        form.resetFields();
        if (values.deployNow && res.data.id) {
          const current = await getProvisionById(res.data.id);
          if (!currentOwner()) return;
          if (current.code !== 200 || current.data?.id !== res.data.id) throw new Error('reconcile');
          mergeRecord(current.data);
          if (isActiveProvision(current.data)) pollStatus(current.data.id!, current.data.latestAttemptId);
        }
        void loadAgents();
        void reloadAppearances();
      } else {
        message.error(provisionMessage(t, res.message, res.errorCode) || t('common.submitFailed'));
      }
    } catch {
      if (posted && currentOwner()) { setWriteUncertain(true); message.error(t('host.writeUncertain')); await loadProvisionHistory(); }
    } finally {
      createPending.current = false;
      setSubmitting(false);
    }
  }, [form, pollStatus, mergeRecord, t, writeUncertain, loadProvisionHistory, loadAgents, reloadAppearances, setHostFilter, setHostSearch, setClusterScope, currentOwner]);

  const handleRetry = useCallback(async (id: number) => {
    if (!currentOwner() || pendingWrites.current.has(id)) return;
    const target = recordsRef.current.find(record => record.id === id);
    if (!target || !selectableForDeploy(target)) return;
    pendingWrites.current.add(id);
    try {
      const res = await retryProvision(id);
      if (!currentOwner()) return;
      const current = recordsRef.current.find(record => record.id === id);
      if (!current || current.targetRevision !== target.targetRevision || current.archived) return;
      if (res.code === 200 && res.data?.id === id && res.data.targetRevision === target.targetRevision) {
        message.success(t('host.retrySubmitted'));
        mergeRecord(res.data);
        if (res.data.id) pollStatus(res.data.id, res.data.latestAttemptId);
        void loadAgents();
      } else {
        message.error(provisionMessage(t, res.message, res.errorCode) || t('host.retryFailed'));
      }
    } catch {
      if (currentOwner()) message.error(t('host.retryFailed'));
    } finally {
      pendingWrites.current.delete(id);
    }
  }, [pollStatus, mergeRecord, t, loadAgents, currentOwner]);

  const handleDelete = useCallback(async (id: number) => {
    if (!currentOwner() || pendingWrites.current.has(id)) return;
    const target = recordsRef.current.find(record => record.id === id);
    if (!target || target.archived) return;
    pendingWrites.current.add(id);
    try {
      const res = await deleteProvision(id);
      if (!currentOwner()) return;
      if (res.code === 200) {
        const record = recordsRef.current.find(item => item.id === id);
        if (!record || record.targetRevision !== target.targetRevision) return;
        message.success(t('common.deleted'));
        mergeRecord({ ...record, archived: true });
        delete pollingAttempts.current[id];
        if (pollingTimers.current[id]) {
          clearTimeout(pollingTimers.current[id]);
          delete pollingTimers.current[id];
        }
      } else {
        message.error(provisionMessage(t, res.message, res.errorCode) || t('common.deleteFailed'));
      }
    } catch {
      if (currentOwner()) message.error(t('common.deleteFailed'));
    } finally {
      pendingWrites.current.delete(id);
    }
  }, [t, mergeRecord, currentOwner]);

  const openRecovery = useCallback((record: HostCredentialVO) => {
    recoveryRequest.current = null;
    setRecoveryLoading(false);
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
    if (!currentOwner() || !recoveryTarget?.agentId || recoveryRequest.current || recoveryLoading) return;
    const request = Symbol();
    recoveryRequest.current = request;
    const current = () => currentOwner() && recoveryRequest.current === request;
    setRecoveryLoading(true);
    setRecoveryError(null);
    try {
      const res = await prepareHostRecovery(recoveryTarget.agentId);
      if (!current()) return;
      if (res.code === 200 && res.data?.agentId === recoveryTarget.agentId) {
        setRecoveryResult(res.data);
      } else {
        setRecoveryError(provisionMessage(t, res.message, res.errorCode) || t('host.recoverFailed'));
      }
    } catch {
      if (current()) setRecoveryError(t('host.recoverFailed'));
    } finally {
      if (current()) {
        recoveryRequest.current = null;
        setRecoveryLoading(false);
      }
    }
  }, [recoveryLoading, recoveryTarget, t, currentOwner]);

  const handleBatchDeploy = useCallback(async (credentialIds: number[]) => {
    if (batchPending.current) return;
    if (!credentialIds.length) return;
    batchPending.current = true;
    try {
      const res = await batchDeploy(credentialIds);
      if (!currentOwner()) return;
      if (res.code === 200 && res.data) {
        const accepted = res.data.filter(result => result.accepted === true);
        message.info(t('host.batchResult', { accepted: accepted.length, rejected: res.data.length - accepted.length }));
        const completed = new Set(accepted.map(result => `c-${result.credentialId}`));
        setSelectedKeys(previous => previous.filter(key => !completed.has(key)));
        res.data.forEach(result => {
          if (!credentialIds.includes(result.credentialId) || result.target?.id !== result.credentialId) return;
          mergeRecord(result.target);
          if (result.accepted && isActiveProvision(result.target)) pollStatus(result.credentialId, result.attemptId);
        });
        void loadAgents();
        void loadProvisionHistory();
      } else {
        message.error(provisionMessage(t, res.message, res.errorCode) || t('host.batchDeployFailed'));
        void loadProvisionHistory();
      }
    } catch {
      if (!currentOwner()) return;
      message.error(t('host.batchDeployFailed'));
      // A batch can commit independently per row; reload rather than resubmitting.
      void loadProvisionHistory();
    } finally {
      batchPending.current = false;
    }
  }, [pollStatus, loadProvisionHistory, mergeRecord, t, loadAgents, currentOwner]);

  const handleImportCsv = useCallback(async () => {
    if (importPending.current || writeUncertain || importFileList.length === 0 || !importFileList[0].originFileObj) return;
    importPending.current = true;
    setImporting(true);
    try {
      const res = await importCsv(importFileList[0].originFileObj);
      if (!currentOwner()) return;
      if (res.code === 200 && res.data) {
        res.data.saved.forEach(mergeRecord);
        setImportErrors(res.data.errors);
        setImportSavedCount(res.data.saved.length);
        setImportFileList([]);
        setHistoryState('success');
        setHostFilter('setup');
        setHostSearch('');
        setResetPosition(previous => previous + 1);
        message.info(t('host.importSaved', { count: res.data.saved.length, errors: res.data.errors.length }));
        if (!res.data.errors.length) { setImportModalVisible(false); setImportFileList([]); }
        void loadAgents();
      } else {
        message.error(provisionMessage(t, res.message, res.errorCode) || t('host.importFailed'));
      }
    } catch {
      if (!currentOwner()) return;
      setWriteUncertain(true);
      setImportFileList([]);
      message.error(t('host.writeUncertain'));
      await loadProvisionHistory();
    } finally {
      importPending.current = false;
      setImporting(false);
    }
  }, [importFileList, t, mergeRecord, writeUncertain, loadProvisionHistory, loadAgents, setHostFilter, setHostSearch, currentOwner]);

  const inventory = useMemo(() => buildHostInventory(dataSource, provisionRecords), [dataSource, provisionRecords]);
  const hostSummary = useMemo(() => {
    const visible = inventory.filter(record => !record.archived);
    const registered = visible.filter(isRegisteredHost);
    return {
      registered: registered.length,
      online: registered.filter(record => record.agentStatus === 1).length,
      offline: registered.filter(record => record.agentStatus !== 1).length,
      setup: visible.length - registered.length,
      attention: visible.filter(hostNeedsAttention).length,
    };
  }, [inventory]);
  const availableTags = useMemo(() => {
    const names = new Set<string>();
    for (const { agentId } of dataSource) {
      if (!agentId) continue;
      for (const tag of agentTags[agentId] ?? []) {
        if (tag.name) names.add(tag.name);
      }
    }
    return [...names].sort((a, b) => a.localeCompare(b));
  }, [agentTags, dataSource]);
  const specOptions = (field: 'os' | 'arch') => [...new Set(inventory.flatMap(record => record[field] || []))]
    .sort((a, b) => a.localeCompare(b)).map(value => ({ value, label: value }));
  const availableVersions = [...new Set(inventory.flatMap(record => record.agentVersion ? [record.agentVersion] : []))].sort(compareVersions);
  const statusOptions = [
    { value: 'online', label: t('host.filterOnline') },
    { value: 'offline', label: t('host.filterOffline') },
    { value: 'setup', label: t('host.filterSetup') },
    { value: 'attention', label: t('host.filterAttention') },
    { value: 'archived', label: t('host.archived') },
  ] as const;
  const resourceOptions = [
    { value: 'high', label: t('inventoryAudit.resourceThreshold') },
    { value: 'cpu', label: 'CPU ≥ 80%' },
    { value: 'mem', label: `${t('host.memory')} ≥ 80%` },
    { value: 'disk', label: `${t('host.disk')} ≥ 85%` },
  ] as const;
  const filters = {
    hostname: inventoryTextFilter(t('host.hostname'), nameFilter, setNameFilter),
    ip: inventoryTextFilter(t('host.ipAddress'), ipFilter, setIpFilter),
    status: inventorySelectFilter(t('host.status'), hostFilter, 'all', setHostFilter,
      [{ value: 'all', label: t('host.filterAll') }, ...statusOptions]),
    cpuUsage: inventoryNumberFilter('CPU', cpuRange, setCpuRange, copy.noData, '%'),
    memUsage: inventoryNumberFilter(t('host.memory'), memRange, setMemRange, copy.noData, '%'),
    diskUsage: inventoryNumberFilter(t('host.disk'), diskRange, setDiskRange, copy.noData, '%'),
    tags: inventorySelectFilter(t('host.tags'), tagFilters, [], setTagFilters,
      availableTags.map(name => ({ value: name, label: name })), t('inventoryAudit.tagsAll'),
      tags => tags.map(tag => ({ label: t('host.tags'), summary: tag, clear: () => setTagFilters(previous => previous.filter(item => item !== tag)) }))),
    os: inventoryField({
      label: t('host.os'), value: { os: osFilter, arch: archFilter, memory: memoryTotalRange },
      initial: { os: '', arch: '', memory: {} as InventoryNumberRange },
      onApply: ({ os, arch, memory }) => { setOsFilter(os); setArchFilter(arch); setMemoryTotalRange(memory); },
      valid: ({ memory }) => validRange(memory),
      summary: ({ os, arch, memory }) => {
        const range = inventoryRangeSummary(memory, copy.noData);
        return [os, arch && `${t('host.arch')}: ${arch}`, range && `${t('host.totalMemory')}: ${range}${memory.missing ? '' : ` ${copy.gib}`}`]
          .filter(Boolean).join(' · ');
      },
      chips: ({ os, arch, memory }) => [
        { label: t('host.os'), summary: os, clear: () => setOsFilter('') },
        { label: t('host.arch'), summary: arch, clear: () => setArchFilter('') },
        { label: `${t('host.totalMemory')} (${copy.gib})`, summary: inventoryRangeSummary(memory, copy.noData), clear: () => setMemoryTotalRange({}) },
      ],
      render: (draft, update) => <>
        <InventoryFilterSelect label={t('host.os')} options={specOptions('os')} value={draft.os || undefined}
          onChange={os => update({ ...draft, os: os ?? '' })} />
        <InventoryFilterSelect label={t('host.arch')} options={specOptions('arch')} value={draft.arch || undefined}
          onChange={arch => update({ ...draft, arch: arch ?? '' })} />
        <InventoryRangeFilter label={t('host.totalMemory')} unit={copy.gib} value={draft.memory}
          onChange={memory => update({ ...draft, memory })} />
      </>,
    }),
    agentVersion: inventorySelectFilter(t('host.agentVersion'), versionFilter, [], setVersionFilter,
      availableVersions.map(value => ({ value, label: value }))),
    lastHeartbeat: inventoryDateFilter(t('host.lastHeartbeat'), heartbeatRange, setHeartbeatRange, copy.notReported),
    createdAt: inventoryDateFilter(t('inventoryTable.createdAt'), createdRange, setCreatedRange),
    updatedAt: inventoryDateFilter(t('inventoryTable.updatedAt'), updatedRange, setUpdatedRange),
    resources: inventorySelectFilter(t('cluster.detail.resources'), resourceFilter, '', setResourceFilter, resourceOptions),
  };
  const advancedFields = Object.entries(filters).filter(([key]) => key !== 'status').map(([, filter]) => filter);
  const activeAdvancedCount = advancedFields.filter(filter => filter.summary).length;
  const resetAdvancedFilters = () => {
    advancedFields.filter(filter => filter.summary).forEach(filter => filter.clear());
  };
  const records = useMemo(() => {
    const list = inventory.filter(matchesHost);
    if (!sortBy) return list;
    const [key, order] = sortBy.split(':');
    const descending = order === 'descend';
    const direction = descending ? -1 : 1;
    return list.sort((a, b) => {
      switch (key) {
        case 'hostname': return direction * hostName(a).localeCompare(hostName(b));
        case 'ip': case 'os': case 'arch': return direction * (a[key] ?? '').localeCompare(b[key] ?? '');
        case 'status': return direction * ((a.agentStatus ?? -1) - (b.agentStatus ?? -1));
        case 'cpuUsage': case 'memUsage': case 'diskUsage':
          return compareInventoryNumbers(liveHostMetric(a, key), liveHostMetric(b, key), descending);
        case 'memTotal': return compareInventoryNumbers(totalGiB(a), totalGiB(b), descending);
        case 'agentVersion': return direction * compareVersions(a.agentVersion || '', b.agentVersion || '');
        case 'lastHeartbeat': return compareInventoryDates(a.lastHeartbeatEpochMs ?? a.lastHeartbeat, b.lastHeartbeatEpochMs ?? b.lastHeartbeat, descending);
        case 'createdAt': case 'updatedAt': return compareInventoryDates(a[key], b[key], descending);
        default: return 0;
      }
    });
  }, [inventory, matchesHost, sortBy]);
  const selection = new Set(selectedKeys);
  const selected = inventory.filter(record => selection.has(getRowKey(record)));
  const selectedMatching = records.filter(record => selection.has(getRowKey(record)));
  const selectedHidden = selected.length - selectedMatching.length;
  const batchReady = agentState === 'ready' && historyState === 'success' && !clusterPending && !clusterFilter.error;
  const approvedTags = selected.filter(record => canSuggestTags(record) && approvedSuggestion?.identities.includes(batchIdentity(record)));
  const approvedScopePresent = approvedSuggestion?.selection.length === selectedKeys.length
    && approvedSuggestion.selection.every((key, index) => selectedKeys[index] === key)
    && approvedTags.length === approvedSuggestion.identities.length;
  const tagScope = !batchReady ? [] : (!selectedHidden ? selected.filter(canSuggestTags) : approvedScopePresent ? approvedTags : [])
    .map(record => ({ agentId: record.agentId!, name: hostName(record) }));
  const onlineTargets = selected.filter(canOpenWorkspace);
  const deployTargets = selected.filter(selectableForDeploy);
  const visibleInventory = inventory.filter(record => !record.archived);
  const openBatchTags = (targets: HostCredentialVO[]) => setBatchTagHosts(targets.map(record => ({
    agentId: record.agentId!, name: hostName(record), identity: batchIdentity(record),
  })));
  const startReview = (action: 'view' | BatchAction) => {
    setSelectionReview(action);
    setBatchRange(selectedHidden ? undefined : 'all');
    setBatchSnapshot(selectedHidden ? undefined : selected);
  };
  const confirmRange = (range: 'all' | 'matching') => {
    setBatchRange(range);
    setBatchSnapshot(range === 'all' ? selected : selectedMatching);
  };
  const batchAction = selectionReview && selectionReview !== 'view' ? selectionReview : null;
  const batchLabels = {
    tag: t('inventoryTable.addTag', { count: selected.filter(canSuggestTags).length }),
    suggest: t('hostTagSuggestions.suggest'),
    deploy: t('host.batchDeploy'),
    terminal: t('cluster.detail.openTerminals'),
    files: t('cluster.detail.openFiles'),
  };
  const currentByKey = new Map(inventory.map(record => [getRowKey(record), record]));
  const recoveryHost = recoveryTarget && currentByKey.get(getRowKey(recoveryTarget));
  const recoveryChanged = recoveryTarget && (!recoveryHost || recoveryTarget.generation !== recoveryHost.generation
    || recoveryTarget.agentId !== recoveryHost.agentId || recoveryTarget.ip !== recoveryHost.ip);
  useLayoutEffect(() => {
    if (!recoveryTarget) recoveryRequest.current = null;
  }, [recoveryTarget]);
  if (recoveryChanged) {
    setRecoveryTarget(null);
    setRecoveryResult(null);
    setRecoveryError(null);
    setRecoveryLoading(false);
  }
  const batchChanged = !!batchAction && !!batchSnapshot?.some(previous => {
    const current = currentByKey.get(getRowKey(previous));
    return !current || batchIdentity(current) !== batchIdentity(previous)
      || batchEligibility[batchAction](current) !== batchEligibility[batchAction](previous)
      || (batchRange === 'matching' && !matchesHost(current));
  });
  const eligible = batchAction ? (batchSnapshot ?? []).filter(batchEligibility[batchAction]) : [];
  const reviewBlocked = !batchReady || batchChanged || !eligible.length
    || (batchAction === 'suggest' && eligible.length > MAX_SUGGESTION_HOSTS)
    || ((batchAction === 'terminal' || batchAction === 'files') && eligible.length > 10)
    || (batchAction === 'deploy' && writeUncertain);
  const checking = useRef(false);
  const activeReview = useRef(batchSnapshot);
  useLayoutEffect(() => {
    activeReview.current = reviewBlocked || batchAction !== 'deploy' ? undefined : batchSnapshot;
  }, [batchAction, batchSnapshot, reviewBlocked]);
  const applyBatch = async () => {
    if (!currentOwner() || !batchAction || reviewBlocked || batchPending.current || checking.current) return;
    if (batchAction === 'deploy') {
      checking.current = true;
      setBatchChecking(true);
      const verified = await Promise.all(eligible.map(async previous => {
        const response = await getProvisionById(previous.id!).catch(() => null);
        const current = response?.code === 200 ? response.data : null;
        return current && selectableForDeploy(current) && batchIdentity(current) === batchIdentity(previous);
      }));
      checking.current = false;
      if (!currentOwner()) return;
      setBatchChecking(false);
      if (activeReview.current !== batchSnapshot || !verified.every(Boolean)) {
        message.warning(t('inventoryAudit.scopeChanged'));
        setBatchSnapshot(undefined);
        setBatchRange(undefined);
        void loadProvisionHistory();
        return;
      }
      setSelectionReview(null);
      await handleBatchDeploy(eligible.map(record => record.id!));
      return;
    }
    setSelectionReview(null);
    if (batchAction === 'tag') openBatchTags(eligible);
    else if (batchAction === 'suggest') setApprovedSuggestion({ identities: eligible.map(batchIdentity), selection: selectedKeys });
    else navigate(`/${batchAction}?hosts=${eligible.map(record => encodeURIComponent(record.agentId!)).join(',')}`);
  };
  const updateChecks = (records: HostCredentialVO[], checked: boolean) => {
    const keys = new Set(records.map(getRowKey));
    setSelectedKeys(previous => checked ? [...new Set([...previous, ...keys])] : previous.filter(key => !keys.has(key)));
  };
  const listing = useInventoryListWindow('host', JSON.stringify([clusterScope, hostFilter, hostSearch, nameFilter, ipFilter,
    tagFilters, osFilter, archFilter, resourceFilter, cpuRange, memRange, diskRange, memoryTotalRange, createdRange,
    updatedRange, heartbeatRange, versionFilter, sortBy, resetPosition]), records.length, batchReady && tagsSettled);
  const cardRows = records.slice(0, listing.shown);
  const loadingInventory = agentState === 'loading' || (historyState === 'loading' && !connectionsReadAt) || clusterPending;
  const hasInventory = !!(agentsReadAt && connectionsReadAt);
  const emptyDescription = t(loadingInventory ? 'common.loading'
    : clusterFilter.error ? 'inventoryAudit.membersUnavailable'
    : !hasInventory ? 'common.requestFailed'
    : visibleInventory.length ? 'host.noMatchingRecords' : 'inventoryAudit.noHosts');
  const uninstallNeedsAttention = failedUninstall;
  const renderActions = (record: HostCredentialVO, tableLayout?: 'wide' | 'compact') => {
    const registered = isRegisteredHost(record);
    const name = hostName(record);
    const triggerLabel = `${t('common.actions')} · ${name}`;
    const blocked = record.lifecycleState === 'DELETING' || isActiveProvision(record);
    const target: AssetTarget | undefined = registered && record.agentId
      ? { kind: 'agents', id: record.agentId }
      : !record.agentId && record.id != null && !record.archived ? { kind: 'credentials', id: record.id } : undefined;
    const edit = target && !blocked ? () => setEditAppearance({ target, name }) : undefined;
    const editLabel = t('inventoryAppearance.edit');
    if (!registered) {
      const actions = <ConnectionActions record={record} onDeploy={handleRetry} onArchive={handleDelete}
        onUpdated={handleUpdatedRecord} onHistory={openHistory} tableLayout={tableLayout}
        triggerLabel={triggerLabel} onEditAppearance={tableLayout ? edit : undefined} />;
      if (tableLayout) return actions;
      return <Space wrap>
        {actions}
        {edit && <Button type="link" onClick={edit}>{editLabel}</Button>}
      </Space>;
    }
    const lifecycleHost = lifecycleHostFromRecord(record);
    const canTerminal = !blocked && !record.lifecyclePending && record.agentStatus === 1;
    const canRecover = !blocked && !record.lifecyclePending && record.agentStatus === 0
      && Boolean(record.registeredAt || record.lastHeartbeat || record.agentVersion);
    const terminal = () => navigate(`/terminal/${encodeURIComponent(record.agentId!)}`);
    const recover = () => openRecovery(record);
    const credentialId = record.id;
    const history = credentialId == null ? undefined : () => openHistory(credentialId,
      (uninstallNeedsAttention(record) || record.lifecycleState === 'DELETING') ? record.latestAttemptId ?? undefined : undefined);
    const historyLabel = t('host.attemptHistory');
    const terminalLabel = t('host.terminal');
    const recoveryLabel = t('host.updateAgent');
    const menu = lifecycleHost && <HostLifecycleMenu compact={!!tableLayout} hideViewActions
      showTerminal={!!tableLayout && (tableLayout === 'compact' || !canTerminal)} triggerLabel={triggerLabel}
      extraItems={tableLayout ? [
        ...(canRecover ? [{ key: 'recover', icon: <KeyOutlined aria-hidden />, label: recoveryLabel, onClick: recover }] : []),
        ...(history ? [{ key: 'history', icon: <HistoryOutlined aria-hidden />, label: historyLabel, onClick: history }] : []),
        ...(edit ? [{ key: 'appearance', label: editLabel, onClick: edit }] : []),
      ] : undefined}
      key={JSON.stringify([lifecycleHost.agentId, lifecycleHost.generation])}
      host={{ ...lifecycleHost, pending: lifecycleHost.pending || blocked }} onChanged={refreshAfterWrite} onUninstallQueued={openHistory} />;
    if (tableLayout) {
      return <div className="inventory-row-actions">
        {tableLayout === 'wide' && canTerminal && <Button type="text" size="small" className="inventory-row-shortcut"
          title={terminalLabel} onClick={terminal}>{terminalLabel}</Button>}
        {menu}
      </div>;
    }
    return <Space wrap>
      <Button icon={<CodeOutlined />} disabled={!canTerminal} onClick={terminal}>{terminalLabel}</Button>
      {canRecover && <Button icon={<KeyOutlined />} onClick={recover}>{recoveryLabel}</Button>}
      {menu}
      {edit && <Button type="link" onClick={edit}>{editLabel}</Button>}
      {history && <Button type="link" onClick={history}>{historyLabel}</Button>}
    </Space>;
  };
  const rowAppearance = (record: HostCredentialVO) => isRegisteredHost(record) && record.agentId
    ? appearances.agents[record.agentId]
    : record.id == null ? undefined : appearances.credentials[String(record.id)];
  const sortable = (key: string) => ({ sorter: true, sortOrder: inventorySortOrder(sortBy, key) });
  const columns: ColumnsType<HostCredentialVO> = [
    {
      title: inventoryFilterTitle(filters.hostname),
      dataIndex: 'hostname',
      key: 'hostname',
      width: 200,
      fixed: 'left',
      ellipsis: true,
      ...sortable('hostname'),
      render: (_, record) => {
        const displayName = record.hostName || record.hostname || record.ip || '—';
        if (isRegisteredHost(record)) {
          return (
            <Tooltip title={displayName}>
              <Link className="es-table-anchor-link" to={`/host/${encodeURIComponent(record.agentId!)}`} style={{ fontWeight: 500 }}>
                <AssetAppearanceGlyph kind="host" appearance={rowAppearance(record)} />
                <span>{displayName}</span>
              </Link>
            </Tooltip>
          );
        }
        return (
          <Tooltip title={displayName}>
            <span className="es-table-anchor-link" style={{ fontWeight: 500 }}>
               <AssetAppearanceGlyph kind="host" appearance={rowAppearance(record)} />
              <span>{displayName}</span>
            </span>
          </Tooltip>
        );
      },
    },
    {
      title: inventoryFilterTitle(filters.ip),
      dataIndex: 'ip',
      key: 'ip',
      width: 158,
      ellipsis: true,
      ...sortable('ip'),
    },
    {
      title: inventoryFilterTitle(filters.status),
      key: 'status',
      width: 128,
      ...sortable('status'),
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
      title: inventoryFilterTitle(filters.cpuUsage),
      dataIndex: 'cpuUsage',
      key: 'cpuUsage',
      width: 116,
      ...sortable('cpuUsage'),
      render: (_, record) => {
        const val = liveHostMetric(record, 'cpuUsage');
        if (val == null) return '—';
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: inventoryFilterTitle(filters.memUsage),
      dataIndex: 'memUsage',
      key: 'memUsage',
      width: 116,
      ...sortable('memUsage'),
      render: (_, record) => {
        const val = liveHostMetric(record, 'memUsage');
        if (val == null) return '—';
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: inventoryFilterTitle(filters.diskUsage),
      dataIndex: 'diskUsage',
      key: 'diskUsage',
      width: 116,
      ...sortable('diskUsage'),
      render: (_, record) => {
        const val = liveHostMetric(record, 'diskUsage');
        if (val == null) return '—';
        return <Progress percent={Number(val.toFixed(1))} size="small"
          strokeColor={getResourceColor(val)} />;
      },
    },
    {
      title: inventoryFilterTitle(filters.tags),
      key: 'tags',
      width: 168,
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
      title: inventoryFilterTitle(filters.os),
      dataIndex: 'os',
      key: 'os',
      width: 148,
      ...sortable('os'),
      render: (_, record) => [record.os, record.arch, record.memTotal ? formatBytes(record.memTotal) : null].filter(Boolean).join(' · ') || '—',
    },
    {
      title: inventoryFilterTitle(filters.agentVersion),
      dataIndex: 'agentVersion',
      key: 'agentVersion',
      width: 156,
      ...sortable('agentVersion'),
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
      title: inventoryFilterTitle(filters.lastHeartbeat),
      dataIndex: 'lastHeartbeat',
      key: 'lastHeartbeat',
      width: 176,
      ...sortable('lastHeartbeat'),
      render: (_, record) => (record.lastHeartbeatEpochMs ?? record.lastHeartbeat) != null ? dayjs(record.lastHeartbeatEpochMs ?? record.lastHeartbeat).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    ...(['createdAt', 'updatedAt'] as const).map(key => ({
      title: inventoryFilterTitle(filters[key]),
      dataIndex: key,
      key,
      width: 168,
      ...sortable(key),
      render: (_: unknown, record: HostCredentialVO) => displayInventoryDate(record[key]),
    })),
    {
      title: t('common.actions'),
      key: 'action',
      ...inventoryActionColumn(false),
      fixed: 'right',
      render: (_, record) => renderActions(record, 'wide'),
    },
  ];
  const tableColumns: ColumnsType<HostCredentialVO> = smallScreen
    ? columns.filter(column => ['hostname', 'action'].includes(String(column.key))).map(column => ({
      ...column,
      ...(column.key === 'action' ? inventoryActionColumn(true) : { width: undefined }),
      fixed: undefined,
      render: column.key === 'action' ? (_, record) => renderActions(record, 'compact') : (_, record) => {
        const status = record.archived ? 'host.archived' : isRegisteredHost(record)
          ? (hostStatusMap[record.agentStatus ?? 0] || hostStatusMap[0]).text
          : provisionStatusMap[record.provisionStatus]?.text || 'host.legacyUnverified';
        return <div className="inventory-mobile-identity">
          {isRegisteredHost(record) ? <Link to={`/host/${encodeURIComponent(record.agentId!)}`}>{hostName(record)}</Link> : <strong>{hostName(record)}</strong>}
          <span>{record.ip} · {t(status)}</span>
        </div>;
      },
    }))
    : columns;
  const table = useInventoryTablePreferences<HostCredentialVO>({
    columns: tableColumns, preferenceKey: 'host-list', lockedColumns: ['hostname', 'action'],
    legacyHiddenKey: 'easyshell-host-visible-columns', compact: smallScreen,
    columnLabels: Object.fromEntries(Object.entries(filters).map(([key, filter]) => [key, filter.label])),
  });
  const clearFilters = () => {
    setHostSearch('');
    setHostFilter('all');
    setClusterScope(null);
    resetAdvancedFilters();
  };
  const staleDescription = (time?: number) => time === undefined
    ? undefined : t('inventoryAudit.stale', { time: dayjs(time).format('HH:mm') });
  const batchHistoryLabel = t('inventoryBatchExperience.history');
  const batch = useHostBatchActions({
    selected, selectedMatching, ready: batchReady, onChanged: refreshAfterWrite, onOpenProvisionHistory: openHistory,
    inventoryActions: [
      { key: 'export', label: t('inventoryAudit.exportSelected', { count: selected.length }) },
      { key: 'tag', label: batchLabels.tag, disabled: !batchReady || !selected.some(canSuggestTags) },
      ...(selectedHidden > 0 && !tagScope.length ? [{ key: 'suggest', label: batchLabels.suggest, disabled: !batchReady || !selected.some(canSuggestTags) }] : []),
      { key: 'terminal', label: `${batchLabels.terminal} (${onlineTargets.length})`, disabled: !batchReady || !onlineTargets.length },
      { key: 'files', label: `${batchLabels.files} (${onlineTargets.length})`, disabled: !batchReady || !onlineTargets.length },
      { key: 'deploy', label: `${batchLabels.deploy} (${deployTargets.length})`, disabled: !batchReady || !deployTargets.length || writeUncertain },
      { key: 'membership', label: t('inventoryAudit.manualClusterActions'), children: [
        { key: 'cluster-add', label: t('inventoryAudit.addToManualCluster'), disabled: !batchReady || !selected.some(canSuggestTags) },
        { key: 'cluster-remove', label: t('inventoryAudit.removeFromManualCluster'), disabled: !batchReady || !selected.some(canSuggestTags) },
      ] },
    ],
    onInventoryAction: key => {
      if (key === 'export') exportCSV(selected, agentTags, t);
      else if (key === 'cluster-add' || key === 'cluster-remove') setMembershipMode(key === 'cluster-add' ? 'ADD' : 'REMOVE');
      else if (key === 'tag' && !selectedHidden && selected.every(canSuggestTags)) openBatchTags(selected);
      else if (key === 'tag' || key === 'suggest' || key === 'terminal' || key === 'files' || key === 'deploy') startReview(key);
    },
  });

  return (
    <PageShell
      title={t('host.management')}
      icon={<DesktopOutlined aria-hidden />}
      extra={
        <Space wrap>
          <HelpTip title={t('host.summaryHint')} ariaLabel={t('host.summaryHintAria')} />
          <Button icon={<KeyOutlined />} onClick={() => setManualInstallVisible(true)}>{t('hostLifecycle.manualInstall.button')}</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setAddModalVisible(true)}>{t('host.addServer')}</Button>
          <Button icon={<ImportOutlined />} onClick={() => setImportModalVisible(true)}>{t('host.importCSV')}</Button>
          <Dropdown trigger={['click']} menu={{
            items: [
             { key: 'all', icon: <DownloadOutlined />, label: t('inventoryAudit.exportAll', { count: visibleInventory.length }),
               disabled: !visibleInventory.length, onClick: () => exportCSV(visibleInventory, agentTags, t) },
             { key: 'matching', icon: <DownloadOutlined />, label: t('inventoryAudit.exportMatching', { count: records.length }),
               disabled: !records.length || clusterFilter.error, onClick: () => exportCSV(records, agentTags, t) },
            ],
          }}>
            <Button aria-label={t('common.actions')} icon={<EllipsisOutlined />} />
          </Dropdown>
        </Space>
      }
    >
      <div className="inventory-overview">
      <span className="inventory-context">{t('inventoryAudit.allVisible')}</span>
      <PageStats items={[
        { key: 'total', label: t('inventoryAudit.registered'), value: agentsReadAt ? hostSummary.registered : '—' },
        { key: 'setup', label: t('inventoryAudit.pendingRecords'), value: hasInventory ? hostSummary.setup : '—' },
        { key: 'online', label: t('host.summaryOnline'), value: agentsReadAt ? hostSummary.online : '—', tone: 'success', hint: t('host.summaryOnlineHint') },
        { key: 'offline', label: t('host.summaryOffline'), value: agentsReadAt ? hostSummary.offline : '—', tone: 'error', hint: t('host.summaryOfflineHint') },
        { key: 'attention', label: t('host.summaryAttention'), value: hasInventory ? hostSummary.attention : '—', tone: 'warning' },
      ]} />
      {!smallScreen && <Card
        size="small"
        className="host-trend-card"
        title={<span className="host-trend-title"><LineChartOutlined />{t(fleetTrend.length < 2 ? 'inventoryAudit.currentResources' : 'hostDetail.resourceHistory')}</span>}
        extra={fleetTrend.length >= 2 && <Text type="secondary">{t('inventoryAudit.trendCoverage', { count: Object.keys(metricsByHost).length })}</Text>}
      >
        {fleetTrend.length < 2 ? (
          <div className="host-trend-current">
            {([
              ['cpuUsage', t('hostDetail.cpuUsage')],
              ['memUsage', t('hostDetail.memoryUsage')],
              ['diskUsage', t('hostDetail.diskUsage')],
            ] as const).map(([key, label]) => {
              const current = fleetCurrent[key];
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
      </Card>}
      </div>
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
            <Select<number> allowClear value={clusterScope ?? undefined} onChange={value => setClusterScope(value ?? null)}
              disabled={hostFilter === 'archived' || hostFilter === 'setup'} loading={clusterPending}
              style={{ width: 156 }} placeholder={t('host.filterCluster')} aria-label={t('host.filterCluster')}
              options={clusterFilter.clusters.map(cluster => ({ value: cluster.id, label: cluster.name }))} />
            <Button
              icon={<FilterOutlined aria-hidden />}
              type={advancedFiltersOpen || activeAdvancedCount > 0 ? 'primary' : 'default'}
              ghost={advancedFiltersOpen || activeAdvancedCount > 0}
              aria-expanded={advancedFiltersOpen}
              onClick={() => setAdvancedFiltersOpen(open => !open)}
            >
              {t('security.console.filters')}{activeAdvancedCount > 0 ? ` (${activeAdvancedCount})` : ''}
            </Button>
          </div>
          <div className="host-page-toolbar-side">
            <Select className="inventory-list-sort" aria-label={t('security.findingUx.filters.sort')}
              value={sortBy || undefined} placeholder={t('security.findingUx.filters.sort')} allowClear
              onChange={value => setSortBy(value ?? '')} options={sortOptions} />
            {!cardView && table.settingsTrigger}
            <Segmented value={view} onChange={setView}
              options={[
                { value: 'cards', icon: <AppstoreOutlined />, label: t('cluster.cardView') },
                { value: 'table', icon: <UnorderedListOutlined />, label: t('cluster.tableView') },
               ]} />
            <Space size={0}>
              <Tooltip title={batchHistoryLabel} trigger={['hover', 'focus']}>
                <Button type="text" icon={<HistoryOutlined aria-hidden />} aria-label={batchHistoryLabel}
                  onClick={batch.openHistory} />
              </Tooltip>
              <Button icon={<ReloadOutlined />} loading={inventoryRefreshing} disabled={inventoryRefreshing}
                aria-label={t('host.refreshHosts')} onClick={() => void refreshFromButton()} />
            </Space>
          </div>
        </div>
        {advancedFiltersOpen && <div className="inventory-list-fields"><InventoryFieldButtons filters={advancedFields} /></div>}
        {(activeAdvancedCount > 0 || !!hostSearch.trim() || hostFilter !== 'all' || clusterScope != null) && (
          <div className="host-active-filters">
            <Space wrap size={6}>
              <InventoryFilterTags filters={advancedFields} />
            </Space>
            {(!cardView || records.length > 0) && <Button size="small" type="link" icon={<ClearOutlined />} onClick={clearFilters}>
              {t('inventoryAudit.clearFilters')}
            </Button>}
          </div>
        )}
      </div>
      {agentState === 'error' && <Alert type="error" title={t('host.agentsLoadFailed')} description={staleDescription(agentsReadAt)} action={<Button onClick={() => void loadAgents()}>{t('common.refresh')}</Button>} />}
      {tagsError && <Alert type="warning" title={copy.tagsUnavailable} action={<Button onClick={() => void loadAgents()}>{t('common.retry')}</Button>} />}
      {historyState === 'error' && <Alert type="warning" title={t('host.loadHistoryFailed')} description={staleDescription(connectionsReadAt)} action={<Button onClick={() => void loadProvisionHistory()}>{t('common.refresh')}</Button>} />}
      {clusterFilter.error && <Alert type="error" title={t('inventoryAudit.membersUnavailable')} action={<Button onClick={clusterFilter.retry}>{t('common.retry')}</Button>} />}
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
      {cardView && cardRows.length > 0 && <div className="inventory-list-fields">
        <Checkbox checked={cardRows.every(record => selection.has(getRowKey(record)))}
          indeterminate={cardRows.some(record => selection.has(getRowKey(record))) && !cardRows.every(record => selection.has(getRowKey(record)))}
          onChange={event => updateChecks(cardRows, event.target.checked)}>{copy.selectShown(cardRows.length)}</Checkbox>
      </div>}
       <div className={selected.length ? 'host-batch-bar is-active' : undefined}>
         {selected.length > 0 && <>
          <span role="status">{t('inventoryTable.selected', { count: selected.length })}
            {selectedHidden > 0 && ` · ${t('inventoryTable.filteredOut', { count: selectedHidden })}`}
          </span>
           <Button size="small" type="link" onClick={() => startReview('view')}>{t('inventoryAudit.reviewSelected')}</Button>
           <Button size="small" type="link" onClick={() => setSelectedKeys([])}>{t('cluster.detail.clearSelection')}</Button>
           {onlineTargets.length > 10 && <Text type="secondary">{t('inventoryTable.workspaceLimit', { max: 10 })}</Text>}
           {tagScope.length > MAX_SUGGESTION_HOSTS && <Text type="secondary">{t('inventoryTable.suggestionLimit', { max: MAX_SUGGESTION_HOSTS })}</Text>}
           {batch.controls}
         </>}
         <TagSuggestionReview scope={tagScope} onChanged={() => { if (mounted.current) void loadAgents(); }} />
       </div>
        {batch.dialogs}
        {membershipMode && <HostManualClusterModal mode={membershipMode} selected={selected} matching={selectedMatching}
          onClose={() => setMembershipMode(null)} onChanged={() => {
            clusterFilter.retry();
            void refreshAfterWrite();
          }} />}
        {editAppearance && <AssetAppearanceEditModal open kind="host" {...editAppearance}
          onClose={() => setEditAppearance(null)} onSaved={() => void reloadAppearances()} />}
       {selectionReview && <Modal open title={batchAction ? batchLabels[batchAction] : t('inventoryAudit.reviewSelected')}
         onOk={batchAction ? applyBatch : undefined} onCancel={() => setSelectionReview(null)}
         footer={batchAction ? undefined : <Button onClick={() => setSelectionReview(null)}>{t('common.close')}</Button>}
         confirmLoading={batchChecking} closable={!batchChecking} mask={{ closable: !batchChecking }} keyboard={!batchChecking}
         cancelButtonProps={{ disabled: batchChecking }} okButtonProps={{ disabled: reviewBlocked }}>
         {batchAction && (selectedHidden > 0 || !batchSnapshot) && <Radio.Group value={batchRange}
           aria-label={t('inventoryAudit.pickScope')} onChange={event => confirmRange(event.target.value)}>
           <Space orientation="vertical">
             <Radio value="matching">{t('inventoryAudit.scopeMatching', { count: selectedMatching.length })}</Radio>
             <Radio value="all">{t('inventoryAudit.scopeAll', { count: selected.length })}</Radio>
           </Space>
         </Radio.Group>}
         {(batchChanged || (batchAction && !batchReady)) && <Alert type="warning" title={t('inventoryAudit.scopeChanged')}
           action={batchReady && <Button size="small" onClick={() => startReview(batchAction!)}>{t('common.refresh')}</Button>} />}
         {batchAction === 'suggest' && eligible.length > MAX_SUGGESTION_HOSTS &&
           <Alert type="warning" title={t('inventoryTable.suggestionLimit', { max: MAX_SUGGESTION_HOSTS })} />}
         {batchAction && batchSnapshot && <div className="inventory-selection-list">
           <strong>{t('inventoryAudit.eligible', { count: eligible.length })}</strong>
           <ul>{eligible.map(record => <li key={getRowKey(record)}>{hostName(record)} · {record.ip || '—'} · {record.agentId || `#${record.id}`}</li>)}</ul>
           {eligible.length !== batchSnapshot.length && <>
             <strong>{t('inventoryAudit.skipped', { count: batchSnapshot.length - eligible.length })}</strong>
             <ul>{batchSnapshot.filter(record => !batchEligibility[batchAction](record)).map(record => (
               <li key={getRowKey(record)}>{hostName(record)} · {record.ip || '—'} · {record.agentId || `#${record.id}`}
                 <div className="inventory-context">{t(`inventoryAudit.${batchReason[batchAction]}`)}</div>
               </li>
             ))}</ul>
           </>}
         </div>}
         {!batchAction && <ul className="inventory-selection-list">
           {selected.map(record => <li key={getRowKey(record)}>
             {hostName(record)} · {record.ip || '—'} · {record.agentId || `#${record.id}`}
             <Button size="small" type="link" onClick={() => updateChecks([record], false)}>{t('cluster.remove')}</Button>
           </li>)}
         </ul>}
       </Modal>}
      {batchTagHosts && <BatchHostTagModal hosts={batchTagHosts}
        validate={async targets => {
          if (!batchReady) return false;
          const response = await getHostList().catch(() => null);
          if (response?.code !== 200 || !Array.isArray(response.data)) return false;
          return targets.every(host => {
            const record = currentByKey.get(`a-${host.agentId}`);
            const agent = response.data.find(item => item.id === host.agentId);
            return record && canSuggestTags(record) && batchIdentity(record) === host.identity
              && agent?.generation === record.generation && agent?.ip === record.ip && agent?.lifecycleState !== 'DELETING';
          });
        }}
        onClose={() => setBatchTagHosts(null)} onChanged={() => { if (mounted.current) void loadAgents(); }} />}
       {!cardView && <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
         <InventoryAssetTable<HostCredentialVO> {...table.tableProps}
           className={smallScreen ? 'inventory-mobile-table' : undefined}
           dataSource={records}
           loading={loadingInventory}
           rowKey={getRowKey}
           scroll={smallScreen ? undefined : { x: 'max-content' }}
           locale={{ emptyText: emptyDescription }}
           rowSelection={{
             fixed: !smallScreen, columnWidth: smallScreen ? 36 : 44, preserveSelectedRowKeys: true,
             selectedRowKeys: selectedKeys,
             onChange: keys => setSelectedKeys(keys.map(String)),
             getCheckboxProps: record => ({ 'aria-label': t('inventoryTable.selectHost', { host: hostName(record) }) }),
             getTitleCheckboxProps: () => ({ 'aria-label': t('inventoryTable.selectPage') }),
           }}
           onChange={(_page, _filters, sorter, extra) => {
             if (extra.action === 'sort' && !Array.isArray(sorter)) {
               setSortBy(sorter.order && sorter.columnKey ? `${sorter.columnKey}:${sorter.order}` : '');
             }
           }}
           pagination={inventoryPagination({ current: listing.current, pageSize: listing.pageSize,
             total: records.length, onChange: listing.onPageChange, compact: smallScreen })}
         />
       </Card>}
      {cardView && <>
         <div className="inventory-card-grid">{!records.length && <Empty className="inventory-card-empty" description={emptyDescription}>
           {!loadingInventory && hasInventory && !clusterFilter.error && (visibleInventory.length
             ? <Button onClick={clearFilters}>{t('inventoryAudit.clearFilters')}</Button>
             : <Button onClick={() => setAddModalVisible(true)}>{t('host.addServer')}</Button>)}
         </Empty>}
           {cardRows.map(record => {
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
                   <AssetAppearanceGlyph kind="host" appearance={rowAppearance(record)} />
                  <div className="host-card-title">
                     {registered ? <Link to={`/host/${encodeURIComponent(record.agentId!)}`} title={hostName(record)}>{hostName(record)}</Link>
                       : <strong>{hostName(record)}</strong>}
                     {(record.hostname || record.hostName) && <span>{record.ip || '—'}</span>}
                     {record.agentVersion && <span title={isAgentOutdated(record.agentVersion, latestAgentVersion)
                       ? t('host.agentOutdated', { current: record.agentVersion, latest: latestAgentVersion }) : undefined}>
                       Agent {record.agentVersion}{isAgentOutdated(record.agentVersion, latestAgentVersion) && <WarningOutlined aria-hidden />}
                     </span>}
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
                    ['cpuUsage', 'CPU', 'primary'],
                    ['memUsage', t('host.memory'), 'success'],
                    ['diskUsage', t('host.disk'), 'warning'],
                  ] as const).map(([key, label, tone]) => {
                    const value = liveHostMetric(record, key);
                    return (
                    <div className="host-card-metric" key={key}>
                      <span title={label}>{label}</span>
                       {value != null
                        ? <Progress percent={Number(value.toFixed(1))} size="small" strokeColor={getResourceColor(value)} style={{ margin: 0 }} />
                        : <Text type="secondary">—</Text>}
                      <Sparkline
                        values={(metricsByHost[record.agentId!] || []).map(point => point[key])}
                        width={54}
                        height={18}
                        tone={tone}
                        ariaLabel={`${label} ${t('hostDetail.resourceHistory')}`}
                      />
                    </div>);
                  })}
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
         <InventoryCardFooter shown={listing.shown} total={records.length} onLoadMore={listing.more} />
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
           <Form.Item name="appearance" noStyle><AssetAppearanceEditor kind="host" /></Form.Item>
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
        onRefreshHosts={refreshAfterWrite}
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
