import type { AiScheduleOccurrence } from '../../types';

export const EVEN_HOUR_INTERVALS = [1, 2, 3, 4, 6, 8, 12] as const;
export type EvenHourInterval = (typeof EVEN_HOUR_INTERVALS)[number];

export type ScheduleFrequencyMode = 'daily' | 'weekly' | 'everyHours' | 'custom';

export interface ParsedScheduleFrequency {
  mode: ScheduleFrequencyMode;
  hour: number;
  minute: number;
  /** ISO-style 1=Mon .. 7=Sun (normalized from Spring cron) */
  weekdays: number[];
  everyHours: EvenHourInterval;
  rawCron: string;
}

const WEEKDAY_NAME_TO_ISO: Record<string, number> = {
  MON: 1,
  TUE: 2,
  WED: 3,
  THU: 4,
  FRI: 5,
  SAT: 6,
  SUN: 7,
};

function parseIntStrict(token: string, min: number, max: number): number | null {
  if (!/^\d+$/.test(token)) return null;
  const n = Number(token);
  return Number.isInteger(n) && n >= min && n <= max ? n : null;
}

/**
 * Spring CronExpression day-of-week accepts 0 or 7 as Sunday, 1..6 as Mon..Sat, or MON..SUN.
 * Note: legacy `0 0 3 ? * 1` in Spring CronExpression means Monday (1).
 */
function parseWeekdaysField(field: string): number[] | null {
  const parts = field.split(',').map((s) => s.trim()).filter(Boolean);
  if (parts.length === 0) return null;
  const set = new Set<number>();
  for (const part of parts) {
    const upper = part.toUpperCase();
    if (upper in WEEKDAY_NAME_TO_ISO) {
      set.add(WEEKDAY_NAME_TO_ISO[upper]);
      continue;
    }
    const num = parseIntStrict(part, 0, 7);
    if (num === null) return null;
    set.add(num === 0 ? 7 : num);
  }
  return Array.from(set).sort((a, b) => a - b);
}

/**
 * Losslessly parses a Spring 6-field cron expression into a friendly mode ONLY when
 * it canonically matches Daily, Weekly, or Even-divisor Every-N-Hours (`0` seconds).
 * Otherwise returns `mode: 'custom'` preserving `rawCron` byte-for-byte.
 */
export function parseCronSchedule(rawCron?: string | null): ParsedScheduleFrequency {
  const raw = typeof rawCron === 'string' ? rawCron : '';
  const trimmed = raw.trim();
  const fallback: ParsedScheduleFrequency = {
    mode: 'custom',
    hour: 2,
    minute: 0,
    weekdays: [1],
    everyHours: 6,
    rawCron: raw || '0 0 2 * * ?',
  };
  if (!trimmed) {
    return { ...fallback, mode: 'daily', rawCron: '0 0 2 * * ?' };
  }

  const tokens = trimmed.split(/\s+/);
  if (tokens.length !== 6) {
    return fallback;
  }
  const [sec, minTok, hourTok, domTok, monTok, dowTok] = tokens;
  if (sec !== '0' || monTok !== '*') {
    return fallback;
  }

  const minute = parseIntStrict(minTok, 0, 59);
  if (minute === null) return fallback;

  // Daily: `0 m H * * ?` or `0 m H * * *`
  const hour = parseIntStrict(hourTok, 0, 23);
  if (hour !== null && domTok === '*' && (dowTok === '?' || dowTok === '*')) {
    return {
      mode: 'daily',
      hour,
      minute,
      weekdays: [1],
      everyHours: 6,
      rawCron: raw,
    };
  }

  // Every N hours (strictly uniform divisors of 24): `0 m */N * * ?` or `0 m * * * ?` (N=1)
  if (domTok === '*' && (dowTok === '?' || dowTok === '*')) {
    if (hourTok === '*') {
      return {
        mode: 'everyHours',
        hour: 0,
        minute,
        weekdays: [1],
        everyHours: 1,
        rawCron: raw,
      };
    }
    const stepMatch = /^\*\/(\d+)$/.exec(hourTok);
    if (stepMatch) {
      const step = Number(stepMatch[1]);
      if ((EVEN_HOUR_INTERVALS as readonly number[]).includes(step)) {
        return {
          mode: 'everyHours',
          hour: 0,
          minute,
          weekdays: [1],
          everyHours: step as EvenHourInterval,
          rawCron: raw,
        };
      }
    }
  }

  // Weekly: `0 m H ? * d1,d2` (or dom=* and specific dow)
  if (hour !== null && (domTok === '?' || domTok === '*') && dowTok !== '*' && dowTok !== '?') {
    const weekdays = parseWeekdaysField(dowTok);
    if (weekdays && weekdays.length > 0) {
      return {
        mode: 'weekly',
        hour,
        minute,
        weekdays,
        everyHours: 6,
        rawCron: raw,
      };
    }
  }

  return fallback;
}

