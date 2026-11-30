import { useState, useEffect, useCallback } from 'react';
import {
  Card,
  Table,
  Button,
  Space,
  Tag,
  Collapse,
  message,
  Popconfirm,
  Typography,
  Tooltip,
  theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import SystemConfig from './config';
import { DeleteOutlined, ClearOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatTime } from '../../utils/format';
import { getMemoryList, deleteMemory, clearAllMemory, triggerSummarization } from '../../api/memory';
import type { AiSessionSummary } from '../../types';

const { Title } = Typography;

const outcomeColorMap: Record<string, string> = {
  SUCCESS: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
};

const MemoryManagement: React.FC<{ highlightKey?: string }> = ({ highlightKey }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [data, setData] = useState<AiSessionSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(10);
  const [paramsOpen, setParamsOpen] = useState(() => !!highlightKey?.startsWith('ai.memory.'));

  useEffect(() => {
    if (highlightKey?.startsWith('ai.memory.')) setParamsOpen(true);
  }, [highlightKey]);

  const fetchData = useCallback(() => {
    setLoading(true);
    getMemoryList(page, pageSize)
      .then((res) => {
        if (res.code === 200 && res.data) {
          setData(res.data.content || []);
          setTotal(res.data.totalElements || 0);
        }
      })
      .catch(() => message.error(t('memory.fetchError')))
      .finally(() => setLoading(false));
  }, [page, pageSize, t]);

  useEffect(() => {
    fetchData();
  }, [fetchData]);
  

  const handleDelete = async (id: number) => {
    try {
      const res = await deleteMemory(id);
      if (res.code === 200) {
        message.success(t('memory.deleteSuccess'));
        fetchData();
      } else {
        message.error(res.message || t('memory.deleteError'));
      }
    } catch {
      message.error(t('memory.deleteError'));
    }
  };

  const handleClearAll = async () => {
    try {
      const res = await clearAllMemory();
      if (res.code === 200) {
        message.success(t('memory.clearSuccess'));
        setPage(0);
        if (page === 0) fetchData();
      } else {
        message.error(res.message || t('memory.deleteError'));
      }
    } catch {
      message.error(t('memory.deleteError'));
    }
  };

  const handleTriggerSummarization = async () => {
    try {
      const res = await triggerSummarization();
      if (res.code === 200) {
        message.success(t('memory.triggerSuccess'));
        setTimeout(() => fetchData(), 5000);
      } else {
        message.error(res.message || t('memory.triggerError'));
      }
    } catch {
      message.error(t('memory.triggerError'));
    }
  };

  const columns: ColumnsType<AiSessionSummary> = [
    {
      title: t('memory.col.summary'),
      dataIndex: 'summary',
      key: 'summary',
      ellipsis: true,
      render: (text: string) => text || '-',
    },
    {
      title: t('memory.col.outcome'),
      dataIndex: 'outcome',
      key: 'outcome',
      width: 90,
      render: (outcome: string) => outcome ? (
        <Tag color={outcomeColorMap[outcome] || 'default'}>
          {t(`memory.outcome.${outcome}`, outcome)}
        </Tag>
      ) : '-',
    },
    {
      title: t('memory.col.hosts'),
      dataIndex: 'hostsInvolved',
      key: 'hostsInvolved',
      width: 130,
      ellipsis: true,
      render: (text: string) => text || '-',
    },
    {
      title: t('memory.col.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 150,
      render: (text: string) => text ? formatTime(text) : '-',
    },
    {
      title: t('memory.col.actions'),
      key: 'actions',
      width: 56,
      render: (_: unknown, record: AiSessionSummary) => (
        <Popconfirm
          title={t('memory.confirmDelete')}
          onConfirm={() => handleDelete(record.id)}
          okText={t('common.confirm')}
          cancelText={t('common.cancel')}
        >
          <Tooltip title={t('common.delete')}>
            <Button type="link" size="small" danger icon={<DeleteOutlined />} />
          </Tooltip>
        </Popconfirm>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText }}>
          {t('memory.title')}
        </Title>
        <Space>
          <Button type="primary" icon={<ThunderboltOutlined />} onClick={handleTriggerSummarization}>
            {t('memory.triggerSummarization')}
          </Button>
          <Popconfirm
            title={t('memory.clearAllConfirm')}
            onConfirm={handleClearAll}
            okText={t('common.confirm')}
            cancelText={t('common.cancel')}
          >
            <Button danger icon={<ClearOutlined />}>
              {t('memory.clearAll')}
            </Button>
          </Popconfirm>
        </Space>
      </div>


      <Collapse
        size="small"
        className="settings-config-collapse"
        style={{ marginBottom: 16 }}
        activeKey={paramsOpen ? ['memory-params'] : []}
        onChange={keys => setParamsOpen(Array.isArray(keys) ? keys.includes('memory-params') : keys === 'memory-params')}
        items={[{
          key: 'memory-params',
          label: t('memory.parameters'),
          children: <SystemConfig compact highlightKey={highlightKey}
            keys={['ai.memory.enabled', 'ai.memory.retrieval-top-k', 'ai.memory.similarity-threshold', 'ai.memory.token-budget-ratio', 'ai.memory.vector-store-path']} />,
        }]}
      />

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiSessionSummary>
          className="ops-table"
          size="small"
          tableLayout="fixed"
          columns={columns}
          dataSource={data}
          rowKey="id"
          loading={loading}
          scroll={{ x: 620, y: 320 }}
          expandable={{
            expandedRowRender: record => <Space direction="vertical" size={4} style={{ width: '100%' }}>
              <Typography.Text type="secondary">
                {t('memory.col.id')}: {record.id} · {t('memory.col.sessionId')}: <code>{record.sessionId}</code>
              </Typography.Text>
              <Typography.Paragraph style={{ margin: 0, whiteSpace: 'pre-wrap' }}>
                {record.summary || '-'}
              </Typography.Paragraph>
              {record.tags && <Space size={2} wrap>
                {record.tags.split(',').filter(Boolean).map(tag => (
                  <Tag key={tag} style={{ fontSize: 12, margin: 0 }}>{tag.trim()}</Tag>
                ))}
              </Space>}
            </Space>,
          }}
          pagination={{
            current: page + 1,
            pageSize,
            total,
            showSizeChanger: true,
            pageSizeOptions: [10, 20, 50],
            position: ['bottomRight'],
            showTotal: (total) => t('memory.total', { count: total }),
            onChange: (p, s) => {
              setPage(p - 1);
              setPageSize(s);
            },
          }}
        />
      </Card>
    </div>
  );
};

export default MemoryManagement;
