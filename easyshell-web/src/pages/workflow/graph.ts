import { Position } from '@xyflow/react';
import type { Edge, Node } from '@xyflow/react';
import { computeDepthMap, groupByDepth } from '../../utils/dagDepth';
import type {
  VariableSpec,
  WorkflowDefinition,
  WorkflowEdge,
  WorkflowNode,
  WorkflowNodeType,
} from './types';

/* Node dimensions and handle contract (§4.1) */

export const NODE_WIDTH = 220;
export const NODE_HEIGHT_STANDARD = 72;
export const NODE_HEIGHT_DUAL = 96;

export const NODE_KEY_PATTERN = /^[a-z][a-z0-9_]{0,63}$/;

/** Condition handles are true (upper right) and false (lower right); classifiers have one per class plus default. */
export const HANDLE_IN = 'in';
export const HANDLE_OUT = 'out';
export const HANDLE_TRUE = 'true';
export const HANDLE_FALSE = 'false';
export const HANDLE_CLASSIFIER_DEFAULT = 'default';

export const CLASSIFIER_NAME_PATTERN = /^[a-z][a-z0-9_]{0,63}$/;
export const MAX_CLASSIFIER_CLASSES = 10;

export interface HandleContract {
  inputs: number;
  outputs: number;
  height: number;
}

