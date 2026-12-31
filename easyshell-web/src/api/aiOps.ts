import request from './request';
import type { ApiResponse, OpsSession } from '../types';
import type { AutoApproveLevel } from './autoApprove';

const root = '/v1/ai/ops';
const planPath = (id: number) => `${root}/plans/${id}`;

export interface OpsPlanInput {
  name: string;
  objective: string;
  targetType: 'agent' | 'cluster' | null;
  targetIds: string[];
  networkTargets?: string[];
  probeIds: number[];
  networkProbes?: OpsNetworkBinding[];
  enabled: boolean;
  autoConfigure?: boolean;
  autoApproveLevels?: AutoApproveLevel[];
  incidentScriptLevels?: AutoApproveLevel[];
  notifyCompleted: boolean;
  notifyChannels: string[];
  provider?: string | null;
  model?: string | null;
  reasoningEffort?: '' | 'low' | 'medium' | 'high' | null;
}

export interface OpsNetworkBinding {
  probeId: number;
  agentId?: string | null;
}

export interface OpsPlan extends OpsPlanInput {
  id: number;
  updatedAt?: string;
  actorId?: number;
  approvalRevision: number;
  wakeEnabled: boolean;
  wakeVersion: number;
  firingIncidents?: number;
  latestIncident?: OpsIncidentSummary | null;
  version?: number;
  submittedVersion?: number | null;
  monitoring?: { activeRules: number; sampledRules: number } | null;
  initializationSessionId?: string | null;
  status?: string | null;
  lastError?: string | null;
  configuration?: OpsStart | null;
}

export interface OpsStart {
  sessionId: string;
  runId?: string | null;
  status: string;
  error?: string | null;
}

export interface OpsConfigurationSession {
  planId: number;
  planName: string;
  planDeleted: boolean;
  objective?: string | null;
  configuration: OpsStart;
  approvals?: OpsApprovalSettings | null;
}

export interface OpsApprovalSettings {
  version: number;
  approvalRevision: number;
  levels: AutoApproveLevel[];
  incidentScriptLevels?: AutoApproveLevel[];
}

export interface OpsIncidentPolicy {
  sessionId: string;
  planId: number;
  approvals?: OpsApprovalSettings | null;
  incident?: OpsIncidentSummary | null;
  planDeleted?: boolean;
}

export type OpsIncidentSummary = Pick<OpsIncident, 'id' | 'planId' | 'sessionId' | 'startedAt' | 'status' | 'repairStatus'>
  & Pick<OpsEvidence, 'observedAt' | 'value' | 'unit' | 'comparator' | 'threshold'> & {
    investigationStatus?: string | null;
    followUpStatus?: string | null;
    sessionDeleted?: boolean;
    verificationDeadline?: string | null;
  };

export function getOpsIncidentPolicy(sessionId: string): Promise<ApiResponse<OpsIncidentPolicy>> {
  return request.get(`${root}/sessions/${encodeURIComponent(sessionId)}/plan-approval`);
}

export function saveOpsApprovals(id: number, settings: OpsApprovalSettings): Promise<ApiResponse<OpsApprovalSettings>> {
  return request.put(`${planPath(id)}/auto-approve`, settings);
}

export interface OpsPassiveEvidence {
  aggregation: 'HOST' | 'ANY' | 'AVERAGE';
  clusterId: number | null;
  scope: string | null;
  expected: number;
  covered: number;
  members: { agentId: string; generation: number; sampleId: string; sampledAt: string; value: number }[];
}

export interface OpsEvidence {
  probeId: number;
  probeVersion: number;
  runId: number;
  observedAt: string;
  metric: string;
  value: number;
  unit?: string | null;
  comparator: string;
  threshold: number;
  passive?: OpsPassiveEvidence | null;
}

