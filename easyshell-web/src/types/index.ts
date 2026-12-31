import type { WorkflowDraftResultEnvelope } from '../pages/ai/chat/workflowToolResult';
import type { ToolOutcome } from '../pages/ai/chat/toolOutcome';
import type { RuleSummary } from './clusterRules';
import type { AssetAppearance } from './inventoryAppearance';

export interface ApiResponse<T> {
  code: number;
  message: string;
  errorCode?: string | null;
  data: T;
}

export interface PageResponse<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  size: number;
  number: number;
}

export interface LoginRequest {
  username: string;
  password: string;
}

export interface LoginResponse {
  accessToken: string;
  refreshToken: string;
}

export interface UserVO {
  id: number;
  username: string;
  email: string;
  /** Legacy compatibility output; the lite edition always returns "user". */
  role: string;
  status: number;
  lastLoginAt: string;
  createdAt: string;
}

/** Minimal active-account entry exposed to ordinary features such as scheduled tasks. */
export interface UserDirectoryVO {
  id: number;
  username: string;
  status: number;
}

export interface UserCreateRequest {
  username: string;
  password: string;
  email?: string;
}

export interface UserUpdateRequest {
  email?: string;
  status?: number;
}

export interface PasswordResetRequest {
  newPassword: string;
}

export interface SystemConfigVO {
  id: number;
  configKey: string;
  configValue: string;
  description: string;
  configGroup: string;
  updatedAt: string;
}

export interface SystemConfigRequest {
  configKey: string;
  configValue: string;
  description?: string;
  configGroup?: string;
}

export interface AgentRuntimeInfo {
  agentVersion?: string | null;
  buildCommit?: string | null;
  buildTime?: string | null;
  goVersion?: string | null;
  protocolVersion?: number | null;
  authMode?: 'legacy' | 'bound' | null;
  serverUrl?: string | null;
  identityServerUrl?: string | null;
  heartbeatInterval?: number | null;
  metricsInterval?: number | null;
  logLevel?: string | null;
  fileRoot?: string | null;
  fileReadOnly?: boolean | null;
  fileMaxSizeMb?: number | null;
  fileMaxListEntries?: number | null;
  allowSystemRoot?: boolean | null;
  configHash?: string | null;
  configAppliedAt?: string | null;
  uptimeSeconds?: number | null;
  capabilities?: string[] | null;
}

export type AgentAuthMode = 'legacy' | 'bound';
export type AgentBootstrapOperation = 'INSTALL' | 'REINSTALL' | 'SWITCH_MODE' | 'REBIND' | 'MIGRATE_URL';
export type AgentBootstrapStatus = 'WAITING' | 'CONSUMED' | 'COMPLETED' | 'EXPIRED' | 'CANCELLED' | 'FAILED';
export type HostActionType = 'RESTART_AGENT' | 'REBOOT_HOST' | 'SHUTDOWN_HOST';
export type HostActionStatus = 'QUEUED' | 'SENT' | 'ACCEPTED' | 'COMPLETED' | 'UNKNOWN' | 'FAILED';

/** One-time install/reinstall/switch/rebind/migration session returned by the lifecycle API. */
export interface HostBootstrapSession {
  id: string;
  agentId: string;
  mode: AgentAuthMode;
  operation: AgentBootstrapOperation;
  fromMode?: AgentAuthMode | null;
  status: AgentBootstrapStatus;
  command?: string | null;
  expiresAt: string;
  serverUrl?: string | null;
  hostname?: string | null;
  generation?: number | null;
  warnings?: string[] | null;
  createdAt?: string | null;
  consumedAt?: string | null;
  completedAt?: string | null;
  error?: string | null;
  /** True when the control plane executed the managed SSH command itself. */
  autoExecuted?: boolean;
  executionStatus?: string | null;
}

