import type { TFunction } from 'i18next';
import { normalizeLanguage } from '../../i18n/localeResources';
import type { ApiResponse, TagVO } from '../../types';
import type { RuleCondition, RuleConditionType, RuleGroup, RuleSchedule } from '../../types/clusterRules';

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
  const options: Intl.DateTimeFormatOptions = { dateStyle: 'medium', timeStyle: 'short' };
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
  if (condition.type !== 'TAG') return t(`ruleCluster.condition.${condition.type}`);
  const tag = tags.find(item => item.id === condition.tagId);
  if (tag) return t('ruleCluster.tagName', { name: tag.name });
  return condition.tagId === undefined ? t('ruleCluster.condition.TAG') : t('ruleCluster.tagId', { id: condition.tagId });
}

export function incompleteRule(rule: RuleGroup): boolean {
  return !rule.conditions.length || rule.conditions.some(node => {
    if ('operator' in node) return incompleteRule(node);
    if (node.type === 'TAG') return !node.tagId;
    return node.type === 'SHELL' && !validShellCondition(node.shell);
  });
}

export function validShellCondition(shell: Extract<RuleCondition, { type: 'SHELL' }>['shell']): boolean {
  return !!shell?.script.trim() && shell.script.length <= 8192 && !shell.script.includes('\0')
    && !(shell.comparison.endsWith('CONTAINS') && !shell.expected.length);
}

export function hasShellCondition(rule: RuleGroup): boolean {
  return rule.conditions.some(node => 'operator' in node ? hasShellCondition(node) : node.type === 'SHELL');
}

export function templateRule(type: RuleConditionType): RuleGroup {
  return { operator: 'ALL', conditions: [{ type }] };
}
