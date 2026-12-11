/**
 * TypeScript representation of definition_json. The server models in workflow/model
 * define the schema and reject unknown fields. See definition.schema.json (§4.1 / NF-4).
 *
 * Field names mirror WorkflowDefinition, WorkflowNode, WorkflowEdge, and VariableSpec.
 * The editor uses these types; the server performs authoritative validation.
 */

export type WorkflowNodeType =
  | 'start'
  | 'script-exec'
  | 'transform'
  | 'condition'
  | 'ai-analyze'
  | 'llm'
  | 'classifier'
  | 'code'
  | 'approval'
  | 'notify'
  | 'wait'
  | 'end';

export type VariableValueType = 'string' | 'number' | 'boolean' | 'json';

export interface VariableSpec {
  type: VariableValueType;
  /** Display name in the run dialog. Defaults to the variable name. */
  label?: string;
  required?: boolean;
  default?: unknown;
  description?: string;
  /** Allowed values for string inputs. The run dialog renders a Select when nonempty. */
  options?: string[];
}

/** abort / skip / partial / compensate(M2) */
export type FailurePolicyCode = 'abort' | 'skip' | 'partial' | 'compensate';

/**
 * Node-specific configuration keys match the server executors exactly:
 * script-exec → `ScriptExecNodeExecutor.configString("script")` /
 *   `configMap("targets")` / `config.get("parameters")` / `config.get("rawParams")`
 * notify       → `NotifyNodeExecutor.configList("channels")` / `configString("messageTemplate")`
 * approval     → `ApprovalNodeExecutor.configString("title"|"mode"|"onTimeout")`
 * condition    → `ConditionNodeExecutor.configString("expression")`
 * wait         → `WaitNodeExecutor.configInt("durationSec")`
 */

export type TargetsMode = 'explicit' | 'cluster' | 'tag' | 'variable';

export interface TargetsConfig {
  mode: TargetsMode;
  /** Agent IDs in explicit mode. */
  agentIds?: string[];
  /** Cluster IDs in cluster mode. */
  clusterIds?: number[];
  /** Tag IDs in tag mode. */
  tagIds?: number[];
  /** Expression path to an upstream host list in variable mode. */
  variableRef?: string;
}

export interface ScriptExecConfig {
  /** Text used for preflight validation. On publish, the server verifies and snapshots library sources. */
  script?: string;
  /** Legacy draft field. It does not enable the script library as a source. */
  scriptId?: string;
  scriptSource?: ScriptLibrarySource;
  /** Parameter values: literals or ${path} expressions. */
  parameters?: Record<string, string>;
  /** Parameters declared as `{{NAME:raw}}`. Requires riskPolicy to allow medium risk. */
  rawParams?: string[];
  /** Target selection. Publishing fails if the mode is missing. */
  targets?: TargetsConfig;
  /** Defaults to reject. */
  onUnsafeValue?: 'reject' | 'raw' | 'truncate';
  /** Defaults to block. */
  riskPolicy?: 'block' | 'allow_medium' | 'strict';
  /** Task dispatch timeout in seconds, separate from the node's timeoutSec. */
  timeoutSeconds?: number;
}

export interface ScriptLibrarySource {
  kind: 'library-v1';
  scriptId: number;
  version: number;
  sha256: string;
}

export interface NotifyConfig {
  /** One to six channel keys: telegram, discord, dingtalk, slack, feishu, or wechat-work. */
  channels?: string[];
  /** Message template: supports ${path} and {{NAME}} values from parameters. */
  messageTemplate?: string;
  /** Values for {{NAME}} placeholders. */
  parameters?: Record<string, string>;
  /** Defaults to info. Other levels prefix the message. */
  level?: 'info' | 'warning' | 'error';
}

export type ApprovalMode = 'approval' | 'human-confirm';

export interface ApprovalConfig {
  /** Defaults to approval. The human-confirm mode adds a manual confirmation prefix to the title. */
  mode?: ApprovalMode;
  /** Required approval title. Supports template rendering. */
  title?: string;
  /** Details template. Defaults to the executor's built-in snapshot. */
  detailTemplate?: string;
  /** Approver roles: ADMIN by default, or SUPER_ADMIN. */
  /** 60..604800 */
  timeoutSec?: number;
  /** Defaults to reject. */
  onTimeout?: 'approve' | 'reject' | 'fail';
  /** Values for {{NAME}} placeholders in the title and details templates. */
  parameters?: Record<string, string>;
}

export interface WaitConfig {
  /** 1..3600 */
  durationSec?: number;
}

export interface ConditionConfig {
  /** Condition expression, limited to 512 characters and the allowed syntax. */
  expression?: string;
}

