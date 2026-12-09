import { useEffect, useRef, useState } from 'react';
import dayjs from 'dayjs';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';

type Range<T> = { lower?: T; upper?: T; missing?: boolean };
export type InventoryDateRange = Range<string>;
export type InventoryNumberRange = Range<number>;

const hasRange = <T,>(range: Range<T>) => range.missing || range.lower !== undefined || range.upper !== undefined;
export const validRange = <T extends string | number,>(range: Range<T>) => range.missing
  || range.lower === undefined || range.upper === undefined || range.lower <= range.upper;

function parseDate(value?: string | number | null) {
  if (value == null || value === '') return null;
  const date = dayjs(value);
  return date.isValid() ? date : null;
}

export function displayInventoryDate(value?: string | null) {
  return parseDate(value)?.format('YYYY-MM-DD HH:mm') ?? '—';
}

export function compareInventoryDates(first: string | number | null | undefined, second: typeof first, descending: boolean) {
  return compareInventoryNumbers(parseDate(first)?.valueOf(), parseDate(second)?.valueOf(), descending);
}

const availableNumber = (value: number | null | undefined): value is number => typeof value === 'number' && Number.isFinite(value);

export function compareInventoryNumbers(first: number | null | undefined, second: typeof first, descending: boolean) {
  if (!availableNumber(first)) return Number(availableNumber(second));
  if (!availableNumber(second)) return -1;
  return descending ? second - first : first - second;
}

function matchesRange<T extends string | number>(value: T | undefined, range: Range<T>) {
  if (!hasRange(range)) return true;
  if (range.missing) return value === undefined;
  return value !== undefined && (range.lower === undefined || value >= range.lower)
    && (range.upper === undefined || value <= range.upper);
}

export function matchesInventoryRange(value: string | number | null | undefined, range: InventoryDateRange, zone?: string) {
  if (!hasRange(range)) return true;
  const date = parseDate(value);
  if (!date || !zone || range.missing) return matchesRange(date?.format('YYYY-MM-DD'), range);
  try {
    const parts = new Intl.DateTimeFormat('sv-SE', { timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit' })
      .formatToParts(date.toDate());
    const calendarDate = ['year', 'month', 'day'].map(part => parts.find(item => item.type === part)?.value).join('-');
    return matchesRange(calendarDate, range);
  } catch {
    return matchesRange(date.toDate().toISOString().slice(0, 10), range);
  }
}

export function matchesInventoryNumber(value: number | null | undefined, range: InventoryNumberRange) {
  return matchesRange(availableNumber(value) ? value : undefined, range);
}

export function inventoryRangeSummary<T>({ lower, upper, missing }: Range<T>, missingLabel = '') {
  if (missing) return missingLabel;
  if (lower !== undefined && upper !== undefined) return `${lower} – ${upper}`;
  if (lower !== undefined) return `≥ ${lower}`;
  return upper !== undefined ? `≤ ${upper}` : '';
}

const listPreferencePrefix = 'es-inventory-session:';
subscribeSessionEpoch(() => {
  try {
    Object.keys(sessionStorage).filter(key => key.startsWith(listPreferencePrefix)).forEach(key => sessionStorage.removeItem(key));
  } catch { /* Storage is optional. */ }
});

const serializeText = (value: string) => value;

export function useInventorySession<T extends string>(name: string, fallback: T, allowed?: readonly T[]) {
  return useListSession(name, fallback, raw => {
    const stored = raw as T;
    return !allowed || allowed.includes(stored) ? stored : fallback;
  }, serializeText);
}

export function useInventorySessionValue<T>(name: string, fallback: T, isValue: (value: unknown) => value is T) {
  return useListSession(name, fallback, raw => {
    const stored: unknown = JSON.parse(raw);
    return isValue(stored) ? stored : fallback;
  }, JSON.stringify);
}

function useListSession<T>(name: string, fallback: T, deserialize: (raw: string) => T, serialize: (value: T) => string) {
  const key = listPreferencePrefix + name;
  const epoch = useRef(getSessionEpoch());
  const [value, setValue] = useState<T>(() => {
    try {
      const stored = sessionStorage.getItem(key);
      if (stored !== null) return deserialize(stored);
    } catch { /* Storage is optional. */ }
    return fallback;
  });
  useEffect(() => {
    if (epoch.current !== getSessionEpoch()) return;
    try { sessionStorage.setItem(key, serialize(value)); } catch { /* The current view still works. */ }
  }, [key, serialize, value]);
  return [value, setValue] as const;
}

export const inventoryStrings = (value: unknown): value is string[] => Array.isArray(value) && value.every(item => typeof item === 'string');
export const inventoryPositiveInteger = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value > 0;

const isNumber = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value) && value >= 0;
const isDate = (value: unknown): value is string => typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value)
  && parseDate(value)?.format('YYYY-MM-DD') === value;
const isObject = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value);

function isRange<T>(value: unknown, isBound: (bound: unknown) => bound is T): value is Range<T> {
  return isObject(value) && (value.lower === undefined || isBound(value.lower))
    && (value.upper === undefined || isBound(value.upper)) && (value.missing === undefined || typeof value.missing === 'boolean');
}

export const inventoryDateRange = (value: unknown): value is InventoryDateRange => isRange(value, isDate) && validRange(value);
export const inventoryNumberRange = (value: unknown): value is InventoryNumberRange => isRange(value, isNumber) && validRange(value);

const cardBatchSize = 20;
export function useInventoryListWindow(name: string, scope: string, total: number, ready: boolean) {
  const [page, setPage] = useInventorySessionValue(`${name}-page`, 1, inventoryPositiveInteger);
  const [pageSize, setPageSize] = useInventorySessionValue(`${name}-page-size`, 20,
    (value): value is number => value === 10 || value === 20 || value === 50 || value === 100);
  const [shown, setShown] = useInventorySessionValue(`${name}-cards-shown`, cardBatchSize,
    (value): value is number => inventoryPositiveInteger(value) && value % cardBatchSize === 0);
  const [previousScope, setPreviousScope] = useState(scope);
  const current = Math.min(page, Math.max(1, Math.ceil(total / pageSize)));
  if (previousScope !== scope) {
    setPreviousScope(scope);
    setPage(1);
    setShown(cardBatchSize);
  } else if (ready && page !== current) {
    setPage(current);
  }
  return {
    current, pageSize, shown: Math.min(total, shown),
    more: () => setShown(count => count + cardBatchSize),
    onPageChange: (next: number, size: number) => {
      setPage(size === pageSize ? next : 1);
      setPageSize(size);
    },
  };
}

export function inventorySortOrder(sort: string, key: string) {
  if (sort === `${key}:ascend`) return 'ascend' as const;
  if (sort === `${key}:descend`) return 'descend' as const;
  return null;
}

export function inventorySortOptions(labels: Record<string, string>) {
  return Object.entries(labels).flatMap(([key, label]) => [
    { value: `${key}:ascend`, label: `${label} ↑` },
    { value: `${key}:descend`, label: `${label} ↓` },
  ]);
}