/** A host power or Agent restart request; status is authoritative and UNKNOWN is never retried. */
export interface HostAction {
  id: string;
  agentId: string;
  generation?: number | null;
  action: HostActionType;
  status: HostActionStatus;
  requestedBy?: number | null;
  reason?: string | null;
  createdAt: string;
  sentAt?: string | null;
  completedAt?: string | null;
  error?: string | null;
}

export interface AgentConfigValues {
  heartbeatInterval?: number | null;
  logLevel?: string | null;
  [key: string]: unknown;
}

/** Desired versus applied Agent configuration; pending means the Agent has not reported the desired hash. */
export interface AgentConfigState {
  desired: AgentConfigValues;
  applied?: AgentConfigValues | null;
  desiredHash?: string | null;
  appliedHash?: string | null;
  pending: boolean;
  editable: string[];
  restartRequired?: boolean;
  appliedAt?: string | null;
  updatedAt?: string | null;
}

export interface Agent {
  id: string;
  hostname: string;
  ip: string;
  os: string;
  arch: string;
  kernel: string;
  cpuModel: string;
  cpuCores: number;
  memTotal: number;
  agentVersion: string;
  status: number;
  lastHeartbeat: string;
  lastHeartbeatAgeSeconds?: number | null;
  lastHeartbeatEpochMs?: number | null;
  registeredEpochMs?: number | null;
  heartbeatObservedAt?: number;
  connected?: boolean;
  cpuUsage: number;
  memUsage: number;
  diskUsage: number;
  registeredAt: string;
  createdAt: string;
  updatedAt: string;
  authMode?: 'legacy' | 'bound' | null;
  generation?: number | null;
  lifecyclePending?: boolean | null;
  lifecycleState?: string | null;
  runtime?: AgentRuntimeInfo | null;
}

export interface ScriptSummary {
  id: number;
  name: string;
  description: string;
  scriptType: string;
  supportedOS?: string[];
  isPublic: boolean;
  isTemplate: boolean;
  version: number;
  updatedAt: string;
}

export interface Script extends ScriptSummary {
  content: string;
  contentSha256?: string;
  createdBy: string;
  createdAt: string;
}

export interface ScriptRequest {
  name: string;
  description: string;
  content: string;
  scriptType: string;
  supportedOS?: string[];
}

export interface Task {
  id: string;
  name: string;
  scriptId: number;
  scriptContent: string;
  scriptPreview?: string;
  scriptType: string;
  timeoutSeconds: number;
  status: number;
  totalCount: number;
  successCount: number;
  failedCount: number;
  createdBy: string;
  startedAt: string;
  finishedAt: string;
  createdAt: string;
  riskLevel?: string;
  approvalStatus?: string;
  source?: string;
  targetAgentIds?: string;
}

export interface TaskCreateRequest {
  name: string;
  scriptId?: number;
  scriptContent?: string;
  agentIds?: string[];
  clusterIds?: number[];
  tagIds?: number[];
  timeoutSeconds: number;
  parameters?: Record<string, string>;
}

export interface Job {
  id: string;
  taskId: string;
  agentId: string;
  status: number;
  exitCode: number;
  output: string;
  startedAt: string;
  finishedAt: string;
}

export interface TaskDetail {
  confirmation?: {
    id: string;
    status: string;
    dispatchedTaskId: string | null;
    expiresAt: string;
    confirmable: boolean;
    source?: string | null;
    collector?: { ruleName: string; intervalSeconds: number } | null;
    submittedBy?: number | null;
    targets?: { agentId: string; generation: number }[] | null;
    scriptPreview?: string | null;
    timeoutSeconds?: number | null;
  } | null;
  task: Task;
  jobs: Job[];
}

export interface AgentBriefVO {
  id: string;
  generation?: number | null;
  hostname: string;
  ip: string;
  cpuUsage: number | null;
  memUsage: number | null;
  diskUsage: number | null;
  lastHeartbeat: string | null;
}