export interface OpsIncident {
  id: number;
  planId: number;
  subscriptionId?: number | null;
  sessionId?: string | null;
  previousSessionId?: string | null;
  start?: OpsStart | null;
  availableSessionIds?: string[] | null;
  progress?: OpsIncidentSummary | null;
  hostId?: string | null;
  generation?: number | null;
  target?: string | null;
  observationAgentId?: string | null;
  observationGeneration?: number | null;
  status: string;
  repairStatus?: string | null;
  startedAt: string;
  recoveredAt?: string | null;
  summary?: string | null;
  evidence?: unknown;
  trigger?: OpsEvidence | null;
  latest?: OpsEvidence | null;
  recovery?: OpsEvidence | null;
  relatedEvidence?: { ruleId: number; status: string; latest: OpsEvidence; recovery?: OpsEvidence | null }[];
  trend?: { from: string; to: string; samples: number; min: number; max: number; latest: number } | null;
}

export type OpsIncidentFilters = { planId?: number; hostId?: string; repairStatus?: string; eventStatus?: string; page: number; size: number };
export type OpsIncidentPage = { items: OpsIncident[]; counts: Record<string, number>; page: number };

export function listOpsPlans(): Promise<ApiResponse<OpsPlan[]>> {
  return request.get(`${root}/plans`);
}

export function planRevisions(plans: OpsPlan[]) {
  return plans.map(({ id, version, approvalRevision, wakeVersion }) => ({ id, version, approvalRevision, wakeVersion }));
}

export function switchOpsPlans(plans: OpsPlan[], enabled: boolean): Promise<ApiResponse<OpsPlan[]>> {
  return request.put(`${root}/plans/enabled`, { enabled, plans: planRevisions(plans) });
}

export function getOpsPlan(id: number): Promise<ApiResponse<OpsPlan>> {
  return request.get(planPath(id));
}

export function getOpsPlanSubmission(key: string, signal?: AbortSignal): Promise<ApiResponse<OpsPlan>> {
  const path = `${root}/plans/submission/${encodeURIComponent(key)}`;
  return signal ? request.get(path, { signal, reject4xxEnvelope: true, headers: { 'Cache-Control': 'no-store' } })
    : request.get(path);
}

export function getOpsConfigurationSession(sessionId: string): Promise<ApiResponse<OpsConfigurationSession>> {
  return request.get(`${root}/configurations/${encodeURIComponent(sessionId)}`);
}

export interface OpsPlanMonitor {
  probeId: number;
  name: string;
  kind: string;
  target: string;
  enabled: boolean;
  owned: boolean;
  triggerEligible?: boolean;
  intervalSeconds: number;
  alertJson?: string | null;
  configJson?: string | null;
}

export function listOpsPlanMonitors(id: number): Promise<ApiResponse<OpsPlanMonitor[]>> {
  return request.get(`${planPath(id)}/monitors`);
}

interface NativeTrial {
  status: string;
  trusted: boolean;
  observedAt?: string;
}

export interface OpsNativeMonitor {
  monitor: OpsPlanMonitor;
  probeVersion: number;
  locked: boolean;
  retired: boolean;
  sample?: NativeTrial;
  trialPassed: boolean;
  changes: {
    version: number;
    action: string;
    actorId: number;
    sourceSessionId?: string;
    reason?: string;
    changedAt?: string;
    definition?: { metric: string; comparator: string; threshold: number; intervalSeconds: number };
    trial?: NativeTrial;
  }[];
}

const nativePath = (plan: number, probe: number) => `${planPath(plan)}/monitors/${probe}`;

export function getOpsNativeMonitor(plan: number, probe: number): Promise<ApiResponse<OpsNativeMonitor>> {
  return request.get(nativePath(plan, probe));
}

export function setOpsNativeEnabled(plan: number, probe: number, enabled: boolean): Promise<ApiResponse<OpsNativeMonitor>> {
  return request.put(`${nativePath(plan, probe)}/enabled`, { enabled });
}

export function setOpsNativeLocked(plan: number, probe: number, locked: boolean): Promise<ApiResponse<OpsNativeMonitor>> {
  return request.put(`${nativePath(plan, probe)}/lock`, { locked });
}

