import { useState, useEffect, useCallback, useRef } from 'react';
import {
  Card,
  Button,
  Table,
  Tag,
  Drawer,
  Typography,
  Spin,
  Tooltip,
  Space,
  Input,
  theme,
  Alert,
} from 'antd';
import {
  EyeOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getInspectReports, getInspectReport } from '../../api/ai';
import type { AiInspectReport } from '../../types';
import { taskTypeMap, reportStatusMap } from '../../utils/status';
import { formatTime } from '../../utils/format';
import MarkdownContent from '../../components/MarkdownContent';

const { Title, Text } = Typography;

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
      render: (text: string) => <span title={text} style={{ fontWeight: 500 }}>{text}</span>,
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
      title: t('reports.postprocess'),
      dataIndex: 'postprocessState',
      key: 'postprocessState',
      render: (state: string | null) => state ? t(`reports.postprocessStates.${state}`, { defaultValue: t('common.unknown') }) : '-',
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
    {
      title: t('reports.col.actions'),
      key: 'action',
      width: 152,
      fixed: 'right' as const,
      render: (_: unknown, record: AiInspectReport) => (
        <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => handleViewDetail(record.id)}>
          {t('reports.detail.viewDetail')}
        </Button>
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
          scroll={{ x: 1100 }}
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

      <Drawer
        title={t('reports.detailTitle')}
        open={drawerVisible}
        onClose={handleCloseDetail}
        width="min(700px, calc(100vw - 24px))"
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
          <div>
            {detail.status === 'pending_confirmation' && <Alert type="warning" showIcon style={{ marginBottom: 16 }} message={t('reports.pendingConfirmation')} description={t('reports.pendingConfirmationHint')} action={<Button href={detail.pendingTaskId ? `/task?taskId=${encodeURIComponent(detail.pendingTaskId)}` : '/ai/approval'}>{t('reports.reviewConfirmation')}</Button>} />}
            <div style={{ marginBottom: 20 }}>
              <Space size={12} style={{ marginBottom: 12 }}>
                <Text strong style={{ fontSize: 16 }}>{detail.taskName}</Text>
                <Tag color={(taskTypeMap[detail.taskType] || { color: 'default' }).color}>
                  {t((taskTypeMap[detail.taskType] || { label: detail.taskType }).label)}
                </Tag>
                <Tag color={(reportStatusMap[detail.status] || { color: 'default' }).color}>
                  {t((reportStatusMap[detail.status] || { label: detail.status }).label)}
                </Tag>
              </Space>
              <div style={{ color: token.colorTextSecondary, fontSize: 13 }}>
                <div>{t('reports.detail.target')}: {detail.targetSummary || '-'}</div>
                <div>{t('reports.detail.createdAt')}: {formatTime(detail.createdAt)}</div>
                <div>{t('reports.postprocess')}: {detail.postprocessState ? t(`reports.postprocessStates.${detail.postprocessState}`, { defaultValue: t('common.unknown') }) : '-'}</div>
                <div>{t('reports.deliveryHint')}</div>
              </div>
            </div>

            <div style={{ marginBottom: 20 }}>
              <Title level={5} style={{ color: token.colorText, marginBottom: 8 }}>
                {t('reports.detail.scriptOutput')}
              </Title>
              <pre
                style={{
                  background: token.colorFillTertiary,
                  border: `1px solid ${token.colorBorderSecondary}`,
                  borderRadius: 8,
                  padding: 16,
                  maxHeight: 400,
                  overflow: 'auto',
                  fontSize: 12,
                  fontFamily: 'monospace',
                  whiteSpace: 'pre-wrap',
                  wordBreak: 'break-all',
                  color: token.colorText,
                  margin: 0,
                }}
              >
                {detail.scriptOutput || t('reports.detail.noOutput')}
              </pre>
            </div>

            <div>
              <Title level={5} style={{ color: token.colorText, marginBottom: 8 }}>
                {t('reports.detail.aiAnalysis')}
              </Title>
              {detail.aiAnalysis ? (
                <div
                  style={{
                    background: token.colorBgContainer,
                    border: `1px solid ${token.colorBorderSecondary}`,
                    borderRadius: 8,
                    padding: 16,
                    lineHeight: 1.8,
                    color: token.colorText,
                  }}
                >
                  <MarkdownContent content={detail.aiAnalysis} />
                </div>
              ) : (
                <Text type="secondary">{t('reports.detail.noAnalysis')}</Text>
              )}
            </div>
          </div>
        ) : null}
      </Drawer>
    </div>
  );
};

export default AiReports;
