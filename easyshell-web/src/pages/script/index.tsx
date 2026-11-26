import { useEffect, useState, useCallback } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import {
  Card, Table, Button, Modal, Dropdown, Tag, Space, message, Tabs, Tooltip, Typography, theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { PlusOutlined, EditOutlined, DeleteOutlined, FileTextOutlined, BookOutlined, EyeOutlined, MoreOutlined, PlayCircleOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { getScriptList, getScriptTemplates, getUserScripts, getScript, deleteScript } from '../../api/script';
import type { Script } from '../../types';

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
  const [viewScript, setViewScript] = useState<Script | null>(null);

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
      title: t('script.name'), dataIndex: 'name', key: 'name', width: 200,
      render: (name: string, record) => (
        <Space>
          {record.isTemplate && <Tag color="gold"><BookOutlined /> {t('script.template')}</Tag>}
          {name}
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
    <>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Typography.Title level={4} style={{ margin: 0, color: token.colorText }}>
          <FileTextOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('script.management')}
        </Typography.Title>
        {activeTab === 'user' && (
          <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('script.create')}</Button>
        )}
      </div>

      <Card styles={{ body: { padding: 0 } }}>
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
                  className="script-table"
                  columns={getColumns(false)}
                  dataSource={userScripts}
                  rowKey="id"
                  loading={loading}
                  tableLayout="fixed"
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
                  className="script-table"
                  columns={getColumns(true)}
                  dataSource={templates}
                  rowKey="id"
                  loading={loading}
                  tableLayout="fixed"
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
        width={700}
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
    </>
  );
};

export default ScriptPage;