/**
 * Start-node inputs are defined in definition.variables (§2.1).
 * This empty interface keeps the type-based dispatch in NodeFormPanel and the inspector consistent.
 */
// eslint-disable-next-line @typescript-eslint/no-empty-object-type
export interface StartConfig {}

export interface TransformMapping {
  name: string;
  /** A literal or ${path}. A standalone ${path} preserves the original value type. */
  value: string;
}

export interface TransformConfig {
  mappings?: TransformMapping[];
}

export type AiOutputMode = 'text' | 'json' | 'json_schema_v1' | (string & {});

export interface AiAnalyzeConfig {
  instructions?: string;
  /** Expression such as ${nodes.check.output}. The resolved input can be truncated to maxInputChars. */
  input?: string;
  /** Defaults to 8000. The model analyzes input without executing commands. */
  maxInputChars?: number;
  /** Defaults to text. JSON mode requests structured JSON from the model. */
  outputMode?: AiOutputMode;
  /** A prompt hint in legacy JSON mode; validated by the server in json_schema_v1 mode. */
  jsonSchema?: string;
}

/** LLM node for text or structured JSON generation without command execution. */
export interface LlmConfig {
  /** null selects the default AI provider. */
  provider?: string | null;
  /** null selects the provider's default model. */
  model?: string | null;
  systemPrompt?: string;
  /** Required template; supports ${path}. */
  userPrompt?: string;
  /** Defaults to text. */
  outputMode?: AiOutputMode;
  /** Schema hint in JSON mode. */
  jsonSchema?: string;
  /** 0..2 */
  temperature?: number;
  /** 1000..32000 */
  maxInputChars?: number;
}

export interface ClassifierClass {
  name: string;
  description?: string;
}

/** Classifier node with one outgoing handle per class, plus default. */
export interface ClassifierConfig {
  input?: string;
  classes?: ClassifierClass[];
  instructions?: string;
  provider?: string | null;
  model?: string | null;
}

export type CodeLanguage = 'javascript' | 'python';

/** Sandbox node for data transformations without host operations. */
export interface CodeConfig {
  language?: CodeLanguage;
  code?: string;
  inputs?: Record<string, string>;
  /** Guest execution budget: 1..5 seconds; isolated startup has a separate bounded allowance. */
  timeoutSec?: number;
}

export interface EndOutput {
  name: string;
  /** A literal or ${path}. A standalone ${path} preserves the original value type. */
  value: string;
}

export interface EndConfig {
  outputs?: EndOutput[];
}

export interface WorkflowNode {
  /** Stable ID within the graph, matching ^[a-z][a-z0-9_]{0,63}$. */
  key: string;
  type: WorkflowNodeType;
  name: string;
  position: { x: number; y: number };
  /** Node-specific configuration. */
  config: Record<string, unknown>;
  retryMax?: number;
  retryIntervalSec?: number;
  /** null uses engine.default-node-timeout-sec. */
  timeoutSec?: number | null;
  onFailure?: FailurePolicyCode;
  outputVar?: string;
  /** Defaults to reject. */
  onUnsafeValue?: 'reject' | 'raw' | 'truncate';
  /** Defaults to block. */
  riskPolicy?: 'block' | 'allow_medium' | 'strict';
}

export interface WorkflowEdge {
  id: string;
  from: string;
  to: string;
  /**
   * Outgoing handle (§2.2): use `true` or `false` for condition nodes, named handles
   * for classifiers, and an optional `out` elsewhere. Legacy condition edges infer it from the expression.
   */
  sourceHandle?: string;
  /** Legacy edge gate. A condition node's true/false handle takes precedence. */
  condition?: string;
  onUpstreamFailure?: 'abort' | 'skip' | 'partial';
}

export interface WorkflowDefinition {
  schemaVersion: 1;
  defaultOnUpstreamFailure: 'abort' | 'skip' | 'partial';
  onRejection: 'abort' | 'continue';
  variables: Record<string, VariableSpec>;
  nodes: WorkflowNode[];
  edges: WorkflowEdge[];
}

/* API types (§6.1 / §6.2) */

import type { PageResponse } from '../../types';

export type { PageResponse };

export type WorkflowStatus = 'draft' | 'published' | 'archived';
export type WorkflowVisibility = 'private' | 'public';

export interface WorkflowSummary {
  id: number;
  name: string;
  description?: string | null;
  category?: string | null;
  status: WorkflowStatus;
  visibility: WorkflowVisibility;
  currentVersionId?: number | null;
  currentVersion?: number | null;
  runCount: number;
  successCount: number;
  failedCount?: number;
  cancelledCount?: number;
  timeoutCount?: number;
  /** Includes pending, queued and waiting runs. */
  runningCount?: number;
  /** Interrupted or unrecognized historical states, not assumed to be active. */
  unknownCount?: number;
  lastRunAt?: string | null;
  createdBy: number;
  createdAt: string;
  updatedAt?: string | null;
}

