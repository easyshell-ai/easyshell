/**
 * Variable references for the workflow editor (design §2.3).
 *
 * These React-independent functions expose workflow inputs, start-node outputs,
 * ancestor outputs, and outputVar aliases to the searchable variable picker.
 *
 * Paths:
 * - Workflow input: `run.input.<name>`
 * - Start-node output: `nodes.<startKey>.output.<name>`
 * - Other node output: `nodes.<key>.output[.<field>]`
 * - Output alias: `<alias>[.<field>]`, equivalent to `nodes.<key>.output`
 */

import type {
  VariableSpec,
  VariableValueType,
  WorkflowDefinition,
  WorkflowNode,
  WorkflowNodeType,
} from './types';

export type VariableGroupKind = 'input' | 'start' | 'node' | 'alias';

export interface WorkflowVariableRef {
  /** Full path to insert into a template or expression. */
  path: string;
  /** Short picker label from the field or node name, before localization. */
  label: string;
  /** Value type for the badge, omitted when the output schema is unknown. */
  type?: VariableValueType;
  required?: boolean;
  description?: string;
  /** Owning node key, absent for workflow inputs. */
  nodeKey?: string;
  /** Only the full output is available because individual fields are unknown, as with script-exec. */
  opaque?: boolean;
}

export interface WorkflowVariableGroup {
  id: string;
  kind: VariableGroupKind;
  /** Group label from the node or fixed schema name. The UI can localize it. */
  label: string;
  /** Node key for a node-specific group. */
  nodeKey?: string;
  refs: WorkflowVariableRef[];
}

export const VARIABLE_GROUP_INPUT = 'run-input';
export const VARIABLE_GROUP_ALIAS = 'output-var';

export function variableGroupIdForNode(key: string): string {
  return `node:${key}`;
}

interface KnownField {
  name: string;
  type: VariableValueType;
  description?: string;
}

/** Known output schemas (§2.3). Derive the start schema from definition.variables. */
const KNOWN_OUTPUT_FIELDS: Partial<Record<WorkflowNodeType, KnownField[]>> = {
  condition: [{ name: 'result', type: 'boolean', description: 'workflow.variable.output.condition.result' }],
  notify: [
    { name: 'delivered', type: 'json', description: 'workflow.variable.output.notify.delivered' },
    { name: 'failed', type: 'json', description: 'workflow.variable.output.notify.failed' },
    { name: 'skipped', type: 'json', description: 'workflow.variable.output.notify.skipped' },
  ],
  approval: [
    { name: 'decision', type: 'string', description: 'workflow.variable.output.approval.decision' },
    { name: 'comment', type: 'string', description: 'workflow.variable.output.approval.comment' },
    { name: 'decidedBy', type: 'number', description: 'workflow.variable.output.approval.decidedBy' },
  ],
  wait: [{ name: 'waitedMs', type: 'number', description: 'workflow.variable.output.wait.waitedMs' }],
  'ai-analyze': [
    { name: 'text', type: 'string', description: 'workflow.variable.output.ai-analyze.text' },
    { name: 'json', type: 'json', description: 'workflow.variable.output.ai-analyze.json' },
    { name: 'structured', type: 'boolean', description: 'workflow.variable.output.ai-analyze.structured' },
    { name: 'model', type: 'string', description: 'workflow.variable.output.ai-analyze.model' },
    { name: 'truncated', type: 'boolean', description: 'workflow.variable.output.ai-analyze.truncated' },
  ],
  llm: [
    { name: 'text', type: 'string', description: 'workflow.variable.output.llm.text' },
    { name: 'json', type: 'json', description: 'workflow.variable.output.llm.json' },
    { name: 'structured', type: 'boolean', description: 'workflow.variable.output.llm.structured' },
    { name: 'model', type: 'string', description: 'workflow.variable.output.llm.model' },
  ],
  classifier: [
    { name: 'class', type: 'string', description: 'workflow.variable.output.classifier.class' },
    { name: 'reason', type: 'string', description: 'workflow.variable.output.classifier.reason' },
    { name: 'raw', type: 'string', description: 'workflow.variable.output.classifier.raw' },
  ],
};

function configString(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value : undefined;
}

/** Extract valid names from {name, value} entries in transform.mappings and end.outputs. */
function namedConfigEntries(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  const names: string[] = [];
  for (const item of value) {
    if (!item || typeof item !== 'object') continue;
    const name = configString((item as { name?: unknown }).name)?.trim();
    if (name && !names.includes(name)) names.push(name);
  }
  return names;
}

/**
 * Return known output fields for a node. Transform and end derive their fields
 * from config names. Script execution has no output schema, so only the full output is exposed.
 */
export function knownOutputFieldsOf(node: WorkflowNode): KnownField[] {
  const fields = KNOWN_OUTPUT_FIELDS[node.type];
  if (fields) {
    if ((node.type === 'llm' || node.type === 'ai-analyze') &&
        node.config?.outputMode === 'json_schema_v1' &&
        typeof node.config?.jsonSchema === 'string') {
      try {
        const schema = JSON.parse(node.config.jsonSchema);
        if (schema && schema.type === 'object' && schema.properties && typeof schema.properties === 'object' && !Array.isArray(schema.properties)) {
          const discovered: KnownField[] = Object.entries(schema.properties)
            .filter(([name, value]) => /^[a-zA-Z_][a-zA-Z0-9_]*$/.test(name) && value != null && typeof value === 'object' && !Array.isArray(value))
            .map(([name, value]) => {
              const type = (value as { type?: unknown }).type;
              return { name: `json.${name}`, type: type === 'string' || type === 'boolean' ? type : type === 'number' || type === 'integer' ? 'number' : 'json' };
            });
          return [...fields, ...discovered];
        }
      } catch { /* Do not infer fields if the source cannot be parsed. */ }
    }
    return fields;
  }
  if (node.type === 'transform') {
    return namedConfigEntries(node.config?.mappings).map((name) => ({ name, type: 'json' as const }));
  }
  if (node.type === 'end') {
    return namedConfigEntries(node.config?.outputs).map((name) => ({ name, type: 'json' as const }));
  }
  return [];
}