export function buildCronSchedule(state: {
  mode: ScheduleFrequencyMode;
  hour: number;
  minute: number;
  weekdays: number[];
  everyHours: number;
  rawCron?: string;
}): string {
  const m = Math.max(0, Math.min(59, Math.floor(state.minute)));
  const h = Math.max(0, Math.min(23, Math.floor(state.hour)));

  if (state.mode === 'daily') {
    return `0 ${m} ${h} * * ?`;
  }
  if (state.mode === 'everyHours') {
    const step = (EVEN_HOUR_INTERVALS as readonly number[]).includes(state.everyHours)
      ? state.everyHours
      : 6;
    return step === 1 ? `0 ${m} * * * ?` : `0 ${m} */${step} * * ?`;
  }
  if (state.mode === 'weekly') {
    const days = Array.from(
      new Set(state.weekdays.filter((d) => Number.isInteger(d) && d >= 1 && d <= 7)),
    ).sort((a, b) => a - b);
    const dow = (days.length > 0 ? days : [1]).join(',');
    return `0 ${m} ${h} ? * ${dow}`;
  }
  return state.rawCron ?? '0 0 2 * * ?';
}

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

type ScheduleTranslate = (key: string, options?: Record<string, unknown>) => string;

function weekdayNames(days: number[], language: string): string {
  const formatter = new Intl.DateTimeFormat(language, { weekday: 'short', timeZone: 'UTC' });
  // 2024-01-01 is a Monday; shift by ISO weekday so the label follows the locale.
  const monday = Date.UTC(2024, 0, 1);
  const names = days.map((day) => formatter.format(new Date(monday + (day - 1) * 86_400_000)));
  try {
    return new Intl.ListFormat(language, { style: 'short', type: 'conjunction' }).format(names);
  } catch {
    return names.join(', ');
  }
}

export function describeCronSchedule(
  cron: string | null | undefined,
  t: ScheduleTranslate,
  language = 'en-US',
): string {
  const parsed = parseCronSchedule(cron);
  const hhmm = `${pad2(parsed.hour)}:${pad2(parsed.minute)}`;
  if (parsed.mode === 'daily') {
    return t('cron.describe.daily', { time: hhmm });
  }
  if (parsed.mode === 'everyHours') {
    return t('cron.describe.everyHours', { count: parsed.everyHours, minute: pad2(parsed.minute) });
  }
  if (parsed.mode === 'weekly') {
    return t('cron.describe.weekly', { days: weekdayNames(parsed.weekdays, language), time: hhmm });
  }
  return parsed.rawCron;
}

// An overlap references the occupying scan. An ordinary skip has no scan of its own.
export function occurrenceScanId(occurrence?: AiScheduleOccurrence | null): number | null {
  const id = occurrence?.scanId;
  if (!occurrence || id == null || !Number.isSafeInteger(id) || id <= 0) return null;
  switch (occurrence.state) {
    case 'SKIPPED_OVERLAP':
    case 'SENT':
    case 'WAITING':
    case 'WAITING_EXPIRED':
    case 'COMPLETED':
    case 'PARTIAL':
    case 'FAILED':
    case 'CANCELLED':
      return id;
    default:
      return null;
  }
}

export function describeScanReason(record: AiScheduleOccurrence, t: ScheduleTranslate): string | null {
  if (record.state === 'SKIPPED_OVERLAP') return t('security.schedUx.reasons.OVERLAP');
  if (record.state === 'SKIPPED') {
    switch (record.reasonCode) {
      case 'TARGET_NOT_ACTIVE': {
        const count = record.inactiveTargetCount;
        return t('security.schedUx.reasons.TARGET_NOT_ACTIVE', {
          detail: count != null && Number.isSafeInteger(count) && count > 0 && count <= 50
            ? t('security.invest.launch.clusterHostCount', { count }) : t('common.unknown'),
        });
      }
      case 'NO_TARGET_HOSTS': return t('security.schedUx.reasons.NO_TARGET_HOSTS');
      case 'EXECUTION_ACCOUNT_DISABLED':
      case 'EXECUTION_ACCOUNT_NOT_BOUND': return t('security.schedUx.reasons.ACCOUNT_UNAVAILABLE');
      case 'INVALID_SECURITY_POLICY': return t('security.schedUx.reasons.INVALID_POLICY');
    }
  }
  return ['SKIPPED', 'FAILED', 'WAITING_EXPIRED', 'UNKNOWN', 'CANCELLED'].includes(record.state)
    ? t('scheduledRuns.reasonUnavailable') : null;
}
