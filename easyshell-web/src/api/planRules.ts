import type { ApiResponse } from '../types';
import type { MonitorKind, PassiveInput, TriggerInput } from './monitor';
import request from './request';
import { planRevisions, type OpsPlan } from './aiOps';

const planPath = (id: number) => `/v1/monitor/plans/${id}`;

export interface PlanImpact {
  token: string;
  subscriptions: number;
  exclusiveRules: number;
  exclusiveProbes: number;
  sharedProbes: number;
}

export function getPlanImpact(id: number): Promise<ApiResponse<PlanImpact>> {
  return request.get(`${planPath(id)}/impact`);
}

export function previewPlanRemoval(plans: OpsPlan[]): Promise<ApiResponse<Pick<PlanImpact, 'token' | 'subscriptions' | 'sharedProbes'>>> {
  return request.post('/v1/monitor/plans/impact', planRevisions(plans));
}

export function retirePlans(plans: OpsPlan[], token: string): Promise<ApiResponse<void>> {
  return request.post('/v1/monitor/plans/retire', { plans: planRevisions(plans), token });
}

export function retirePlan(id: number, token: string, retireRules: boolean, retireProbes: boolean): Promise<ApiResponse<void>> {
  return request.post(`${planPath(id)}/retire`, { token, retireRules, retireProbes });
}

export function detachSubscription(id: number, version: number): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/subscriptions/${id}/detach`, { version });
}

export function changePlanCondition(id: number, version: number, condition: TriggerInput): Promise<ApiResponse<number>> {
  return request.post(`/v1/monitor/subscriptions/${id}/condition`, { version, condition });
}

export interface PlanSourceInput extends Omit<TriggerInput, 'probeVersion' | 'version' | 'planIds' | 'notifyChannels' | 'allowShell'> {
  probeId?: number;
  probeVersion?: number;
  kind: MonitorKind;
  targetType: 'agent' | 'cluster' | 'network';
  targetId: string;
  aggregation?: PassiveInput['aggregation'];
  intervalSeconds: number;
  timeoutSeconds?: number;
  unit?: string;
  collector?: string;
  scriptContent?: string;
}

export interface PlanSourceResult {
  items: {
    probeId?: number;
    probeVersion?: number;
    sourceIntervalSeconds?: number;
    triggerId?: number;
    agentId?: string;
    action: string;
    reason?: string;
  }[];
  reused: number;
  created: number;
  additionalTasksPerDay: number;
}

export function resolvePlanSource(id: number, step: 'preview' | 'apply', body: PlanSourceInput): Promise<ApiResponse<PlanSourceResult>> {
  return request.post(`${planPath(id)}/sources/${step}`, body);
}
