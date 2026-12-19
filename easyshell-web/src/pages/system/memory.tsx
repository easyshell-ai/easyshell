import { useEffect, useRef } from 'react';
import { useSessionEpoch } from '../../hooks/useSessionOwner';
import { useHighlightedSetting } from './useHighlightedSetting';
import { useSettingsPage } from './useSettingsPage';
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
  const { data, total, page, pageSize, loading, changePage, refresh, current, column, toolbar } =
    useSettingsPage(getMemoryList, 10, 'memory.fetchError', [
      { key: 'summary', label: t('memory.col.summary') }, { key: 'hostsInvolved', label: t('memory.col.hosts') },
      { key: 'outcome', label: t('memory.col.outcome'), options: Object.keys(outcomeColorMap).map(value => ({ value, label: t(`memory.outcome.${value}`) })) },
      { key: 'createdAt', label: t('memory.col.createdAt'), date: true },
    ]);
  const [paramsOpen, setParamsOpen] = useHighlightedSetting(
    highlightKey?.startsWith('ai.memory.') ? highlightKey : undefined, true, false);
  const summaryTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  useEffect(() => () => clearTimeout(summaryTimer.current), []);

  const handleDelete = async (id: number) => {
    try {
      const res = await deleteMemory(id);
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('memory.deleteSuccess'));
        refresh();
      } else {
        message.error(res.message || t('memory.deleteError'));
      }
    } catch {
      if (current()) message.error(t('memory.deleteError'));
    }
  };

  const handleClearAll = async () => {
    try {
      const res = await clearAllMemory();
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('memory.clearSuccess'));
        refresh(true);
      } else {
        message.error(res.message || t('memory.deleteError'));
      }
    } catch {
      if (current()) message.error(t('memory.deleteError'));
    }
  };

  const handleTriggerSummarization = async () => {
    try {
      const res = await triggerSummarization();
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('memory.triggerSuccess'));
        clearTimeout(summaryTimer.current);
        summaryTimer.current = setTimeout(() => { if (current()) refresh(); }, 5000);
      } else {
        message.error(res.message || t('memory.triggerError'));
      }
    } catch {
      if (current()) message.error(t('memory.triggerError'));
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

      {toolbar}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiSessionSummary>
          className="ops-table"
          size="small"
          tableLayout="fixed"
          columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))}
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
            onChange: changePage,
          }}
        />
      </Card>
    </div>
  );
};

export default function MemorySettings(props: { highlightKey?: string }) {
  return <MemoryManagement key={useSessionEpoch()} {...props} />;
}
