import React, { useMemo } from 'react';
import { Button, Tag, Space, theme } from 'antd';
import {
  CheckCircleOutlined, CloseCircleOutlined, LoadingOutlined,
  ClockCircleOutlined, PauseCircleOutlined, QuestionCircleOutlined,
} from '@ant-design/icons';
import {
  ReactFlow, Background, Controls,
  type Node, type Edge, Position,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { useTranslation } from 'react-i18next';
import type { ExecutionPlan } from '../../../types';
import { computeDepthMap, groupByDepth } from '../../../utils/dagDepth';

interface DagPlanViewProps {
  plan: ExecutionPlan;
  currentStepIndex: number;
  checkpointSteps: ReadonlySet<number>;
  onApproveCheckpoint: (stepIndex: number) => void;
  onRejectCheckpoint: (stepIndex: number) => void;
  checkpointLoading?: number | null;
}

type ThemeToken = ReturnType<typeof theme.useToken>['token'];

const buildStatusConfig = (token: ThemeToken): Record<string, { color: string; icon: React.ReactNode }> => ({
  pending:          { color: token.colorTextQuaternary, icon: <ClockCircleOutlined /> },
  running:          { color: token.colorPrimary, icon: <LoadingOutlined spin /> },
  completed:        { color: token.colorSuccess, icon: <CheckCircleOutlined /> },
  failed:           { color: token.colorError, icon: <CloseCircleOutlined /> },
  skipped:          { color: token.colorWarning, icon: <QuestionCircleOutlined /> },
  waiting_approval: { color: token.colorInfo, icon: <PauseCircleOutlined /> },
});

const DagPlanView: React.FC<DagPlanViewProps> = ({
  plan, currentStepIndex, checkpointSteps,
  onApproveCheckpoint, onRejectCheckpoint, checkpointLoading,
}) => {
  const { token } = theme.useToken();
  const statusConfig = useMemo(() => buildStatusConfig(token), [token]);
  const { t } = useTranslation();

  const { nodes, edges } = useMemo(() => {
    const steps = plan.steps;
    const nodeList: Node[] = [];
    const edgeList: Edge[] = [];

    // Calculate depth from dependsOn using the same src/utils/dagDepth.ts implementation as the workflow canvas.
    const depthMap = computeDepthMap(
      steps.map((s) => String(s.index)),
      steps.flatMap((s) => (s.dependsOn || []).map((d) => ({ from: String(d), to: String(s.index) })))
    );

    // Group by depth layer
    const layers = groupByDepth(
      steps.map((s) => String(s.index)),
      depthMap
    );

    const X_GAP = 280;
    const Y_GAP = 100;

    steps.forEach(step => {
      const key = String(step.index);
      const depth = depthMap.get(key) || 0;
      const layerNodes = layers.get(depth) || [];
      const posInLayer = layerNodes.indexOf(key);

      const status = step.status || (step.index < currentStepIndex ? 'completed'
        : step.index === currentStepIndex ? 'running' : 'pending');
      const statusConf = statusConfig[status] || statusConfig.pending;
      const isCheckpoint = step.checkpoint && checkpointSteps.has(step.index);

      nodeList.push({
        id: String(step.index),
        position: { x: depth * X_GAP, y: posInLayer * Y_GAP },
        data: {
          label: (
            <div style={{ padding: 8, minWidth: 180 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 4, marginBottom: 4 }}>
                {statusConf.icon}
                <strong>#{step.index}</strong>
                {step.agent && <Tag style={{ marginRight: 0 }}>{step.agent}</Tag>}
              </div>
              <div style={{ fontSize: 12, marginBottom: step.checkpoint ? 6 : 0 }}>
                {step.description}
              </div>
              {step.condition && (
                <div style={{ fontSize: 12, color: token.colorTextSecondary }}>
                  {t('dag.step.condition')}: {step.condition}
                </div>
              )}
              {isCheckpoint && (
                <Space style={{ marginTop: 4 }}>
                  <Button
                    size="small" type="primary"
                    loading={checkpointLoading === step.index}
                    onClick={(e) => { e.stopPropagation(); onApproveCheckpoint(step.index); }}
                  >
                    {t('dag.checkpoint.approve')}
                  </Button>
                  <Button
                    size="small" danger
                    loading={checkpointLoading === step.index}
                    onClick={(e) => { e.stopPropagation(); onRejectCheckpoint(step.index); }}
                  >
                    {t('dag.checkpoint.reject')}
                  </Button>
                </Space>
              )}
            </div>
          ),
        },
        sourcePosition: Position.Right,
        targetPosition: Position.Left,
        style: {
          border: `2px solid ${statusConf.color}`,
          borderRadius: token.borderRadius,
          background: token.colorBgContainer,
          padding: 0,
        },
      });

      // Edges from dependsOn
      if (step.dependsOn) {
        step.dependsOn.forEach(dep => {
          edgeList.push({
            id: `e${dep}-${step.index}`,
            source: String(dep),
            target: String(step.index),
            animated: status === 'running',
            style: {
              stroke: step.condition ? token.colorWarning : token.colorPrimary,
              strokeDasharray: step.condition ? '5 5' : undefined,
            },
            label: step.condition ? step.condition : undefined,
            labelStyle: { fontSize: 12 },
          });
        });
      }
    });

    return { nodes: nodeList, edges: edgeList };
  }, [plan, currentStepIndex, checkpointSteps, checkpointLoading, token, statusConfig, t, onApproveCheckpoint, onRejectCheckpoint]);

  return (
    <div style={{ width: '100%', height: 400, border: `1px solid ${token.colorBorderSecondary}`, borderRadius: token.borderRadius }}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        fitView
        attributionPosition="bottom-left"
        nodesDraggable={false}
        nodesConnectable={false}
        elementsSelectable={false}
      >
        <Background />
        <Controls />
      </ReactFlow>
    </div>
  );
};

export default DagPlanView;
