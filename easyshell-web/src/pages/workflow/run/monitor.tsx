import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useParams } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Drawer,
  Empty,
  Popconfirm,
  Row,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
  message,
} from 'antd';
import { ArrowLeftOutlined, ReloadOutlined, StopOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import { theme } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { cancelWorkflowRun, getWorkflowRun, getWorkflowVersion, testRunNode } from '../api';
import { useVerifiedSession } from '../../../contexts/verifiedSession';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';
import { useWorkflowOwner } from '../useWorkflowOwner';
import type { WorkflowDefinition, WorkflowNodeRun, WorkflowRunDetail, WorkflowTestRun } from '../types';
import { definitionToFlow } from '../graph';
import { nodeRunStatusMap } from '../status';
import { useListTools } from '../../../components/common/useListTools';
import { formatDateTime } from '../../../utils/format';
import WorkflowCanvas, { type WorkflowCanvasNodeClick } from '../editor/canvas/WorkflowCanvas';
import RunLogPanel from './RunLogPanel';
import '../workflow.css';

const { Title, Text } = Typography;

const TERMINAL = ['succeeded', 'failed', 'cancelled', 'timeout', 'interrupted'];

/**
 * Read-only run graph. Use the same depth layout as DagPlanView and color
 * nodes using their run statuses: pending, running, succeeded, failed, skipped, or suspended.
 */
const WorkflowRunMonitorPage: React.FC = () => {
  const { runId } = useParams<{ runId: string }>();
  const session = useVerifiedSession();
  return session && runId ? <RunMonitor key={`${session.epoch}:${session.userId}:${runId}`} runId={runId} epoch={session.epoch} /> : null;
};

function RunMonitor({ runId, epoch }: { runId: string; epoch: number }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();

  const [detail, setDetail] = useState<WorkflowRunDetail | null>(null);
  const [version, setVersion] = useState<{ workflowId: number; versionId: number; definition: WorkflowDefinition | null }>();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [inspectedNodeRun, setInspectedNodeRun] = useState<WorkflowNodeRun | null>(null);
  const [onlyFailed, setOnlyFailed] = useState(false);
  const cancelling = useRef(false);
  const [cancelPending, setCancelPending] = useState(false);
  const ownsRun = useWorkflowOwner();
  const ownsControl = useWorkflowOwner(detail?.run.versionId);
  const view = useMemo(() => ({ epoch, runId }), [epoch, runId]);
  const read = useChatRead(view);
  const request = useRef<AbortController | null>(null);
  useLayoutEffect(() => () => { request.current?.abort(); }, []);
  const load = useCallback((reason: ChatReadReason) => read(async current => {
    const controller = new AbortController();
    request.current = controller;
    setLoading(true);
    setError(null);
    try {
      const res = await getWorkflowRun(runId, controller.signal);
      if (!current()) return;
      if (res.code === 200 && res.data?.run.id === runId && res.data.nodeRuns.every(node => node.runId === runId)) {
        setDetail(res.data);
        // A refresh can remove an attempt. Never leave the drawer showing an
        // object that is no longer part of the loaded run snapshot.
        setInspectedNodeRun((current) => {
          if (!current) return null;
          return res.data?.nodeRuns?.find((nodeRun) => nodeRun.id === current.id && nodeRun.nodeKey === current.nodeKey && nodeRun.attempt === current.attempt) || null;
        });
      } else {
        setDetail(null);
        setInspectedNodeRun(null);
        setError(res.code === 404 ? '404' : res.code === 403 ? '403' : 'unavailable');
      }
    } catch {
      if (!current()) return;
      setDetail(null);
      setInspectedNodeRun(null);
      setError('unavailable');
    } finally {
      if (current()) setLoading(false);
    }
  }, reason), [read, runId]);
  useVisibleChatPoll(load, error || (detail && TERMINAL.includes(detail.run.status)) ? null : 3000);

  // Load the immutable definition by run.workflowId and run.versionId so the canvas can draw the edges.
  const workflowId = detail?.run.workflowId;
  const versionId = detail?.run.versionId;
  const definition = version && version.workflowId === workflowId && version.versionId === versionId ? version.definition : undefined;
  useEffect(() => {
    if (!workflowId || !versionId) return;
    const controller = new AbortController();
    const complete = (definition: WorkflowDefinition | null) => {
      if (ownsRun() && !controller.signal.aborted) setVersion({ workflowId, versionId, definition });
    };
    getWorkflowVersion(workflowId, versionId, controller.signal).then(res => {
      complete(res.code === 200 && res.data?.id === versionId ? res.data.definition : null);
    }).catch(() => complete(null));
    return () => controller.abort();
  }, [workflowId, versionId, ownsRun]);

  const statuses = useMemo(() => {
    const map: Record<string, string> = {};
    for (const nodeRun of detail?.nodeRuns || []) map[nodeRun.nodeKey] = nodeRun.status;
    return map;
  }, [detail?.nodeRuns]);

  const { nodes, edges } = useMemo(() => {
    if (!definition) return { nodes: [], edges: [] };
    const flow = definitionToFlow(definition);
    const nodeRunByKey = new Map<string, WorkflowNodeRun>();
    for (const nodeRun of detail?.nodeRuns || []) nodeRunByKey.set(nodeRun.nodeKey, nodeRun);
    return {
      nodes: flow.nodes.map((node) => ({
        ...node,
        data: {
          ...node.data,
          nodeRunId: nodeRunByKey.get(node.id)?.id,
          status: statuses[node.id] || 'pending',
        },
      })),
      edges: flow.edges,
    };
  }, [definition, detail?.nodeRuns, statuses]);

  const openNodeRun = useCallback((nodeRun: WorkflowNodeRun | null) => {
    setInspectedNodeRun(nodeRun);
  }, []);

  const openNodeRunFromCanvas = useCallback((payload: WorkflowCanvasNodeClick) => {
    const nodeRuns = detail?.nodeRuns || [];
    const nodeRun = payload.nodeRunId
      ? nodeRuns.find((candidate) => candidate.id === payload.nodeRunId)
      : nodeRuns.filter((candidate) => candidate.nodeKey === payload.nodeKey).length === 1
        ? nodeRuns.find((candidate) => candidate.nodeKey === payload.nodeKey)
        : undefined;
    openNodeRun(nodeRun || null);
  }, [detail?.nodeRuns, openNodeRun]);

  const visibleNodeRuns = useMemo(
    () => (detail?.nodeRuns || []).filter((nodeRun) => !onlyFailed || nodeRun.status === 'failed'),
    [detail?.nodeRuns, onlyFailed]
  );

  const nodeTools = useListTools(visibleNodeRuns, [
    { key: 'nodeKey', label: t('workflow.run.col.nodeKey'), value: node => node.nodeKey },
    { key: 'nodeType', label: t('workflow.run.col.nodeType'), value: node => t(`workflow.node.type.${node.nodeType}`) },
    { key: 'status', label: t('common.status'), value: node => node.status,
      options: Object.entries(nodeRunStatusMap).map(([value, entry]) => ({ value, label: t(entry.text) })) },
    { key: 'attempt', label: t('workflow.run.col.attempt'), value: node => node.attempt },
    { key: 'taskId', label: t('workflow.run.col.task'), value: node => node.taskId },
    { key: 'errorMessage', label: t('workflow.run.col.error'), value: node => node.errorMessage },
    { key: 'createdAt', label: t('common.createdAt'), value: node => node.createdAt, date: true },
  ]);
  const nodeColumns: ColumnsType<WorkflowNodeRun> = useMemo(
    () => [
      {
        title: t('workflow.run.col.nodeKey'),
        dataIndex: 'nodeKey',
        key: 'nodeKey',
        width: 160,
        render: (key: string) => <Typography.Text code>{key}</Typography.Text>,
      },
      {
        title: t('workflow.run.col.nodeType'),
        dataIndex: 'nodeType',
        key: 'nodeType',
        width: 120,
        render: (type: string) => t(`workflow.node.type.${type}`),
      },
      {
        title: t('common.status'),
        dataIndex: 'status',
        key: 'status',
        width: 120,
        render: (status: WorkflowNodeRun['status']) => {
          const mapped = nodeRunStatusMap[status] || nodeRunStatusMap.pending;
          return <Tag color={mapped.color}>{t(mapped.text)}</Tag>;
        },
      },
      { title: t('workflow.run.col.attempt'), dataIndex: 'attempt', key: 'attempt', width: 80 },
      {
        title: t('workflow.run.col.task'),
        dataIndex: 'taskId',
        key: 'taskId',
        width: 220,
        render: (taskId: string | null) =>
          taskId ? (
            <Typography.Link href={`/task?taskId=${taskId}`}>{taskId.slice(0, 12)}…</Typography.Link>
          ) : (
            '-'
          ),
      },
      {
        title: t('workflow.run.col.error'),
        dataIndex: 'errorMessage',
        key: 'errorMessage',
        ellipsis: true,
        render: (value: string | null) => (value ? <Text type="danger">{value}</Text> : '-'),
      },
      {
        title: t('common.createdAt'),
        dataIndex: 'createdAt',
        key: 'createdAt',
        width: 170,
        render: (value: string) => (value ? formatDateTime(value) : '-'),
      },
    ],
    [t]
  );

  if ((loading && !detail) || (detail && detail.run.id !== runId)) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 160 }}>
        <Spin size="large" />
      </div>
    );
  }

  if (error) {
    return (
      <div style={{ padding: 16 }}>
        {error === '403' ? (
          <Alert type="error" showIcon message={t('workflow.error.403')} description={t('workflow.error.403Desc')} />
        ) : error === '404' ? (
          <Alert type="error" showIcon message={t('workflow.error.run404')} description={t('workflow.error.404Desc')} />
        ) : (
          <Alert type="error" showIcon message={t('workflow.run.detailUnavailable')} />
        )}
      </div>
    );
  }

  if (!detail) return null;
  const run = detail.run;
  const running = detail.nodeRuns.filter(n => n.status === 'running').map(n => n.nodeKey);
  const announcement = running.length
    ? t('workflow.run.ariaRunning', { nodes: running.join(', ') })
    : t('workflow.run.ariaStatus', { status: t(`workflow.nodeStatus.${run.status}`) });

  return (
    <div style={{ padding: 16 }}>
      <Card size="small" style={{ marginBottom: 12 }} styles={{ body: { padding: '12px 16px' } }}>
        <Row gutter={[12, 12]} align="middle">
          <Col flex="auto">
            <Space size={12} wrap>
              <Button icon={<ArrowLeftOutlined />} onClick={() => window.history.back()} />
              <Title level={5} style={{ margin: 0, color: token.colorText }}>
                {t('workflow.run.title')} · <Typography.Text code style={{ fontSize: 13 }}>{run.id}</Typography.Text>
              </Title>
              <Tag color={runStatusColor(run.status)}>{t(`workflow.nodeStatus.${run.status}`)}</Tag>
              <Text type="secondary" style={{ fontSize: 12 }}>
                {t('workflow.run.col.version')}: v{run.versionNo}
              </Text>
            </Space>
          </Col>
          <Col>
            <Space>
              <Button icon={<ReloadOutlined />} loading={loading} onClick={() => void load('invalidate')}>
                {t('common.refresh')}
              </Button>
              {!TERMINAL.includes(run.status) && (
                <Popconfirm
                  title={t('workflow.run.cancelConfirm')}
                  description={t('workflow.run.cancelHint')}
                  okText={t('common.confirm')}
                  cancelText={t('common.cancel')}
                  okButtonProps={{ danger: true }}
                  disabled={cancelPending || run.cancelRequested}
                  onConfirm={async () => {
                    if (!ownsControl() || cancelling.current || run.cancelRequested) return;
                    cancelling.current = true;
                    setCancelPending(true);
                    try {
                      const res = await cancelWorkflowRun(run.id);
                      if (!ownsControl()) return;
                      if (res.code === 200 && res.data?.id === runId) {
                        message.success(t('workflow.run.cancelRequested'));
                        await load('invalidate');
                      } else message.error(res.message || t('workflow.run.cancelFailed'));
                    } catch {
                      if (ownsControl()) message.error(t('workflow.run.cancelFailed'));
                    } finally {
                      cancelling.current = false;
                      if (ownsRun()) setCancelPending(false);
                    }
                  }}
                >
                  <Button danger disabled={cancelPending || run.cancelRequested} icon={<StopOutlined />}>
                    {t('workflow.run.cancel')}
                  </Button>
                </Popconfirm>
              )}
            </Space>
          </Col>
        </Row>
      </Card>

      <Row gutter={[12, 12]}>
        <Col flex="auto">
          <Card
            size="small"
            title={t('workflow.run.canvasTitle')}
            styles={{ body: { padding: 0, height: 460 } }}
          >
            {definition ? (
              <WorkflowCanvas
                nodes={nodes}
                edges={edges}
                onNodesChange={() => undefined}
                onEdgesChange={() => undefined}
                onConnect={() => undefined}
                connectionContext={{ nodes: definition.nodes, edges: definition.edges }}
                onDropNode={() => undefined}
                onMoveNodes={() => undefined}
                onRequestDelete={() => undefined}
                onCopyNodes={() => undefined}
                onPasteNodes={() => undefined}
                onDuplicateNodes={() => undefined}
                onSelectionChange={() => undefined}
                onNodeClick={openNodeRunFromCanvas}
                onOpenNodeConfig={() => undefined}
                onEditEdge={() => undefined}
                onUndo={() => undefined}
                onRedo={() => undefined}
                onSave={() => undefined}
                readOnly
                statuses={statuses}
              />
            ) : definition === null || !workflowId || !versionId ? (
              <Alert type="warning" showIcon message={t('workflow.run.detailUnavailable')} />
            ) : (
              <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 120 }}>
                <Spin />
              </div>
            )}
          </Card>
        </Col>
      </Row>

      {/* Announce run status changes using a polite live region. */}
      <div role="status" aria-live="polite" className="wf-sr-only" data-testid="run-announcer">
        {announcement}
      </div>

      <Row gutter={[12, 12]} style={{ marginTop: 12 }} className="wf-run-detail-row">
        <Col xs={24} lg={12} className="wf-run-detail-col">
          <Card
            size="small"
            title={t('workflow.run.nodes')}
            className="wf-run-detail-card"
            styles={{ body: { padding: 0 } }}
            extra={
              <Select
                size="small"
                value={onlyFailed ? 'failed' : 'all'}
                onChange={(value) => setOnlyFailed(value === 'failed')}
                options={[
                  { value: 'all', label: t('workflow.run.filter.all') },
                  { value: 'failed', label: t('workflow.run.filter.failed') },
                ]}
                aria-label={t('workflow.run.filter.label')}
                style={{ width: 130 }}
              />
            }
          >
            {nodeTools.toolbar}
            <Table<WorkflowNodeRun>
              columns={nodeColumns.map(item => ({ ...item, ...nodeTools.column(String(item.key)) }))}
              dataSource={nodeTools.rows}
              rowKey="id"
              size="small"
              pagination={false}
              scroll={{ x: 900 }}
              onRow={(record) => ({
                onClick: () => {
                  openNodeRun(record);
                },
                style: { cursor: 'pointer' },
              })}
              locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('workflow.run.filter.empty')} /> }}
            />
          </Card>
        </Col>
        <Col xs={24} lg={12} className="wf-run-detail-col">
          <div className="wf-run-detail-side">
            <Card size="small" title={t('workflow.run.info')} className="wf-run-detail-card">
              <Descriptions size="small" column={1}>
                <Descriptions.Item label={t('workflow.run.col.trigger')}>
                  {t(`workflow.run.trigger.${run.triggerType}`)}
                </Descriptions.Item>
                <Descriptions.Item label={t('workflow.run.input')}>
                  {run.input == null ? t('workflow.run.dataUnavailable') : <pre className="wf-inline-json">{JSON.stringify(run.input, null, 2)}</pre>}
                </Descriptions.Item>
                <Descriptions.Item label={t('workflow.run.variables')}>
                  {run.variablesTruncated && <Tag color="orange">{t('workflow.run.variablesTruncated')}</Tag>}
                  {run.variables == null ? t('workflow.run.dataUnavailable') : <pre className="wf-inline-json">{JSON.stringify(run.variables, null, 2)}</pre>}
                </Descriptions.Item>
                <Descriptions.Item label={t('workflow.run.output')}>
                  {run.output ? (
                    <pre className="wf-inline-json">{JSON.stringify(run.output, null, 2)}</pre>
                  ) : (
                    t('workflow.run.dataUnavailable')
                  )}
                </Descriptions.Item>
                {run.errorMessage && (
                  <Descriptions.Item label={t('workflow.run.col.error')}>
                    <Text type="danger">{visibleError(t, run.errorMessage, t('common.operationFailed'))}</Text>
                  </Descriptions.Item>
                )}
              </Descriptions>
            </Card>
            <Card size="small" title={t('workflow.run.logs')} className="wf-run-detail-card wf-run-log-card">
              <div className="wf-run-log-body">
                <RunLogPanel key={run.id} runId={run.id} active={!TERMINAL.includes(run.status)} />
              </div>
            </Card>
          </div>
        </Col>
      </Row>

      <Drawer
        title={t('workflow.run.inspector.title')}
        open={!!inspectedNodeRun}
        onClose={() => openNodeRun(null)}
        width={520}
        styles={{ body: { padding: 0 } }}
      >
        {inspectedNodeRun && (
          <div className="wf-run-inspector" data-testid="run-node-inspector">
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label={t('workflow.run.col.nodeKey')}>
                <Text code>{inspectedNodeRun.nodeKey}</Text>
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.col.nodeType')}>
                {t(`workflow.node.type.${inspectedNodeRun.nodeType}`)}
              </Descriptions.Item>
              <Descriptions.Item label={t('common.status')}>
                <Tag color={nodeRunStatusMap[inspectedNodeRun.status]?.color}>
                  {t(nodeRunStatusMap[inspectedNodeRun.status]?.text || 'workflow.nodeStatus.pending')}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.col.attempt')}>{inspectedNodeRun.attempt}</Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.col.task')}>
                {inspectedNodeRun.taskId ? (
                  <Typography.Link href={`/task?taskId=${inspectedNodeRun.taskId}`}>{inspectedNodeRun.taskId}</Typography.Link>
                ) : (
                  '-'
                )}
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.inspector.input')}>
                {inspectedNodeRun.input == null ? t('workflow.run.dataUnavailable') : <pre className="wf-inline-json">{JSON.stringify(inspectedNodeRun.input, null, 2)}</pre>}
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.inspector.output')}>
                {inspectedNodeRun.output?._outputState === 'preview' && <Alert type="warning" showIcon message={t('workflow.run.outputPreview')} />}
                {inspectedNodeRun.output?._outputState === 'damaged' ? <Alert type="error" showIcon message={t('workflow.run.outputDamaged')} />
                  : inspectedNodeRun.output == null ? t('workflow.run.dataUnavailable') : <pre className="wf-inline-json">{JSON.stringify(inspectedNodeRun.output, null, 2)}</pre>}
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.col.error')}>
                {inspectedNodeRun.errorMessage
                  ? <Text type="danger">{visibleError(t, inspectedNodeRun.errorMessage, t('common.operationFailed'))}</Text> : '-'}
              </Descriptions.Item>
              <Descriptions.Item label={t('workflow.run.inspector.warning')}>
                {inspectedNodeRun.warningMessage
                  ? <Text type="warning">{visibleError(t, inspectedNodeRun.warningMessage, t('workflow.run.inspector.warning'))}</Text> : '-'}
              </Descriptions.Item>
            </Descriptions>

            <NodeTest key={inspectedNodeRun.id} runId={runId} nodeKey={inspectedNodeRun.nodeKey} />
          </div>
        )}
      </Drawer>
    </div>
  );
}