export interface DashboardStats {
  totalAgents: number;
  onlineAgents: number;
  offlineAgents: number;
  scriptsAvailable: boolean;
  totalScripts: number | null;
  tasksAvailable: boolean;
  totalTasks: number | null;
  avgCpuUsage: number | null;
  avgMemUsage: number | null;
  avgDiskUsage: number | null;
  recentTasks: Task[] | null;
  onlineAgentDetails: AgentBriefVO[];
  unstableAgents: number;
  todayTasks: number | null;
  todaySuccessTasks: number | null;
  todayFailedTasks: number | null;
  taskSuccessRate: number | null;
  todayTaskSuccessRate?: number | null;
  successfulTasks?: number | null;
  terminalTasks?: number | null;
  highCpuAgents: number;
  highMemAgents: number;
  highDiskAgents: number;
}

export interface MetricSnapshot {
  id: number;
  agentId: string;
  cpuUsage: number;
  memUsage: number;
  diskUsage: number;
  recordedAt: string;
}

export type ClusterCustomFieldType = 'text' | 'single_select' | 'multi_select';

export interface ClusterCustomField {
  id: number;
  label: string;
  type: ClusterCustomFieldType;
  options: string[];
  required: boolean;
  sortOrder: number;
}

export interface ClusterCustomFieldRequest {
  id?: number;
  label: string;
  type: ClusterCustomFieldType;
  options?: string[];
  required?: boolean;
  sortOrder?: number;
}

export type ClusterFieldValue = string | string[] | null;

export interface ClusterVO {
  id: number;
  name: string;
  description: string;
  appearance?: AssetAppearance | null;
  agentCount: number;
  /** Visible members currently online; omitted by older servers. */
  onlineAgentCount?: number | null;
  /** Averages over visible members with a reported value; omitted by older servers. */
  avgCpuUsage?: number | null;
  avgMemUsage?: number | null;
  avgDiskUsage?: number | null;
  createdBy: number;
  createdAt: string;
  updatedAt?: string | null;
  customFields?: ClusterCustomField[];
  ruleSummary?: RuleSummary | null;
}

export interface ClusterDetailVO {
  id: number;
  name: string;
  description: string;
  appearance?: AssetAppearance | null;
  createdBy: number;
  createdAt?: string;
  membershipRevision?: number;
  agents: Agent[];
  customFields?: ClusterCustomField[];
  memberFieldValues?: Record<string, Record<string, ClusterFieldValue>>;
  ruleSummary?: RuleSummary | null;
}

export interface ClusterRequest {
  name: string;
  description?: string;
  appearance?: AssetAppearance;
  customFields?: ClusterCustomFieldRequest[];
}

export interface TagVO {
  id: number;
  name: string;
  color: string;
  agentCount: number;
}

export interface TagRequest {
  name: string;
  color?: string;
}

export interface AuditLog {
  id: number;
  userId: number;
  username: string;
  action: string;
  resourceType: string;
  resourceId: string;
  detail: string;
  ip: string;
  result: string;
  createdAt: string;
}

export interface AuditLogStatsBucket {
  key: string;
  count: number;
}

export interface AuditLogStats {
  total: number;
  success: number;
  failed: number;
  today: number;
  uniqueUsers: number;
  topActions: AuditLogStatsBucket[];
  topResources: AuditLogStatsBucket[];
}

export interface HostProvisionRequest {
  ip: string;
  sshPort: number;
  sshUsername: string;
  sshPassword?: string;
  authType?: 'password' | 'key';
  sshPrivateKey?: string;
  hostName?: string;
  appearance?: AssetAppearance;
  authMode?: 'legacy' | 'bound';
  deployNow?: boolean;
}

