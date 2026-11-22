import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Card,
  Col,
  Input,
  Row,
  Select,
  Space,
  Statistic,
  Tabs,
  theme,
} from 'antd';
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

type SecurityTab = 'findings' | 'scans' | 'schedules';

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
   * Lane B will define the chat request fields; this page never POSTs chat itself.
   */
  onAddToChat?: (findingId: number, title: string) => void;
  /** Optional navigation override after a scan is admitted. */
  onOpenChat?: (scan: SecurityScan) => void;
  /** Optional preloaded hosts/sessions for embedding or tests. */
  hosts?: Agent[];
  sessions?: AiChatSession[];
  defaultAiSessionId?: string | null;
}

export default function SecurityPage({
  onAddToChat,
  onOpenChat,
  hosts,
  sessions,
  defaultAiSessionId,
}: SecurityPageProps) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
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

  const statistics = [
    {
      key: 'total',
      label: t('security.overview.total'),
      value: overview?.totalFindings ?? 0,
      color: token.colorText,
    },
    {
      key: 'unresolved',
      label: t('security.overview.unresolved'),
      value: overview?.unresolvedFindings ?? 0,
      color: token.colorWarning,
    },
    {
      key: 'high',
      label: t('security.overview.high'),
      value: overview?.bySeverity?.HIGH ?? 0,
      color: token.colorError,
    },
    {
      key: 'medium',
      label: t('security.overview.medium'),
      value: overview?.bySeverity?.MEDIUM ?? 0,
      color: token.colorWarning,
    },
    {
      key: 'low',
      label: t('security.overview.low'),
      value: overview?.bySeverity?.LOW ?? 0,
      color: token.colorInfo,
    },
    {
      key: 'activeScans',
      label: t('security.overview.activeScans'),
      value: overview?.activeScans ?? 0,
      color: token.colorPrimary,
    },
  ];

  const findingsTab = (
    <Space orientation="vertical" size="large" style={{ width: '100%' }}>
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

      <Row gutter={[12, 12]}>
        {statistics.map((statistic) => (
          <Col xs={12} sm={8} lg={4} key={statistic.key}>
            <Card size="small" loading={overviewLoading && !overview}>
              <div data-testid={`security-stat-${statistic.key}`}>
                <Statistic
                  title={statistic.label}
                  value={statistic.value}
                  styles={{ content: { color: statistic.color } }}
                />
              </div>
            </Card>
          </Col>
        ))}
      </Row>

      {scanFilterId != null && (
        <Alert
          type="info"
          showIcon
          title={t('security.list.scanFilter', { id: scanFilterId })}
          action={
            <Button
              size="small"
              onClick={() => {
                setScanFilterId(null);
                setPage(0);
              }}
            >
              {t('security.list.clearScanFilter')}
            </Button>
          }
        />
      )}

      <Card size="small" styles={{ body: { padding: 12 } }}>
        <Space wrap>
          <Select
            aria-label={t('security.filter.severity')}
            allowClear
            style={{ width: 140 }}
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
            style={{ width: 160 }}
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
            style={{ width: 190 }}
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
            style={{ width: 240 }}
            prefix={<SearchOutlined />}
            placeholder={t('security.filter.keywordPlaceholder')}
            value={keyword}
            onChange={(event) => {
              setKeyword(event.target.value);
              setPage(0);
            }}
          />
          <Button onClick={resetFilters}>{t('security.filter.reset')}</Button>
        </Space>
      </Card>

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

      <Card styles={{ body: { padding: 0 } }}>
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
      </Card>
    </Space>
  );

  return (
    <PageShell
      title={t('security.title')}
      icon={<SafetyCertificateOutlined />}
      description={t('security.description')}
      extra={
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setScanOpen(true)}>
          {t('security.scan.launch')}
        </Button>
      }
    >
      <Tabs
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
        sessions={sessions}
        defaultAiSessionId={defaultAiSessionId}
        onOpenChat={onOpenChat}
        onLaunched={handleLaunched}
      />
    </PageShell>
  );
}
