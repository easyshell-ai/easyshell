import { useState, useEffect, useCallback, useRef } from 'react';
import {
  Card,
  Button,
  Table,
  Tag,
  Typography,
  Spin,
  Tooltip,
  Space,
  Input,
  theme,
  Alert,
} from 'antd';
import {
  AuditOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { getInspectReports, getInspectReport } from '../../api/ai';
import type { AiInspectReport } from '../../types';
import { taskTypeMap, reportStatusMap } from '../../utils/status';
import { formatTime } from '../../utils/format';
import MarkdownContent from '../../components/MarkdownContent';
import DetailDrawer from '../../components/common/DetailDrawer';
import DetailActionLink from '../../components/common/DetailActionLink';

const { Title, Text } = Typography;
const diagnosticStates = new Set(['blocked', 'unknown', 'running', 'pending_confirmation']);

const AiReports: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [loading, setLoading] = useState(false);
  const [listError, setListError] = useState<'identity' | 'fetch' | null>(null);
  const requestRef = useRef(0);
  const [reports, setReports] = useState<AiInspectReport[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(10);
  const [drawerVisible, setDrawerVisible] = useState(false);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detail, setDetail] = useState<AiInspectReport | null>(null);
  const [detailId, setDetailId] = useState<number | null>(null);
  const [detailError, setDetailError] = useState(false);
  const [query, setQuery] = useState('');
  const detailRequestRef = useRef(0);
  const diagnostic = detail && diagnosticStates.has(detail.status) ? detail.aiAnalysis : null;
  const analysis = !diagnostic ? detail?.aiAnalysis?.trim() : undefined;

  useEffect(() => () => { ++detailRequestRef.current; }, []);

  const fetchReports = useCallback(() => {
    const requestId = ++requestRef.current;
    setLoading(true);
    setListError(null);
    getInspectReports(page, pageSize)
      .then((res) => {
        if (requestId !== requestRef.current) return;
        if (res.code === 200 && res.data) {
          setReports(res.data.content);
          setTotal(res.data.totalElements);
        } else setListError(res.code === 503 ? 'identity' : 'fetch');
      })
      .catch((error: unknown) => {
        if (requestId !== requestRef.current) return;
        const code = (error as { response?: { data?: { code?: number } } })?.response?.data?.code;
        setListError(code === 503 ? 'identity' : 'fetch');
      })
      .finally(() => { if (requestId === requestRef.current) setLoading(false); });
  }, [page, pageSize]);

  useEffect(() => {
    fetchReports();
    return () => { ++requestRef.current; };
  }, [fetchReports]);

  const handleViewDetail = async (id: number) => {
    const requestId = ++detailRequestRef.current;
    setDrawerVisible(true);
    setDetailId(id);
    setDetailLoading(true);
    setDetail(null);
    setDetailError(false);
    try {
      const res = await getInspectReport(id);
      if (requestId !== detailRequestRef.current) return;
      if (res.code === 200 && res.data) {
        setDetail(res.data);
      } else {
        setDetailError(true);
      }
    } catch {
      if (requestId === detailRequestRef.current) setDetailError(true);
    } finally {
      if (requestId === detailRequestRef.current) setDetailLoading(false);
    }
  };

  const handleCloseDetail = () => {
    ++detailRequestRef.current;
    setDrawerVisible(false);
    setDetail(null);
    setDetailId(null);
    setDetailError(false);
    setDetailLoading(false);
  };

  const columns = [
    {
      title: t('reports.col.taskName'),
      dataIndex: 'taskName',
      key: 'taskName',
      width: 220,
      ellipsis: true,
      render: (text: string, record: AiInspectReport) => (
        <Button type="link" title={text} onClick={() => handleViewDetail(record.id)}
          style={{ padding: 0, maxWidth: '100%' }}>
          <span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>{text}</span>
        </Button>
      ),
    },
    {
      title: t('reports.col.taskType'),
      dataIndex: 'taskType',
      key: 'taskType',
      width: 120,
      render: (type: string) => {
        const info = taskTypeMap[type] || { color: 'default', label: type };
        return <Tag color={info.color}>{t(info.label)}</Tag>;
      },
    },
    {
      title: t('reports.col.targetSummary'),
      dataIndex: 'targetSummary',
      key: 'targetSummary',
      width: 200,
      ellipsis: true,
      render: (text: string) => (
        <Tooltip title={text}>
          <span>{text || '-'}</span>
        </Tooltip>
      ),
    },
    {
      title: t('reports.col.status'),
      dataIndex: 'status',
      key: 'status',
      width: 100,
      render: (status: string) => {
        const info = reportStatusMap[status] || { color: 'default', label: status };
        return <Tag color={info.color}>{t(info.label)}</Tag>;
      },
    },
    {
      title: t('reports.col.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 170,
      render: (time: string) => (
        <span style={{ color: token.colorTextSecondary, fontSize: 13 }}>{formatTime(time)}</span>
      ),
    },
  ];

  const filteredReports = reports.filter(report => {
    const term = query.trim().toLowerCase();
    if (!term) return true;
    return `${report.taskName} ${report.targetSummary} ${report.taskType}`.toLowerCase().includes(term);
  });

  return (
    <div>
      <div style={{ marginBottom: embedded ? 12 : 16, display: 'flex', justifyContent: embedded ? 'flex-end' : 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
        {!embedded && <Title level={4} style={{ margin: 0, color: token.colorText }}>
          {t('reports.title')}
        </Title>}
        <Space wrap>
          <Input allowClear placeholder={t('reports.search')} value={query} onChange={event => setQuery(event.target.value)} style={{ width: 220, maxWidth: '100%' }} aria-label={t('reports.search')} />
          <Button icon={<ReloadOutlined />} onClick={fetchReports}>
            {t('common.refresh')}
          </Button>
        </Space>
      </div>

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        {listError ? <Alert type="error" showIcon message={listError === 'identity'
          ? t('resourceIdentity.unavailable')
          : t('resourceIdentity.fetchFailed')} /> : <Table
          className="ops-table"
          dataSource={filteredReports}
          columns={columns}
          rowKey="id"
          loading={loading}
          scroll={{ x: 810 }}
          locale={{ emptyText: t('reports.noReports') }}
          pagination={{
            current: page + 1,
            pageSize,
            total,
            showSizeChanger: true,
            showTotal: (count) => t('common.total', { count }),
            onChange: (p, ps) => {
              setPage(p - 1);
              setPageSize(ps);
            },
          }}
        />}
      </Card>

      <DetailDrawer
        title={t('reports.detailTitle')}
        open={drawerVisible}
        onClose={handleCloseDetail}
      >
        {detailLoading ? (
          <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 80 }}>
            <Spin size="large" />
          </div>
        ) : detailError ? (
          <Alert
            type="error"
            showIcon
            message={t('reports.detailUnavailable')}
            action={<Button onClick={() => { if (detailId !== null) void handleViewDetail(detailId); }}>
              {t('common.retry')}
            </Button>}
          />
        ) : detail ? (
          <>
            <div className="es-detail-panel">
              <h3 className="es-detail-heading">{detail.taskName}</h3>
              <div className="es-detail-meta">
                <Tag color={(taskTypeMap[detail.taskType] || { color: 'default' }).color}>
                  {t((taskTypeMap[detail.taskType] || { label: detail.taskType }).label)}
                </Tag>
                <Tag color={(reportStatusMap[detail.status] || { color: 'default' }).color}>
                  {t((reportStatusMap[detail.status] || { label: detail.status }).label)}
                </Tag>
              </div>
              <dl className="es-detail-facts">
                <div><dt>{t('reports.detail.target')}</dt><dd>{detail.targetSummary || '—'}</dd></div>
                <div><dt>{t('reports.detail.createdAt')}</dt><dd>{formatTime(detail.createdAt)}</dd></div>
              </dl>
              {detail.executionTaskId && <div className="es-detail-actions">
                <DetailActionLink icon={<PlayCircleOutlined />} to={`/task?taskId=${encodeURIComponent(detail.executionTaskId)}`}>
                  {t('aiOps.executionTask')}
                </DetailActionLink>
              </div>}
              {detail.status === 'pending_confirmation' && <>
                <Alert type="warning" showIcon title={t('reports.pendingConfirmation')} description={t('reports.pendingConfirmationHint')} />
                <div className="es-detail-actions"><DetailActionLink icon={<AuditOutlined />}
                  href={detail.pendingTaskId ? `/task?taskId=${encodeURIComponent(detail.pendingTaskId)}` : '/ai/approval'}>
                  {t('reports.reviewConfirmation')}
                </DetailActionLink></div>
              </>}
            </div>

            <section className="es-detail-section">
              <h4 className="es-detail-section-title">{t('reports.detail.scriptOutput')}</h4>
              {diagnostic && <>
                <Alert showIcon type="warning" title={operationError(t, { message: diagnostic }, 'aiOps.feedback.diagnostic')} />
                <details>
                  <summary>{t('aiOps.feedback.diagnostic')}</summary>
                  <pre className="es-detail-code">{maskChatSecrets(diagnostic)}</pre>
                </details>
              </>}
              <pre className="es-detail-code">{detail.scriptOutput || t('reports.detail.noOutput')}</pre>
            </section>

            {analysis && <section className="es-detail-section">
              <h4 className="es-detail-section-title">{t('reports.detail.aiAnalysis')}</h4>
              <div className="es-detail-panel"><MarkdownContent content={analysis} /></div>
            </section>}
            {detail.postprocessState && <details>
              <summary>{t('reports.postprocess')}</summary>
              <Text>{t(`reports.postprocessStates.${detail.postprocessState}`, { defaultValue: t('common.unknown') })}</Text>
              <br />
              <Text type="secondary">{t('reports.deliveryHint')}</Text>
            </details>}
          </>
        ) : null}
      </DetailDrawer>
    </div>
  );
};

export default AiReports;