export const HANDLE_CONTRACT: Record<WorkflowNodeType, HandleContract> = {
  start: { inputs: 0, outputs: 1, height: NODE_HEIGHT_STANDARD },
  'script-exec': { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  transform: { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  condition: { inputs: 1, outputs: 2, height: NODE_HEIGHT_DUAL },
  'ai-analyze': { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  llm: { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  classifier: { inputs: 1, outputs: 2, height: NODE_HEIGHT_DUAL },
  code: { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  approval: { inputs: 1, outputs: 1, height: NODE_HEIGHT_DUAL },
  notify: { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  wait: { inputs: 1, outputs: 1, height: NODE_HEIGHT_STANDARD },
  end: { inputs: 1, outputs: 0, height: NODE_HEIGHT_STANDARD },
};

export function nodeHeight(type: WorkflowNodeType, sourceHandleCount?: number): number {
  if (type === 'classifier' && sourceHandleCount && sourceHandleCount > 3) {
    // Up to three labeled handles fit at the dual-output height; add rows beyond that.
    return Math.max(NODE_HEIGHT_DUAL, 28 + sourceHandleCount * 18);
  }
  return HANDLE_CONTRACT[type]?.height ?? NODE_HEIGHT_STANDARD;
}

export function nodeHasInput(type: WorkflowNodeType): boolean {
  return (HANDLE_CONTRACT[type]?.inputs ?? 0) > 0;
}

export function nodeHasOutput(type: WorkflowNodeType): boolean {
  return (HANDLE_CONTRACT[type]?.outputs ?? 0) > 0;
}

/** Source handle IDs for a node type, ordered top to bottom. End nodes have none. */
export function sourceHandles(type: WorkflowNodeType): string[] {
  const outputs = HANDLE_CONTRACT[type]?.outputs ?? 0;
  if (outputs === 0) return [];
  if (type === 'condition') return [HANDLE_TRUE, HANDLE_FALSE];
  // Classifier handles depend on config.classes; the type alone provides only default.
  if (type === 'classifier') return [HANDLE_CLASSIFIER_DEFAULT];
  return [HANDLE_OUT];
}

/** Valid classifier class names for the preview and handles, deduplicated in order and limited to ten. */
export function classifierClassNamesOf(config: unknown): string[] {
  const raw = (config as { classes?: unknown } | undefined)?.classes;
  if (!Array.isArray(raw)) return [];
  const names: string[] = [];
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue;
    const name = typeof (item as { name?: unknown }).name === 'string'
      ? (item as { name: string }).name.trim()
      : '';
    if (!name || !CLASSIFIER_NAME_PATTERN.test(name) || names.includes(name)) continue;
    names.push(name);
    if (names.length >= MAX_CLASSIFIER_CLASSES) break;
  }
  return names;
}

export interface NodeHandleSource {
  type?: WorkflowNodeType;
  nodeType?: WorkflowNodeType;
  config?: Record<string, unknown>;
  classNames?: string[];
}

function normalizeHandleSource(
  source: WorkflowNodeType | NodeHandleSource | WorkflowNode
): { type: WorkflowNodeType; classNames: string[] } {
  if (typeof source === 'string') return { type: source, classNames: [] };
  const candidate = source as NodeHandleSource;
  const type = (candidate.nodeType ?? candidate.type ?? 'script-exec') as WorkflowNodeType;
  const explicit = candidate.classNames;
  const classNames =
    explicit && explicit.length > 0
      ? explicit.filter((name) => CLASSIFIER_NAME_PATTERN.test(name)).slice(0, MAX_CLASSIFIER_CLASSES)
      : classifierClassNamesOf(candidate.config);
  return { type, classNames };
}

/**
 * Source handles for a particular node:
 * - condition → true / false
 * - classifier → configured class names plus default
 * - end → []
 * - all others → out
 */
export function sourceHandlesForNode(
  source: WorkflowNodeType | NodeHandleSource | WorkflowNode
): string[] {
  const { type, classNames } = normalizeHandleSource(source);
  if (type === 'end') return [];
  if (type === 'condition') return [HANDLE_TRUE, HANDLE_FALSE];
  if (type === 'classifier') return [...classNames, HANDLE_CLASSIFIER_DEFAULT];
  return [HANDLE_OUT];
}

/** Each classifier handle (class or default) allows at most one outgoing edge. */
export function isClassifierHandle(
  source: { type?: WorkflowNodeType; nodeType?: WorkflowNodeType },
  sourceHandle: string | null | undefined
): boolean {
  const type = source.nodeType ?? source.type;
  return type === 'classifier' && !!sourceHandle;
}


export function isFalseBranchHandle(sourceHandle: string | null | undefined, sourceType: WorkflowNodeType): boolean {
  return sourceType === 'condition' && sourceHandle === HANDLE_FALSE;
}

/* Node keys */

/** Generate keys for dropped or pasted nodes: n1, n2, and so on, skipping existing keys. */
export function nextNodeKey(existingKeys: Iterable<string>): string {
  const used = new Set(existingKeys);
  let i = 1;
  while (used.has(`n${i}`)) i += 1;
  return `n${i}`;
}

export function isValidNodeKey(key: string): boolean {
  return NODE_KEY_PATTERN.test(key);
}

export function edgeIdFor(from: string, sourceHandle: string | null | undefined, to: string): string {
  return `${from}:${sourceHandle || HANDLE_OUT}->${to}`;
}

/* Connection validation (isValidConnection, §4.1) */

export type ConnectionRejection =
  | 'ENDPOINT_MISSING'
  | 'START_HAS_INPUT'
  | 'END_HAS_OUTPUT'
  | 'SELF_CONNECTION'
  | 'UNKNOWN_HANDLE'
  | 'CLASSIFIER_HANDLE_TAKEN'
  | 'DUPLICATE_EDGE'
  | 'CYCLE';

export interface ConnectionLike {
  source: string;
  target: string;
  sourceHandle?: string | null;
}

export interface ConnectionContext {
  nodes: WorkflowNode[];
  edges: WorkflowEdge[];
}

/**
 * An edge creates a cycle if its target can already reach its source. The server rechecks in DagValidator.
 */
export function wouldCreateCycle(edges: WorkflowEdge[], from: string, to: string): boolean {
  if (from === to) return true;
  const adjacency = new Map<string, string[]>();
  for (const edge of edges) {
    if (!adjacency.has(edge.from)) adjacency.set(edge.from, []);
    adjacency.get(edge.from)!.push(edge.to);
  }
  const stack = [to];
  const seen = new Set<string>();
  while (stack.length > 0) {
    const current = stack.pop()!;
    if (current === from) return true;
    if (seen.has(current)) continue;
    seen.add(current);
    for (const next of adjacency.get(current) || []) stack.push(next);
  }
  return false;
}

/** Return null for an allowed connection, or a reason code the caller can localize. */
export function checkConnection(context: ConnectionContext, connection: ConnectionLike): ConnectionRejection | null {
  const { source, target } = connection;
  const sourceNode = context.nodes.find((n) => n.key === source);
  const targetNode = context.nodes.find((n) => n.key === target);
  if (!sourceNode || !targetNode) return 'ENDPOINT_MISSING';
  // Start nodes only have outgoing edges; end nodes only have incoming edges (§2.1).
  if (targetNode.type === 'start') return 'START_HAS_INPUT';
  if (sourceNode.type === 'end') return 'END_HAS_OUTPUT';
  if (source === target) return 'SELF_CONNECTION';

  const handle = connection.sourceHandle || HANDLE_OUT;
  const sourceHandlesOfNode = sourceHandlesForNode(sourceNode);
  // Classifier handles come from config.classes. Reject missing or renamed handles
  // instead of falling back to true/false, which belong to condition nodes.
  if (!sourceHandlesOfNode.includes(handle)) return 'UNKNOWN_HANDLE';
  const duplicate = context.edges.some(
    (e) => e.from === source && e.to === target && edgeHandleOf(context.nodes, e) === handle
  );
  if (duplicate) return 'DUPLICATE_EDGE';
  if (
    isClassifierHandle(sourceNode, handle) &&
    context.edges.some((e) => e.from === source && edgeHandleOf(context.nodes, e) === handle)
  ) {
    // Match DagValidator: each classifier branch accepts at most one edge.
    return 'CLASSIFIER_HANDLE_TAKEN';
  }
  if (wouldCreateCycle(context.edges, source, target)) return 'CYCLE';
  return null;
}

/**
 * New connections have no condition by default. This check prevents adding one
 * to a false-branch edge later (§4.1).
 */
export function canSetEdgeCondition(
  nodes: WorkflowNode[],
  edge: { from: string; sourceHandle?: string | null }
): boolean {
  const sourceType = nodes.find((n) => n.key === edge.from)?.type;
  if (!sourceType || sourceType === 'classifier') return false;
  return !isFalseBranchHandle(edge.sourceHandle, sourceType);
}

/* Conversion between workflow definitions and React Flow */

/**
 * Structured node summaries let the canvas render a one-line preview.
 * The variable picker and inspector can reuse the data without parsing localized text.
 */
export interface WorkflowNodeData {
  key: string;
  nodeType: WorkflowNodeType;
  name: string;
  /** Exact node run on the monitor canvas. Absent in the editor. */
  nodeRunId?: string;
  /** Status used to color the node on the monitor. Undefined in the editor. */
  status?: string;
  outputVar?: string;
  /** Node output path, nodes.<key>.output. The start node aliases workflow inputs. */
  outputPath?: string;
  /** Start: number of entries in definition.variables. */
  inputCount?: number;
  /** End: number of entries in config.outputs. */
  outputCount?: number;
  /** Transform: number of entries in config.mappings. */
  mappingCount?: number;
  /** Script execution: first line of the script. */
  scriptPreview?: string;
  /** AI analysis: first line of the instructions. */
  aiInstructionsPreview?: string;
  /** LLM: provider and model, if configured. */
  providerModel?: string;
  /** LLM: first line of userPrompt. */
  userPromptPreview?: string;
  /** Classifier: class count and names for the canvas handles. */
  classCount?: number;
  classNames?: string[];
  /** Code: language and first line of the source. */
  language?: string;
  codePreview?: string;
  /** Condition: expression. */
  expression?: string;
  /** Notify: severity. */
  notifyLevel?: string;
  /** Notify: channel count. */
  channelCount?: number;
  /** Approval: title. */
  approvalTitle?: string;
  /** Wait: duration in seconds. */
  durationSec?: number;
  /** One-line canvas summary derived from the structured fields above. */
  summary?: string;
  [extra: string]: unknown;
}

export type WorkflowFlowNode = Node<WorkflowNodeData, 'workflowNode'>;
export type WorkflowFlowEdge = Edge<
  { condition?: string; onUpstreamFailure?: string; sourceType?: WorkflowNodeType },
  'workflowEdge'
>;

export type WorkflowNodeSummary = Pick<
  WorkflowNodeData,
  | 'inputCount'
  | 'outputCount'
  | 'mappingCount'
  | 'scriptPreview'
  | 'aiInstructionsPreview'
  | 'providerModel'
  | 'userPromptPreview'
  | 'classCount'
  | 'classNames'
  | 'language'
  | 'codePreview'
  | 'expression'
  | 'notifyLevel'
  | 'channelCount'
  | 'approvalTitle'
  | 'durationSec'
>;

function configString(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value : undefined;
}

function configListLength(value: unknown): number {
  return Array.isArray(value) ? value.length : 0;
}

/** Preview the first line in at most 72 characters. The inspector shows the full content. */
export function firstLineOf(value: unknown): string | undefined {
  const text = configString(value)?.trim();
  if (!text) return undefined;
  const line = text.split(/\r?\n/, 1)[0].trim();
  return line.length > 72 ? `${line.slice(0, 71)}…` : line;
}

/** Derive card summaries for existing, new, and pasted nodes without mutating the definition. */
export function nodeSummaryOf(
  node: WorkflowNode,
  variables: Record<string, VariableSpec> = {}
): WorkflowNodeSummary {
  const config = node.config || {};
  switch (node.type) {
    case 'start':
      return { inputCount: Object.keys(variables || {}).length };
    case 'end':
      return { outputCount: configListLength(config.outputs) };
    case 'transform':
      return { mappingCount: configListLength(config.mappings) };
    case 'condition':
      return { expression: configString(config.expression) };
    case 'script-exec':
      return { scriptPreview: firstLineOf(config.script) };
    case 'ai-analyze':
      return { aiInstructionsPreview: firstLineOf(config.instructions) };
    case 'llm': {
      const provider = configString(config.provider);
      const model = configString(config.model);
      return {
        providerModel: provider || model ? [provider, model].filter(Boolean).join('/') : undefined,
        userPromptPreview: firstLineOf(config.userPrompt),
      };
    }
    case 'classifier': {
      const classNames = classifierClassNamesOf(config);
      return { classCount: classNames.length, classNames };
    }
    case 'code': {
      const language = configString(config.language);
      return {
        language: language === 'python' ? 'python' : language === 'javascript' ? 'javascript' : undefined,
        codePreview: firstLineOf(config.code),
      };
    }
    case 'notify':
      return {
        notifyLevel: configString(config.level) || 'info',
        channelCount: configListLength(config.channels),
      };
    case 'approval':
      return { approvalTitle: firstLineOf(config.title) || configString(config.title) };
    case 'wait':
      return {
        durationSec:
          typeof config.durationSec === 'number' && Number.isFinite(config.durationSec)
            ? config.durationSec
            : undefined,
      };
    default:
      return {};
  }
}

/** Format the summary without i18n so the UI can replace the text independently. */
export function nodeSummaryTextOf(type: WorkflowNodeType, summary: WorkflowNodeSummary): string {
  switch (type) {
    case 'start':
      return summary.inputCount == null ? '' : `in: ${summary.inputCount}`;
    case 'end':
      return summary.outputCount == null ? '' : `out: ${summary.outputCount}`;
    case 'transform':
      return summary.mappingCount == null ? '' : `map: ${summary.mappingCount}`;
    case 'condition':
      return summary.expression || '';
    case 'script-exec':
      return summary.scriptPreview || '';
    case 'ai-analyze':
      return summary.aiInstructionsPreview || '';
    case 'llm':
      return summary.providerModel || summary.userPromptPreview || '';
    case 'classifier':
      return summary.classCount == null ? '' : `${summary.classCount} classes`;
    case 'code':
      return [summary.language, summary.codePreview].filter(Boolean).join(' · ');
    case 'notify':
      return [summary.notifyLevel || 'info', `${summary.channelCount ?? 0} ch`].join(' · ');
    case 'approval':
      return summary.approvalTitle || '';
    case 'wait':
      return summary.durationSec == null ? '' : `${summary.durationSec}s`;
    default:
      return '';
  }
}

/** Convert a WorkflowNode to a React Flow node and derive its summary from the current config. */
export function flowNodeOf(
  node: WorkflowNode,
  variables: Record<string, VariableSpec> = {}
): WorkflowFlowNode {
  const summary = nodeSummaryOf(node, variables);
  return {
    id: node.key,
    type: 'workflowNode',
    position: { x: node.position?.x ?? 0, y: node.position?.y ?? 0 },
    data: {
      key: node.key,
      nodeType: node.type,
      name: node.name,
      status: undefined,
      outputVar: node.outputVar,
      outputPath: `nodes.${node.key}.output`,
      ...summary,
      summary: nodeSummaryTextOf(node.type, summary),
    },
    sourcePosition: Position.Right,
    targetPosition: Position.Left,
    deletable: true,
  };
}

/**
 * Apply monitor statuses only when supplied. Preserve unchanged node references
 * so unrelated status updates do not disturb selection or dragging.
 */
export function applyNodeStatuses(
  nodes: WorkflowFlowNode[],
  statuses?: Record<string, string>
): WorkflowFlowNode[] {
  if (!statuses) return nodes;
  let changed = false;
  const next = nodes.map((node) => {
    const status = statuses[node.id];
    if (status === undefined || status === node.data.status) return node;
    changed = true;
    return { ...node, data: { ...node.data, status } };
  });
  return changed ? next : nodes;
}

export function definitionToFlow(definition: WorkflowDefinition): {
  nodes: WorkflowFlowNode[];
  edges: WorkflowFlowEdge[];
} {
  const nodes: WorkflowFlowNode[] = (definition.nodes || []).map((node) =>
    flowNodeOf(node, definition.variables || {})
  );

  const edges: WorkflowFlowEdge[] = (definition.edges || []).map((edge) => {
    const sourceType = definition.nodes.find((node) => node.key === edge.from)?.type;
    const sourceHandle = edgeHandleOf(definition.nodes || [], edge);
    return {
      id: edge.id || edgeIdFor(edge.from, sourceHandle, edge.to),
      source: edge.from,
      target: edge.to,
      sourceHandle,
      type: 'workflowEdge',
      // Keep the full expression in tooltip data; it does not belong in the edge label.
      data: {
        condition: edge.condition,
        onUpstreamFailure: edge.onUpstreamFailure,
        sourceType,
      },
    };
  });

  return { nodes, edges };
}

/**
 * Prefer edge.sourceHandle. Legacy condition edges use the true branch when an
 * expression is present and the false branch when it is absent.
 */
export function edgeHandleOf(
  nodes: WorkflowNode[],
  edge: { from: string; sourceHandle?: string | null; condition?: string }
): string {
  if (edge.sourceHandle) return edge.sourceHandle;
  const source = nodes.find((n) => n.key === edge.from);
  if (source?.type === 'classifier') {
    // Classifiers have no legacy expression mapping. Use default when the handle is absent.
    return HANDLE_CLASSIFIER_DEFAULT;
  }
  if (source?.type !== 'condition') return HANDLE_OUT;
  return edge.condition ? HANDLE_TRUE : HANDLE_FALSE;
}

export function flowToDefinition(
  nodes: WorkflowFlowNode[],
  edges: WorkflowFlowEdge[],
  base: WorkflowDefinition
): WorkflowDefinition {
  const positionById = new Map(nodes.map((n) => [n.id, n.position]));
  const order: string[] = nodes.map((n) => n.id);

  const definitionNodes: WorkflowNode[] = order
    .map((key) => {
      const existing = base.nodes.find((n) => n.key === key);
      const position = positionById.get(key)!;
      return {
        ...(existing || { key, type: 'script-exec', name: key, config: {} }),
        key,
        position: { x: Math.round(position.x), y: Math.round(position.y) },
      } as WorkflowNode;
    })
    .filter((n) => isValidNodeKey(n.key));

  const definitionEdges: WorkflowEdge[] = edges
    .filter((e) => definitionNodes.some((n) => n.key === e.source) && definitionNodes.some((n) => n.key === e.target))
    .map((e) => {
      const sourceType = definitionNodes.find((n) => n.key === e.source)!.type;
      const sourceHandle = edgeHandleOf(definitionNodes, {
        from: e.source,
        sourceHandle: e.sourceHandle,
        condition: e.data?.condition,
      });
      const isFalse = isFalseBranchHandle(sourceHandle, sourceType);
      const condition =
        isFalse || sourceType === 'classifier' ? undefined : e.data?.condition || undefined;
      const existing = base.edges.find((edge) => edge.id === e.id);
      // Omit the implicit out handle to keep legacy definitions stable.
      // Persist condition, classifier, and other custom handles explicitly.
      const writeHandle = sourceType === 'condition' || sourceType === 'classifier' || sourceHandle !== HANDLE_OUT;
      return {
        id: e.id || edgeIdFor(e.source, sourceHandle, e.target),
        from: e.source,
        to: e.target,
        ...(writeHandle ? { sourceHandle } : {}),
        ...(condition ? { condition } : {}),
        ...(e.data?.onUpstreamFailure ? { onUpstreamFailure: e.data.onUpstreamFailure as 'abort' | 'skip' | 'partial' } : {}),
        ...(existing?.onUpstreamFailure && !e.data?.onUpstreamFailure
          ? { onUpstreamFailure: existing.onUpstreamFailure }
          : {}),
        ...(existing?.condition && !condition && !isFalse && !e.data?.condition
          ? { condition: existing.condition }
          : {}),
      } as WorkflowEdge;
    });

  return {
    schemaVersion: 1,
    defaultOnUpstreamFailure: base.defaultOnUpstreamFailure || 'skip',
    onRejection: base.onRejection || 'abort',
    variables: base.variables || {},
    nodes: definitionNodes,
    edges: definitionEdges,
  };
}

/* Layered automatic layout without elkjs */

export interface LayoutOptions {
  xGap?: number;
  yGap?: number;
  originX?: number;
  originY?: number;
}

export function autoLayoutPositions(
  nodes: WorkflowNode[],
  edges: WorkflowEdge[],
  options: LayoutOptions = {}
): Record<string, { x: number; y: number }> {
  const { xGap = NODE_WIDTH + 80, yGap = 120, originX = 80, originY = 80 } = options;
  const keys = nodes.map((n) => n.key);
  const depths = computeDepthMap(
    keys,
    edges.map((e) => ({ from: e.from, to: e.to }))
  );
  const layers = groupByDepth(keys, depths);

  const positions: Record<string, { x: number; y: number }> = {};
  for (const [depth, layerKeys] of layers) {
    layerKeys.forEach((key, indexInLayer) => {
      positions[key] = { x: originX + depth * xGap, y: originY + indexInLayer * yGap };
    });
  }
  return positions;
}

/* Affected nodes and edges for deletion confirmation */
export interface DeleteImpact {
  nodes: string[];
  edges: string[];
}

/** Selected nodes and their incident edges, all of which are deleted together. */
export function computeDeleteImpact(selectedNodeKeys: string[], edges: WorkflowEdge[]): DeleteImpact {
  const nodeSet = new Set(selectedNodeKeys);
  return {
    nodes: [...nodeSet],
    edges: edges.filter((e) => nodeSet.has(e.from) || nodeSet.has(e.to)).map((e) => e.id),
  };
}

/* New-node defaults */

/**
 * Configuration keys must match the server executors exactly: `script`, `targets`,
 * `channels`, `messageTemplate`, `expression`, and `durationSec`.
 * The server reports `NODE_CONFIG_INVALID` for misspelled keys at publish time.
 */
export const DEFAULT_NODE_CONFIG: Record<WorkflowNodeType, Record<string, unknown>> = {
  start: {},
  'script-exec': {
    script: '',
    targets: { mode: 'explicit', agentIds: [] },
    parameters: {},
    rawParams: [],
    riskPolicy: 'block',
    onUnsafeValue: 'reject',
  },
  transform: { mappings: [] },
  condition: { expression: '' },
  'ai-analyze': {
    instructions: '',
    input: '',
    maxInputChars: 8000,
    outputMode: 'text',
    jsonSchema: '',
  },
  llm: {
    provider: null,
    model: null,
    systemPrompt: '',
    userPrompt: '',
    outputMode: 'text',
    jsonSchema: '',
    temperature: 0.3,
    maxInputChars: 8000,
  },
  classifier: {
    input: '',
    classes: [],
    instructions: '',
    provider: null,
    model: null,
  },
  code: {
    language: 'javascript',
    code: '',
    inputs: {},
    timeoutSec: 5,
  },
  notify: { channels: ['telegram'], messageTemplate: '', parameters: {} },
  approval: {
    mode: 'approval',
    title: '',
    timeoutSec: 86400,
    onTimeout: 'reject',
    parameters: {},
  },
  wait: { durationSec: 60 },
  end: { outputs: [] },
};

/**
 * Start, end, and wait use the engine default or their own duration field.
 * Allow 60 seconds for in-memory transforms and 120 for model and network latency in AI analysis.
 */
const DEFAULT_TIMEOUT_SEC: Record<WorkflowNodeType, number | null> = {
  start: null,
  'script-exec': 600,
  transform: 60,
  condition: 600,
  'ai-analyze': 120,
  llm: 180,
  classifier: 120,
  code: 30,
  approval: 600,
  notify: 600,
  wait: null,
  end: null,
};

export function createWorkflowNode(
  type: WorkflowNodeType,
  key: string,
  position: { x: number; y: number },
  name?: string
): WorkflowNode {
  return {
    key,
    type,
    name: name || key,
    position,
    config: structuredClone(DEFAULT_NODE_CONFIG[type]),
    retryMax: 0,
    retryIntervalSec: 5,
    timeoutSec: DEFAULT_TIMEOUT_SEC[type],
    onFailure: 'abort',
  };
}

/* Entry and exit nodes for new and existing workflows */

export interface StartEndNodes {
  start: WorkflowNode;
  end: WorkflowNode;
}

function unusedKey(preferred: string, used: Set<string>): string {
  if (!used.has(preferred)) {
    used.add(preferred);
    return preferred;
  }
  const key = nextNodeKey(used);
  used.add(key);
  return key;
}

/**
 * Create a start/end pair. Prefer `start` and `end` as keys, falling back to
 * unused numbered keys. Callers can override the display names with localized text.
 */
export function createStartAndEndNodes(
  existingKeys: Iterable<string> = [],
  startPosition: { x: number; y: number } = { x: 80, y: 80 },
  endPosition: { x: number; y: number } = { x: 900, y: 80 }
): StartEndNodes {
  const used = new Set(existingKeys);
  const startKey = unusedKey('start', used);
  const endKey = unusedKey('end', used);
  return {
    start: createWorkflowNode('start', startKey, startPosition, 'Start'),
    end: createWorkflowNode('end', endKey, endPosition, 'End'),
  };
}

export interface EnsureEntryExitResult {
  definition: WorkflowDefinition;
  addedKeys: string[];
  changed: boolean;
}

/**
 * Add any missing entry or exit node and leave connections to the editor.
 * Place the nodes 320 px outside the existing bounds, or at x=80 and x=900 for an empty graph.
 */
export function ensureEntryExit(definition: WorkflowDefinition): EnsureEntryExitResult {
  const hasStart = definition.nodes.some((node) => node.type === 'start');
  const hasEnd = definition.nodes.some((node) => node.type === 'end');
  if (hasStart && hasEnd) return { definition, addedKeys: [], changed: false };

  const used = new Set(definition.nodes.map((node) => node.key));
  const xs = definition.nodes.map((node) => node.position?.x ?? 0);
  const ys = definition.nodes.map((node) => node.position?.y ?? 0);
  const startX = xs.length > 0 ? Math.min(...xs) - 320 : 80;
  const endX = xs.length > 0 ? Math.max(...xs) + 320 : 900;
  const edgeY = ys.length > 0 ? Math.min(...ys) : 80;

  const added: WorkflowNode[] = [];
  const addedKeys: string[] = [];

  if (!hasStart) {
    const key = unusedKey('start', used);
    added.push(createWorkflowNode('start', key, { x: startX, y: edgeY }, 'Start'));
    addedKeys.push(key);
  }
  if (!hasEnd) {
    const key = unusedKey('end', used);
    added.push(createWorkflowNode('end', key, { x: endX, y: edgeY }, 'End'));
    addedKeys.push(key);
  }

  return {
    definition: { ...definition, nodes: [...definition.nodes, ...added] },
    addedKeys,
    changed: added.length > 0,
  };
}
