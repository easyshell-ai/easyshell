export const KNOWLEDGE_EXPERIENCE_PATH = '/knowledge?section=experience';
export const OPS_PLANS_PATH = '/ai/ops';
export const OPS_INCIDENTS_PATH = `${OPS_PLANS_PATH}?tab=operations`;
export const MONITOR_PATH = '/monitor';
export const MONITOR_RULES_PATH = `${MONITOR_PATH}?tab=rules`;
export const MONITOR_CREATE_PATH = `${MONITOR_PATH}?create=network`;

/** Evidence opens the passive view even when the scan is waiting for approval. */
export function scanEvidencePath(scanId: unknown): string | undefined {
  if (typeof scanId !== 'number' && typeof scanId !== 'string') return undefined;
  const id = String(scanId);
  if (!/^[1-9]\d*$/.test(id) || !Number.isSafeInteger(Number(id))) return undefined;
  return `/security/scans/${id}?view=evidence`;
}

export type ScheduleHistorySource = { scanId: number; reportId?: never } | { reportId: number; scanId?: never };

export function scheduleHistoryPath(id: number, source: ScheduleHistorySource): string {
  const filter = source.scanId != null ? `scanId=${source.scanId}` : `reportId=${source.reportId}`;
  return `/ai/inspection?tab=schedules&history=${id}&${filter}`;
}

export function readOpsPlansPage(params: URLSearchParams): number {
  const value = params.get('plansPage') ?? '';
  const page = Number(value);
  return /^[1-9]\d*$/.test(value) && Number.isSafeInteger(page) ? page : 1;
}

export function opsPlansPath(page = 1): string {
  return page > 1 ? `${OPS_PLANS_PATH}?plansPage=${page}` : OPS_PLANS_PATH;
}

export function opsPlanPath(id: number, section?: string, page = 1): string {
  const path = `${OPS_PLANS_PATH}/plans/${id}`;
  const params = new URLSearchParams();
  if (section) params.set('section', section);
  if (page > 1) params.set('plansPage', String(page));
  return params.size ? `${path}?${params}` : path;
}

export function opsPlanRulePath(planId: number, ruleId: number, page = 1): string {
  return `${opsPlanPath(planId, 'rules', page)}&rule=${ruleId}`;
}

export function selectPlanRule(params: URLSearchParams, focus?: {
  rule?: number; probeId?: number; triggerId?: number; subscriptionId?: number;
}) {
  const next = new URLSearchParams(params);
  next.set('section', 'rules');
  for (const key of ['rule', 'probeId', 'triggerId', 'subscriptionId'] as const) {
    next.delete(key);
    const id = focus?.[key];
    if (id && Number.isSafeInteger(id) && id > 0) next.set(key, String(id));
  }
  return next;
}

export function opsPlanIncidentsPath(id: number, page = 1, section?: string): string {
  const params = new URLSearchParams({ planId: String(id) });
  if (page > 1) params.set('plansPage', String(page));
  if (section) params.set('section', section);
  return `${OPS_INCIDENTS_PATH}&${params}`;
}

export function opsOpenIncidentsPath(id: number, page = 1, section?: string): string {
  return `${opsPlanIncidentsPath(id, page, section)}&eventStatus=FIRING`;
}

export function opsIncidentPath(id: number | string): string {
  return `${OPS_INCIDENTS_PATH}&incident=${encodeURIComponent(id)}`;
}

export function chatSessionPath(id: string): string {
  return `/ai/chat?session=${encodeURIComponent(id)}`;
}

export function opsSetupChatPath(sessionId: string, planId: number, page = 1, section?: string): string {
  if (page === 1 && !section) return chatSessionPath(sessionId);
  const params = new URLSearchParams({ session: sessionId, returnPlan: String(planId) });
  if (page > 1) params.set('plansPage', String(page));
  if (section) params.set('section', section);
  return `/ai/chat?${params}`;
}

export function readOpsPlanReturn(planId: number, params: URLSearchParams) {
  if (params.get('returnPlan') !== String(planId)) return { page: 1, section: undefined };
  const section = params.get('section') ?? '';
  return { page: readOpsPlansPage(params), section: ['goal', 'summary', 'scope', 'rules'].includes(section) ? section : undefined };
}

export function monitorProbePath(id: number, returnPlan?: number, page = 1, section = 'rules', ruleId?: number): string {
  const params = new URLSearchParams({ probeId: String(id) });
  if (returnPlan != null) {
    params.set('returnPlan', String(returnPlan));
    params.set('section', section);
    if (page > 1) params.set('plansPage', String(page));
    if (ruleId != null) params.set('rule', String(ruleId));
  }
  return `${MONITOR_PATH}?${params}`;
}

export function monitorTriggerPath(triggerId: number, subscriptionId?: number, returnPlan?: number, page = 1): string {
  const params = new URLSearchParams({ triggerId: String(triggerId) });
  if (subscriptionId != null) params.set('subscriptionId', String(subscriptionId));
  if (returnPlan != null) {
    params.set('returnPlan', String(returnPlan));
    params.set('section', 'rules');
    if (page > 1) params.set('plansPage', String(page));
  }
  return `${MONITOR_PATH}?${params}`;
}
