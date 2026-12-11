import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
  Tooltip,
  Dropdown,
  message,
} from 'antd';
import {
  CloudUploadOutlined,
  DeleteOutlined,
  EditOutlined,
  MoreOutlined,
  PartitionOutlined,
  PlusOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../i18n/visibleError';
import { theme } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  archiveWorkflow,
  createWorkflow,
  issuesOf,
  getWorkflowDetail,
  getWorkflowVersion,
  getWorkflowPage,
  publishWorkflow,
  saveWorkflowDraft,
  triggerWorkflowRun,
  validateWorkflow,
  type WorkflowPageResult,
  type PublishRequest,
} from './api';
import type { ValidationIssue, WorkflowDefinition, WorkflowSummary } from './types';
import { TriggerModal } from './editor/modals';
import { createStartAndEndNodes } from './graph';
import { templateById, WORKFLOW_TEMPLATES } from './editor/templates';
import { formatDateTime } from '../../utils/format';
import PageShell from '../../layouts/PageShell';
import './workflow.css';

const { Text } = Typography;

interface PublishTarget {
  id: number;
  name: string;
  token?: PublishRequest;
}

const WorkflowListPage: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();

  const [loading, setLoading] = useState(true);
  const [page, setPage] = useState<WorkflowPageResult>({
    content: [], totalElements: 0, totalPages: 0, size: 20, number: 0,
  });
  const [keyword, setKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<'active' | 'draft' | 'published' | 'archived'>('active');
  const [createOpen, setCreateOpen] = useState(false);
  const [creating, setCreating] = useState(false);
  const [createForm] = Form.useForm<{
    name: string;
    description?: string;
    category?: string;
    visibility?: 'private' | 'public';
    template?: string;
  }>();

  const [triggerTarget, setTriggerTarget] = useState<{ id: number; name: string; versionId: number; version: number; definition: WorkflowDefinition } | null>(null);
  const [triggerLoading, setTriggerLoading] = useState(false);
  const [publishTarget, setPublishTarget] = useState<PublishTarget | null>(null);
  const [publishIssues, setPublishIssues] = useState<ValidationIssue[]>([]);
  const [publishLoading, setPublishLoading] = useState(false);
  const publishGeneration = useRef(0);

  useEffect(() => () => { publishGeneration.current += 1; }, []);

  const closePublish = useCallback(() => {
    publishGeneration.current += 1;
    setPublishTarget(null);
    setPublishIssues([]);
    setPublishLoading(false);
  }, []);

  const fetchPage = useCallback(async (current = 0, search = keyword, status = statusFilter) => {
    setLoading(true);
    try {
      const res = await getWorkflowPage({ page: current, size: 20, keyword: search || undefined, status });
      if (res.code === 200 && res.data) {
        setPage(res.data);
      } else if (res.code === 403) {
        message.error(t('workflow.error.403'));
      } else {
        message.error(res.message || t('workflow.list.fetchFailed'));
      }
    } catch {
      message.error(t('workflow.list.fetchFailed'));
    } finally {
      setLoading(false);
    }
  }, [keyword, statusFilter, t]);

  useEffect(() => {
    void fetchPage(0, '', 'active');
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const handleCreate = useCallback(async () => {
    const values = await createForm.validateFields();
    setCreating(true);
    try {
      // Keep the template selection on the client. The create DTO does not accept a template field.
      const { template: templateId, ...payload } = values;
      const res = await createWorkflow(payload);
      if (res.code === 200 && res.data) {
        const workflow = res.data;
        // Create an initial draft immediately using Start and End or the selected template.
        // If the draft save fails, warn once and still open the editor, which has guidance for empty or incomplete workflows.
        const template = templateById(templateId);
        const { start, end } = createStartAndEndNodes();
        const definition: WorkflowDefinition = template
          ? template.build()
          : {
              schemaVersion: 1,
              defaultOnUpstreamFailure: 'skip',
              onRejection: 'abort',
              variables: {},
              nodes: [
                { ...start, name: t('workflow.node.type.start') },
                { ...end, name: t('workflow.node.type.end') },
              ],
              edges: [],
            };
        try {
          const seeded = await saveWorkflowDraft(workflow.id, { definition, expectedAbsent: true, baseVersion: 0 });
          if (seeded.code !== 200) message.warning(t('workflow.list.seedFailed'));
        } catch {
          message.warning(t('workflow.list.seedFailed'));
        }
        message.success(t('workflow.list.created'));
        setCreateOpen(false);
        createForm.resetFields();
        navigate(`/workflow/editor/${workflow.id}`);
      } else {
        message.error(res.message || t('workflow.list.createFailed'));
      }
    } finally {
      setCreating(false);
    }
  }, [createForm, navigate, t]);

  const openTrigger = useCallback(
    async (workflow: WorkflowSummary) => {
      try {
        const res = await getWorkflowDetail(workflow.id);
        if (res.code !== 200 || !res.data) {
          message.error(res.message || t('workflow.list.fetchFailed'));
          return;
        }
        const versionId = res.data.workflow.currentVersionId;
        if (!versionId) {
          message.warning(t('workflow.trigger.notPublished'));
          return;
        }
        const versionRes = await getWorkflowVersion(workflow.id, versionId);
        if (versionRes.code !== 200 || !versionRes.data?.definition || versionRes.data.id !== versionId) {
          message.error(versionRes.message || t('workflow.list.fetchFailed'));
          return;
        }
        setTriggerTarget({ id: workflow.id, name: workflow.name, versionId, version: versionRes.data.version, definition: versionRes.data.definition });
      } catch {
        message.error(t('workflow.list.fetchFailed'));
      }
    },
    [t]
  );

  const handleTrigger = useCallback(
    async (inputs: Record<string, unknown>, idempotencyKey: string) => {
      if (!triggerTarget) return;
      setTriggerLoading(true);
      try {
        const res = await triggerWorkflowRun(triggerTarget.id, { input: inputs, idempotencyKey, versionId: triggerTarget.versionId });
        if (res.code === 200 && res.data) {
          message.success(t('workflow.trigger.success'));
          setTriggerTarget(null);
          navigate(`/workflow/run/${res.data.id}`);
        } else if (res.code === 409) {
          message.warning(t('workflow.trigger.notPublished'));
        } else if (res.code === 429) {
          message.warning(t('workflow.trigger.concurrency'));
        } else {
          message.error(res.message || t('workflow.trigger.failed'));
        }
      } finally {
        setTriggerLoading(false);
      }
    },
    [triggerTarget, navigate]
  );

  const openPublish = useCallback(async (workflow: WorkflowSummary) => {
    const generation = ++publishGeneration.current;
    setPublishTarget({ id: workflow.id, name: workflow.name });
    setPublishIssues([]);
    setPublishLoading(true);
    try {
      // The list page has no editor state, so fetch the server draft definition before validation.
      // A missing validation request body returns 400; it does not mean no issues were found.
      const detailRes = await getWorkflowDetail(workflow.id);
      if (generation !== publishGeneration.current) return;
      if (detailRes.code !== 200 || !detailRes.data) {
        message.error(detailRes.message || t('workflow.list.fetchFailed'));
        setPublishIssues([]);
        return;
      }
      const definition = detailRes.data.draft?.definition;
      const draft = detailRes.data.draft;
      if (!definition || !draft?.definitionSha256) {
        // Without a draft row, publish will return 400 because there is nothing to publish.
        // Do not show a successful validation result before it runs.
        message.error(t('workflow.publish.failed'));
        setPublishTarget(null);
        return;
      }
      const res = await validateWorkflow(workflow.id, definition);
      if (generation !== publishGeneration.current) return;
      if (res.code !== 200 || !res.data) {
        message.error(res.message || t('workflow.publish.failed'));
        setPublishTarget(null);
        return;
      }
      setPublishIssues(issuesOf(res.data));
      if (res.data.valid) setPublishTarget({ id: workflow.id, name: workflow.name, token: {
        draftId: draft.id, baseVersion: draft.baseVersion, definitionSha256: draft.definitionSha256,
      } });
    } catch {
      if (generation !== publishGeneration.current) return;
      message.error(t('workflow.publish.failed'));
      setPublishTarget(null);
    } finally {
      if (generation === publishGeneration.current) setPublishLoading(false);
    }
  }, [t]);

  const confirmPublish = useCallback(async () => {
    if (!publishTarget?.token) return;
    const generation = publishGeneration.current;
    setPublishLoading(true);
    try {
      const res = await publishWorkflow(publishTarget.id, publishTarget.token);
      if (generation !== publishGeneration.current) return;
      if (res.code === 200) {
        message.success(t('workflow.publish.success'));
        closePublish();
        void fetchPage(page.number, keyword);
      } else if (res.code === 422) {
        setPublishIssues(issuesOf(res.data));
      } else if (res.code === 449) {
        message.warning(t('workflow.publish.riskBlocked'));
      } else {
        message.error(res.message || t('workflow.publish.failed'));
        setPublishTarget({ id: publishTarget.id, name: publishTarget.name });
      }
    } catch {
      if (generation !== publishGeneration.current) return;
      message.error(t('workflow.publish.failed'));
      setPublishTarget({ id: publishTarget.id, name: publishTarget.name });
    } finally {
      if (generation === publishGeneration.current) setPublishLoading(false);
    }
  }, [publishTarget, fetchPage, page.number, keyword, closePublish, t]);

  const columns: ColumnsType<WorkflowSummary> = useMemo(
    () => [
      {
        title: t('workflow.list.col.name'),
        dataIndex: 'name',
        key: 'name',
        width: 300,
        ellipsis: true,
        render: (name: string, record) => (
          <Space direction="vertical" size={0}>
            <Text strong style={{ color: token.colorText }}>{name}</Text>
            {record.description && (
              <Text type="secondary" style={{ fontSize: 12 }}>{record.description}</Text>
            )}
          </Space>
        ),
      },
      {
        title: t('common.status'),
        dataIndex: 'status',
        key: 'status',
        width: 100,
        render: (status: WorkflowSummary['status']) => (
          <Tag color={status === 'published' ? 'green' : status === 'archived' ? 'default' : 'orange'}>
            {t(`workflow.status.${status}`)}
          </Tag>
        ),
      },
      {
        title: t('workflow.list.col.category'),
        dataIndex: 'category',
        key: 'category',
        width: 120,
        render: (category: string | null) => category || '-',
      },
      {
        title: t('workflow.list.col.version'),
        dataIndex: 'currentVersion',
        key: 'currentVersion',
        width: 90,
        render: (version: number | null) => (version ? `v${version}` : '-'),
      },
      {
        title: t('workflow.list.col.runs'),
        key: 'runs',
        width: 260,
        render: (_, record) => (
          <span className="wf-run-stats">
            <span className="wf-run-total">{record.runCount} {t('workflow.list.stats.total')}</span>
            {record.successCount > 0 && <span data-tone="success">{record.successCount} {t('workflow.nodeStatus.succeeded')}</span>}
            {(record.failedCount ?? 0) > 0 && <span data-tone="danger">{record.failedCount} {t('workflow.nodeStatus.failed')}</span>}
            {(record.runningCount ?? 0) > 0 && <span data-tone="info">{record.runningCount} {t('workflow.list.stats.inProgress')}</span>}
            {(record.timeoutCount ?? 0) > 0 && <span data-tone="warning">{record.timeoutCount} {t('workflow.nodeStatus.timeout')}</span>}
            {(record.cancelledCount ?? 0) > 0 && <span>{record.cancelledCount} {t('workflow.nodeStatus.cancelled')}</span>}
            {!!record.unknownCount && <span data-tone="warning">{record.unknownCount} {t('workflow.list.stats.unknown')}</span>}
          </span>
        ),
      },
      {
        title: t('workflow.list.col.lastRunAt'),
        dataIndex: 'lastRunAt',
        key: 'lastRunAt',
        width: 170,
        render: (value: string | null) => (value ? formatDateTime(value) : '-'),
      },
      {
        title: t('common.createdAt'),
        dataIndex: 'createdAt',
        key: 'createdAt',
        width: 170,
        render: (value: string) => (value ? formatDateTime(value) : '-'),
      },
      {
        title: t('common.actions'),
        key: 'action',
        width: 190,
        fixed: 'right',
        render: (_, record) => {
          const published = record.status === 'published';
          return <Space size={2} wrap={false}>
            <Button type="link" size="small" icon={<EditOutlined />} onClick={() => navigate(`/workflow/editor/${record.id}`)}>
              {t('workflow.list.edit')}
            </Button>
            <Tooltip title={published ? undefined : t('workflow.list.publishFirst')}>
              <span>
                <Button type="link" size="small" icon={<PlayCircleOutlined />} disabled={!published} onClick={() => void openTrigger(record)}>
                  {t('workflow.trigger.action')}
                </Button>
              </span>
            </Tooltip>
            <Dropdown trigger={['click']} menu={{ items: [
              { key: 'publish', icon: <CloudUploadOutlined />, label: t('workflow.publish.action') },
              { key: 'runs', label: t('workflow.run.title') },
              { type: 'divider' as const },
              { key: 'archive', danger: true, icon: <DeleteOutlined />, label: t('workflow.list.archiveConfirm') },
            ], onClick: ({ key }) => {
              if (key === 'publish') void openPublish(record);
              if (key === 'runs') navigate(`/workflow/run?workflowId=${record.id}`);
              if (key === 'archive') {
                Modal.confirm({
                  title: t('workflow.list.archiveConfirm'),
                  okText: t('common.confirm'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
                  onOk: async () => {
                    const res = await archiveWorkflow(record.id);
                    if (res.code === 200) { message.success(t('workflow.list.archived')); void fetchPage(page.number, keyword); }
                    else message.error(res.message || t('workflow.list.archiveFailed'));
                  },
                });
              }
            } }}>
              <Button type="text" size="small" icon={<MoreOutlined />} aria-label={t('common.actions')} />
            </Dropdown>
          </Space>;
        },
      },
    ],
    [t, token.colorText, navigate, openTrigger, openPublish, fetchPage, page.number, keyword]
  );

  return (
    <PageShell
      title={t('workflow.list.title')}
      icon={<PartitionOutlined />}
      extra={
        <Space wrap>
          <Select
            value={statusFilter}
            onChange={(value) => {
              setStatusFilter(value);
              void fetchPage(0, keyword, value);
            }}
            options={[
              { value: 'active', label: t('workflow.list.statusFilter.active') },
              { value: 'draft', label: t('workflow.status.draft') },
              { value: 'published', label: t('workflow.status.published') },
              { value: 'archived', label: t('workflow.status.archived') },
            ]}
            style={{ width: 130 }}
            aria-label={t('workflow.list.statusFilter.label')}
          />
          <Input.Search
            allowClear
            placeholder={t('workflow.list.searchPlaceholder')}
            onSearch={(value) => {
              setKeyword(value);
              void fetchPage(0, value, statusFilter);
            }}
            style={{ width: 240 }}
          />
          <Button icon={<ReloadOutlined />} onClick={() => void fetchPage(page.number, keyword, statusFilter)} loading={loading}>
            {t('common.refresh')}
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateOpen(true)} data-testid="create-workflow">
            {t('workflow.list.create')}
          </Button>
        </Space>
      }
    >
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<WorkflowSummary>
          className="ops-table"
          columns={columns}
          dataSource={page.content}
          rowKey="id"
          loading={loading}
          scroll={{ x: 1560 }}
          pagination={{
            current: page.number + 1,
            pageSize: page.size,
            total: page.totalElements,
            showSizeChanger: false,
            showTotal: (total) => t('common.totalItems', { count: total }),
            onChange: (current) => void fetchPage(current - 1, keyword),
          }}
          locale={{ emptyText: t('workflow.list.empty') }}
        />
      </Card>

      <Modal
        title={t('workflow.list.create')}
        open={createOpen}
        onCancel={() => setCreateOpen(false)}
        onOk={() => void handleCreate()}
        confirmLoading={creating}
        okText={t('common.create')}
        cancelText={t('common.cancel')}
      >
        <Form form={createForm} layout="vertical" initialValues={{ template: '' }}>
          <Form.Item name="name" label={t('workflow.list.col.name')} rules={[{ required: true, message: t('workflow.list.nameRequired') }]}>
            <Input />
          </Form.Item>
          <Form.Item name="description" label={t('workflow.list.description')}>
            <Input.TextArea rows={3} />
          </Form.Item>
          <Form.Item name="category" label={t('workflow.list.col.category')}>
            <Input />
          </Form.Item>
          <Form.Item name="template" label={t('workflow.list.template')} extra={t('workflow.list.templateHint')}>
            <Select
              options={[
                { value: '', label: t('workflow.list.templateNone') },
                ...WORKFLOW_TEMPLATES.map((template) => ({
                  value: template.id,
                  label: t(`workflow.template.${template.id}.name`),
                })),
              ]}
            />
          </Form.Item>
        </Form>
      </Modal>

      {triggerTarget && (
        <TriggerModal
          open={!!triggerTarget}
          definition={triggerTarget.definition}
          workflowName={triggerTarget.name}
          version={triggerTarget.version}
          loading={triggerLoading}
          onCancel={() => setTriggerTarget(null)}
          onSubmit={(inputs, key) => void handleTrigger(inputs, key)}
        />
      )}

      {publishTarget && (
        <Modal
          open={!!publishTarget}
          title={t('workflow.publish.title')}
          onCancel={closePublish}
          width={640}
          footer={<Space>
            <Button onClick={closePublish}>{t('common.cancel')}</Button>
            <Button icon={<ReloadOutlined />} onClick={() => void openPublish({ id: publishTarget.id, name: publishTarget.name } as WorkflowSummary)} loading={publishLoading}>{t('workflow.publish.revalidate')}</Button>
            <Button type="primary" danger={publishIssues.some((issue) => issue.severity === 'ERROR')} onClick={() => void confirmPublish()} loading={publishLoading} disabled={!publishTarget.token || publishIssues.some((issue) => issue.severity === 'ERROR')}>
              {t(publishIssues.some((issue) => issue.severity === 'ERROR') ? 'workflow.publish.blocked' : 'workflow.publish.confirm')}
            </Button>
          </Space>}
        >
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <Text>{t('workflow.list.col.name')}: <Text strong>{publishTarget.name}</Text></Text>
            {publishTarget.token && publishIssues.length === 0 && <Alert type="success" showIcon message={t('workflow.publish.noIssues')} />}
            {publishIssues.some((issue) => issue.severity === 'ERROR') && <Alert type="error" showIcon message={t('workflow.publish.errorCount', { count: publishIssues.filter((issue) => issue.severity === 'ERROR').length })} description={<Text type="secondary">{t('workflow.publish.errorHint')}</Text>} />}
            <div className="wf-issue-list">
              {[...publishIssues.filter((issue) => issue.severity === 'ERROR'), ...publishIssues.filter((issue) => issue.severity === 'WARNING')].map((issue, index) => (
                <div key={`${issue.code}-${issue.nodeKey || 'definition'}-${index}`} className={`wf-issue wf-issue-${issue.severity.toLowerCase()}`}>
                   <Space size={8} wrap><Tag color={issue.severity === 'ERROR' ? 'red' : 'orange'}>
                     {t(issue.severity === 'ERROR' ? 'common.error' : 'workflow.run.inspector.warning')}
                   </Tag>{issue.nodeKey && <Tag>{issue.nodeKey}</Tag>}</Space>
                   <div>{visibleError(t, issue.message, t('workflow.publish.errorHint'))}</div>
                </div>
              ))}
            </div>
          </Space>
        </Modal>
      )}

      {page.content.length === 0 && !loading && (
        <Alert style={{ marginTop: 16 }} type="info" showIcon message={t('workflow.list.emptyHint')} />
      )}
    </PageShell>
  );
};

export default WorkflowListPage;
