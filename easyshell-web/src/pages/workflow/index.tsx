import React, { useCallback, useEffect, useEffectEvent, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  Modal,
  Radio,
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
  getWorkflowPage,
  publishWorkflow,
  saveWorkflowDraft,
  validateWorkflow,
  type WorkflowCreateRequest,
  type WorkflowPageResult,
  type PublishRequest,
} from './api';
import type { ValidationIssue, WorkflowDefinition, WorkflowSummary } from './types';
import { TriggerModal } from './editor/modals';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import { useWorkflowOwner } from './useWorkflowOwner';
import { useWorkflowTrigger } from './useWorkflowTrigger';
import { createStartAndEndNodes } from './graph';
import { templateById, WORKFLOW_TEMPLATES, type WorkflowTemplateId } from './editor/templates';
import { formatDateTime } from '../../utils/format';
import PageShell from '../../layouts/PageShell';
import { usePagedList } from '../../components/common/useListTools';
import FormModal from '../../components/form/FormModal';
import './workflow.css';

const { Text } = Typography;

type CreateValues = WorkflowCreateRequest & { template: WorkflowTemplateId | '' };

interface PublishTarget {
  id: number;
  name: string;
  token?: PublishRequest;
}

const WorkflowListPage: React.FC = () => {
  const session = useVerifiedSession();
  return session && <WorkflowList key={`${session.epoch}:${session.userId}`} />;
};