export interface HostCredentialVO {
  id: number | null;
  ip: string;
  sshPort: number;
  sshUsername: string;
  authType: string;
  hostName: string | null;
  agentId: string | null;
  provisionStatus: string;
  provisionLog: string;
  errorMessage: string | null;
  createdAt: string;
  updatedAt: string;
  // Agent-merged fields (from unified list)
  latestAttemptId?: string | null;
  latestAttemptOperation?: string | null;
  attemptSummary?: string | null;
  archived?: boolean;
  queueErrorCode?: string | null;
  targetRevision?: number | null;
  eligibleRevision?: number | null;
  inspectedAt?: string | null;
  /** True only when a unique proven managed installation can be reinstalled/uninstalled. */
  managedInstallAvailable?: boolean;
  /** SHA-256 hex of the pinned SSH host key; null until first connection or after reset. */
  hostKeySha256?: string | null;
  hostname: string | null;
  os: string | null;
  arch: string | null;
  kernel: string | null;
  cpuModel: string | null;
  cpuCores: number | null;
  memTotal: number | null;
  agentVersion: string | null;
  agentStatus: number | null;
  lastHeartbeat: string | null;
  lastHeartbeatEpochMs?: number | null;
  registeredEpochMs?: number | null;
  cpuUsage: number | null;
  memUsage: number | null;
  diskUsage: number | null;
  registeredAt: string | null;
  authMode?: 'legacy' | 'bound' | null;
  generation?: number | null;
  lifecyclePending?: boolean | null;
  lifecycleState?: string | null;
  runtime?: AgentRuntimeInfo | null;
}

export type HostInfo = Agent;

export interface HostImportResult {
  saved: HostCredentialVO[];
  errors: { row: number; code: string }[];
}
export interface HostDeployResult {
  credentialId: number;
  accepted: boolean;
  attemptId: string | null;
  code: string | null;
  target: HostCredentialVO;
}
export interface HostProvisionAttemptVO {
  id: string;
  credentialId: number;
  initiatedBy: number;
  actorName: string;
  operation: string;
  targetRevision: number;
  status: string;
  summary: string | null;
  finalizeState?: string | null;
  finalizeAttempts?: number;
  finalizeError?: string | null;
  createdAt: string;
  updatedAt: string;
  deadlineAt: string;
  finishedAt: string | null;
  auditPending: boolean;
  stages: { at: string; code: string }[];
}
/** Mirrors HostProvisionAttempts.Confirmation; contains no additional preview/effect fields. */
export interface HostManagedConfirmation {
  id: string;
  operation: string;
  installId: string;
  installRevision: number;
  targetRevision: number;
  artifactSha256: string;
  expiresAt: string;
}
export interface SettingDefinitionVO {
  key: string;
  type: string;
  minimum: number | null;
  maximum: number | null;
  allowedValues: string[];
  consumer: string;
  applicationTiming: string;
  supportStatus: string;
  writeSurfaces: string[];
  secret: boolean;
  applicability: { modelKey: string; excludedModels: string[]; excludedModelPrefixes: string[]; whenExcluded: string } | null;
  ownerPage?: string;
  section?: string;
  visibility?: 'normal' | 'advanced' | 'diagnostic';
  scope?: string;
  labelKey?: string;
  descriptionKey?: string;
  aliases?: string[];
  defaultValue?: string | null;
}

export interface AiProviderConfig {
  provider: string;
  apiKey: string;
  baseUrl: string;
  model: string;
  temperature?: number;
  topP?: number;
  maxTokens?: number;
}

export interface AiEmbeddingConfig {
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
}

export interface AiOrchestratorConfig {
  sopEnabled: boolean;
  memoryEnabled: boolean;
}

export interface AiChannelConfig {
  channel: string;
  enabled: boolean;
  settings: Record<string, string>;
}


export interface AiConfigVO {
  enabled: boolean;
  defaultProvider: string;
  providers: Record<string, AiProviderConfig>;
  channels: Record<string, AiChannelConfig>;
  embedding?: AiEmbeddingConfig;
  orchestrator?: AiOrchestratorConfig;
}