function NodeTest({ runId, nodeKey }: { runId: string; nodeKey: string }) {
  const { t } = useTranslation();
  const ownsAttempt = useWorkflowOwner();
  const pending = useRef(false);
  const [testRunning, setTestRunning] = useState(false);
  const [testResult, setTestResult] = useState<WorkflowTestRun | null>(null);
  const [testError, setTestError] = useState<string | null>(null);
  const runNodeTest = async () => {
    if (pending.current || !ownsAttempt()) return;
    pending.current = true;
    setTestRunning(true);
    setTestError(null);
    setTestResult(null);
    try {
      const res = await testRunNode(runId, nodeKey);
      if (!ownsAttempt()) return;
      if (res.code === 200 && res.data?.nodeKey === nodeKey) setTestResult(res.data);
      else setTestError(res.code === 403 ? t('workflow.run.detailUnavailable') : (res.message || t('workflow.run.testRunFailed')));
    } catch {
      if (ownsAttempt()) setTestError(t('workflow.run.testRunFailed'));
    } finally {
      pending.current = false;
      if (ownsAttempt()) setTestRunning(false);
    }
  };
  return (
    <div className="wf-run-test">
      <Space>
        <Button type="primary" icon={<ThunderboltOutlined />} loading={testRunning}
          onClick={() => void runNodeTest()} data-testid="run-node-test">
          {t('workflow.run.inspector.testRun')}
        </Button>
        <Text type="secondary" style={{ fontSize: 12 }}>{t('workflow.run.inspector.testRunHint')}</Text>
      </Space>
      {testError && <Alert style={{ marginTop: 10 }} type="error" showIcon message={testError} />}
      {testResult && (
        <div className="wf-test-result" data-testid="run-node-test-result">
          {testResult.status === 'incomplete' && <Alert type="warning" showIcon title={t('workflow.run.previewIncomplete')} />}
          <Descriptions size="small" column={1} bordered title={t('workflow.run.inspector.testResult')}>
            <Descriptions.Item label={t('workflow.run.inspector.testStatus')}>
              <Tag color={testResult.status === 'ok' ? 'green' : testResult.status === 'blocked' ? 'red' : 'warning'}>
                {t(testResult.status === 'ok' ? 'common.success'
                  : testResult.status === 'blocked' ? 'errors.WORKFLOW_RISK_BLOCKED' : 'workflow.run.inspector.warning')}
              </Tag>
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.riskLevel')}>
              {testResult.riskLevel || '-'}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.riskPolicy')}>
              {testResult.riskPolicy || '-'}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.conditionResult')}>
              {testResult.conditionResult == null ? '-' : t(testResult.conditionResult ? 'common.yes' : 'common.no')}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.targetCount')}>
              {testResult.targetAgentCount ?? '-'}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.renderedScript')}>
              {testResult.renderedScript ? <pre className="wf-inline-json">{testResult.renderedScript}</pre> : '-'}
            </Descriptions.Item>
            <Descriptions.Item label={t('workflow.run.inspector.warnings')}>
              {testResult.warnings && testResult.warnings.length > 0 ? (
                <Space direction="vertical" size={2}>
                  {[...new Set(testResult.warnings)].map((warning, index) => (
                    <Text key={index} type="warning">
                      {visibleError(t, warning, t('workflow.run.inspector.warning'))}
                    </Text>
                  ))}
                </Space>
              ) : '-'}
            </Descriptions.Item>
          </Descriptions>
        </div>
      )}
    </div>
  );
}

function runStatusColor(status: string): string {
  const mapped = { pending: 'default', running: 'processing', succeeded: 'success', failed: 'error', cancelled: 'default', timeout: 'warning', waiting: 'purple', queued: 'default', interrupted: 'warning' } as Record<string, string>;
  return mapped[status] || 'default';
}

export default WorkflowRunMonitorPage;
