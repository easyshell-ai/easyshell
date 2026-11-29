import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Input, Select, Space, Tabs, Tag } from 'antd';
import { PlusOutlined, SafetyCertificateOutlined, SearchOutlined } from '@ant-design/icons';
import { useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import HelpTip from '../../components/common/HelpTip';
import { getHostList } from '../../api/host';
import {
  getSecurityFindings,
  getSecurityOverview,
  type SecurityDisposition,
  type SecurityFindingSummary,
  type SecurityOverview,
  type SecurityScan,
  type SecuritySeverity,
} from '../../api/security';
import type { Agent, AiChatSession } from '../../types';
import FindingDetail from './FindingDetail';
import FindingList, { type FindingEmptyKind } from './FindingList';
import ScanLaunchDialog from './ScanLaunchDialog';
import SecurityScanHistory from './SecurityScanHistory';
import SecuritySchedules from './SecuritySchedules';
import VulnerabilityLibrary from './VulnerabilityLibrary';
import { agentToPeer, buildHostIdentityMap, matchesHostQuery } from './hostIdentity';
import { securityScanDetailPath } from './securityNavigation';
import './security.css';

type SecurityTab = 'findings' | 'scans' | 'schedules' | 'vulnerabilities';
const severityOptions: SecuritySeverity[] = ['HIGH', 'MEDIUM', 'LOW'];
const dispositionOptions: SecurityDisposition[] = [
  'OPEN',
  'ACKNOWLEDGED',
  'ACCEPTED',
  'FALSE_POSITIVE',
  'RESOLVED',
  'REOPENED',
  'NEEDS_REVIEW',
];

export interface SecurityPageProps {
  onAddToChat?: (findingId: number, title: string) => void;
  onOpenChat?: (scan: SecurityScan) => void;
  hosts?: Agent[];
  sessions?: AiChatSession[];
  defaultAiSessionId?: string | null;
}

export default function SecurityPage({
  onAddToChat,
  onOpenChat,
  hosts: propHosts,
}: SecurityPageProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const location = useLocation();

  const initialQuery = useMemo(() => {
    const params = new URLSearchParams(location.search);
    const rawTab = params.get('tab');
    const tab: SecurityTab =
      rawTab === 'findings' || rawTab === 'risk' || rawTab === 'risks'
        ? 'findings'
        : rawTab === 'schedules' ? 'schedules'
          : rawTab === 'vulnerabilities' ? 'vulnerabilities' : 'scans';
    const rawScan = Number(params.get('scanId'));
    const scanId = Number.isInteger(rawScan) && rawScan > 0 ? rawScan : null;
    const rawFinding = Number(params.get('findingId'));
    const findingId = Number.isInteger(rawFinding) && rawFinding > 0 ? rawFinding : null;
    return { tab, scanId, findingId };
  }, [location.search]);

  const [activeTab, setActiveTab] = useState<SecurityTab>(initialQuery.tab);
  const [loadedHosts, setLoadedHosts] = useState<Agent[]>([]);
  const hosts = propHosts ?? loadedHosts;

  const [overview, setOverview] = useState<SecurityOverview | null>(null);
  const [overviewError, setOverviewError] = useState(false);

  const [findings, setFindings] = useState<SecurityFindingSummary[]>([]);
  const [findingsLoading, setFindingsLoading] = useState(true);
  const [findingsError, setFindingsError] = useState(false);
  const [hasLoadedFindings, setHasLoadedFindings] = useState(false);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);

  const [severity, setSeverity] = useState<SecuritySeverity | undefined>();
  const [disposition, setDisposition] = useState<SecurityDisposition | undefined>();
  const [host, setHost] = useState('');
  const [keyword, setKeyword] = useState('');
  const [scanFilterId, setScanFilterId] = useState<number | null>(initialQuery.scanId);
  const [selectedFindingId, setSelectedFindingId] = useState<number | null>(
    initialQuery.findingId,
  );
  const [scanOpen, setScanOpen] = useState(false);
  const [requestedScanId, setRequestedScanId] = useState<number | null>(null);
  const [scanRefreshToken, setScanRefreshToken] = useState(0);

  const overviewRequestRef = useRef(0);
  const findingsRequestRef = useRef(0);

  useEffect(() => {
    if (propHosts !== undefined) return undefined;
    let cancelled = false;
    Promise.resolve(getHostList())
      .then((res) => {
        if (!cancelled && res?.code === 200 && Array.isArray(res.data)) {
          setLoadedHosts(res.data);
        }
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [propHosts]);

  const loadOverview = useCallback(() => {
    const request = ++overviewRequestRef.current;
    setOverviewError(false);
    getSecurityOverview()
      .then((response) => {
        if (request !== overviewRequestRef.current) return;
        if (response.code === 200 && response.data) setOverview(response.data);
        else setOverviewError(true);
      })
      .catch(() => {
        if (request === overviewRequestRef.current) setOverviewError(true);
      });
  }, []);

  const loadFindings = useCallback(() => {
    const request = ++findingsRequestRef.current;
    setFindingsLoading(true);
    setFindingsError(false);
    getSecurityFindings({
      severity,
      status: disposition,
      host: host.trim() || undefined,
      keyword: keyword.trim() || undefined,
      scanId: scanFilterId ?? undefined,
      page,
      size: pageSize,
    })
      .then((response) => {
        if (request !== findingsRequestRef.current) return;
        if (response.code === 200 && response.data) {
          setFindings(response.data.items ?? []);
          setTotal(response.data.total ?? 0);
          setHasLoadedFindings(true);
        } else {
          // Never wipe already loaded rows on a refresh error (§8).
          setFindingsError(true);
        }
      })
      .catch(() => {
        if (request === findingsRequestRef.current) setFindingsError(true);
      })
      .finally(() => {
        if (request === findingsRequestRef.current) setFindingsLoading(false);
      });
  }, [severity, disposition, host, keyword, scanFilterId, page, pageSize]);

  useEffect(() => {
    const requestRef = overviewRequestRef;
    loadOverview();
    return () => {
      ++requestRef.current;
    };
  }, [loadOverview]);

  useEffect(() => {
    const requestRef = findingsRequestRef;
    loadFindings();
    return () => {
      ++requestRef.current;
    };
  }, [loadFindings]);

  const handleChanged = () => {
    loadFindings();
    loadOverview();
  };

  const handleLaunched = (scan: SecurityScan) => {
    loadOverview();
    setScanRefreshToken((value) => value + 1);
    if (scan?.id) {
      navigate(securityScanDetailPath(scan.id));
    }
  };

  const openFindingFromScan = useCallback((findingId: number, scanId: number) => {
    setScanFilterId(scanId);
    setPage(0);
    setActiveTab('findings');
    setSelectedFindingId(findingId);
  }, []);

  const openFindingsForScan = useCallback((scanId: number) => {
    setScanFilterId(scanId);
    setPage(0);
    setActiveTab('findings');
  }, []);

  const openScanFromSchedule = useCallback(
    (scanId: number) => {
      navigate(securityScanDetailPath(scanId));
    },
    [navigate],
  );

  const clearRequestedScan = useCallback(() => setRequestedScanId(null), []);

  const handleTabChange = (key: string) => {
    setActiveTab(key as SecurityTab);
    if (key === 'findings') {
      setScanFilterId(null);
      setPage(0);
    }
  };

  const resetFilters = () => {
    setSeverity(undefined);
    setDisposition(undefined);
    setHost('');
    setKeyword('');
    setScanFilterId(null);
    setPage(0);
  };

  const hostOptions = useMemo(() => {
    const peers = hosts.map(agentToPeer);
    const map = buildHostIdentityMap(peers);
    return hosts.map((item) => {
      const resolved = map.get(item.id);
      const statusText =
        item.status === 1
          ? t('security.invest.host.online')
          : t('security.invest.host.offline');
      return {
        value: item.id,
        label: `${resolved?.primaryText ?? item.id} (${statusText})`,
        peer: agentToPeer(item),
      };
    });
  }, [hosts, t]);

  const onlineHostCount = useMemo(
    () => hosts.filter((item) => item.status === 1).length,
    [hosts],
  );

  const hasFilter = Boolean(
    severity || disposition || host.trim() || keyword.trim() || scanFilterId != null,
  );

  const emptyKind: FindingEmptyKind = useMemo(() => {
    if (findingsError && !hasLoadedFindings) return 'error';
    if (hasFilter) return 'filtered';
    if ((overview?.activeScans ?? 0) > 0) return 'running';
    if (hasLoadedFindings && (overview?.totalFindings ?? 0) === 0) return 'never';
    return 'zeroRisk';
  }, [findingsError, hasLoadedFindings, hasFilter, overview]);

  const findingsTab = (
    <div className="security-tab-stack">
      {overviewError && (
        <Alert
          type="error"
          showIcon
          title={t('security.overview.fetchFailed')}
          action={
            <Button size="small" onClick={loadOverview}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      {scanFilterId != null && (
        <div className="security-scan-filter">
          <Space size={8} wrap>
            <span>{t('security.list.scanFilter', { id: scanFilterId })}</span>
            <Button
              size="small"
              type="link"
              onClick={() => navigate(securityScanDetailPath(scanFilterId))}
            >
              {t('security.invest.active.viewDetail')}
            </Button>
          </Space>
          <Button
            size="small"
            type="link"
            onClick={() => {
              setScanFilterId(null);
              setPage(0);
            }}
          >
            {t('security.list.clearScanFilter')}
          </Button>
        </div>
      )}

      <div className="security-command" role="search">
        <span className="security-command-label">{t('security.console.filters')}</span>
        <Select
          aria-label={t('security.filter.severity')}
          allowClear
          style={{ width: 136 }}
          placeholder={t('security.filter.severity')}
          value={severity}
          options={severityOptions.map((value) => ({
            value,
            label: t(`security.severity.${value}`),
          }))}
          onChange={(value: SecuritySeverity | undefined) => {
            setSeverity(value);
            setPage(0);
          }}
        />
        <Select
          aria-label={t('security.filter.disposition')}
          allowClear
          style={{ width: 156 }}
          placeholder={t('security.filter.disposition')}
          value={disposition}
          options={dispositionOptions.map((value) => ({
            value,
            label:
              value === 'ACKNOWLEDGED'
                ? t('security.invest.findings.disposition.ACKNOWLEDGED')
                : t(`security.disposition.${value}`),
          }))}
          onChange={(value: SecurityDisposition | undefined) => {
            setDisposition(value);
            setPage(0);
          }}
        />
        {hostOptions.length > 0 ? (
          <Select
            aria-label={t('security.filter.host')}
            allowClear
            showSearch
            style={{ width: 240 }}
            placeholder={t('security.invest.findings.hostFilterPlaceholder')}
            value={host || undefined}
            options={hostOptions}
            filterOption={(input, option) =>
              option?.peer ? matchesHostQuery(option.peer, input) : false
            }
            onChange={(value: string | undefined) => {
              setHost(value ?? '');
              setPage(0);
            }}
          />
        ) : (
          <Input
            aria-label={t('security.filter.host')}
            allowClear
            style={{ width: 200 }}
            placeholder={t('security.invest.findings.hostFilterPlaceholder')}
            value={host}
            onChange={(event) => {
              setHost(event.target.value);
              setPage(0);
            }}
          />
        )}
        <Input
          aria-label={t('security.filter.keyword')}
          allowClear
          style={{ width: 230 }}
          prefix={<SearchOutlined />}
          placeholder={t('security.filter.keywordPlaceholder')}
          value={keyword}
          onChange={(event) => {
            setKeyword(event.target.value);
            setPage(0);
          }}
        />
        <Button className="security-command-reset" onClick={resetFilters}>
          {t('security.filter.reset')}
        </Button>
      </div>

      {findingsError && (
        <Alert
          type="error"
          showIcon
          title={t('security.list.fetchFailed')}
          description={
            findings.length > 0 ? t('security.invest.findings.staleOnErrorHint') : undefined
          }
          action={
            <Button size="small" onClick={loadFindings}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      <section className="security-panel">
        <header className="security-panel-head">
          <div>
            <span className="security-kicker">{t('security.console.riskKicker')}</span>
            <h2 className="security-panel-title">{t('security.console.riskRegister')}</h2>
          </div>
          <span className="security-panel-count">
            {t('security.console.records', { count: total })}
          </span>
        </header>
        <FindingList
          findings={findings}
          loading={findingsLoading}
          page={page}
          pageSize={pageSize}
          total={total}
          hosts={hosts}
          emptyKind={emptyKind}
          onLaunchScan={() => setScanOpen(true)}
          onResetFilters={resetFilters}
          onViewScans={() => setActiveTab('scans')}
          onPageChange={(nextPage, nextSize) => {
            setPage(nextPage);
            setPageSize(nextSize);
          }}
          onOpen={(finding) => setSelectedFindingId(finding.id)}
        />
      </section>
    </div>
  );

  return (
    <PageShell
      title={t('security.title')}
      icon={<SafetyCertificateOutlined />}
      extra={
        <Space wrap>
          <HelpTip title={t('security.console.summaryHint')} />
          {hosts.length > 0 && (
            <Tag>
              {t('security.invest.scopeBar.summary', {
                total: hosts.length,
                online: onlineHostCount,
              })}
            </Tag>
          )}
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setScanOpen(true)}>
            {t('security.invest.launchCta')}
          </Button>
        </Space>
      }
    >
      <div className="security-console" data-testid="security-console">
        <div className="security-summary-strip" aria-label={t('security.console.summaryAria')}>
          <button type="button" onClick={() => { setActiveTab('findings'); resetFilters(); }}>
            <strong>{overview?.unresolvedFindings ?? '—'}</strong>
            <span>{t('security.console.unresolved')}</span>
          </button>
          <button type="button" data-tone="error" onClick={() => { setActiveTab('findings'); resetFilters(); setSeverity('HIGH'); }}>
            <strong>{overview?.bySeverity?.HIGH ?? '—'}</strong>
            <span>{t('security.severity.HIGH')}</span>
          </button>
          <button type="button" data-tone="warning" onClick={() => { setActiveTab('findings'); resetFilters(); setSeverity('MEDIUM'); }}>
            <strong>{overview?.bySeverity?.MEDIUM ?? '—'}</strong>
            <span>{t('security.severity.MEDIUM')}</span>
          </button>
          <button type="button" data-tone="info" onClick={() => setActiveTab('scans')}>
            <strong>{overview?.activeScans ?? '—'}</strong>
            <span>{t('security.console.activeScans')}</span>
          </button>
          <button type="button" data-tone="success" onClick={() => { setActiveTab('findings'); resetFilters(); setSeverity('LOW'); }}>
            <strong>{overview?.bySeverity?.LOW ?? '—'}</strong>
            <span>{t('security.severity.LOW')}</span>
          </button>
        </div>
        <Tabs
          className="security-console-tabs"
          activeKey={activeTab}
          onChange={handleTabChange}
          items={[
            {
              key: 'scans',
              label: t('security.tabs.scans'),
              children: (
                <SecurityScanHistory
                  onOpenFinding={openFindingFromScan}
                  onOpenFindingsForScan={openFindingsForScan}
                  requestedScanId={requestedScanId}
                  onRequestedScanHandled={clearRequestedScan}
                  refreshToken={scanRefreshToken}
                />
              ),
            },
            { key: 'findings', label: t('security.tabs.findings'), children: findingsTab },
            {
              key: 'vulnerabilities',
              label: t('security.tabs.vulnerabilities'),
              children: <VulnerabilityLibrary onOpenFinding={(id) => {
                setScanFilterId(null);
                setSelectedFindingId(id);
                setActiveTab('findings');
              }} />,
            },
            {
              key: 'schedules',
              label: t('security.tabs.schedules'),
              children: <SecuritySchedules onOpenScan={openScanFromSchedule} />,
            },
          ]}
        />
      </div>

      <FindingDetail
        key={selectedFindingId ?? 'closed'}
        findingId={selectedFindingId}
        open={selectedFindingId !== null}
        onClose={() => setSelectedFindingId(null)}
        onChanged={handleChanged}
        onAddToChat={onAddToChat}
      />

      <ScanLaunchDialog
        open={scanOpen}
        onClose={() => setScanOpen(false)}
        hosts={propHosts ?? (loadedHosts.length > 0 ? loadedHosts : undefined)}
        onOpenChat={onOpenChat}
        onLaunched={handleLaunched}
      />
    </PageShell>
  );
}
