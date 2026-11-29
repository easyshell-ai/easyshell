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

interface ZonedParts {
  year: number;
  month: number;
  day: number;
  hour: number;
  minute: number;
  second: number;
  isoWeekday: number;
}

const SHORT_DOW_MAP: Record<string, number> = {
  Mon: 1,
  Tue: 2,
  Wed: 3,
  Thu: 4,
  Fri: 5,
  Sat: 6,
  Sun: 7,
};

function getZonedParts(epochMs: number, formatter: Intl.DateTimeFormat): ZonedParts {
  const map: Record<string, string> = {};
  for (const part of formatter.formatToParts(new Date(epochMs))) {
    if (part.type !== 'literal') map[part.type] = part.value;
  }
  return {
    year: Number(map.year),
    month: Number(map.month),
    day: Number(map.day),
    hour: Number(map.hour) % 24,
    minute: Number(map.minute),
    second: Number(map.second),
    isoWeekday: SHORT_DOW_MAP[map.weekday] ?? 1,
  };
}

function matchCronField(
  field: string,
  value: number,
  min: number,
  max: number,
  isDow = false,
): boolean {
  if (field === '*' || field === '?') return true;
  for (const rawPart of field.split(',')) {
    const part = rawPart.trim().toUpperCase();
    if (!part) continue;
    if (part === '*') return true;
    const stepSplit = part.split('/');
    if (stepSplit.length > 2) return false;
    const step = stepSplit.length === 2 ? parseIntStrict(stepSplit[1], 1, max - min + 1) : 1;
    if (step === null) return false;

    let rangeStart = min;
    let rangeEnd = max;
    const base = stepSplit[0];
    if (base !== '*') {
      const dash = base.split('-');
      const resolveToken = (tok: string): number | null => {
        if (isDow && tok in WEEKDAY_NAME_TO_ISO) return WEEKDAY_NAME_TO_ISO[tok];
        const parsed = parseIntStrict(tok, isDow ? 0 : min, isDow ? 7 : max);
        if (parsed === null) return null;
        return isDow && parsed === 0 ? 7 : parsed;
      };
      if (dash.length === 1) {
        const single = resolveToken(dash[0]);
        if (single === null) return false;
        if (stepSplit.length === 1) {
          if (value === single) return true;
          continue;
        }
        rangeStart = single;
      } else if (dash.length === 2) {
        const s = resolveToken(dash[0]);
        const e = resolveToken(dash[1]);
        if (s === null || e === null || s > e) return false;
        rangeStart = s;
        rangeEnd = e;
      } else {
        return false;
      }
    }
    if (value >= rangeStart && value <= rangeEnd && (value - rangeStart) % step === 0) {
      return true;
    }
  }
  return false;
}

/**
 * Computes the next `count` firing times formatted as `YYYY-MM-DD HH:mm` in `timeZone`
 * for supported Spring six-field expressions with zero seconds.
 */
export function computeNextCronRuns(
  rawCron: string | null | undefined,
  timeZone = 'Asia/Shanghai',
  count = 3,
  fromDate: Date = new Date(),
): string[] {
  if (!rawCron) return [];
  const tokens = rawCron.trim().split(/\s+/);
  if (tokens.length !== 6 || !/^0+$/.test(tokens[0])) return [];
  const [, minField, hourField, domField, monField, dowField] = tokens;
  let formatter: Intl.DateTimeFormat;
  try {
    formatter = new Intl.DateTimeFormat('en-US', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      weekday: 'short',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    });
  } catch {
    return [];
  }

  // Three weekly occurrences can span 21 days.
  const startMs = Math.floor(fromDate.getTime() / 60000) * 60000 + 60000;
  const maxIterations = 60 * 24 * Math.max(14, count * 7);
  const results: string[] = [];

  for (let i = 0; i < maxIterations && results.length < count; i += 1) {
    const candidateMs = startMs + i * 60000;
    const p = getZonedParts(candidateMs, formatter);
    if (
      matchCronField(minField, p.minute, 0, 59) &&
      matchCronField(hourField, p.hour, 0, 23) &&
      matchCronField(domField, p.day, 1, 31) &&
      matchCronField(monField, p.month, 1, 12) &&
      matchCronField(dowField, p.isoWeekday, 1, 7, true)
    ) {
      results.push(
        `${p.year}-${pad2(p.month)}-${pad2(p.day)} ${pad2(p.hour)}:${pad2(p.minute)}`,
      );
    }
  }
  return results;
}

export interface TranslatedSkipReason {
  codeKey: string;
  occupyingScanId: number | null;
  detail: string | null;
}

export function classifyScheduleReason(rawReason?: string | null): TranslatedSkipReason | null {
  if (!rawReason || !rawReason.trim()) return null;
  const text = rawReason.trim();
  const scanMatch = /\(scan\s+(\d+)\)/i.exec(text);
  const occupyingScanId = scanMatch ? Number(scanMatch[1]) : null;

  if (/Another scan of this plan is PENDING\/RUNNING\/WAITING|SCAN_OVERLAP/i.test(text)) {
    return { codeKey: 'OVERLAP', occupyingScanId, detail: text };
  }
  if (text.startsWith('TARGET_NOT_ACTIVE')) {
    const suffix = text.split(':')[1]?.trim() || null;
    return { codeKey: 'TARGET_NOT_ACTIVE', occupyingScanId: null, detail: suffix };
  }
  if (text.startsWith('NO_TARGET_HOSTS')) {
    return { codeKey: 'NO_TARGET_HOSTS', occupyingScanId: null, detail: text };
  }
  if (text.startsWith('EXECUTION_ACCOUNT_DISABLED') || text.startsWith('EXECUTION_ACCOUNT_NOT_BOUND')) {
    return { codeKey: 'ACCOUNT_UNAVAILABLE', occupyingScanId: null, detail: text };
  }
  if (text.startsWith('INVALID_SECURITY_POLICY')) {
    return { codeKey: 'INVALID_POLICY', occupyingScanId: null, detail: text };
  }
  return { codeKey: 'OTHER', occupyingScanId, detail: text };
}