export interface AiConfigSaveRequest {
  enabled: boolean;
  defaultProvider?: string;
  providers?: Record<string, { apiKey?: string; baseUrl?: string; model?: string; temperature?: number; topP?: number; maxTokens?: number }>;
  channels?: Record<string, { enabled?: boolean; settings?: Record<string, string> }>;
  embedding?: { provider?: string; model?: string; apiKey?: string; baseUrl?: string };
  orchestrator?: { sopEnabled?: boolean; memoryEnabled?: boolean };
}

export interface AiTestRequest {
  provider: string;
  apiKey?: string;
  baseUrl?: string;
  model?: string;
}

export interface AiTestResult {
  success: boolean;
  message: string;
  responseTimeMs: number;
  modelInfo: string;
}

export type RiskLevel = 'LOW' | 'MEDIUM' | 'HIGH' | 'BANNED';

export interface CommandRisk {
  command: string;
  level: RiskLevel;
  reason: string;
}

export interface RiskAssessment {
  overallRisk: RiskLevel;
  commandRisks: CommandRisk[];
  bannedMatches: string[];
  autoExecutable: boolean;
  explanation: string;
}

export interface AiRiskRulesVO {
  bannedCommands: string[];
  highCommands: string[];
  lowCommands: string[];
  lowCompoundCommands?: string[];
  defaultBannedCommands?: string[];
  defaultHighCommands?: string[];
  defaultLowCommands?: string[];
  defaultLowCompoundCommands?: string[];
  builtinFromDeployment?: boolean;
}

export interface AiRiskRulesSaveRequest {
  bannedCommands?: string[];
  highCommands?: string[];
  lowCommands?: string[];
  lowCompoundCommands?: string[];
}

export interface AiRiskAssessRequest {
  scriptContent: string;
}

export type OpsSession = 'CONFIGURATION' | 'INCIDENT';

export interface AiChatSession {
  id: string;
  titlePending?: boolean;
  opsSession?: OpsSession | null;
  workspaceClusterId?: number | null;
  parentSessionId?: string | null;
  agentName?: string | null;
  title: string;
  provider: string;
  messageCount: number;
  createdAt: string;
  updatedAt: string;
  archivedAt?: string | null;
  /** Host-security transcripts are reachable from the security pages, not the chat sidebar. */
  securityInvestigation?: boolean;
  findingGeneration?: boolean;
  reviewOnly?: boolean;
}

export interface ChatTraceEntry {
  id: number;
  sessionId?: string;
  invocationId?: string | null;
  iteration?: number;
  role?: string;
  content?: string;
  toolName?: string;
  toolArgs?: string;
  toolResult?: string;
  agentName?: string;
  durationMs?: number;
  createdAt?: string;
}

export interface AiToolCall {
  toolCallId?: string;
  questionId?: string;
  toolName: string;
  toolArgs: string;
  toolResult?: string;
  /** Server-owned part state; live SSE rows have no status until the snapshot arrives. */
  partStatus?: 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  toolOutcome?: ToolOutcome;
  workflowDraftResult?: WorkflowDraftResultEnvelope;
}

/** Legacy responses may omit coverage and report a MIME-derived status. */
export interface AttachmentExtraction {
  parseStatus?: string | null;
  extractionCoverage?: 'COMPLETE' | 'PAGE_LIMIT' | 'CHAR_LIMIT' | 'NONE' | 'UNKNOWN' | null;
  textPages?: number | null;
  totalPages?: number | null;
}

export interface AiChatAttachment extends AttachmentExtraction {
  id: string;
  name: string;
  mediaType: string;
  sizeBytes: number;
  sessionId: string | null;
  messageId: number | null;
  createdAt: string;
  /** Preview is returned by upload/read, but omitted from history metadata. */
  text?: string;
  truncated?: boolean;
}

