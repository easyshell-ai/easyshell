import { useEffect, useState, useCallback } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  Card, Table, Button, Modal, Dropdown, Tag, Space, message, Tooltip, theme, Input, Select, Tabs,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlusOutlined, EditOutlined, DeleteOutlined, FileTextOutlined, EyeOutlined, MoreOutlined, PlayCircleOutlined, SearchOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { getScriptList, getUserScripts, getScript, deleteScript } from '../../api/script';
import PageShell from '../../layouts/PageShell';
import MarketPanel from '../market/MarketPanel';
import type { Script } from '../../types';
import { normalizeScriptOS, scriptOSOptions } from '../../utils/scriptOS';
import ScriptOSTags from './ScriptOSTags';
import './script.css';

const scriptTypeColors: Record<string, string> = {
  bash: 'green',
  shell: 'blue',
};

const ScriptPage: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const activeTab = searchParams.get('tab') === 'market' ? 'market' : 'library';
  const [scripts, setScripts] = useState<Script[]>([]);
  const [loading, setLoading] = useState(true);
  const [query, setQuery] = useState('');
  const [typeFilter, setTypeFilter] = useState('all');
  const [osFilter, setOSFilter] = useState<string>();
  const [viewScript, setViewScript] = useState<Script | null>(null);

  const filteredScripts = scripts.filter(script => {
    if (typeFilter !== 'all' && script.scriptType !== typeFilter) return false;
    if (osFilter && !normalizeScriptOS(script.supportedOS).includes(osFilter)) return false;
    const term = query.trim().toLowerCase();
    if (!term) return true;
    return `${script.name} ${script.description || ''} ${script.content || ''}`.toLowerCase().includes(term);
  });

  const openView = (record: Script) => {
    setViewScript(record);
    getScript(record.id).then((response) => {
      if (response.code === 200 && response.data) setViewScript(response.data);
    }).catch(() => { /* keep the summary view when details cannot be loaded */ });
  };

  const fetchData = useCallback(() => {
    setLoading(true);
    getUserScripts()
      .then((response) => {
        if (response.code === 200) setScripts(response.data || []);
      })
      .catch(() => {
        getScriptList()
          .then((response) => {
            if (response.code === 200) setScripts((response.data || []).filter(script => !script.isTemplate));
          })
          .catch(() => {
            // The empty state is the truthful result when both list endpoints fail.
          });
      })
      .finally(() => setLoading(false));
  }, []);

  useEffect(() => {
    fetchData();
  }, [fetchData]);

  const changeTab = (key: string) => {
    const next = new URLSearchParams(searchParams);
    if (key === 'market') next.set('tab', 'market');
    else next.delete('tab');
    setSearchParams(next, { replace: true });
  };

  const handleCreate = () => navigate('/script/new');
  const handleEdit = (record: Script) => navigate(`/script/edit/${record.id}`);

  const handleDelete = (id: number) => {
    deleteScript(id).then((res) => {
      if (res.code === 200) {
        message.success(t('common.deleteSuccess'));
        fetchData();
      } else {
        message.error(res.message || t('common.deleteFailed'));
      }
    }).catch(() => message.error(t('common.deleteFailed')));
  };

  const columns: ColumnsType<Script> = [
    {
      title: t('script.name'), dataIndex: 'name', key: 'name', width: 260, ellipsis: true,
      render: (name: string) => <span title={name}>{name}</span>,
    },
    {
      title: t('script.type'), dataIndex: 'scriptType', key: 'scriptType', width: 100,
      render: (type: string) => <Tag color={scriptTypeColors[type] || 'default'}>{type}</Tag>,
    },
    {
      title: t('script.operatingSystems'), dataIndex: 'supportedOS', width: 190,
      render: (values: Script['supportedOS']) => <ScriptOSTags values={values} />,
    },
    { title: t('script.description'), dataIndex: 'description', key: 'description', ellipsis: true },
    { title: t('script.version'), dataIndex: 'version', key: 'version', width: 80 },
    {
      title: t('common.updateTime'), dataIndex: 'updatedAt', key: 'updatedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('common.actions'), key: 'action', width: 82,
      render: (_: unknown, record: Script) => (
        <Space size={2} wrap={false} className="script-row-actions">
          <Tooltip title={t('script.run')}>
            <Button type="text" size="small" aria-label={t('script.run')} icon={<PlayCircleOutlined />}
              onClick={() => navigate(`/task?compose=1&scriptId=${record.id}`)} />
          </Tooltip>
          <Dropdown
            trigger={['click']}
            menu={{
              items: [
                { key: 'view', label: t('common.view'), icon: <EyeOutlined />, onClick: () => openView(record) },
                { key: 'edit', label: t('common.edit'), icon: <EditOutlined />, onClick: () => handleEdit(record) },
                { type: 'divider' as const },
                {
                  key: 'delete', danger: true, label: t('common.delete'), icon: <DeleteOutlined />,
                  onClick: () => Modal.confirm({
                    title: t('script.confirmDelete'), okText: t('common.confirm'), cancelText: t('common.cancel'),
                    okButtonProps: { danger: true }, onOk: () => handleDelete(record.id),
                  }),
                },
              ],
            }}
          >
            <Button type="text" size="small" aria-label={t('workspace.moreActions')} icon={<MoreOutlined />} />
          </Dropdown>
        </Space>
      ),
    },
  ];

  return (
    <PageShell
      title={<><FileTextOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('script.management')}</>}
      extra={activeTab === 'library'
        ? <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('script.create')}</Button>
        : undefined}
    >
      <Tabs
        className="script-tabs"
        activeKey={activeTab}
        onChange={changeTab}
        items={[
          {
            key: 'library',
            label: t('script.tab_library'),
            children: (
              <>
                <div className="script-filter-bar">
                  <Input allowClear prefix={<SearchOutlined />} value={query} onChange={event => setQuery(event.target.value)} placeholder={t('script.search')} aria-label={t('script.search')} style={{ width: 260 }} />
                  <Select value={typeFilter} onChange={setTypeFilter} style={{ minWidth: 140, width: 'auto', maxWidth: '100%' }} popupMatchSelectWidth={false}
                    options={[
                      { value: 'all', label: t('script.filterAll') },
                      { value: 'bash', label: 'bash' },
                      { value: 'shell', label: 'shell' },
                    ]} />
                  <Select
                    allowClear
                    value={osFilter}
                    onChange={setOSFilter}
                    placeholder={t('script.allOperatingSystems')}
                    aria-label={t('script.operatingSystems')}
                    style={{ width: 190 }}
                    options={scriptOSOptions}
                    showSearch={{ optionFilterProp: 'label' }}
                  />
                </div>
                <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
                  <div className="script-table-wrap">
                    <Table<Script>
                      className="script-table ops-table"
                      columns={columns}
                      dataSource={filteredScripts}
                      rowKey="id"
                      loading={loading}
                      scroll={{ x: 960 }}
                      pagination={{ pageSize: 20 }}
                    />
                  </div>
                </Card>
              </>
            ),
          },
          {
            key: 'market',
            label: t('script.tab_market'),
            children: <MarketPanel />,
          },
        ]}
      />

      <Modal
        title={viewScript?.name || t('common.view')}
        open={!!viewScript}
        onCancel={() => setViewScript(null)}
        footer={<Button onClick={() => setViewScript(null)}>{t('common.close')}</Button>}
        width="min(700px, calc(100vw - 24px))"
      >
        {viewScript && (
          <>
            <p style={{ color: token.colorTextSecondary, marginBottom: 12 }}>{viewScript.description}</p>
            <div style={{ display: 'flex', gap: 8, marginBottom: 12 }}>
              <Tag color={scriptTypeColors[viewScript.scriptType] || 'default'}>{viewScript.scriptType}</Tag>
              <Tag>v{viewScript.version}</Tag>
              <ScriptOSTags values={viewScript.supportedOS} />
            </div>
            <pre style={{
              background: token.colorFillAlter,
              color: token.colorText,
              border: `1px solid ${token.colorBorderSecondary}`,
              borderRadius: 8,
              padding: 16,
              fontSize: 13,
              fontFamily: "'Cascadia Code', 'Fira Code', 'Consolas', monospace",
              maxHeight: 400,
              overflow: 'auto',
              whiteSpace: 'pre-wrap',
              wordBreak: 'break-all',
              margin: 0,
            }}>
              {viewScript.content}
            </pre>
          </>
        )}
      </Modal>
    </PageShell>
  );
};

export default ScriptPage;
