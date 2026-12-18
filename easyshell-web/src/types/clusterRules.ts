import type { ClusterCustomFieldRequest, ClusterFieldValue } from './index';

export type RuleStatus = 'ENABLED' | 'PAUSED' | 'NEEDS_ATTENTION';
export type RuleBatchStatus = 'QUEUED' | 'SYNCING' | 'APPLYING' | 'APPLIED' | 'FAILED' | 'SUPERSEDED' | 'CANCELLED';
export type RuleTrigger = 'PUBLISH' | 'SCHEDULE' | 'MANUAL' | 'RETRY';
export type LegacyFactType = 'UBUNTU' | 'MYSQL_SYSTEM_PACKAGE' | 'MYSQL_SYSTEMD_RUNNING' | 'MYSQL_DOCKER_RUNNING';
export type TextFactType = 'OPERATING_SYSTEM' | 'SOFTWARE_TAG';
export type NumericFactType = 'CPU_CORES' | 'RAM_TOTAL' | 'DISK_TOTAL';
export type NumericComparison = 'AT_LEAST' | 'AT_MOST' | 'EQUALS';
export type RuleCondition = { type: LegacyFactType }
  | { type: 'TAG'; tagId?: number }
  | { type: 'SHELL'; shell?: ShellCondition }
  | { type: TextFactType; fact?: { text: string } }
  | { type: NumericFactType; fact?: { comparison: NumericComparison; amount?: number } };
export type RuleConditionType = RuleCondition['type'];
export type ShellComparison = 'EQUALS' | 'NOT_EQUALS' | 'CONTAINS' | 'NOT_CONTAINS';

export interface ShellCondition {
  script: string;
  scriptName?: string;
  comparison: ShellComparison;
  expected: string;
}

export interface ShellTestResult {
  id: string;
  pending: boolean;
  output?: string | null;
  evidence: { decision: 'MATCH' | 'MISS' | 'UNKNOWN'; reason: string };
}

export interface RuleTemplate {
  id: string;
  name: string;
  rule: RuleGroup;
}
export type RuleImpact = 'ADD' | 'REMOVE' | 'RETAIN' | 'UNKNOWN';

export interface RuleGroup {
  operator: 'ALL' | 'ANY';
  conditions: (RuleCondition | RuleGroup)[];
}

export interface RuleSchedule {
  frequency: 'DAILY' | 'WEEKLY';
  time: string;
  dayOfWeek?: number | null;
  zone: string;
  overlapPolicy?: import('./index').OverlapPolicy;
}

export interface RuleSummary {
  type: string;
  status: RuleStatus;
  schedule: RuleSchedule;
  nextRefreshAt: string | null;
  reason: string | null;
}

export interface RuleDraft {
  name: string;
  description: string;
  rule: RuleGroup;
  schedule: RuleSchedule;
  autoAddFieldValues: Record<string, ClusterFieldValue>;
  baseRuleVersion?: number;
  execution?: 'KEEP' | 'TAKE_OVER';
  customFields?: (ClusterCustomFieldRequest & { key: string })[];
}

export interface RuleCounts {
  add: number;
  remove: number;
  retain: number;
  unknown: number;
}

export interface RuleTaskReference {
  id: string;
  name: string | null;
  type: string;
}

export interface RulePreview {
  previewId: string;
  expiresAt: string;
  evaluatedAt: string;
  counts: RuleCounts;
  membershipRevision: number | null;
  nextRefreshAt: string | null;
  taskReferences: { complete: boolean; items: RuleTaskReference[] };
}

export interface RuleHostResult {
  agentId: string;
  hostname: string | null;
  generation: number;
  member: boolean;
  fixed: boolean;
  decision: 'MATCH' | 'MISS' | 'UNKNOWN';
  impact: RuleImpact;
  reason: string | null;
  source?: string | null;
  observedAt?: string | null;
}

export interface RulePage<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface RuleBatch {
  id: number;
  ruleVersion: number;
  trigger: RuleTrigger;
  status: RuleBatchStatus;
  reason: string | null;
  queuedAt: string;
  finishedAt: string | null;
  counts: RuleCounts | null;
  retryOfBatchId: number | null;
  membershipRevision: number | null;
}

export interface ClusterRule {
  clusterId: number;
  name: string;
  description: string | null;
  rule: RuleGroup;
  ruleVersion: number;
  executorId: number;
  status: RuleStatus;
  reason: string | null;
  schedule: RuleSchedule;
  autoAddFieldValues: Record<string, ClusterFieldValue>;
  membershipRevision: number;
  nextRefreshAt: string | null;
  activeBatch: RuleBatch | null;
  latestSuccessfulBatch: RuleBatch | null;
  pinnedAgentIds: string[];
}

export interface RulePublication {
  clusterId: number;
  ruleVersion: number;
  batchId: number;
}