/** Snapshot supplied by the server; display metadata, never execution authorization. */
export interface ChatTargetRef {
  type: 'HOST' | 'CLUSTER';
  id: string;
  name: string | null;
  generation: number | null;
  sourceClusterId: string | null;
  sourceClusterName: string | null;
  membershipRevision: number | null;
}

export interface ChatFact {
  code: string;
  fields: Array<{ kind: 'VALUE' | 'DOMAIN'; value: string } | { kind: 'MISSING' | 'UNKNOWN' }>;
}

export interface ChatFacts {
  sections: Array<{ header: ChatFact[]; rows: ChatFact[][] }>;
}

export interface AiChatSegment {
  kind: 'text' | 'tool' | 'facts';
  facts?: ChatFacts;
  text?: string;
  toolCallId?: string;
  toolName?: string;
  toolArgs?: string;
  toolResult?: string;
  approvalTaskId?: string | null;
  questionId?: string;
  partStatus?: 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  toolOutcome?: ToolOutcome;
}

type ChatInputRole = 'user' | 'background';

export type ChatTaskOrigin =
  | 'OPS_CONFIGURE' | 'OPS_MANUAL' | 'OPS_INCIDENT' | 'OPS_FOLLOW_UP'
  | 'SCAN_MANUAL' | 'SCAN_RETRY' | 'SCAN_TIMER' | 'SCAN_IMMEDIATE'
  | 'FINDING_GENERATION' | 'DELEGATION' | 'UNKNOWN';

export interface AiChatMessage {
  id: number;
  sessionId: string;
  /** Position in a managed context, independent of source timestamps and IDs. */
  readonly contextOrdinal?: number;
  /** Original attachment/message provenance when displayed in a user branch. */
  readonly sourceSessionId?: string;
  role: ChatInputRole | 'assistant' | 'system' | 'tool';
  /** Confirmed provider response for this answer, never a composer preference. */
  readonly actualModel?: string | null;
  /** Background task input only; a subagent report has no origin. */
  readonly taskOrigin?: ChatTaskOrigin | null;
  content: string;
  toolName?: string;
  processData?: string;
  /** Ordered text/tool presentation for a completed assistant turn. */
  segments?: AiChatSegment[];
  /** Server-owned history column; never derived from processData. */
  toolResults?: WorkflowDraftResultEnvelope[];
  attachments?: AiChatAttachment[];
  readonly refs?: ChatTargetRef[] | null;
  createdAt: string;
}

export interface AiChatRequest {
  /** One immutable queue/steer intent, including retries after a lost receipt. */
  deliveryKey?: string;
  /** Only a steer is bound to the originating run, including receipt lookup. */
  expectedRunId?: string;
  /** Explicit consent for the exact ordinary ASK superseded by a new turn. */
  cancelQuestion?: { id: string; version: number };
  autoApprove?: import('../api/autoApprove').AutoApproveRequest;
  incidentRef?: string;
  viewerZone?: string;
  connectorId?: string;
  connectorQueryIds?: string[];
  executionMode?: 'PLAN' | 'BUILD';
  workspaceClusterId?: number | null;
  attachmentIds?: string[];
  sessionId?: string;
  agentKey?: 'expert' | 'operations' | 'security';
  message: string;
  provider?: string;
  model?: string;
  reasoningEffort?: 'low' | 'medium' | 'high';
  enableTools?: boolean;
  targetAgentIds?: string[];
}

export interface AiChatResponse {
  sessionId: string;
  content: string;
  /** Server-owned response projection; never included in chat requests. */
  readonly toolResults?: WorkflowDraftResultEnvelope[];
}

