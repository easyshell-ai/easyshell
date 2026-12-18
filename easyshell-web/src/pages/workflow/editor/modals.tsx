import React, { useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Switch,
  Tag,
  Typography,
  message,
} from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import type { ValidationIssue, WorkflowDefinition, WorkflowNode } from '../types';
import { sourceHandlesForNode } from '../graph';
import { useWorkflowOwner } from '../useWorkflowOwner';

const { Text } = Typography;

/* Publish dialog: red for errors and yellow for warnings. */

export interface PublishModalProps {
  open: boolean;
  issues: ValidationIssue[];
  /** Allow publication to continue when the issues contain warnings only. */
  onCancel: () => void;
  onConfirm: () => void;
  onRevalidate: () => void;
  loading: boolean;
  ready?: boolean;
}

export const PublishModal: React.FC<PublishModalProps> = ({ open, issues, onCancel, onConfirm, onRevalidate, loading, ready = true }) => {
  const { t } = useTranslation();
  const errors = issues.filter((i) => i.severity === 'ERROR');
  const warnings = issues.filter((i) => i.severity === 'WARNING');

  return (
    <Modal
      title={t('workflow.publish.title')}
      open={open}
      onCancel={onCancel}
      footer={
        <Space>
          <Button onClick={onCancel}>{t('common.cancel')}</Button>
          <Button icon={<ReloadOutlined />} onClick={onRevalidate} loading={loading}>
            {t('workflow.publish.revalidate')}
          </Button>
          <Button type="primary" danger={errors.length > 0} onClick={onConfirm} loading={loading} disabled={errors.length > 0 || !ready}>
            {errors.length > 0 ? t('workflow.publish.blocked') : t('workflow.publish.confirm')}
          </Button>
        </Space>
      }
      width={640}
    >
      <Space direction="vertical" size={12} style={{ width: '100%' }}>
        {ready && errors.length === 0 && warnings.length === 0 && (
          <Alert type="success" showIcon message={t('workflow.publish.noIssues')} />
        )}
        {errors.length > 0 && (
          <Alert
            type="error"
            showIcon
            message={t('workflow.publish.errorCount', { count: errors.length })}
            description={<Text type="secondary">{t('workflow.publish.errorHint')}</Text>}
          />
        )}
        <div className="wf-issue-list">
          {[...errors, ...warnings].map((issue, index) => (
            <div
              key={`${issue.code}-${issue.nodeKey || 'definition'}-${index}`}
              className={`wf-issue wf-issue-${issue.severity.toLowerCase()}`}
            >
              <Space size={8} wrap>
                <Tag color={issue.severity === 'ERROR' ? 'red' : 'orange'}>
                  {t(issue.severity === 'ERROR' ? 'common.error' : 'workflow.run.inspector.warning')}
                </Tag>
                {issue.nodeKey && <Tag>{issue.nodeKey}</Tag>}
              </Space>
              <div>{visibleError(t, issue.message, t('workflow.publish.errorHint'))}</div>
            </div>
          ))}
        </div>
      </Space>
    </Modal>
  );
};

/* Run dialog: inputs and idempotency key */

export interface TriggerModalProps {
  open: boolean;
  definition: WorkflowDefinition;
  workflowName: string;
  version?: number;
  onCancel: () => void;
  onSubmit: (inputs: Record<string, unknown>, idempotencyKey: string) => void | Promise<void>;
  loading: boolean;
}

/**
 * The form holds workflow inputs and an Ant Design-managed idempotency key.
 * Input names match ^[a-z][a-z0-9_]{0,63}$ and therefore cannot collide with an underscore-prefixed key.
 */
interface TriggerFormValues extends Record<string, unknown> {
  __idem?: string;
}

function newIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) return crypto.randomUUID();
  return `idem-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

/** Ant Design validateFields rejects with { errorFields, values, outOfDate }, which distinguishes validation errors from other failures. */
function isValidationRejection(error: unknown): boolean {
  return typeof error === 'object' && error !== null && 'errorFields' in error;
}

/** Serialize objects and arrays for the JSON input field. Display strings as provided. */
function jsonInitialValue(value: unknown): string {
  if (value == null) return '';
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return '';
  }
}

export const TriggerModal: React.FC<TriggerModalProps> = ({
  open, definition, workflowName, version, onCancel, onSubmit, loading,
}) => {
  const { t } = useTranslation();
  const [form] = Form.useForm<TriggerFormValues>();
  const ownsForm = useWorkflowOwner(open);

  // Generate a new idempotency key on each opening. Updating the Ant Design form store also updates the input.
  useEffect(() => {
    if (open) form.setFieldValue('__idem', newIdempotencyKey());
  }, [open, form]);

  const variables = useMemo(() => Object.entries(definition.variables || {}), [definition.variables]);

  const handleOk = async () => {
    let inputs: Record<string, unknown>;
    let key: string;
    try {
      // The form stays mounted even without workflow variables. It contains the idempotency key, and the validated inputs are then {}.
      const { __idem, ...raw } = await form.validateFields();
      if (!ownsForm()) return;
      inputs = { ...raw };
      key = __idem ?? '';
      // JSON input is text in the form. Parse it before submission and treat blank text as an omitted value.
      for (const [name, spec] of variables) {
        if (spec.type !== 'json') continue;
        const value = inputs[name];
        if (typeof value === 'string') {
          inputs[name] = value.trim() ? JSON.parse(value) : undefined;
        }
      }
    } catch (error) {
      if (!ownsForm()) return;
      message.error(
        isValidationRejection(error) ? t('workflow.trigger.validationFailed') : t('workflow.trigger.failed'),
      );
      return;
    }
    try {
      await onSubmit(inputs, key);
    } catch {
      if (ownsForm()) message.warning(t('workflow.trigger.outcomeUnknown'));
    }
  };

  return (
    <Modal
      title={<Space>{t('workflow.trigger.title', { name: workflowName })}{version != null && <Tag>{t('workflow.list.col.version')}: v{version}</Tag>}</Space>}
      open={open}
      onCancel={onCancel}
      onOk={() => void handleOk()}
      confirmLoading={loading}
      okText={t('workflow.trigger.submit')}
      cancelText={t('common.cancel')}
      width={560}
    >
      <Form form={form} layout="vertical" requiredMark="optional">
        {variables.length === 0 && (
          <Alert type="info" showIcon message={t('workflow.trigger.noVariables')} />
        )}
        {variables.map(([name, spec]) => (
          <Form.Item
            key={name}
            name={name}
            data-testid={`trigger-variable-${name}`}
            label={
              <Space size={6} wrap>
                <span>{spec.label || name}</span>
                {spec.label && spec.label !== name && <Text code>{name}</Text>}
                <Tag>{spec.type}</Tag>
                {spec.required && <Tag color="red">{t('workflow.trigger.required')}</Tag>}
              </Space>
            }
            tooltip={spec.description}
            rules={[
              { required: spec.required, message: t('workflow.trigger.required') },
              ...(spec.type === 'json'
                ? [
                    {
                      validator: (_rule: unknown, value: unknown) => {
                        if (typeof value !== 'string' || !value.trim()) return Promise.resolve();
                        try {
                          JSON.parse(value);
                          return Promise.resolve();
                        } catch {
                          return Promise.reject(new Error(t('workflow.trigger.invalidJson')));
                        }
                      },
                    },
                  ]
                : []),
            ]}
            initialValue={spec.type === 'json' ? jsonInitialValue(spec.default) : spec.default}
          >
            {spec.type === 'string' && (spec.options?.length ?? 0) > 0 ? (
              <Select
                options={(spec.options || []).map((option) => ({ value: option, label: option }))}
                showSearch
                optionFilterProp="label"
                placeholder={spec.description || t('workflow.trigger.selectPlaceholder')}
              />
            ) : spec.type === 'number' ? (
              <InputNumber style={{ width: '100%' }} />
            ) : spec.type === 'boolean' ? (
              <Switch />
            ) : spec.type === 'json' ? (
              <Input.TextArea rows={4} style={{ fontFamily: 'monospace', fontSize: 12 }} />
            ) : (
              <Input />
            )}
          </Form.Item>
        ))}
        <Form.Item
          label={t('workflow.trigger.idempotencyKey')}
          tooltip={t('workflow.trigger.idempotencyHint')}
          required
          style={{ marginTop: 8 }}
        >
          <Space.Compact style={{ width: '100%' }}>
            <Form.Item
              name="__idem"
              noStyle
              initialValue={newIdempotencyKey()}
              rules={[{ required: true, message: t('workflow.trigger.required') }]}
            >
              <Input />
            </Form.Item>
            <Button icon={<ReloadOutlined />} onClick={() => form.setFieldValue('__idem', newIdempotencyKey())} />
          </Space.Compact>
        </Form.Item>
      </Form>
    </Modal>
  );
};

/* Three draft conflict choices, without an automatic merge (design §4.3) */

export interface VersionConflictModalProps {
  open: boolean;
  target: import('../api').DraftToken | null;
  onCancel: () => void;
  onOverwrite: () => void;
  onSaveCopy: () => void;
  onDiscard: () => void;
  busy: boolean;
}

export const VersionConflictModal: React.FC<VersionConflictModalProps> = ({
  open, target, onCancel, onOverwrite, onSaveCopy, onDiscard, busy,
}) => {
  const { t } = useTranslation();
  return (
    <Modal
      title={t('workflow.conflict.title')}
      open={open}
      onCancel={onCancel}
      footer={<Button onClick={onCancel}>{t('common.cancel')}</Button>}
      width={560}
    >
      <Alert type="warning" showIcon message={t('workflow.conflict.message')} style={{ marginBottom: 16 }} />
      {target && <Alert type="info" style={{ marginBottom: 16 }} message={`${t('workflow.conflict.draftId')}: ${target.draftId} · ${t('workflow.conflict.baseVersion')}: ${target.baseVersion}`} description={`SHA-256: ${target.definitionSha256}`} />}
      <Space direction="vertical" style={{ width: '100%' }}>
        <Button block type="primary" loading={busy} disabled={!target || busy} onClick={onOverwrite}>
          {t('workflow.conflict.overwrite')}
        </Button>
        <Button block disabled={busy} onClick={onSaveCopy}>
          {t('workflow.conflict.saveCopy')}
        </Button>
        <Button block danger disabled={busy} onClick={onDiscard}>
          {t('workflow.conflict.discard')}
        </Button>
      </Space>
    </Modal>
  );
};

/* Edit an edge condition by double-clicking the edge */

export interface EdgeEditModalProps {
  open: boolean;
  edge: {
    id: string;
    from: string;
    to: string;
    sourceHandle?: string | null;
    condition?: string;
    onUpstreamFailure?: 'abort' | 'skip' | 'partial';
  } | null;
  nodes: WorkflowNode[];
  onCancel: () => void;
  onSave: (edgeId: string, patch: { condition?: string; onUpstreamFailure?: 'abort' | 'skip' | 'partial' }) => void;
}

export const EdgeEditModal: React.FC<EdgeEditModalProps> = (props) =>
  props.open && props.edge ? <EdgeEditor key={props.edge.id} {...props} /> : null;

const EdgeEditor: React.FC<EdgeEditModalProps> = ({ open, edge, nodes, onCancel, onSave }) => {
  const { t } = useTranslation();
  const [condition, setCondition] = useState(edge?.condition || '');
  const [onUpstreamFailure, setOnUpstreamFailure] = useState<'abort' | 'skip' | 'partial'>(edge?.onUpstreamFailure || 'skip');

  const sourceNode = nodes.find((n) => n.key === edge?.from);
  const sourceType = sourceNode?.type;
  // sourceHandle controls condition IF/ELSE branches and classifier class/default branches (§2.2).
  // Show the branch directly so users do not have to enter a second expression or class.
  const conditionGated = sourceType === 'condition';
  const classifierGated = sourceType === 'classifier';
  const branchGated = conditionGated || classifierGated;
  const handleCount = sourceNode ? sourceHandlesForNode(sourceNode).length : 1;
  const branchLabel = edge?.sourceHandle || (classifierGated ? 'default' : 'true');

  return (
    <Modal
      title={t('workflow.edge.title', { from: edge?.from, to: edge?.to })}
      open={open}
      onCancel={onCancel}
      onOk={() =>
        edge &&
        onSave(edge.id, {
          condition: branchGated ? undefined : condition.trim() || undefined,
          onUpstreamFailure,
        })
      }
      okText={t('common.save')}
      cancelText={t('common.cancel')}
    >
      {conditionGated && (
        <Alert
          type="info"
          showIcon
          message={t('workflow.edge.conditionGatedTitle')}
          description={
            <Space direction="vertical" size={4}>
              <span>{t('workflow.edge.conditionGatedDesc')}</span>
              <Space size={6}>
                <span>{t('workflow.edge.sourceBranch')}:</span>
                <Tag color={edge?.sourceHandle === 'false' ? 'orange' : 'green'}>
                  {edge?.sourceHandle === 'false' ? 'ELSE' : 'IF'}
                </Tag>
                <Text code>{branchLabel}</Text>
              </Space>
            </Space>
          }
          style={{ marginBottom: 12 }}
        />
      )}
      {classifierGated && (
        <Alert
          type="info"
          showIcon
          message={t('workflow.edge.classifierGatedTitle')}
          description={
            <Space direction="vertical" size={4}>
              <span>{t('workflow.edge.classifierGatedDesc')}</span>
              <Space size={6}>
                <span>{t('workflow.edge.sourceBranch')}:</span>
                <Tag color={branchLabel === 'default' ? 'default' : 'blue'}>{branchLabel}</Tag>
              </Space>
            </Space>
          }
          style={{ marginBottom: 12 }}
        />
      )}
      {!branchGated && (
        <Alert type="info" showIcon message={t('workflow.edge.conditionHint')} style={{ marginBottom: 12 }} />
      )}
      <Form layout="vertical">
        {!branchGated && (
          <Form.Item
            label={t('workflow.edge.condition')}
            tooltip={t('workflow.edge.conditionHint')}
            extra={handleCount > 1 ? t('workflow.edge.dualHandleHint') : undefined}
          >
            <Input
              value={condition}
              onChange={(event) => setCondition(event.target.value)}
              placeholder="nodes.n1.output.count > 0"
              style={{ fontFamily: 'monospace' }}
              aria-label={t('workflow.edge.condition')}
            />
          </Form.Item>
        )}
        <Form.Item label={t('workflow.edge.onUpstreamFailure')}>
          <Select
            value={onUpstreamFailure}
            onChange={(value) => setOnUpstreamFailure(value)}
            options={[
              { value: 'skip', label: 'skip' },
              { value: 'abort', label: 'abort' },
              { value: 'partial', label: 'partial' },
            ]}
          />
        </Form.Item>
      </Form>
    </Modal>
  );
};
