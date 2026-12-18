import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ReactFlow,
  ReactFlowProvider,
  Background,
  Controls,
  MiniMap,
  Handle,
  Panel,
  Position,
  ViewportPortal,
  useReactFlow,
  useNodeConnections,
  SelectionMode,
  type Connection,
  type EdgeMouseHandler,
  type IsValidConnection,
  type NodeMouseHandler,
  type OnNodesChange,
  type OnEdgesChange,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '../../../../theme/reactflow.css';
import { Badge, message } from 'antd';
import {
  AuditOutlined,
  BranchesOutlined,
  ClockCircleOutlined,
  CodeOutlined,
  MessageOutlined,
  NotificationOutlined,
  PlayCircleOutlined,
  RobotOutlined,
  StopOutlined,
  SwapOutlined,
  TagsOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { semanticVar } from '../../../../theme/semantics';
import { useTheme } from '../../../../contexts/themeContext';
import { useResponsive } from '../../../../hooks/useResponsive';
import {
  HANDLE_IN,
  HANDLE_OUT,
  NODE_WIDTH,
  applyNodeStatuses,
  checkConnection,
  nodeHasInput,
  nodeHeight,
  nodeSummaryTextOf,
  sourceHandlesForNode,
  type ConnectionContext,
  type WorkflowFlowEdge,
  type WorkflowFlowNode,
  type WorkflowNodeData,
} from '../../graph';
import { CLIPBOARD_MIME, readClipboard, type ClipboardPayload } from './clipboard';
import { computeAlignment, type AlignmentGuide, type Box } from './alignment';
import WorkflowEdge from './WorkflowEdge';
import type { WorkflowNodeType } from '../../types';

/* Node appearance uses theme tokens; do not hard-code hex colors. */

const NODE_TYPE_ICON: Record<WorkflowNodeType, React.ReactNode> = {
  start: <PlayCircleOutlined />,
  'script-exec': <CodeOutlined />,
  transform: <SwapOutlined />,
  condition: <BranchesOutlined />,
  'ai-analyze': <RobotOutlined />,
  llm: <MessageOutlined />,
  classifier: <TagsOutlined />,
  code: <CodeOutlined />,
  approval: <AuditOutlined />,
  notify: <NotificationOutlined />,
  wait: <ClockCircleOutlined />,
  end: <StopOutlined />,
};

/** Run status colors use semantic tokens from src/theme for both light and dark modes. */
const STATUS_VAR: Record<string, string> = {
  pending: semanticVar('pending'),
  running: semanticVar('running'),
  succeeded: semanticVar('succeeded'),
  failed: semanticVar('failed'),
  skipped: semanticVar('skipped'),
  waiting: semanticVar('approvalWaiting'),
  suspended: semanticVar('approvalWaiting'),
  cancelled: semanticVar('cancelled'),
  timeout: semanticVar('timeout'),
};

/** Place true above false on condition nodes; distribute classifier handles evenly. */
const HANDLE_TOP_RATIO: Record<string, number> = {
  [HANDLE_IN]: 0.5,
  [HANDLE_OUT]: 0.5,
  true: 0.32,
  false: 0.68,
};

function handleTopRatio(
  nodeType: WorkflowNodeType,
  handleId: string,
  index: number,
  count: number
): number {
  if (nodeType === 'condition' && (handleId === 'true' || handleId === 'false')) {
    return HANDLE_TOP_RATIO[handleId];
  }
  if (nodeType === 'classifier') return count <= 1 ? 0.5 : (index + 1) / (count + 1);
  return 0.5;
}

function handleLabelOf(handleId: string): string {
  if (handleId === 'true') return 'IF';
  if (handleId === 'false') return 'ELSE';
  return handleId;
}

interface WorkflowNodeCardProps {
  id: string;
  data: WorkflowNodeData;
  selected: boolean;
}

const SourceHandle = ({ nodeId, handleId, topRatio, label }: { nodeId: string; handleId: string; topRatio: number; label: string }) => {
  const connections = useNodeConnections({ id: nodeId, handleType: 'source', handleId });
  return (
    <Handle type="source" position={Position.Right} id={handleId} style={{ top: `${topRatio * 100}%` }}>
      {handleId !== HANDLE_OUT && connections.length === 0 && <span className="wf-handle-label">{label}</span>}
    </Handle>
  );
};

const WorkflowNodeCard = React.memo(function WorkflowNodeCard({ id, data, selected }: WorkflowNodeCardProps) {
  const { t } = useTranslation();
  const statusColor = data.status ? STATUS_VAR[data.status] : undefined;
  const handles = sourceHandlesForNode(data);
  const height = nodeHeight(data.nodeType, handles.length);
  const summary = data.summary || nodeSummaryTextOf(data.nodeType, data);

  return (
    <div
      className="wf-node"
      data-status={data.status || 'idle'}
      data-node-type={data.nodeType}
      data-selected={selected ? 'true' : 'false'}
      aria-label={`${data.name} ${t(`workflow.node.type.${data.nodeType}`)}`}
      style={{
        width: NODE_WIDTH,
        height,
        borderColor: selected ? 'var(--es-color-primary)' : statusColor || 'var(--es-color-border)',
      }}
    >
      {nodeHasInput(data.nodeType) && (
        <Handle type="target" position={Position.Left} id={HANDLE_IN} style={{ top: '50%' }} />
      )}
      <div className="wf-node-head">
        <span className="wf-node-icon" style={statusColor ? { color: statusColor } : undefined}>
          {NODE_TYPE_ICON[data.nodeType]}
        </span>
        <span className="wf-node-name">{data.name}</span>
        {data.status && (
          <Badge
            status={
              data.status === 'running'
                ? 'processing'
                : data.status === 'succeeded'
                  ? 'success'
                  : data.status === 'failed'
                    ? 'error'
                    : 'default'
            }
          />
        )}
      </div>
      {summary && (
        <div className="wf-node-summary" title={summary}>
          {summary}
        </div>
      )}
      <div className="wf-node-foot">
        <span className="wf-node-key">{data.key}</span>
        <span className="wf-node-type">{t(`workflow.node.type.${data.nodeType}`)}</span>
      </div>
      {handles.map((handleId, index) => (
        <SourceHandle
          key={handleId}
          nodeId={id}
          handleId={handleId}
          topRatio={handleTopRatio(data.nodeType, handleId, index, handles.length)}
          label={handleLabelOf(handleId)}
        />
      ))}
    </div>
  );
});

const nodeTypes = { workflowNode: WorkflowNodeCard };
const edgeTypes = { workflowEdge: WorkflowEdge };

/**
 * Keep these constants at module scope. React Flow's StoreUpdater synchronizes
 * them by prop identity. Passing new objects on each render can cause repeated
 * store updates, node measurements, and onNodesChange callbacks until React
 * reports "Maximum update depth exceeded".
 */
const FIT_VIEW_OPTIONS = { padding: 0.2, maxZoom: 1 };
const FIT_VIEW_OPTIONS_MOBILE = { padding: 0.16, minZoom: 0.45, maxZoom: 1 };
const TRANSLATE_EXTENT: [[number, number], [number, number]] = [
  [-4000, -4000],
  [8000, 8000],
];
const SNAP_GRID: [number, number] = [20, 20];

/* Workflow canvas */

export interface WorkflowCanvasProps {
  nodes: WorkflowFlowNode[];
  edges: WorkflowFlowEdge[];
  onNodesChange: OnNodesChange<WorkflowFlowNode>;
  onEdgesChange: OnEdgesChange<WorkflowFlowEdge>;
  /** Connection already validated by checkConnection; the parent persists it. */
  onConnect: (connection: Connection) => void;
  connectionContext: ConnectionContext;
  onDropNode: (type: WorkflowNodeType, position: { x: number; y: number }) => void;
  /** Persist positions once after mouse or keyboard movement stops. Do not serialize during a drag (NF-3). */
  onMoveNodes: (moves: Array<{ id: string; position: { x: number; y: number } }>) => void;
  onRequestDelete: (nodeKeys: string[], edgeIds: string[]) => void;
  onCopyNodes: (nodeKeys: string[]) => void;
  onPasteNodes: (payload: ClipboardPayload) => void;
  onDuplicateNodes: (nodeKeys: string[]) => void;
  /** @deprecated Use React Flow's node.selected. Retained for run monitor compatibility. */
  onSelectionChange?: (nodeKeys: string[], edgeIds: string[]) => void;
  /** Open a node in read-only mode without taking over React Flow selection. */
  onNodeClick?: (payload: WorkflowCanvasNodeClick) => void;
  onOpenNodeConfig: (key: string) => void;
  onEditEdge: (edgeId: string) => void;
  onUndo: () => void;
  onRedo: () => void;
  onSave: () => void;
  readOnly?: boolean;
  /** Apply per-node status colors in the read-only run monitor. */
  statuses?: Record<string, string>;
}

export interface WorkflowCanvasNodeClick {
  nodeRunId?: string;
  nodeKey: string;
}

const KEY_MOVE = 20;
const KEY_MOVE_FINE = 4;

// Exported for focused identity regression tests; this pure helper has no refresh state.
// eslint-disable-next-line react-refresh/only-export-components
export function reuseUnchangedGuides(previous: AlignmentGuide[], next: AlignmentGuide[]): AlignmentGuide[] {
  return previous.length === next.length && previous.every((guide, index) => {
    const other = next[index];
    return guide.orientation === other.orientation && guide.position === other.position
      && guide.start === other.start && guide.end === other.end;
  }) ? previous : next;
}

function WorkflowCanvasInner(props: WorkflowCanvasProps) {
  const {
    nodes, edges, onNodesChange, onEdgesChange, onConnect, connectionContext,
    onDropNode, onMoveNodes, onRequestDelete, onCopyNodes, onPasteNodes, onDuplicateNodes,
    onNodeClick, onOpenNodeConfig, onEditEdge, onUndo, onRedo, onSave,
    readOnly = false, statuses,
  } = props;
  const { t } = useTranslation();
  const { screenToFlowPosition } = useReactFlow();
  const { isDark } = useTheme();
  const { isMobile } = useResponsive();
  const [guides, setGuides] = useState<AlignmentGuide[]>([]);
  const wrapperRef = useRef<HTMLDivElement>(null);

  const selectedNodeKeys = useMemo(() => nodes.filter((n) => n.selected).map((n) => n.id), [nodes]);
  const selectedEdgeIds = useMemo(() => edges.filter((e) => e.selected).map((e) => e.id), [edges]);

  // Keep the reference stable across ordinary renders: React Flow's StoreUpdater
  // compares these props by identity. It only changes when the language changes.
  const ariaLabelConfig = useMemo(() => ({
    'node.a11yDescription.default': t('workflow.canvas.aria.node'),
    'edge.a11yDescription.default': t('workflow.canvas.aria.edge'),
  }), [t]);

  // Without statuses, return the original editor nodes. The monitor clones only nodes whose status changed.
  const decoratedNodes = useMemo(() => applyNodeStatuses(nodes, statuses), [nodes, statuses]);

  const miniMapNodeColor = useCallback((node: { id: string }) => {
    const status = statuses?.[node.id];
    return status ? STATUS_VAR[status] || semanticVar('pending') : 'var(--es-color-border)';
  }, [statuses]);

  const rejectConnection = useCallback(
    (connection: { source: string; target: string; sourceHandle?: string | null }) => {
      const rejection = checkConnection(connectionContext, connection);
      if (!rejection) return false;
      message.warning(t(`workflow.canvas.reject.${rejection}`));
      return true;
    },
    [connectionContext, t]
  );

  const handleConnect = useCallback(
    (connection: Connection) => {
      if (
        rejectConnection({
          source: connection.source,
          target: connection.target,
          sourceHandle: connection.sourceHandle,
        })
      ) {
        return;
      }
      onConnect(connection);
    },
    [onConnect, rejectConnection]
  );

  /* Alignment guides and snapping */

  const alignmentInputs = useCallback(
    (node: WorkflowFlowNode, dragged: WorkflowFlowNode[]) => {
      const draggedIds = new Set(dragged.map((n) => n.id));
      const movingBox: Box = {
        x: node.position.x,
        y: node.position.y,
        width: NODE_WIDTH,
        height: nodeHeight(node.data.nodeType, sourceHandlesForNode(node.data).length),
      };
      const others = nodes
        .filter((n) => !draggedIds.has(n.id))
        .map<Box>((n) => ({
          x: n.position.x,
          y: n.position.y,
          width: NODE_WIDTH,
          height: nodeHeight(n.data.nodeType, sourceHandlesForNode(n.data).length),
        }));
      return { movingBox, others };
    },
    [nodes]
  );

  const handleNodeDrag = useCallback(
    (_event: unknown, node: WorkflowFlowNode, dragged: WorkflowFlowNode[]) => {
      const { movingBox, others } = alignmentInputs(node, dragged);
      const nextGuides = computeAlignment(movingBox, others).guides;
      setGuides((previous) => reuseUnchangedGuides(previous, nextGuides));
    },
    [alignmentInputs]
  );

  const handleNodeDragStop = useCallback(
    (_event: unknown, node: WorkflowFlowNode, dragged: WorkflowFlowNode[]) => {
      setGuides((previous) => reuseUnchangedGuides(previous, []));
      const { movingBox, others } = alignmentInputs(node, dragged);
      const { snapped } = computeAlignment(movingBox, others);
      const dx = snapped.x - movingBox.x;
      const dy = snapped.y - movingBox.y;
      // Commit once even without snapping. An unchanged definition is a no-op, but unsnapped moves must still persist.
      onMoveNodes(
        dragged.map((n) => ({
          id: n.id,
          position: { x: Math.round(n.position.x + dx), y: Math.round(n.position.y + dy) },
        }))
      );
    },
    [alignmentInputs, onMoveNodes]
  );

  /* Drag nodes from the palette */

  const handleDragOver = useCallback((event: React.DragEvent) => {
    event.preventDefault();
    event.dataTransfer.dropEffect = 'copy';
  }, []);

  const handleDrop = useCallback(
    (event: React.DragEvent) => {
      event.preventDefault();
      const raw = event.dataTransfer.getData(CLIPBOARD_MIME);
      if (!raw) return;
      let payload: { type?: WorkflowNodeType };
      try {
        payload = JSON.parse(raw);
      } catch {
        return;
      }
      if (!payload?.type) return;
      const position = screenToFlowPosition({ x: event.clientX, y: event.clientY });
      onDropNode(payload.type, { x: Math.round(position.x - NODE_WIDTH / 2), y: Math.round(position.y - 36) });
    },
    [onDropNode, screenToFlowPosition]
  );

  /** The palette's keyboard alternative to HTML5 drag and drop sends screen coordinates through a custom event and uses the same placement calculation. */
  const handlePaletteDropEvent = useCallback(
    (event: Event) => {
      const detail = (event as CustomEvent<{ type?: WorkflowNodeType; clientX: number; clientY: number }>).detail;
      if (!detail?.type) return;
      const position = screenToFlowPosition({ x: detail.clientX, y: detail.clientY });
      onDropNode(detail.type, { x: Math.round(position.x - NODE_WIDTH / 2), y: Math.round(position.y - 36) });
    },
    [onDropNode, screenToFlowPosition]
  );

  useEffect(() => {
    const element = wrapperRef.current;
    if (!element || readOnly) return;
    element.addEventListener('wf:palette-drop', handlePaletteDropEvent);
    return () => element.removeEventListener('wf:palette-drop', handlePaletteDropEvent);
  }, [handlePaletteDropEvent, readOnly]);

  /* Keyboard shortcuts (option 3) */

  const handleKeyDown = useCallback(
    (event: React.KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable)) return;
      const mod = event.ctrlKey || event.metaKey;
      const key = event.key.toLowerCase();

      if (mod && key === 'z') {
        event.preventDefault();
        if (event.shiftKey) onRedo();
        else onUndo();
        return;
      }
      if (mod && key === 'y') {
        event.preventDefault();
        onRedo();
        return;
      }
      if (mod && key === 's') {
        event.preventDefault();
        onSave();
        return;
      }
      if (mod && key === 'a') {
        event.preventDefault();
        onNodesChange(nodes.map((n) => ({ id: n.id, type: 'select', selected: true })));
        onEdgesChange(edges.map((e) => ({ id: e.id, type: 'select', selected: true })));
        return;
      }
      if (mod && key === 'c') {
        event.preventDefault();
        onCopyNodes(selectedNodeKeys);
        return;
      }
      if (mod && key === 'v') {
        event.preventDefault();
        void readClipboard().then((payload) => {
          if (payload) onPasteNodes(payload);
        }).catch(() => message.error(t('common.pasteUnavailable')));
        return;
      }
      if (mod && key === 'd') {
        event.preventDefault();
        onDuplicateNodes(selectedNodeKeys);
        return;
      }
      if (event.key === 'Delete' || event.key === 'Backspace') {
        if (selectedNodeKeys.length === 0 && selectedEdgeIds.length === 0) return;
        event.preventDefault();
        onRequestDelete(selectedNodeKeys, selectedEdgeIds);
        return;
      }
      if (event.key === 'Enter' && selectedNodeKeys.length === 1) {
        event.preventDefault();
        onOpenNodeConfig(selectedNodeKeys[0]);
        return;
      }
      if (event.key === 'Escape') {
        onNodesChange(nodes.map((n) => ({ id: n.id, type: 'select', selected: false })));
        onEdgesChange(edges.map((e) => ({ id: e.id, type: 'select', selected: false })));
        return;
      }
      if (event.key.startsWith('Arrow') && selectedNodeKeys.length > 0) {
        // Move 20 px normally or 4 px with Shift. React Flow's built-in 5 px move does not enter history.
        event.preventDefault();
        event.stopPropagation();
        const step = event.shiftKey ? KEY_MOVE_FINE : KEY_MOVE;
        const dx = event.key === 'ArrowLeft' ? -step : event.key === 'ArrowRight' ? step : 0;
        const dy = event.key === 'ArrowUp' ? -step : event.key === 'ArrowDown' ? step : 0;
        onMoveNodes(
          nodes
            .filter((n) => n.selected)
            .map((n) => ({ id: n.id, position: { x: n.position.x + dx, y: n.position.y + dy } }))
        );
      }
    },
    [
      t, nodes, edges, onNodesChange, onEdgesChange, selectedNodeKeys, selectedEdgeIds,
      onUndo, onRedo, onSave, onCopyNodes, onPasteNodes, onDuplicateNodes,
      onRequestDelete, onOpenNodeConfig, onMoveNodes,
    ]
  );

  const isValidConnection = useCallback<IsValidConnection<WorkflowFlowEdge>>(
    (connection) =>
      checkConnection(connectionContext, {
        source: connection.source,
        target: connection.target,
        sourceHandle: connection.sourceHandle,
      }) === null,
    [connectionContext]
  );

  const handleNodeDoubleClick = useCallback<NodeMouseHandler<WorkflowFlowNode>>(
    (_event, node) => onOpenNodeConfig(node.id),
    [onOpenNodeConfig]
  );

  const handleNodeClick = useCallback<NodeMouseHandler<WorkflowFlowNode>>(
    (_event, node) => onNodeClick?.({ nodeRunId: node.data.nodeRunId, nodeKey: node.data.key }),
    [onNodeClick]
  );

  const handleEdgeDoubleClick = useCallback<EdgeMouseHandler<WorkflowFlowEdge>>(
    (_event, edge) => onEditEdge(edge.id),
    [onEditEdge]
  );

  const handlePaneClick = useCallback(() => {
    setGuides((previous) => reuseUnchangedGuides(previous, []));
  }, []);

  return (
    <div
      className="wf-canvas"
      ref={wrapperRef}
      role="application"
      aria-label={t('workflow.canvas.ariaLabel')}
      onKeyDown={readOnly ? undefined : handleKeyDown}
      onDragOver={readOnly ? undefined : handleDragOver}
      onDrop={readOnly ? undefined : handleDrop}
      data-testid="workflow-canvas"
    >
      <ReactFlow<WorkflowFlowNode, WorkflowFlowEdge>
        nodes={decoratedNodes}
        edges={edges}
        onNodesChange={readOnly ? undefined : onNodesChange}
        onEdgesChange={readOnly ? undefined : onEdgesChange}
        onConnect={readOnly ? undefined : handleConnect}
        nodeTypes={nodeTypes}
        edgeTypes={edgeTypes}
        colorMode={isDark ? 'dark' : 'light'}
        fitView
        fitViewOptions={isMobile ? FIT_VIEW_OPTIONS_MOBILE : FIT_VIEW_OPTIONS}
        minZoom={0.2}
        maxZoom={2}
        translateExtent={TRANSLATE_EXTENT}
        snapToGrid
        snapGrid={SNAP_GRID}
        onlyRenderVisibleElements
        nodesDraggable={!readOnly}
        nodesConnectable={!readOnly}
        nodesFocusable
        elementsSelectable
        elevateNodesOnSelect
        selectionOnDrag={!readOnly}
        selectionMode={SelectionMode.Full}
        panOnDrag={false}
        panActivationKeyCode="Space"
        multiSelectionKeyCode="Control"
        // The canvas handles deletion and movement shortcuts so they support confirmation, undo, and alignment snapping.
        deleteKeyCode={null}
        isValidConnection={readOnly ? undefined : isValidConnection}
        onNodeDrag={readOnly ? undefined : handleNodeDrag}
        onNodeDragStop={readOnly ? undefined : handleNodeDragStop}
        onNodeClick={readOnly ? handleNodeClick : undefined}
        onNodeDoubleClick={readOnly ? undefined : handleNodeDoubleClick}
        onEdgeDoubleClick={readOnly ? undefined : handleEdgeDoubleClick}
        onPaneClick={handlePaneClick}
        ariaLabelConfig={ariaLabelConfig}
      >
        <Background gap={20} size={1} />
        <Controls showInteractive={false} />
        <MiniMap
          pannable
          zoomable
          nodeStrokeWidth={3}
          nodeColor={miniMapNodeColor}
          style={{ width: 140, height: 96, borderRadius: 8 }}
        />
        <ViewportPortal>
          <svg className="wf-alignment-layer" aria-hidden="true">
            {guides.map((guide, index) => (
              <line
                key={`${guide.orientation}-${guide.position}-${index}`}
                x1={guide.orientation === 'vertical' ? guide.position : guide.start}
                y1={guide.orientation === 'vertical' ? guide.start : guide.position}
                x2={guide.orientation === 'vertical' ? guide.position : guide.end}
                y2={guide.orientation === 'vertical' ? guide.end : guide.position}
                stroke="var(--es-color-primary)"
                strokeWidth={1}
                strokeDasharray="4 3"
              />
            ))}
          </svg>
        </ViewportPortal>
        {!readOnly && (
          <Panel position="top-right">
            <span className="wf-canvas-hint">{t('workflow.canvas.hint')}</span>
          </Panel>
        )}
      </ReactFlow>
    </div>
  );
}

export default function WorkflowCanvas(props: WorkflowCanvasProps) {
  return (
    <ReactFlowProvider>
      <WorkflowCanvasInner {...props} />
    </ReactFlowProvider>
  );
}
