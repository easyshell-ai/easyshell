import { useState, useEffect, useCallback, useRef } from 'react';
import {
  Card,
  Table,
  Button,
  Space,
  Tag,
  Modal,
  Form,
  Input,
  Select,
  message,
  Typography,
  Descriptions,
  theme,
  Alert,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined,
  EditOutlined,
  SettingOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import {
  getSystemConfigList,
  saveSystemConfig,
  getSettingCatalog,
} from '../../api/system';
import type { SystemConfigVO, SettingDefinitionVO } from '../../types';
import { Link } from 'react-router-dom';
import { settingEditable } from './settingMetadata';

const { Title, Text } = Typography;

const groupColorMap: Record<string, string> = {
  agent: 'blue',
  task: 'green',
  system: 'purple',
};

const SystemConfig: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const [configs, setConfigs] = useState<SystemConfigVO[]>([]);
  const [allConfigValues, setAllConfigValues] = useState<Record<string, string>>({});
  const [loading, setLoading] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingConfig, setEditingConfig] = useState<SystemConfigVO | null>(null);
  const [filterGroup, setFilterGroup] = useState<string | undefined>(undefined);
  const [form] = Form.useForm();
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const [fetchError, setFetchError] = useState(false);
  const requestGeneration = useRef(0);
  const pending = useRef(false);
  const [saving, setSaving] = useState(false);
  const selectedKey = Form.useWatch('configKey', form);
  const selectedDefinition = catalog.find(item => item.key === selectedKey);
  const writable = (key: string) => {
    const definition = catalog.find(item => item.key === key);
    const modelKey = definition?.applicability?.modelKey;
    return Boolean(definition && !definition.secret && (!modelKey || Object.hasOwn(allConfigValues, modelKey)) && settingEditable(catalog, key, 'GENERIC', modelKey ? allConfigValues[modelKey] : ''));
  };

  const fetchConfigs = useCallback(() => {
    const generation = ++requestGeneration.current;
    setLoading(true);
    setFetchError(false);
    Promise.all([getSystemConfigList(), getSettingCatalog()])
      .then(([res, metadata]) => {
        if (generation !== requestGeneration.current) return;
        if (res.code !== 200 || !Array.isArray(res.data) || metadata.code !== 200 || !Array.isArray(metadata.data)) throw new Error('catalog');
        setConfigs(res.data.filter(item => !filterGroup || item.configGroup === filterGroup)); setAllConfigValues(Object.fromEntries(res.data.map(item => [item.configKey, item.configValue]))); setCatalog(metadata.data);
      })
      .catch(() => { if (generation === requestGeneration.current) { setFetchError(true); setCatalog([]); } })
      .finally(() => { if (generation === requestGeneration.current) setLoading(false); });
  }, [filterGroup]);

  useEffect(() => {
    fetchConfigs();
    return () => { ++requestGeneration.current; };
  }, [fetchConfigs]);

  const handleSave = async (values: {
    configKey: string;
    configValue: string;
    description?: string;
    configGroup?: string;
  }) => {
    if (pending.current || !writable(values.configKey)) return;
    const definition = catalog.find(item => item.key === values.configKey)!;
    const numeric = Number(values.configValue);
    if ((definition.type === 'integer' && !Number.isInteger(numeric)) || (['number', 'integer'].includes(definition.type) && (!Number.isFinite(numeric) || definition.minimum != null && numeric < definition.minimum || definition.maximum != null && numeric > definition.maximum)) || (definition.allowedValues?.length > 0 && !definition.allowedValues.includes(values.configValue)) || (definition.type === 'boolean' && !['true', 'false'].includes(values.configValue))) {
      message.error(t('config.constraintFailed')); return;
    }
    pending.current = true; setSaving(true);
    try {
      const res = await saveSystemConfig(values);
      if (res.code === 200) {
        message.success(editingConfig ? t('config.saveSuccess') : t('config.saveSuccess'));
        setModalOpen(false);
        setEditingConfig(null);
        form.resetFields();
        fetchConfigs();
      } else {
        message.error(res.message || t('config.saveError'));
      }
    } catch {
      message.error(t('config.saveError'));
    } finally {
      pending.current = false; setSaving(false);
    }
  };

  const openCreate = () => {
    setEditingConfig(null);
    form.resetFields();
    setModalOpen(true);
  };

  const openEdit = (config: SystemConfigVO) => {
    if (pending.current || !writable(config.configKey)) return;
    setEditingConfig(config);
    form.setFieldsValue({
      configKey: config.configKey,
      configValue: config.configValue,
      description: config.description,
      configGroup: config.configGroup,
    });
    setModalOpen(true);
  };

  const agentConfigs = configs.filter((c) => c.configGroup === 'agent');

  const columns: ColumnsType<SystemConfigVO> = [
    { title: t('config.supportAndTiming'), key: 'metadata', width: 220, render: (_, record) => {
      const definition = catalog.find(item => item.key === record.configKey);
      return <Space orientation="vertical" size={2}><Tag>{definition?.supportStatus || t('common.unknown')}</Tag><Text type="secondary">{definition?.applicationTiming || '—'}</Text>{definition?.secret && <Link to={record.configKey.startsWith('ai.channel.') ? '/system/bot' : '/system/ai'}>{t('config.dedicatedSettings')}</Link>}</Space>;
    } },
    {
      title: t('config.col.group'),
      dataIndex: 'configGroup',
      key: 'configGroup',
      width: 120,
      render: (group: string) => (
        <Tag color={groupColorMap[group] || 'default'}>
          {t(`config.group.${group}`, { defaultValue: group })}
        </Tag>
      ),
    },
    {
      title: t('config.col.key'),
      dataIndex: 'configKey',
      key: 'configKey',
      render: (text: string) => (
        <Text code style={{ color: token.colorText, fontSize: isMobile ? 12 : 14 }}>
          {text}
        </Text>
      ),
    },
    {
      title: t('config.col.value'),
      dataIndex: 'configValue',
      key: 'configValue',
      render: (text: string) => (
        <Text strong style={{ color: token.colorPrimary }}>
          {text}
        </Text>
      ),
    },
    {
      title: t('config.col.description'),
      dataIndex: 'description',
      key: 'description',
      ellipsis: true,
      responsive: ['md'],
      render: (text: string) => t(text, { defaultValue: text }),
    },
    {
      title: t('config.col.updatedAt'),
      dataIndex: 'updatedAt',
      key: 'updatedAt',
      width: 160,
      responsive: ['lg'],
      render: (v: string) => (v ? dayjs(v).format('YYYY-MM-DD HH:mm') : '-'),
    },
    {
      title: t('config.col.actions'),
      key: 'actions',
      width: isMobile ? 100 : 150,
      fixed: isMobile ? 'right' : undefined,
      render: (_, record) => (
        <Space size="small">
          <Button
            type="link"
            size="small"
            icon={<EditOutlined />}
            disabled={!writable(record.configKey)}
            title={!writable(record.configKey) ? t('config.metadataReadOnly') : undefined}
            onClick={() => openEdit(record)}
          >
            {!isMobile && t('common.edit')}
          </Button>
        </Space>
      ),
    },
  ];

  return (
    <div>
      {fetchError && <Alert type="error" title={t('config.catalogFailed')} action={<Button onClick={fetchConfigs}>{t('common.retry')}</Button>} />}
      <div style={{ 
        marginBottom: 16, 
        display: 'flex', 
        justifyContent: 'space-between', 
        alignItems: 'center',
        flexWrap: isMobile ? 'wrap' : 'nowrap',
        gap: 8,
      }}>
        <Title level={isMobile ? 5 : 4} style={{ margin: 0, color: token.colorText }}>
          {t('config.title')}
        </Title>
        <Space wrap={isMobile} size={isMobile ? 'small' : 'middle'}>
          <Select
            allowClear
            placeholder={t('config.filterPlaceholder')}
            style={{ width: isMobile ? 120 : 150 }}
            size={isMobile ? 'small' : 'middle'}
            value={filterGroup}
            onChange={(v) => setFilterGroup(v)}
          >
            <Select.Option value="agent">{t('config.group.agent')}</Select.Option>
            <Select.Option value="task">{t('config.group.task')}</Select.Option>
            <Select.Option value="system">{t('config.group.system')}</Select.Option>
          </Select>
          <Button
            type="primary"
            size={isMobile ? 'small' : 'middle'}
            icon={<PlusOutlined />}
            onClick={openCreate}
            disabled={!catalog.some(item => writable(item.key))}
          >
            {t('config.createConfig')}
          </Button>
        </Space>
      </div>

      {agentConfigs.length > 0 && !filterGroup && (
        <Card
          size="small"
          title={
            <Space>
              <SettingOutlined style={{ color: token.colorPrimary }} />
              <span style={{ color: token.colorText }}>{t('config.agentConfig')}</span>
            </Space>
          }
          style={{ marginBottom: 16 }}
        >
          <Descriptions column={{ xs: 1, sm: 2, md: 4 }} size="small">
            {agentConfigs.map((c) => (
              <Descriptions.Item
                key={c.id}
                label={
                  <span style={{ color: token.colorTextSecondary }}>
                    {t(c.description || c.configKey, { defaultValue: c.description || c.configKey })}
                  </span>
                }
              >
                <Text strong style={{ color: token.colorPrimary }}>
                    {c.configValue} · {catalog.find(item => item.key === c.configKey)?.supportStatus || t('common.unknown')}
                </Text>
              </Descriptions.Item>
            ))}
          </Descriptions>
        </Card>
      )}

      <Card styles={{ body: { padding: 0 } }}>
        <Table<SystemConfigVO>
          columns={columns}
          dataSource={configs}
          rowKey="id"
          loading={loading}
          pagination={false}
          scroll={{ x: isMobile ? 500 : undefined }}
          size={isMobile ? 'small' : 'middle'}
        />
      </Card>

      <Modal
        title={editingConfig ? t('config.editConfig') : t('config.createConfig')}
        open={modalOpen}
        onCancel={() => {
          if (pending.current) return;
          setModalOpen(false);
          setEditingConfig(null);
        }}
        footer={null}
        closable={!saving} keyboard={!saving} mask={{ closable: !saving }}
        destroyOnClose
      >
        <Form form={form} disabled={saving} layout="vertical" onFinish={handleSave}>
          <Form.Item
            name="configKey"
            label={t('config.field.key')}
            rules={[{ required: true, message: t('config.field.keyRequired') }]}
          >
            <Select disabled={!!editingConfig} showSearch options={catalog.filter(item => writable(item.key)).map(item => ({ value: item.key, label: item.key }))} />
          </Form.Item>
          <Form.Item
            name="configValue"
            label={t('config.field.value')}
            rules={[{ required: true, message: t('config.field.valueRequired') }]}
          >
            <Input placeholder={t('config.field.valuePlaceholder')} />
          </Form.Item>
          {selectedDefinition && <Typography.Paragraph type="secondary">{selectedDefinition.consumer} · {selectedDefinition.applicationTiming}{selectedDefinition.minimum != null ? ` · min ${selectedDefinition.minimum}` : ''}{selectedDefinition.maximum != null ? ` · max ${selectedDefinition.maximum}` : ''}{selectedDefinition.allowedValues?.length ? ` · ${selectedDefinition.allowedValues.join(', ')}` : ''}</Typography.Paragraph>}
          <Form.Item name="description" label={t('config.field.description')}>
            <Input placeholder={t('config.field.descriptionPlaceholder')} />
          </Form.Item>
          <Form.Item name="configGroup" label={t('config.field.group')}>
            <Select placeholder={t('config.field.groupPlaceholder')} allowClear>
              <Select.Option value="agent">{t('config.group.agent')}</Select.Option>
              <Select.Option value="task">{t('config.group.task')}</Select.Option>
              <Select.Option value="system">{t('config.group.system')}</Select.Option>
            </Select>
          </Form.Item>
          <Form.Item>
            <Space style={{ width: '100%', justifyContent: 'flex-end' }}>
              <Button disabled={saving} onClick={() => setModalOpen(false)}>{t('common.cancel')}</Button>
              <Button
                type="primary"
                htmlType="submit"
                loading={saving}
              >
                {t('common.save')}
              </Button>
            </Space>
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default SystemConfig;