export type AgentEventType =
  | 'SESSION'
  | 'PLAN'
  | 'STEP_START'
  | 'THINKING'
  | 'TOOL_CALL'
  | 'TOOL_RESULT'
  | 'CONTENT'
  | 'FACTS'
  | 'STEP_COMPLETE'
  | 'APPROVAL'
  | 'PLATFORM_OPERATION_CONFIRMATION'
  | 'AWAITING_INPUT'
  | 'STEER_ADMITTED'
  | 'STEER_APPLIED'
  | 'DONE'
  | 'ERROR'
  // Phase 1 agentic additions
  | 'ITERATION_START'
  | 'MODEL_REASONING'
  | 'MODEL_USED'
  | 'REFLECTION'
  | 'SUBTASK_STARTED'
  | 'SUBTASK_COMPLETED'
  | 'SUBTASK_PROGRESS'
  // Phase 2 planning additions
  | 'PLAN_AWAIT_CONFIRMATION'
  | 'PLAN_CONFIRMED'
  | 'PLAN_REJECTED'
  | 'STEP_RETRY'
  | 'PLAN_SUMMARY'
  | 'REVIEW_START'
  | 'REVIEW_COMPLETE'
  | 'PARALLEL_START'
  | 'PARALLEL_PROGRESS'
  | 'PARALLEL_COMPLETE'
  // Phase 3 advanced capabilities additions
  | 'MEMORY_RETRIEVED'
  | 'SOP_MATCHED'
  | 'SOP_APPLIED'
  | 'TASK_CLASSIFIED'
  | 'STEP_CHECKPOINT'
  | 'STEP_CONDITION_EVAL'
  | 'VARIABLE_SET';

export interface PlanStep {
  index: number;
  description: string;
  agent: string;
  status: 'pending' | 'running' | 'completed' | 'failed' | 'skipped' | 'waiting_approval';
  tools?: string[];
  hosts?: string[];
  parallelGroup?: number;
  rollbackHint?: string;
  result?: string;
  error?: string;
  dependsOn?: number[];
  condition?: string;
  checkpoint?: boolean;
  outputVar?: string;
  timeoutSec?: number;
  onFailure?: string;
  inputVars?: Record<string, string>;
}

export interface ExecutionPlan {
  summary: string;
  steps: PlanStep[];
  requiresConfirmation?: boolean;
  estimatedRisk?: string;
}

export interface AgentEvent {
  type: AgentEventType;
  facts?: ChatFacts;
  errorCode?: string;
  reasoningActive?: boolean;
  actualModel?: string;
  agent?: string;
  stepIndex?: number;
  stepDescription?: string;
  content?: string;
  toolName?: string;
  toolArgs?: string;
  toolResult?: string;
  callId?: string;
  toolCallId?: string;
  toolOutcome?: ToolOutcome;
  workflowDraftResult?: WorkflowDraftResultEnvelope;
  plan?: ExecutionPlan;
  sessionId?: string;
  planId?: string;
  waitKind?: string;
  waitRef?: string;
  /** Chat message id for STEER_APPLIED / sealed assistant id for STEER_ADMITTED. */
  messageId?: number;
  /** STEER_APPLIED input role. Legacy steer events omit the role for user messages. */
  messageRole?: ChatInputRole;
  sealedCreatedAt?: string;
  segments?: AiChatSegment[];
  admittedSteers?: Array<{ messageId: number; role?: ChatInputRole; content: string; createdAt?: string }>;
  approvalData?: Record<string, unknown>;
  platformOperationData?: Record<string, unknown>;
  /** UTF-16 offset in the recovered assistant text, supplied on compact replay. */
  replyTextOffset?: number;
  metadata?: Record<string, string>;
  maxIterations?: number;
  iterationNumber?: number;
  // Phase 2 additions
  iteration?: number;
  parallelGroup?: number;
  totalTasks?: number;
  completedTasks?: number;
}

