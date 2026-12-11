/**
 * Presentation metadata for the twelve node types: group, pinned status, and
 * the i18n key for the short description.
 *
 * Render the shared NODE_ICON mapping in NodePalette and NodeInspector instead
 * of exporting JSX from this data module, which would conflict with react-refresh.
 * Defaults and field contracts remain in graph.ts and the server executors.
 */

import type { WorkflowNodeType } from '../types';

export type NodeCategory = 'entry' | 'host' | 'data' | 'ai' | 'flow' | 'human';

export interface NodeRegistryEntry {
  type: WorkflowNodeType;
  category: NodeCategory;
  /** Inserted automatically in new workflows and cannot be dragged from the palette. */
  fixed?: boolean;
}

export const NODE_CATEGORIES: NodeCategory[] = ['entry', 'host', 'data', 'ai', 'flow', 'human'];

export const NODE_REGISTRY: NodeRegistryEntry[] = [
  { type: 'start', category: 'entry', fixed: true },
  { type: 'end', category: 'entry', fixed: true },
  { type: 'script-exec', category: 'host' },
  { type: 'transform', category: 'data' },
  { type: 'ai-analyze', category: 'ai' },
  { type: 'llm', category: 'ai' },
  { type: 'classifier', category: 'ai' },
  { type: 'code', category: 'data' },
  { type: 'condition', category: 'flow' },
  { type: 'wait', category: 'flow' },
  { type: 'approval', category: 'human' },
  { type: 'notify', category: 'human' },
];

export function nodeRegistryEntry(type: WorkflowNodeType): NodeRegistryEntry {
  return NODE_REGISTRY.find((entry) => entry.type === type) ?? { type, category: 'data' };
}

export const NODE_CATEGORY_LABEL_KEY: Record<NodeCategory, string> = {
  entry: 'workflow.node.category.entry',
  host: 'workflow.node.category.host',
  data: 'workflow.node.category.data',
  ai: 'workflow.node.category.ai',
  flow: 'workflow.node.category.flow',
  human: 'workflow.node.category.human',
};