const WorkflowList: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();

  const ownsAccount = useWorkflowOwner();
  const [query, setQuery] = useState({ number: 0, keyword: '' });
  const { grid, column, button, setFilter } = usePagedList<WorkflowSummary>([
    { key: 'name', label: t('workflow.list.col.name') },
    { key: 'category', label: t('workflow.list.col.category') },
    { key: 'status', label: t('common.status'), options: ['draft', 'published', 'archived'].map(value => ({ value, label: t(`workflow.status.${value}`) })) },
    { key: 'currentVersion', label: t('workflow.list.col.version') }, { key: 'runs', label: t('workflow.list.col.runs') },
    { key: 'lastRunAt', label: t('workflow.list.col.lastRunAt'), date: true }, { key: 'createdAt', label: t('common.createdAt'), date: true },
  ], () => setQuery(previous => ({ ...previous, number: 0 })));
  const [result, setResult] = useState<{ query: typeof query; page?: WorkflowPageResult }>();
  const loading = result?.query !== query;
  const page = result?.page ?? {
    content: [], totalElements: 0, totalPages: 0, size: 20, number: 0,
  };
  const refresh = useCallback(() => setQuery(previous => ({ ...previous })), []);
  const [createOpen, setCreateOpen] = useState(false);
  const [createDirty, setCreateDirty] = useState(false);
  const [creating, setCreating] = useState(false);
  const [createForm] = Form.useForm<CreateValues>();
  const selectedTemplate = Form.useWatch('template', createForm);

  const { target: triggerTarget, loading: triggerLoading, open: openTrigger, close: closeTrigger, submit: handleTrigger } = useWorkflowTrigger();
  const [publishTarget, setPublishTarget] = useState<PublishTarget | null>(null);
  const [publishIssues, setPublishIssues] = useState<ValidationIssue[]>([]);
  const publishErrors = publishIssues.filter(issue => issue.severity === 'ERROR');
  const [publishLoading, setPublishLoading] = useState(false);
  const publishGeneration = useRef(0);

  const createPending = useRef(false);
  const publishing = useRef(false);
  const [modal, modalContext] = Modal.useModal();

  const closePublish = useCallback(() => {
    publishGeneration.current += 1;
    setPublishTarget(null);
    setPublishIssues([]);
    setPublishLoading(false);
  }, []);

  const reportFailure = useEffectEvent((code?: number, reason?: string) => {
    message.error(code === 403 ? t('workflow.error.403') : reason || t('workflow.list.fetchFailed'));
  });
  useEffect(() => {
    const request = new AbortController();
    const current = () => ownsAccount() && !request.signal.aborted;
    getWorkflowPage({ ...grid, page: query.number, size: 20, keyword: query.keyword || undefined,
      status: grid['grid.status'] || 'active' }, request.signal)
      .then(res => {
        if (!current()) return;
        if (res.code === 200 && res.data) setResult({ query, page: res.data });
        else { setResult({ query }); reportFailure(res.code, res.message); }
      }).catch(() => {
        if (current()) { setResult({ query }); reportFailure(); }
      });
    return () => request.abort();
  }, [ownsAccount, query, grid]);

  const handleCreate = async (values: CreateValues) => {
    if (createPending.current || !ownsAccount()) return;
    createPending.current = true;
    setCreating(true);
    try {
      // Keep the template selection on the client. The create DTO does not accept a template field.
      const { template: templateId, ...payload } = values;
      const res = await createWorkflow(payload);
      if (!ownsAccount()) return;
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
          if (!ownsAccount()) return;
          if (seeded.code !== 200) message.warning(t('workflow.list.seedFailed'));
        } catch {
          if (!ownsAccount()) return;
          message.warning(t('workflow.list.seedFailed'));
        }
        message.success(t('workflow.list.created'));
        setCreateOpen(false);
        setCreateDirty(false);
        navigate(`/workflow/editor/${workflow.id}`);
      } else {
        message.error(res.message || t('workflow.list.createFailed'));
      }
    } catch {
      if (ownsAccount()) message.error(t('workflow.list.createFailed'));
    } finally {
      createPending.current = false;
      if (ownsAccount()) setCreating(false);
    }
  };

  const openPublish = useCallback(async (workflow: Pick<WorkflowSummary, 'id' | 'name'>) => {
    if (!ownsAccount() || publishing.current) return;
    const generation = ++publishGeneration.current;
    const current = () => ownsAccount() && generation === publishGeneration.current;
    setPublishTarget({ id: workflow.id, name: workflow.name });
    setPublishIssues([]);
    setPublishLoading(true);
    try {
      // The list page has no editor state, so fetch the server draft definition before validation.
      // A missing validation request body returns 400; it does not mean no issues were found.
      const detailRes = await getWorkflowDetail(workflow.id);
      if (!current()) return;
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
      if (!current()) return;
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
      if (!current()) return;
      message.error(t('workflow.publish.failed'));
      setPublishTarget(null);
    } finally {
      if (current()) setPublishLoading(false);
    }
  }, [ownsAccount, t]);

  const confirmPublish = useCallback(async () => {
    if (!publishTarget?.token || !ownsAccount() || publishing.current) return;
    publishing.current = true;
    const generation = publishGeneration.current;
    const current = () => ownsAccount() && generation === publishGeneration.current;
    setPublishLoading(true);
    try {
      const res = await publishWorkflow(publishTarget.id, publishTarget.token);
      if (!current()) return;
      if (res.code === 200) {
        message.success(t('workflow.publish.success'));
        closePublish();
        refresh();
      } else if (res.code === 422) {
        setPublishIssues(issuesOf(res.data));
      } else if (res.code === 449) {
        message.warning(t('workflow.publish.riskBlocked'));
      } else {
        message.error(res.message || t('workflow.publish.failed'));
        setPublishTarget({ id: publishTarget.id, name: publishTarget.name });
      }
    } catch {
      if (!current()) return;
      message.error(t('workflow.publish.failed'));
      setPublishTarget({ id: publishTarget.id, name: publishTarget.name });
    } finally {
      publishing.current = false;
      if (current()) setPublishLoading(false);
    }
  }, [publishTarget, ownsAccount, refresh, closePublish, t]);

  const columns: ColumnsType<WorkflowSummary> = useMemo(
    () => [
      {
        title: t('workflow.list.col.name'),
        dataIndex: 'name',
        key: 'name',
        width: 300,
        ellipsis: true,
        render: (name: string, record) => (
          <Space orientation="vertical" size={0}>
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
                modal.confirm({
                  title: t('workflow.list.archiveConfirm'),
                  okText: t('common.confirm'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
                  onOk: async () => {
                    if (!ownsAccount()) return;
                    const res = await archiveWorkflow(record.id);
                    if (!ownsAccount()) return;
                    if (res.code === 200) { message.success(t('workflow.list.archived')); refresh(); }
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
    [t, token.colorText, navigate, openTrigger, openPublish, modal, ownsAccount, refresh]
  );

  return (
    <PageShell
      title={t('workflow.list.title')}
      icon={<PartitionOutlined />}
      extra={
        <Space wrap>
          {button}
          <Select
            value={grid['grid.status'] ?? 'active'}
            onChange={value => setFilter('status', value === 'active' ? undefined : value)}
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
              setQuery({ ...query, number: 0, keyword: value });
            }}
            style={{ width: 240 }}
          />
          <Button icon={<ReloadOutlined />} onClick={refresh} loading={loading}>
            {t('common.refresh')}
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateOpen(true)} data-testid="create-workflow">
            {t('workflow.list.create')}
          </Button>
        </Space>
      }
    >
      {modalContext}
      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<WorkflowSummary>
          className="ops-table"
          columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))}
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
            onChange: (current) => setQuery({ ...query, number: current - 1 }),
          }}
          locale={{ emptyText: t('workflow.list.empty') }}
        />
      </Card>

      <FormModal
        title={t('workflow.list.create')}
        open={createOpen}
        busy={creating}
        dirty={createDirty}
        destroyOnHidden
        onCancel={() => {
          if (createPending.current) return;
          setCreateOpen(false);
          setCreateDirty(false);
          createForm.resetFields();
        }}
        okButtonProps={{ htmlType: 'submit', form: 'workflow-create' }}
        okText={t('common.create')}
        cancelText={t('common.cancel')}
      >
        <Form
          form={createForm}
          name="workflow-create"
          layout="vertical"
          disabled={creating}
          initialValues={{ template: '' }}
          clearOnDestroy
          scrollToFirstError={{ focus: true }}
          onValuesChange={() => setCreateDirty(true)}
          onFinish={handleCreate}
        >
          <Form.Item
            name="template"
            label={t('workflow.list.template')}
            extra={<span aria-live="polite">{selectedTemplate
              ? t(`workflow.template.${selectedTemplate}.safeDesc`)
              : t('workflow.list.templateHint')}</span>}
          >
            <Radio.Group aria-label={t('workflow.list.template')} style={{ width: '100%' }}>
              <div className="es-form-grid" style={{ rowGap: 8 }}>
                <Radio className="es-form-wide" value="">{t('workflow.list.templateNone')}</Radio>
                {WORKFLOW_TEMPLATES.map(({ id }) => (
                  <Radio key={id} value={id}>{t(`workflow.template.${id}.safeName`)}</Radio>
                ))}
              </div>
            </Radio.Group>
          </Form.Item>
          {(selectedTemplate === 'restart' || selectedTemplate === 'aiReview') && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 16 }}
              title={t(selectedTemplate === 'restart'
                ? 'workflow.template.restart.executionWarning'
                : 'workflow.template.aiReview.externalInputWarning')}
            />
          )}
          <div className="es-form-grid">
            <Form.Item name="name" label={t('workflow.list.col.name')} rules={[{ required: true, whitespace: true, message: t('workflow.list.nameRequired') }]}>
              <Input />
            </Form.Item>
            <Form.Item name="category" label={t('workflow.list.col.category')}>
              <Input />
            </Form.Item>
          </div>
          <Form.Item name="description" label={t('workflow.list.description')}>
            <Input.TextArea rows={3} />
          </Form.Item>
        </Form>
      </FormModal>

      {triggerTarget && (
        <TriggerModal
          open={!!triggerTarget}
          definition={triggerTarget.version.definition}
          workflowName={triggerTarget.name}
          version={triggerTarget.version.version}
          loading={triggerLoading}
          onCancel={closeTrigger}
          onSubmit={handleTrigger}
        />
      )}

      {publishTarget && (
        <FormModal
          open={!!publishTarget}
          title={t('workflow.publish.title')}
          busy={publishLoading && !!publishTarget.token}
          onCancel={() => { if (!publishing.current) closePublish(); }}
          width={640}
          cancelText={t('common.cancel')}
          okText={t(publishErrors.length ? 'workflow.publish.blocked' : 'workflow.publish.confirm')}
          okButtonProps={{ danger: !!publishErrors.length, disabled: !publishTarget.token || !!publishErrors.length }}
          onOk={() => void confirmPublish()}
          footer={(_, { CancelBtn, OkBtn }) => (
            <>
              <CancelBtn />
              <Button
                icon={<ReloadOutlined />}
                onClick={() => void openPublish(publishTarget)}
                loading={publishLoading && !publishTarget.token}
                disabled={publishLoading}
              >
                {t('workflow.publish.revalidate')}
              </Button>
              <OkBtn />
            </>
          )}
        >
          <Space orientation="vertical" size={12} style={{ width: '100%' }}>
            <Text>{t('workflow.list.col.name')}: <Text strong>{publishTarget.name}</Text></Text>
            {publishTarget.token && publishIssues.length === 0 && <Alert type="success" showIcon title={t('workflow.publish.noIssues')} />}
            {publishErrors.length > 0 && <Alert type="error" showIcon title={t('workflow.publish.errorCount', { count: publishErrors.length })} description={<Text type="secondary">{t('workflow.publish.errorHint')}</Text>} />}
            <div className="wf-issue-list">
              {[...publishErrors, ...publishIssues.filter((issue) => issue.severity === 'WARNING')].map((issue, index) => (
                <div key={`${issue.code}-${issue.nodeKey || 'definition'}-${index}`} className={`wf-issue wf-issue-${issue.severity.toLowerCase()}`}>
                   <Space size={8} wrap><Tag color={issue.severity === 'ERROR' ? 'red' : 'orange'}>
                     {t(issue.severity === 'ERROR' ? 'common.error' : 'workflow.run.inspector.warning')}
                   </Tag>{issue.nodeKey && <Tag>{issue.nodeKey}</Tag>}</Space>
                   <div>{visibleError(t, issue.message, t('workflow.publish.errorHint'))}</div>
                </div>
              ))}
            </div>
          </Space>
        </FormModal>
      )}

      {page.content.length === 0 && !loading && (
        <Alert style={{ marginTop: 16 }} type="info" showIcon title={t('workflow.list.emptyHint')} />
      )}
    </PageShell>
  );
};

export default WorkflowListPage;
