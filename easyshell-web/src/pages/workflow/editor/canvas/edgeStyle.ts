/**
 * Presentation logic for custom edges (design §3.5, §2.2, and Workflow 2.1).
 *
 * Condition edges display IF or ELSE from sourceHandle. Classifier edges display
 * the class name or default. For legacy definitions with condition text but no
 * sourceHandle, show a compact IF pill. Ordinary edges with a condition show a
 * condition badge only on hover or selection.
 */

import { HANDLE_CLASSIFIER_DEFAULT, HANDLE_FALSE, HANDLE_TRUE } from '../../graph';
import type { WorkflowNodeType } from '../../types';
import type { TFunction } from 'i18next';

export type EdgePillKind = 'if' | 'else' | 'legacy-if' | 'class' | 'none';

export interface EdgePillInfo {
  kind: EdgePillKind;
  /** Persistent label text; render nothing for none. */
  text: string;
  /** Hover tooltip with the full condition or class description. */
  title?: string;
  /** CSS modifier class. */
  className: string;
}

const NONE: EdgePillInfo = { kind: 'none', text: '', className: '' };

function withCondition(base: string, condition?: string): string {
  return condition ? `${base} · ${condition}` : base;
}

/**
 * @param sourceType type of the source node, preferring the value in the store
 * @param sourceHandle React Flow source handle ID
 * @param condition legacy edge expression from edge.data.condition
 */
export function edgePillOf(
  sourceType: WorkflowNodeType | undefined,
  sourceHandle: string | null | undefined,
  condition?: string
): EdgePillInfo {
  if (sourceType === 'classifier') {
    const handle = sourceHandle || HANDLE_CLASSIFIER_DEFAULT;
    const isDefault = handle === HANDLE_CLASSIFIER_DEFAULT;
    return {
      kind: 'class',
      text: handle,
      title: isDefault ? 'classifier · default (no class matched)' : `classifier · class ${handle}`,
      className: isDefault ? 'wf-edge-pill--class wf-edge-pill--default' : 'wf-edge-pill--class',
    };
  }

  if (sourceType !== 'condition') return NONE;

  if (sourceHandle === HANDLE_TRUE) {
    return {
      kind: 'if',
      text: 'IF',
      title: withCondition('IF (true)', condition),
      className: 'wf-edge-pill--if',
    };
  }
  if (sourceHandle === HANDLE_FALSE) {
    return {
      kind: 'else',
      text: 'ELSE',
      title: 'ELSE (false)',
      className: 'wf-edge-pill--else',
    };
  }
  // Legacy definitions and manually pasted edges may retain a condition expression without a handle.
  if (condition) {
    return {
      kind: 'legacy-if',
      text: 'IF',
      title: withCondition('IF', condition),
      className: 'wf-edge-pill--if wf-edge-pill--legacy',
    };
  }
  return NONE;
}

/** Tooltip for the condition badge on an ordinary edge. */
export function conditionBadgeTitle(condition: string | undefined, t: TFunction): string {
  return condition
    ? t('workflow.edge.conditionBadgeWithValue', { condition })
    : t('workflow.edge.conditionBadge');
}
