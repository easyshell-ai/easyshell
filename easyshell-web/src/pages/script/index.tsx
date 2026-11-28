import { useEffect, useState, useCallback } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import {
  Card, Table, Button, Modal, Dropdown, Tag, Space, message, Tabs, Tooltip, theme, Input, Select,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlusOutlined, EditOutlined, DeleteOutlined, FileTextOutlined, BookOutlined, EyeOutlined, MoreOutlined, PlayCircleOutlined, SearchOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { getScriptList, getScriptTemplates, getUserScripts, getScript, deleteScript } from '../../api/script';
import PageShell from '../../layouts/PageShell';
import type { Script } from '../../types';
import './script.css';

const scriptTypeColors: Record<string, string> = {
  bash: 'green',
  shell: 'blue',
};

const ScriptPage: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [userScripts, setUserScripts] = useState<Script[]>([]);
  const [templates, setTemplates] = useState<Script[]>([]);
  const [loading, setLoading] = useState(true);
  const [activeTab, setActiveTab] = useState('user');
  const [query, setQuery] = useState('');
  const [typeFilter, setTypeFilter] = useState('all');
  const [viewScript, setViewScript] = useState<Script | null>(null);
  const filterScripts = (items: Script[]) => items.filter(script => {
    if (typeFilter !== 'all' && script.scriptType !== typeFilter) return false;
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
    Promise.all([getUserScripts(), getScriptTemplates()])
      .then(([userRes, templateRes]) => {
        if (userRes.code === 200) setUserScripts(userRes.data || []);
        if (templateRes.code === 200) setTemplates(templateRes.data || []);
      })
      .catch(() => {
        getScriptList().then((res) => {
          if (res.code === 200) {
            const all = res.data || [];
            setUserScripts(all.filter((s) => !s.isTemplate));
            setTemplates(all.filter((s) => s.isTemplate));
          }
        }).catch(() => {
          // Both the dedicated lists and the combined fallback failed; the empty
          // state plus the stopped spinner is the truthful result.
        });
      })
      .finally(() => setLoading(false));
  }, []);

  useEffect(() => {
    fetchData();
  }, [fetchData]);

  const handleCreate = () => {
    navigate('/script/new');
  };

  const handleEdit = (record: Script) => {
    navigate(`/script/edit/${record.id}`);
  };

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

  const getColumns = (isTemplate: boolean): ColumnsType<Script> => [
    {
      title: t('script.name'), dataIndex: 'name', key: 'name', width: 220, ellipsis: true,
      render: (name: string, record) => (
        <Space size={6} style={{ maxWidth: '100%', overflow: 'hidden' }}>
          {record.isTemplate && <Tag color="gold" style={{ flexShrink: 0 }}><BookOutlined /> {t('script.template')}</Tag>}
          <span title={name} style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{name}</span>
        </Space>
      ),
    },
    {
      title: t('script.type'), dataIndex: 'scriptType', key: 'scriptType', width: 100,
      render: (type: string) => <Tag color={scriptTypeColors[type] || 'default'}>{type}</Tag>,
    },
    { title: t('script.description'), dataIndex: 'description', key: 'description', ellipsis: true },
    { title: t('script.version'), dataIndex: 'version', key: 'version', width: 80 },
    { title: t('script.creator'), dataIndex: 'createdBy', key: 'createdBy', width: 100 },
    {
      title: t('common.updateTime'), dataIndex: 'updatedAt', key: 'updatedAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    ...(!isTemplate ? [{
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
    }] : [{
      title: t('common.actions'), key: 'action', width: 118,
      render: (_: unknown, record: Script) => (
        <Space size={2} wrap={false} className="script-row-actions">
          <Button type="link" size="small" onClick={() => navigate(`/script/new?templateId=${record.id}`)}>{t('script.useTemplate')}</Button>
          <Tooltip title={t('common.view')}>
            <Button type="text" size="small" aria-label={t('common.view')} icon={<EyeOutlined />} onClick={() => openView(record)} />
          </Tooltip>
        </Space>
      ),
    }]),
  ];

  return (
    <PageShell
      title={<><FileTextOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('script.management')}</>}
      extra={activeTab === 'user'
        ? <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('script.create')}</Button>
        : undefined}
      filter={<div className="script-filter-bar">
        <Input allowClear prefix={<SearchOutlined />} value={query} onChange={event => setQuery(event.target.value)} placeholder={t('script.search')} aria-label={t('script.search')} style={{ width: 260 }} />
        <Select value={typeFilter} onChange={setTypeFilter} style={{ minWidth: 140, width: 'auto', maxWidth: '100%' }} popupMatchSelectWidth={false}
          options={[
            { value: 'all', label: t('host.filterAll') },
            { value: 'bash', label: 'bash' },
            { value: 'shell', label: 'shell' },
          ]} />
      </div>}
    >
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Tabs
          activeKey={activeTab}
          onChange={setActiveTab}
          items={[
            {
              key: 'user',
              label: <><FileTextOutlined /> {t('script.library')} ({userScripts.length})</>,
              children: (
                <div className="script-table-wrap">
                <Table<Script>
                  className="script-table ops-table"
                  columns={getColumns(false)}
                  dataSource={filterScripts(userScripts)}
                  rowKey="id"
                  loading={loading}
                  scroll={{ x: 960 }}
                  pagination={{ pageSize: 20 }}
                />
                </div>
              ),
            },
            {
              key: 'template',
              label: <><BookOutlined /> {t('script.templates')} ({templates.length})</>,
              children: (
                <div className="script-table-wrap">
                <Table<Script>
                  className="script-table ops-table"
                  columns={getColumns(true)}
                  dataSource={filterScripts(templates)}
                  rowKey="id"
                  loading={loading}
                  scroll={{ x: 960 }}
                  pagination={{ pageSize: 20 }}
                />
                </div>
              ),
            },
          ]}
        />
      </Card>

      <Modal
        title={viewScript?.name || t('script.template')}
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
