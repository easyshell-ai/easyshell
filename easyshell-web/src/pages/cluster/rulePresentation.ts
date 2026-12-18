import type { TFunction } from 'i18next';
import { normalizeLanguage } from '../../i18n/localeResources';
import type { ApiResponse, TagVO } from '../../types';
import type { RuleCondition, RuleConditionType, RuleGroup, RuleSchedule } from '../../types/clusterRules';

export const systemConditionTypes = ['OPERATING_SYSTEM', 'CPU_CORES', 'RAM_TOTAL', 'DISK_TOTAL', 'SOFTWARE_TAG'] as const;
export const numericComparisons = ['AT_LEAST', 'AT_MOST', 'EQUALS'] as const;

export function conditionTypeLabel(t: TFunction, type: RuleConditionType): string {
  if (type === 'SHELL') return t('ruleConditions.shellContains');
  return t(`ruleConditions.${type}`, { defaultValue: t(`ruleCluster.condition.${type}`) });
}

export class RuleRequestError extends Error {
  readonly code?: string | null;

  constructor(code?: string | null) {
    super(code || 'Rule request failed');
    this.code = code;
  }
}

export function readRuleResponse<T>(response: ApiResponse<T>): T {
  if (response.code !== 200) throw new RuleRequestError(response.errorCode);
  return response.data;
}

export function ruleErrorText(t: TFunction, code?: string | null): string {
  return code ? t(`ruleCluster.error.${code}`, { defaultValue: t('common.operationFailed') }) : t('common.operationFailed');
}

export function ruleErrorCode(error: unknown): string | null {
  return error instanceof RuleRequestError ? error.code ?? null : null;
}

export function formatRuleTime(value: string | null | undefined, language: string, zone?: string): string {
  if (!value) return '—';
  const date = new Date(value);
  if (!Number.isFinite(date.valueOf())) return '—';
  const options: Intl.DateTimeFormatOptions = {
    year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', timeZoneName: 'shortOffset',
  };
  try {
    return new Intl.DateTimeFormat(normalizeLanguage(language), { ...options, timeZone: zone }).format(date);
  } catch {
    return new Intl.DateTimeFormat(normalizeLanguage(language), { ...options, timeZone: 'UTC' }).format(date) + ' UTC';
  }
}

export function weekdayLabel(day: number, language: string): string {
  const monday = Date.UTC(2024, 0, 1);
  return new Intl.DateTimeFormat(normalizeLanguage(language), { weekday: 'long', timeZone: 'UTC' })
    .format(monday + (day - 1) * 86_400_000);
}

export function scheduleLabel(t: TFunction, schedule: RuleSchedule, language: string): string {
  const { time, zone, dayOfWeek } = schedule;
  return schedule.frequency === 'DAILY'
    ? t('ruleCluster.schedule.dailyAt', { time, zone })
    : t('ruleCluster.schedule.weeklyAt', { time, zone, day: weekdayLabel(dayOfWeek ?? 1, language) });
}

export function conditionLabel(t: TFunction, condition: RuleCondition, tags: TagVO[]): string {
  if (condition.type === 'SHELL' && condition.shell) {
    return t('clusterCustomRule.shellSummary', {
      operator: t(`clusterCustomRule.compare.${condition.shell.comparison}`),
      value: condition.shell.expected,
    });
  }
  if ('fact' in condition && condition.fact) {
    const label = conditionTypeLabel(t, condition.type);
    if ('text' in condition.fact) return `${label}: ${condition.fact.text}`;
    const { amount, comparison } = condition.fact;
    const unit = condition.type === 'CPU_CORES' ? '' : ' GiB';
    if (amount === undefined) return label;
    return `${label} · ${t(`ruleConditions.${comparison}`)} ${amount}${unit}`;
  }
  if (condition.type !== 'TAG') return conditionTypeLabel(t, condition.type);
  const tag = tags.find(item => item.id === condition.tagId);
  if (tag) return t('ruleCluster.tagName', { name: tag.name });
  return condition.tagId === undefined ? t('ruleCluster.condition.TAG') : t('ruleCluster.tagId', { id: condition.tagId });
}

export function incompleteRule(rule: RuleGroup): boolean {
  return !rule.conditions.length || rule.conditions.some(node => {
    if ('operator' in node) return incompleteRule(node);
    if (node.type === 'TAG') return !node.tagId;
    if (node.type === 'SHELL') return !validShellCondition(node.shell);
    if (node.type === 'OPERATING_SYSTEM' || node.type === 'SOFTWARE_TAG') return !node.fact?.text.trim();
    if (node.type === 'CPU_CORES' || node.type === 'RAM_TOTAL' || node.type === 'DISK_TOTAL') return !node.fact?.amount;
    return false;
  });
}

export function validShellCondition(shell: Extract<RuleCondition, { type: 'SHELL' }>['shell']): boolean {
  return !!shell?.script.trim() && shell.script.length <= 8192 && !shell.script.includes('\0')
    && !(shell.comparison.endsWith('CONTAINS') && !shell.expected.length);
}

export function hasShellCondition(rule: RuleGroup): boolean {
  return rule.conditions.some(node => 'operator' in node ? hasShellCondition(node) : node.type === 'SHELL');
}

export function hasTagIdCondition(rule: RuleGroup): boolean {
  return rule.conditions.some(node => 'operator' in node ? hasTagIdCondition(node) : node.type === 'TAG');
}

export function templateRule(condition: RuleCondition): RuleGroup {
  return { operator: 'ALL', conditions: [condition] };
}