export function runOpsNativeMonitor(plan: number, probe: number): Promise<ApiResponse<{ status: string }>> {
  return request.post(`${nativePath(plan, probe)}/run`);
}

export function listOpsPlanHosts(id: number): Promise<ApiResponse<string[]>> {
  return request.get(`${planPath(id)}/hosts`);
}

export function saveOpsPlan(input: OpsPlanInput, ...[id, options]:
  [id: undefined, submission: { key: string; draftVersion?: number }] |
  [id: number, revisions: { version: number; approvalRevision?: number }]): Promise<ApiResponse<OpsPlan>> {
  if (id == null) {
    const { key, draftVersion } = options;
    return request.post(`${root}/plans`, input, { headers: {
      'Idempotency-Key': key,
      ...(draftVersion == null ? {} : { 'X-Chat-Draft': key, 'X-Chat-Draft-Version': String(draftVersion) }),
    } });
  }
  if (!Number.isSafeInteger(options.version) || options.version < 1) throw new Error('Missing plan version');
  const headers: Record<string, string> = { 'X-Plan-Version': String(options.version) };
  if (input.autoApproveLevels != null || options.approvalRevision != null) {
    const revision = options.approvalRevision;
    if (revision == null || !Number.isSafeInteger(revision) || revision < 0) throw new Error('Missing plan approval revision');
    headers['X-Approval-Revision'] = String(revision);
  }
  return request.put(planPath(id), input, { headers });
}

export function deleteOpsPlan(id: number): Promise<ApiResponse<void>> {
  return request.delete(planPath(id));
}

export function runOpsPlan(id: number, version?: number): Promise<ApiResponse<OpsStart>> {
  const path = `${planPath(id)}/run`;
  return version == null ? request.post(path)
    : request.post(path, undefined, { headers: { 'X-Plan-Version': String(version) } });
}

export function listOpsIncidents(params: OpsIncidentFilters): Promise<ApiResponse<OpsIncidentPage>> {
  return request.get(`${root}/incidents/page`, { params });
}

export interface OpsRuleInput {
  name: string;
  collector: string;
  comparator: string;
  threshold: number;
  intervalSeconds: number;
  timeoutSeconds: number;
  enabled: boolean;
  reason?: string;
  agentId?: string | null;
  relatedRuleId?: number | null;
  scriptContent?: string | null;
  metricUnit?: string | null;
}

export interface OpsRule extends OpsRuleInput {
  id: number;
  locked: boolean;
  deleted?: boolean;
  version: number;
  unit?: string;
  approvalStatus?: 'pending' | 'approved' | 'rejected' | 'expired' | null;
  collectorTrial?: {
    status: 'TRIAL_REQUIRED' | 'PENDING' | 'RUNNING' | 'PASSED' | 'FAILED' | 'UNKNOWN' | 'SCOPE_CHANGED';
    errorCode?: string | null;
  } | null;
  activeInstanceCount?: number;
  changes: OpsRuleVersion[];
  instances: { agentId: string; probeId: number; status: string }[];
}

export interface OpsRuleVersion {
  version: number;
  action: string;
  actorId?: number;
  reason?: string | null;
  sourceSessionId?: string | null;
  changedAt?: string | null;
  definition: OpsRuleInput;
  unit?: string;
}

// Projections for recorded remediation, authorization and reusable experience.
export interface OpsAuthorization {
  id: number;
  status: string;
  hostId?: string | null;
  scriptVersion?: string | number | null;
}

export interface OpsRepairVerification {
  attemptId: number;
  status: string;
  taskId?: string | null;
  jobId?: string | null;
  cause?: string | null;
  before?: unknown;
  atSend?: unknown;
  after?: unknown;
  receiptAt?: string | null;
  releaseBasis?: string | null;
}

export interface OpsRepairDetail {
  authorizations: OpsAuthorization[];
  approvalStatus?: string | null;
  scriptVersion?: string | number | null;
  verification?: OpsRepairVerification | null;
}

