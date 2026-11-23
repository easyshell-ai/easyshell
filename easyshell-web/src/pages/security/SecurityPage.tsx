import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Input, Select, Tabs } from 'antd';
import { PlusOutlined, SafetyCertificateOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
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
import FindingList from './FindingList';
import FindingDetail from './FindingDetail';
import ScanLaunchDialog from './ScanLaunchDialog';
import SecurityScanHistory from './SecurityScanHistory';
import SecuritySchedules from './SecuritySchedules';
import './security.css';

type SecurityTab = 'findings' | 'scans' | 'schedules';
type MetricTone = 'neutral' | 'hot' | 'warm' | 'cool' | 'active';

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
  /**
   * Host-application callback for adding a finding to the AI conversation.
   * The page never POSTs chat itself.
   */
  onAddToChat?: (findingId: number, title: string) => void;
  /** Optional navigation override after a scan is admitted. */
  onOpenChat?: (scan: SecurityScan) => void;
  /** Optional preloaded hosts for embedding or tests. */
  hosts?: Agent[];
  /** Reserved for host embeddings; the launch flow creates its own session. */
  sessions?: AiChatSession[];
  /** Reserved for host embeddings; the launch flow creates its own session. */
  defaultAiSessionId?: string | null;
}

export default function SecurityPage({
  onAddToChat,
  onOpenChat,
  hosts,
}: SecurityPageProps) {
  const { t } = useTranslation();
  const [activeTab, setActiveTab] = useState<SecurityTab>('findings');
  const [overview, setOverview] = useState<SecurityOverview | null>(null);
  const [overviewLoading, setOverviewLoading] = useState(true);
  const [overviewError, setOverviewError] = useState(false);
  const [findings, setFindings] = useState<SecurityFindingSummary[]>([]);
  const [findingsLoading, setFindingsLoading] = useState(true);
  const [findingsError, setFindingsError] = useState(false);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [severity, setSeverity] = useState<SecuritySeverity | undefined>();
  const [disposition, setDisposition] = useState<SecurityDisposition | undefined>();
  const [host, setHost] = useState('');
  const [keyword, setKeyword] = useState('');
  const [scanFilterId, setScanFilterId] = useState<number | null>(null);
  const [selectedFindingId, setSelectedFindingId] = useState<number | null>(null);
  const [scanOpen, setScanOpen] = useState(false);
  const [requestedScanId, setRequestedScanId] = useState<number | null>(null);
  const [scanRefreshToken, setScanRefreshToken] = useState(0);
  const overviewRequestRef = useRef(0);
  const findingsRequestRef = useRef(0);

  const loadOverview = useCallback(() => {
    const request = ++overviewRequestRef.current;
    setOverviewLoading(true);
    setOverviewError(false);
    getSecurityOverview()
      .then((response) => {
        if (request !== overviewRequestRef.current) return;
        if (response.code === 200 && response.data) setOverview(response.data);
        else setOverviewError(true);
      })
      .catch(() => {
        if (request === overviewRequestRef.current) setOverviewError(true);
      })
      .finally(() => {
        if (request === overviewRequestRef.current) setOverviewLoading(false);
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
        } else {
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

  const handleLaunched = () => {
    loadOverview();
    setScanRefreshToken((value) => value + 1);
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

  const openScanFromSchedule = useCallback((scanId: number) => {
    setRequestedScanId(scanId);
    setActiveTab('scans');
  }, []);

  const clearRequestedScan = useCallback(() => setRequestedScanId(null), []);

  const handleTabChange = (key: string) => {
    setActiveTab(key as SecurityTab);
    if (key === 'findings') {
      // A direct tab click shows the normal risk list; programmatic jumps set the
      // filter before switching tabs and never go through this handler.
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

  const statistics: {
    key: string;
    label: string;
    value: number;
    tone: MetricTone;
  }[] = [
    { key: 'total', label: t('security.overview.total'), value: overview?.totalFindings ?? 0, tone: 'neutral' },
    { key: 'unresolved', label: t('security.overview.unresolved'), value: overview?.unresolvedFindings ?? 0, tone: 'warm' },
    { key: 'high', label: t('security.overview.high'), value: overview?.bySeverity?.HIGH ?? 0, tone: 'hot' },
    { key: 'medium', label: t('security.overview.medium'), value: overview?.bySeverity?.MEDIUM ?? 0, tone: 'warm' },
    { key: 'low', label: t('security.overview.low'), value: overview?.bySeverity?.LOW ?? 0, tone: 'cool' },
    { key: 'activeScans', label: t('security.overview.activeScans'), value: overview?.activeScans ?? 0, tone: 'active' },
  ];
  const high = overview?.bySeverity?.HIGH ?? 0;
  const medium = overview?.bySeverity?.MEDIUM ?? 0;
  const low = overview?.bySeverity?.LOW ?? 0;
  const severityTotal = high + medium + low;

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
          <span>{t('security.list.scanFilter', { id: scanFilterId })}</span>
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
          style={{ width: 132 }}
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
          style={{ width: 148 }}
          placeholder={t('security.filter.disposition')}
          value={disposition}
          options={dispositionOptions.map((value) => ({
            value,
            label: t(`security.disposition.${value}`),
          }))}
          onChange={(value: SecurityDisposition | undefined) => {
            setDisposition(value);
            setPage(0);
          }}
        />
        <Input
          aria-label={t('security.filter.host')}
          allowClear
          style={{ width: 172 }}
          placeholder={t('security.filter.hostPlaceholder')}
          value={host}
          onChange={(event) => {
            setHost(event.target.value);
            setPage(0);
          }}
        />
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
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setScanOpen(true)}>
          {t('security.scan.launch')}
        </Button>
      }
    >
      <div className="security-console" data-testid="security-console">
        <section
          className="security-threat-board"
          aria-label={t('security.console.severityRail')}
          aria-busy={overviewLoading}
        >
          <div className="security-threat-head">
            <span className="security-kicker">
              <i className="security-live-dot" aria-hidden="true" />
              {t('security.console.eyebrow')} · {t('security.console.live')}
            </span>
            <span className="security-threat-total">
              {t('security.console.findingsCount', { count: overview?.totalFindings ?? 0 })}
            </span>
          </div>
          <div className="security-severity-rail" aria-hidden="true">
            {severityTotal === 0 ? (
              <i data-tone="empty" style={{ flexGrow: 1 }} />
            ) : (
              <>
                {high > 0 && <i data-tone="hot" style={{ flexGrow: high }} />}
                {medium > 0 && <i data-tone="warm" style={{ flexGrow: medium }} />}
                {low > 0 && <i data-tone="cool" style={{ flexGrow: low }} />}
              </>
            )}
          </div>
          <div className="security-metrics">
            {statistics.map((statistic) => (
              <div
                key={statistic.key}
                className="security-metric"
                data-tone={statistic.tone}
                data-testid={`security-stat-${statistic.key}`}
              >
                <span>{statistic.label}</span>
                <strong>{statistic.value}</strong>
              </div>
            ))}
          </div>
        </section>

        <Tabs
          className="security-console-tabs"
          activeKey={activeTab}
          onChange={handleTabChange}
          items={[
            { key: 'findings', label: t('security.tabs.findings'), children: findingsTab },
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
        hosts={hosts}
        onOpenChat={onOpenChat}
        onLaunched={handleLaunched}
      />
    </PageShell>
  );
}