export interface WorkflowVersionSummary {
  id: number;
  version: number;
  baseVersion: number;
  definitionSha256?: string | null;
  changelog?: string | null;
  isValid: boolean;
  estimatedRisk?: string | null;
  publishedAt?: string | null;
  createdAt: string;
}

export interface WorkflowVersionDetail extends WorkflowVersionSummary {
  definition: WorkflowDefinition;
}

export interface WorkflowDetail {
  workflow: WorkflowSummary;
  versions: WorkflowVersionSummary[];
  /** Draft version, or null if absent. Publishing creates a new draft automatically (G-14). */
  draft: WorkflowVersionDetail | null;
}

export interface ValidationIssue {
  severity: 'ERROR' | 'WARNING';
  code: string;
  message: string;
  nodeKey?: string | null;
}

/**
 * Response to POST /{id}/validate and to a 422 publish failure.
 * estimatedRisk is computed before interpolation and must be labeled as an estimate (G-16).
 */
export interface WorkflowValidationResult {
  valid: boolean;
  issues: ValidationIssue[];
  estimatedRisk?: string | null;
  riskMatches?: string[] | null;
}

export type RunStatus =
  | 'pending'
  | 'queued'
  | 'running'
  | 'waiting'
  | 'succeeded'
  | 'failed'
  | 'cancelled'
  | 'timeout'
  | 'interrupted';

export type NodeRunStatus =
  | 'pending'
  | 'running'
  | 'waiting'
  | 'succeeded'
  | 'failed'
  | 'skipped'
  | 'cancelled'
  | 'timeout';

/** List, trigger, and cancel responses contain control fields without the run snapshot. */
export interface WorkflowRunControlSummary {
  id: string;
  workflowId: number;
  versionId: number;
  versionNo: number;
  triggerType: 'manual' | 'scheduled' | 'replay';
  status: RunStatus;
  cancelRequested: boolean;
  startedBy: number;
  createdAt: string;
  startedAt?: string | null;
  finishedAt?: string | null;
  durationMs?: number | null;
}

export interface WorkflowRun extends WorkflowRunControlSummary {
  input?: Record<string, unknown> | null;
  output?: Record<string, unknown> | null;
  errorMessage?: string | null;
  variables?: Record<string, unknown> | null;
  variablesTruncated?: boolean;
  currentNodes?: string[] | null;
}

export interface WorkflowNodeRun {
  id: string;
  runId: string;
  nodeKey: string;
  nodeType: WorkflowNodeType;
  attempt: number;
  status: NodeRunStatus;
  taskId?: string | null;
  input?: Record<string, unknown> | null;
  output?: Record<string, unknown> | null;
  errorMessage?: string | null;
  warningMessage?: string | null;
  createdAt: string;
  finishedAt?: string | null;
}

export interface WorkflowRunDetail {
  run: WorkflowRun;
  nodeRuns: WorkflowNodeRun[];
}

/** Result of testing one node (POST /runs/{runId}/nodes/{nodeKey}/test-run). */
export interface WorkflowTestRun {
  nodeKey: string;
  nodeType: WorkflowNodeType | string;
  /** incomplete is input-only preview, not execution proof. */
  status: 'ok' | 'blocked' | 'incomplete' | 'unavailable' | string;
  riskLevel?: string | null;
  /** Retains matched patterns only, without the original command text (§6.2 / B2 #13). */
  riskMatches?: string[] | null;
  riskPolicy?: string | null;
  /** Full script after L2 rendering. null for condition nodes. */
  renderedScript?: string | null;
  resolvedParameters?: Record<string, string> | null;
  conditionResult?: boolean | null;
  targetAgentCount?: number | null;
  warnings?: string[] | null;
}

export type ApprovalStatus = 'pending' | 'approved' | 'rejected' | 'timeout' | 'cancelled';

export interface WorkflowApproval {
  canApprove?: boolean;
  canReject?: boolean;
  approveUnavailableReason?: string | null;
  rejectUnavailableReason?: string | null;
  id: number;
  runId: string;
  workflowId?: number | null;
  workflowName?: string | null;
  nodeKey: string;
  nodeType: string;
  title: string;
  detail?: Record<string, unknown> | null;
  riskLevel?: string | null;
  /** Retains matched patterns only, without the original command text (§6.2 / B2 #13). */
  riskMatches?: string | null;
  status: ApprovalStatus;
  decidedBy?: number | null;
  decidedAt?: string | null;
  reason?: string | null;
  expiresAt?: string | null;
  createdAt: string;
}