export interface OpsScriptVersion {
  id: number;
  interpreter: string;
  scriptPreview: string;
}

export function getOpsScriptVersion(id: number): Promise<ApiResponse<OpsScriptVersion>> {
  return request.get(`${root}/script-versions/${id}`);
}

export type OpsExperienceScope = 'HOST' | 'CLUSTER' | 'GENERAL';

export interface OpsExperience {
  id: number;
  scope: OpsExperienceScope;
  title: string;
  summary?: string | null;
  cause?: string | null;
  conditions?: string | null;
  hostId?: string | null;
  clusterId?: number | null;
  verifiedHostIds?: string[];
  incidentId?: number | null;
  scriptId?: string | number | null;
  scriptVersion?: string | number | null;
}

export function getOpsIncident(id: number): Promise<ApiResponse<OpsIncident>> {
  return request.get(`${root}/incidents/${id}`);
}

export function getOpsRepairDetail(id: number): Promise<ApiResponse<OpsRepairDetail>> {
  return request.get(`${root}/incidents/${id}/repair`);
}

const rulesPath = (planId: number) => `${planPath(planId)}/rules`;
const rulePath = (planId: number, ruleId: number) => `${rulesPath(planId)}/${ruleId}`;

export interface OpsCollector {
  id: string;
  unit: string;
}

export function listOpsCollectors(): Promise<ApiResponse<OpsCollector[]>> {
  return request.get(`${root}/collectors`);
}

export function listOpsRules(planId: number): Promise<ApiResponse<OpsRule[]>> {
  return request.get(rulesPath(planId));
}

export function saveOpsRule(planId: number, input: OpsRuleInput, ruleId?: number): Promise<ApiResponse<OpsRule>> {
  return ruleId == null
    ? request.post(rulesPath(planId), input)
    : request.put(rulePath(planId, ruleId), input);
}

export function deleteOpsRule(planId: number, ruleId: number): Promise<ApiResponse<void>> {
  return request.delete(rulePath(planId, ruleId));
}

export function setOpsRuleLocked(planId: number, ruleId: number, locked: boolean): Promise<ApiResponse<OpsRule>> {
  return request.put(`${rulePath(planId, ruleId)}/lock`, { locked });
}

export function setOpsRuleEnabled(planId: number, ruleId: number, enabled: boolean): Promise<ApiResponse<OpsRule>> {
  return request.put(`${rulePath(planId, ruleId)}/enabled`, { enabled });
}

export function rollbackOpsRule(planId: number, ruleId: number, version: number, reason?: string): Promise<ApiResponse<OpsRule>> {
  return request.post(`${rulePath(planId, ruleId)}/rollback`, { version, reason });
}

export function runOpsRule(planId: number, ruleId: number, agentId: string): Promise<ApiResponse<{ status: string }>> {
  return request.post(`${rulePath(planId, ruleId)}/run`, { agentId });
}

export function listOpsExperiences(): Promise<ApiResponse<OpsExperience[]>> {
  return request.get(`${root}/experiences`);
}

export function revokeOpsAuthorization(id: number): Promise<ApiResponse<void>> {
  return request.post(`${root}/authorizations/${id}/revoke`);
}

export type RepairReuseBlock = 'RISK_NOT_REUSABLE' | 'INDEPENDENT_CAUSE_REQUIRED' | 'SCOPE_CHANGED';

export interface RepairReuse {
  eligible?: boolean;
  repairReuseBlock?: RepairReuseBlock | null;
}

export function canReuseRepair(approval: RepairReuse & { source?: string | null }) {
  return approval.source === 'ai_ops' && approval.eligible === true && approval.repairReuseBlock == null;
}

export function isOpsApproval(approval: { opsSession?: OpsSession | null; source?: string | null }): boolean {
  return approval.opsSession != null || approval.source === 'ai_ops';
}

export const isCollectorApproval = (approval: { source?: string | null }) => approval.source === 'ai_ops_collector';