function nodeRefs(node: WorkflowNode): WorkflowVariableRef[] {
  const basePath = `nodes.${node.key}.output`;
  const refs: WorkflowVariableRef[] = [
    {
      path: basePath,
      label: 'output',
      type: 'json',
      nodeKey: node.key,
    },
  ];
  for (const field of knownOutputFieldsOf(node)) {
    refs.push({
      path: `${basePath}.${field.name}`,
      label: field.name,
      type: field.type,
      description: field.description,
      nodeKey: node.key,
    });
  }
  return refs;
}

function startRefs(node: WorkflowNode, variables: Record<string, VariableSpec>): WorkflowVariableRef[] {
  return Object.entries(variables || {}).map(([name, spec]) => ({
    path: `nodes.${node.key}.output.${name}`,
    label: name,
    type: spec?.type,
    required: spec?.required,
    description: spec?.description,
    nodeKey: node.key,
  }));
}

function inputGroup(variables: Record<string, VariableSpec>): WorkflowVariableGroup {
  return {
    id: VARIABLE_GROUP_INPUT,
    kind: 'input',
    label: 'run.input',
    refs: Object.entries(variables || {}).map(([name, spec]) => ({
      path: `run.input.${name}`,
      label: name,
      type: spec?.type,
      required: spec?.required,
      description: spec?.description,
    })),
  };
}

function aliasRefs(node: WorkflowNode): WorkflowVariableRef[] {
  const alias = configString(node.outputVar)?.trim();
  if (!alias) return [];
  const refs: WorkflowVariableRef[] = [
    { path: alias, label: alias, type: 'json', nodeKey: node.key },
  ];
  for (const field of knownOutputFieldsOf(node)) {
    refs.push({
      path: `${alias}.${field.name}`,
      label: `${alias}.${field.name}`,
      type: field.type,
      description: field.description,
      nodeKey: node.key,
    });
  }
  return refs;
}

/** List transitive ancestors, excluding the node itself. The visited set terminates traversal even if a legacy definition contains a cycle. */
export function ancestorKeysOf(definition: WorkflowDefinition, nodeKey: string): Set<string> {
  const incoming = new Map<string, string[]>();
  for (const edge of definition.edges || []) {
    if (!incoming.has(edge.to)) incoming.set(edge.to, []);
    incoming.get(edge.to)!.push(edge.from);
  }
  const ancestors = new Set<string>();
  const stack = [...(incoming.get(nodeKey) || [])];
  while (stack.length > 0) {
    const key = stack.pop()!;
    if (key === nodeKey || ancestors.has(key)) continue;
    ancestors.add(key);
    for (const parent of incoming.get(key) || []) stack.push(parent);
  }
  return ancestors;
}

function buildGroups(
  definition: WorkflowDefinition,
  ancestorFilter?: Set<string>
): WorkflowVariableGroup[] {
  const variables = definition.variables || {};
  const groups: WorkflowVariableGroup[] = [inputGroup(variables)];

  const allowed = (node: WorkflowNode): boolean =>
    !ancestorFilter || ancestorFilter.has(node.key);

  for (const node of definition.nodes || []) {
    // Start outputs mirror the workflow inputs. Keep the input group even when filtering the start node itself.
    if (node.type !== 'start' || !allowed(node)) continue;
    const refs = startRefs(node, variables);
    if (refs.length > 0) {
      groups.push({
        id: variableGroupIdForNode(node.key),
        kind: 'start',
        label: node.name || node.key,
        nodeKey: node.key,
        refs,
      });
    }
  }

  for (const node of definition.nodes || []) {
    if (node.type === 'start' || !allowed(node)) continue;
    groups.push({
      id: variableGroupIdForNode(node.key),
      kind: 'node',
      label: node.name || node.key,
      nodeKey: node.key,
      refs: nodeRefs(node),
    });
  }

  const aliases: WorkflowVariableRef[] = [];
  for (const node of definition.nodes || []) {
    if (!allowed(node)) continue;
    aliases.push(...aliasRefs(node));
  }
  if (aliases.length > 0) {
    groups.push({
      id: VARIABLE_GROUP_ALIAS,
      kind: 'alias',
      label: 'outputVar',
      refs: aliases,
    });
  }

  return groups;
}

/** List all references in the definition without filtering by ancestry, for templates and documentation. */
export function workflowVariablesOf(definition: WorkflowDefinition): WorkflowVariableGroup[] {
  return buildGroups(definition);
}

/** List only references from a node's ancestors to avoid unavailable values at runtime. */
export function availableVariablesForNode(
  definition: WorkflowDefinition,
  nodeKey: string
): WorkflowVariableGroup[] {
  return buildGroups(definition, ancestorKeysOf(definition, nodeKey));
}
