import type { MonitorQuery, MonitorRow, RuleView, SubscriptionView } from '../../api/monitor';
import { MONITOR_PATH, opsPlanPath, readOpsPlanReturn, readOpsPlansPage } from '../../router/paths';
import { monitorKinds } from './probeFields';

export const rulePreviewSize = 50;

export function positiveId(value: string | null) {
  if (!value || !/^[1-9]\d*$/.test(value)) return undefined;
  const id = Number(value);
  return Number.isSafeInteger(id) ? id : undefined;
}

export function readMonitorQuery(params: URLSearchParams): MonitorQuery {
  const kind = monitorKinds.find(item => item === params.get('kind'));
  const status = params.get('status');
  const rules = params.get('rules') ?? (params.get('tab') === 'rules' ? 'with' : undefined);
  const q = params.get('q')?.trim();
  const query: MonitorQuery = {
    page: positiveId(params.get('page')) ?? 1,
    size: Math.min(100, positiveId(params.get('size')) ?? 20),
  };
  if (q) query.q = q;
  if (kind) query.kind = kind;
  if (status === 'healthy' || status === 'unhealthy' || status === 'firing') query.status = status;
  if (rules === 'with' || rules === 'without' || rules === 'inactive') query.rules = rules;
  for (const key of ['planId', 'probeId', 'triggerId', 'subscriptionId'] as const) {
    const id = positiveId(params.get(key));
    if (key === 'probeId' && params.get('view') === 'detail') continue;
    if (id) query[key] = id;
  }
  return query;
}

export function queryParams(query: MonitorQuery) {
  const params = new URLSearchParams();
  for (const [key, value] of Object.entries(query)) {
    if (value == null || value === '' || (key === 'page' && value === 1) || (key === 'size' && value === 20)) continue;
    params.set(key, String(value));
  }
  if (query.rules === 'with') params.set('tab', 'rules');
  if (query.probeId) params.set('view', 'table');
  return params;
}

export function detailPath(params: URLSearchParams, probeId: number) {
  const next = new URLSearchParams(params);
  next.set('probeId', String(probeId));
  // Opening a row on page N must not turn that list into a single-ID search.
  if (params.get('view') === 'table') next.delete('view');
  else next.set('view', 'detail');
  return `${MONITOR_PATH}?${next}`;
}

export function readMonitorFocus(params: URLSearchParams) {
  return {
    probeId: positiveId(params.get('focusProbe')) ?? positiveId(params.get('probeId')),
    triggerId: positiveId(params.get('focusTrigger')) ?? positiveId(params.get('triggerId')),
    subscriptionId: positiveId(params.get('focusSubscription')) ?? positiveId(params.get('subscriptionId')),
    rule: positiveId(params.get('rule')),
    childPage: positiveId(params.get('childPage')),
  };
}

export type MonitorFocus = ReturnType<typeof readMonitorFocus>;

export function matchesRule(rule: RuleView, focus: MonitorFocus) {
  return !!(focus.triggerId || focus.subscriptionId || focus.rule)
    && (!focus.triggerId || rule.id === focus.triggerId)
    && (!focus.rule || rule.legacyRuleId === focus.rule)
    && (!focus.subscriptionId || rule.subscriptions.some(sub => sub.id === focus.subscriptionId));
}

export function matchesFocus(row: MonitorRow, focus: MonitorFocus) {
  if (focus.probeId && row.probe.id !== focus.probeId) return false;
  if (focus.childPage && row.ruleCount > rulePreviewSize) return true;
  if (!focus.triggerId && !focus.subscriptionId && !focus.rule) return true;
  return row.rules.some(rule => matchesRule(rule, focus));
}

export function planReturnPath(params: URLSearchParams) {
  const planId = positiveId(params.get('returnPlan'));
  if (!planId) return;
  const { section, page } = readOpsPlanReturn(planId, params);
  let path = opsPlanPath(planId, section, page);
  if (section === 'rules') {
    for (const key of ['rule', 'triggerId', 'subscriptionId']) {
      const id = positiveId(params.get(key));
      if (id) path += `&${key}=${id}`;
    }
  }
  return path;
}

export function planRulePath(params: URLSearchParams, planId: number, probeId?: number, rule?: RuleView, sub?: SubscriptionView) {
  const back = queryParams(readMonitorQuery(params));
  const page = readOpsPlansPage(params);
  if (page > 1) back.set('plansPage', String(page));
  let path = opsPlanPath(planId, 'rules', page);
  if (probeId) {
    back.set('focusProbe', String(probeId));
    path += `&probeId=${rule?.legacyProbeId ?? probeId}`;
    const focus = readMonitorFocus(params);
    if (probeId === focus.probeId && focus.childPage) back.set('childPage', String(focus.childPage));
  }
  if (rule?.legacyRuleId) {
    path += `&rule=${rule.legacyRuleId}`;
    back.set('rule', String(rule.legacyRuleId));
  }
  if (rule?.id) {
    path += `&triggerId=${rule.id}`;
    back.set('focusTrigger', String(rule.id));
  }
  if (sub?.id) {
    path += `&subscriptionId=${sub.id}`;
    back.set('focusSubscription', String(sub.id));
  }
  return `${path}&returnMonitor=${encodeURIComponent(back.toString())}`;
}

export function readMonitorReturn(params: URLSearchParams) {
  if (!params.has('returnMonitor')) return;
  const input = new URLSearchParams(params.get('returnMonitor')!);
  const safe = queryParams(readMonitorQuery(input));
  for (const key of ['focusProbe', 'focusTrigger', 'focusSubscription', 'childPage', 'rule', 'plansPage']) {
    const id = positiveId(input.get(key));
    if (id) safe.set(key, String(id));
  }
  return safe.size ? `${MONITOR_PATH}?${safe}` : MONITOR_PATH;
}