// Phase 3 — Memory and SOP types
export interface AiSessionSummary {
  id: number;
  sessionId: string;
  userId: number;
  summary: string;
  keyOperations: string;
  hostsInvolved: string;
  servicesInvolved: string;
  outcome: string;
  tags: string;
  embeddingId: string;
  pinnedAt?: string | null;
  originSessionId?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface AiSopTemplate {
  id: number;
  title: string;
  description: string;
  stepsJson: string;
  triggerPattern: string;
  category: string;
  confidence: number;
  enabled: boolean;
  totalCount: number;
  createdAt: string;
  updatedAt: string;
}

export interface AiSopTemplateRequest {
  title?: string;
  description?: string;
  stepsJson?: string;
  triggerPattern?: string;
  category?: string;
  enabled?: boolean;
}

export interface HostSoftwareInventory {
  id: number;
  agentId: string;
  softwareName: string;
  softwareVersion: string | null;
  softwareType: string;
  processId: number | null;
  listeningPorts: string | null;
  detectedAt: string;
  isDockerContainer: boolean;
  dockerImage: string | null;
  dockerContainerName: string | null;
  dockerContainerStatus: string | null;
  dockerPorts: string | null;
}

export type OverlapPolicy = 'FIRST' | 'BOTH';

export interface AiModelSettings {
  provider?: string | null;
  model?: string | null;
  reasoningEffort?: '' | 'low' | 'medium' | 'high' | null;
}

export interface AiScheduledTask extends AiModelSettings {
  securityPolicyJson?: string | null;
  executionUserId?: number;
  creatorReviewRequired?: boolean;
  definitionVersion?: number | null;
  id: number;
  name: string;
  description: string;
  taskType: string;
  cronExpression: string;
  timeZone?: string;
  overlapPolicy?: OverlapPolicy;
  targetType: string;
  targetIds: string;
  scriptTemplate: string | null;
  aiPrompt: string | null;
  enabled: boolean;
  lastRunAt: string | null;
  nextRunAt: string | null;
  nextRunAtEpochMs?: number | null;
  createdBy: number;
  createdAt: string;
  updatedAt: string;
  notifyStrategy: string | null;
  notifyChannels: string | null;
  notifyAiPrompt: string | null;
}

export interface AiScheduledTaskRequest extends AiModelSettings {
  securityPolicyJson?: string;
  definitionVersion?: number;
  name: string;
  description?: string;
  taskType: string;
  cronExpression: string;
  timeZone?: string;
  overlapPolicy?: OverlapPolicy;
  targetType: string;
  targetIds: string;
  scriptTemplate?: string;
  aiPrompt?: string;
  enabled?: boolean;
  notifyStrategy?: string;
  notifyChannels?: string;
  notifyAiPrompt?: string;
}

export interface AiInspectReport {
  postprocessState?: string | null;
  pendingTaskId?: string | null;
  executionTaskId?: string | null;
  id: number;
  scheduledTaskId: number;
  taskType: string;
  taskName: string;
  targetSummary: string;
  scriptOutput: string | null;
  aiAnalysis: string | null;
  status: string;
  createdBy: number;
  createdAt: string;
}

export interface BuiltInTemplate {
  type: string;
  name: string;
  description: string;
  script: string;
  aiPrompt: string;
}

export interface AiScheduleOccurrence {
  id: string;
  scheduledTaskId: number;
  triggerKind?: 'TIMER' | 'MANUAL_RUN' | null;
  requestedBy?: number | null;
  slotKey: string;
  scheduledFor?: string | null;
  calendar?: { local: string; offset: string; timeZone: string; overlapPolicy: OverlapPolicy } | null;
  definitionVersion?: number | null;
  state: 'CLAIMED' | 'SENT' | 'WAITING' | 'COMPLETED' | 'PARTIAL' | 'WAITING_EXPIRED' | 'FAILED' | 'CANCELLED' | 'SKIPPED' | 'SKIPPED_OVERLAP' | 'UNKNOWN';
  reportId?: number | null;
  taskId?: string | null;
  scanId?: number | null;
  reasonCode?: string | null;
  inactiveTargetCount?: number | null;
  skipReason?: string | null;
  error?: string | null;
  createdAt?: string | null;
  createdAtEpochMs?: number | null;
}
