import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  BaseEdge,
  EdgeLabelRenderer,
  getBezierPath,
  useStore,
  type EdgeProps,
} from '@xyflow/react';
import { conditionBadgeTitle, edgePillOf } from './edgeStyle';
import type { WorkflowFlowEdge, WorkflowFlowNode } from '../../graph';

/**
 * Render persistent IF/ELSE pills; ordinary edges have no persistent label (§3.5).
 *
 * Prefer the source node type from the React Flow store, since new edges can lack
 * data.sourceType. Otherwise use the type stored by definitionToFlow.
 */
export default function WorkflowEdge(props: EdgeProps<WorkflowFlowEdge>) {
  const {
    id,
    source,
    sourceHandleId,
    sourceX,
    sourceY,
    sourcePosition,
    targetX,
    targetY,
    targetPosition,
    markerEnd,
    style,
    interactionWidth,
    selected,
    data,
  } = props;

  const [hovered, setHovered] = useState(false);
  const { t } = useTranslation();
  const sourceNodeType = useStore(
    (state) => (state.nodeLookup.get(source)?.data as WorkflowFlowNode['data'] | undefined)?.nodeType,
  );
  const sourceType = sourceNodeType ?? data?.sourceType;
  const [edgePath, labelX, labelY] = getBezierPath({
    sourceX,
    sourceY,
    sourcePosition,
    targetX,
    targetY,
    targetPosition,
  });

  const pill = edgePillOf(sourceType, sourceHandleId, data?.condition);
  const showPill = pill.kind !== 'none';
  const showConditionBadge = !showPill && !!data?.condition && (hovered || !!selected);

  return (
    <>
      <g onMouseEnter={() => setHovered(true)} onMouseLeave={() => setHovered(false)}>
        <BaseEdge
          id={id}
          path={edgePath}
          markerEnd={markerEnd}
          style={style}
          interactionWidth={interactionWidth ?? 24}
        />
      </g>
      {(showPill || showConditionBadge) && (
        <EdgeLabelRenderer>
          <div
            className="wf-edge-label nodrag nopan"
            style={{ transform: `translate(-50%, -50%) translate(${labelX}px, ${labelY}px)` }}
          >
            {showPill ? (
              <span className={`wf-edge-pill ${pill.className}`} title={pill.title}>
                {pill.text}
              </span>
            ) : (
              <span className="wf-edge-cond-badge" title={conditionBadgeTitle(data?.condition, t)}>
                {t('workflow.edge.conditionBadge')}
              </span>
            )}
          </div>
        </EdgeLabelRenderer>
      )}
    </>
  );
}
