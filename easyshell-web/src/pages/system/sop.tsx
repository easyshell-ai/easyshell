import { useState, useEffect, useRef } from 'react';
import { useSessionEpoch } from '../../hooks/useSessionOwner';
import { useHighlightedSetting } from './useHighlightedSetting';
import { useSettingsPage } from './useSettingsPage';
import {
  Card,
  Alert,
  Table,
  Button,
  Space,
  Tag,
  Collapse,
  Form,
  Input,
  Switch,
  message,
  Popconfirm,
  Typography,
  Tooltip,
  theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  EditOutlined,
  DeleteOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { formatTime } from '../../utils/format';
import { getAiReadiness } from '../../api/ai';
import { getSopList, updateSop, deleteSop, triggerSopExtraction } from '../../api/sop';
import type { AiSopTemplate, AiSopTemplateRequest } from '../../types';
import FormModal from '../../components/form/FormModal';
import SystemConfig from './config';
import { requestSettings } from '../../utils/settingsNavigation';

const { Title } = Typography;
const { TextArea } = Input;

const readProcedures = (page: number, size: number, grid?: Record<string, string>) =>
  grid ? getSopList(page, size, undefined, undefined, grid) : getSopList(page, size);

const SopManagement: React.FC<{ highlightKey?: string }> = ({ highlightKey }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [embeddingConfigured, setEmbeddingConfigured] = useState(true);
  const [sopReady, setSopReady] = useState(true);
  const [readinessMissing, setReadinessMissing] = useState<string[]>([]);
  const { data, total, page, pageSize, loading, changePage, refresh, current, column, toolbar } =
    useSettingsPage(readProcedures, 20, 'sop.fetchError', [
      { key: 'id', label: t('sop.col.id') }, { key: 'title', label: t('sop.col.title') },
      { key: 'category', label: t('sop.col.category') }, { key: 'confidence', label: t('sop.col.confidence') },
      { key: 'enabled', label: t('sop.col.enabled'), options: [{ value: '1', label: t('common.enabled') }, { value: '0', label: t('common.disabled') }] },
      { key: 'totalCount', label: t('sop.col.usageCount') }, { key: 'createdAt', label: t('sop.col.createdAt'), date: true },
    ]);
  const [editingSop, setEditingSop] = useState<AiSopTemplate | null>(null);
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const submitting = useRef(false);
  const [paramsOpen, setParamsOpen] = useHighlightedSetting(
    highlightKey?.startsWith('ai.sop.') ? highlightKey : undefined, true, false);
  const closeEdit = () => {
    setDirty(false);
    setEditingSop(null);
  };

  useEffect(() => {
    let active = true;
    getAiReadiness().then((res) => {
      if (!active || !current()) return;
      if (res.code === 200 && res.data) {
        setSopReady(res.data.sopReady);
        setEmbeddingConfigured(res.data.embeddingReady);
        setReadinessMissing(res.data.missing || []);
      } else setSopReady(false);
    }).catch(() => {
      // Keep the page usable if readiness is temporarily unavailable; do not claim ready.
      if (active && current()) setSopReady(false);
    });
    return () => { active = false; };
  }, [current]);

  const handleSubmit = async (values: AiSopTemplateRequest) => {
    if (!editingSop || !current() || submitting.current) return;
    submitting.current = true;
    setSaving(true);
    try {
      const res = await updateSop(editingSop.id, values);
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('sop.updateSuccess'));
        closeEdit();
        refresh();
      } else {
        message.error(res.message || t('sop.updateError'));
      }
    } catch {
      if (current()) message.error(t('sop.updateError'));
    } finally {
      submitting.current = false;
      if (current()) setSaving(false);
    }
  };

  const handleToggle = async (sop: AiSopTemplate) => {
    try {
      const res = await updateSop(sop.id, { enabled: !sop.enabled });
      if (!current()) return;
      if (res.code === 200) {
        refresh();
      } else {
        message.error(res.message || t('sop.updateError'));
      }
    } catch {
      if (current()) message.error(t('sop.updateError'));
    }
  };

  const handleDelete = async (id: number) => {
    try {
      const res = await deleteSop(id);
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('sop.deleteSuccess'));
        refresh();
      } else {
        message.error(res.message || t('sop.deleteError'));
      }
    } catch {
      if (current()) message.error(t('sop.deleteError'));
    }
  };

  const handleExtract = async () => {
    try {
      const res = await triggerSopExtraction();
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('sop.extractSuccess'));
      } else {
        message.error(res.message || t('sop.extractError'));
      }
    } catch {
      if (current()) message.error(t('sop.extractError'));
    }
  };

  const columns: ColumnsType<AiSopTemplate> = [
    {
      title: t('sop.col.id'),
      dataIndex: 'id',
      key: 'id',
      width: 60,
    },
    {
      title: t('sop.col.title'),
      dataIndex: 'title',
      key: 'title',
      width: 200,
      ellipsis: true,
      render: (text: string) => (
        <span style={{ fontWeight: 500 }}>{text}</span>
      ),
    },
    {
      title: t('sop.col.category'),
      dataIndex: 'category',
      key: 'category',
      width: 120,
      render: (text: string) => text ? <Tag color="blue">{text}</Tag> : '-',
    },
    {
      title: t('sop.col.confidence'),
      dataIndex: 'confidence',
      key: 'confidence',
      width: 100,
      align: 'center',
      render: (val: number) => {
        const pct = Math.round((val || 0) * 100);
        const color = pct >= 80 ? 'green' : pct >= 50 ? 'orange' : 'default';
        return <Tag color={color}>{pct}%</Tag>;
      },
    },
    {
      title: t('sop.col.enabled'),
      dataIndex: 'enabled',
      key: 'enabled',
      width: 80,
      render: (enabled: boolean, record: AiSopTemplate) => (
        <Switch
          aria-label={`${t('sop.col.enabled')}: ${record.title}`}
          checked={enabled}
          size="small"
          onChange={() => handleToggle(record)}
        />
      ),
    },
    {
      title: t('sop.col.usageCount'),
      dataIndex: 'totalCount',
      key: 'totalCount',
      width: 80,
      align: 'center',
    },
    {
      title: t('sop.col.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 160,
      render: (text: string) => text ? formatTime(text) : '-',
    },
    {
      title: t('sop.col.actions'),
      key: 'actions',
      width: 120,
      render: (_: unknown, record: AiSopTemplate) => (
        <Space size="small">
          <Tooltip title={t('common.edit')}>
            <Button
              type="link"
              size="small"
              icon={<EditOutlined />}
              aria-label={t('common.edit')}
              onClick={() => { if (!submitting.current) setEditingSop(record); }}
            />
          </Tooltip>
          <Popconfirm
            title={t('sop.confirmDelete')}
            onConfirm={() => handleDelete(record.id)}
            okText={t('common.confirm')}
            cancelText={t('common.cancel')}
          >
            <Tooltip title={t('common.delete')}>
              <Button type="link" size="small" danger icon={<DeleteOutlined />} aria-label={t('common.delete')} />
            </Tooltip>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText }}>
          {t('sop.title')}
        </Title>
        <Button type="primary" icon={<ThunderboltOutlined />} onClick={handleExtract}>
          {t('sop.extract')}
        </Button>
      </div>

      <Collapse
        size="small"
        className="settings-config-collapse"
        style={{ marginBottom: 16 }}
        activeKey={paramsOpen ? ['sop-params'] : []}
        onChange={keys => setParamsOpen(Array.isArray(keys) ? keys.includes('sop-params') : keys === 'sop-params')}
        items={[{
          key: 'sop-params',
          label: t('sop.parameters'),
          children: <SystemConfig compact highlightKey={highlightKey}
            keys={['ai.sop.enabled', 'ai.sop.confidence-threshold', 'ai.sop.min-success-count', 'ai.sop.extraction-cron']} />,
        }]}
      />

      {(!sopReady || !embeddingConfigured) && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          title={t('sop.embeddingWarning')}
          description={readinessMissing.length
            ? t('sop.readinessMissing', { keys: readinessMissing.join(', ') })
            : undefined}
          action={
            <Button size="small" type="link" onClick={() => requestSettings('ai')}>
              {t('sop.goToSettings')}
            </Button>
          }
        />
      )}

      {toolbar}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiSopTemplate>
          className="ops-table"
          columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))}
          dataSource={data}
          rowKey="id"
          loading={loading}
          scroll={{ x: 920 }}
          pagination={{
            current: page + 1,
            pageSize,
            total,
            showTotal: (total) => t('sop.total', { count: total }),
            onChange: changePage,
          }}
        />
      </Card>

      <FormModal
        title={t('sop.editTitle')}
        open={!!editingSop}
        busy={saving}
        dirty={dirty}
        onCancel={() => { if (!submitting.current) closeEdit(); }}
        okText={t('common.save')}
        okButtonProps={{ htmlType: 'submit', form: 'sop-editor' }}
        cancelText={t('common.cancel')}
        destroyOnHidden
        width={640}
      >
        <Form<AiSopTemplateRequest>
          key={editingSop?.id}
          name="sop-editor"
          layout="vertical"
          className="es-form-grid"
          initialValues={editingSop ?? undefined}
          disabled={saving}
          scrollToFirstError={{ focus: true }}
          onValuesChange={() => setDirty(true)}
          onFinish={handleSubmit}
        >
          <Form.Item
            name="title"
            label={t('sop.field.title')}
            rules={[{ required: true, whitespace: true, message: t('sop.field.titleRequired') }]}
          >
            <Input maxLength={200} />
          </Form.Item>

          <Form.Item name="category" label={t('sop.field.category')}>
            <Input maxLength={50} placeholder={t('sop.field.categoryPlaceholder')} />
          </Form.Item>

          <Form.Item className="es-form-wide" name="description" label={t('sop.field.description')}>
            <TextArea rows={3} />
          </Form.Item>

          <Form.Item
            className="es-form-wide"
            name="stepsJson"
            label={t('sop.field.stepsJson')}
            validateTrigger="onBlur"
            rules={[{
              async validator(_, value?: string) {
                // Preserve legacy plain text on unrelated edits. New steps may use arrays or envelopes.
                if (value === editingSop?.stepsJson) return;
                try {
                  JSON.parse(value ?? '');
                } catch {
                  throw new Error(t('sop.field.stepsJsonInvalid'));
                }
              },
            }]}
          >
            <TextArea className="es-form-code" rows={5} spellCheck={false} placeholder={t('sop.field.stepsJsonPlaceholder')} />
          </Form.Item>

          <Form.Item className="es-form-wide" name="triggerPattern" label={t('sop.field.triggerPattern')}>
            <Input maxLength={500} placeholder={t('sop.field.triggerPatternPlaceholder')} />
          </Form.Item>

          <Form.Item className="es-form-wide es-form-toggle" name="enabled" label={t('sop.field.enabled')} valuePropName="checked">
            <Switch />
          </Form.Item>
        </Form>
      </FormModal>
    </div>
  );
};

export default function SopSettings(props: { highlightKey?: string }) {
  return <SopManagement key={useSessionEpoch()} {...props} />;
}
