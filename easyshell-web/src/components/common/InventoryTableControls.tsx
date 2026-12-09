/* eslint-disable react-refresh/only-export-components -- The field factories keep the same controls available in headers and the filter panel. */
import { useCallback, useId, useRef, useState, type ReactNode } from 'react';
import { Button, Checkbox, Input, InputNumber, Popover, Select, Space, Tag } from 'antd';
import { SearchOutlined, FilterOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { inventoryListExperienceFor } from '../../i18n/inventoryListExperience';
import { inventoryRangeSummary, validRange, type InventoryDateRange, type InventoryNumberRange } from './inventoryListState';
import './InventoryTableControls.css';

export function useInventoryListCopy() {
  const { t, i18n } = useTranslation();
  const locale = inventoryListExperienceFor(i18n?.resolvedLanguage ?? i18n?.language);
  const translate = (key: keyof typeof locale, values?: Record<string, number>) =>
    t(`inventoryListExperience.${key}`, { defaultValue: locale[key], ...values });
  return {
    apply: translate('apply'), minimum: translate('minimum'), maximum: translate('maximum'),
    noData: translate('noData'), notReported: translate('notReported'), unscheduled: translate('unscheduled'),
    invalidRange: translate('invalidRange'), gib: translate('gib'), onlineMembers: translate('onlineMembers'),
    averageCpu: translate('averageCpu'), averageMemory: translate('averageMemory'), averageDisk: translate('averageDisk'),
    tagsUnavailable: translate('tagsUnavailable'), selectShown: (count: number) => translate('selectShown', { count }),
  };
}

export function InventoryRangeFilter({ label, value, onChange, missingLabel, unit, integer }: {
  label: string;
  value: InventoryNumberRange;
  onChange: (next: InventoryNumberRange) => void;
  missingLabel?: string;
  unit?: string;
  integer?: boolean;
}) {
  const copy = useInventoryListCopy();
  return <div className="inventory-filter-field" role="group" aria-label={label}>
    <span>{label}{unit && ` (${unit})`}</span>
    <div className="inventory-range-inputs">
      {([['lower', copy.minimum], ['upper', copy.maximum]] as const).map(([bound, text]) =>
        <InputNumber key={bound} aria-label={`${label} · ${text}`} placeholder={text} min={0}
          precision={integer ? 0 : undefined} disabled={value.missing} value={value[bound] ?? null}
          onChange={next => onChange({ ...value, [bound]: next ?? undefined })} />)}
    </div>
    <Checkbox checked={value.missing ?? false} onChange={event => onChange(event.target.checked ? { missing: true } : {})}>
      {missingLabel ?? copy.noData}
    </Checkbox>
  </div>;
}

export function InventoryDateFilter({ label, value, onChange, missingLabel }: {
  label: string;
  value: InventoryDateRange;
  onChange: (next: InventoryDateRange) => void;
  missingLabel?: string;
}) {
  const { t } = useTranslation();
  return <div className="inventory-filter-field" role="group" aria-label={label}>
    <span>{label}</span>
    {([['lower', t('inventoryTable.startDate')], ['upper', t('inventoryTable.endDate')]] as const).map(([bound, text]) =>
      <label key={bound}>{text}
        <Input type="date" aria-label={`${label} · ${text}`} disabled={value.missing} value={value[bound] ?? ''}
          onChange={event => onChange({ ...value, [bound]: event.target.value || undefined })} />
      </label>)}
    {missingLabel && <Checkbox checked={value.missing ?? false}
      onChange={event => onChange(event.target.checked ? { missing: true } : {})}>{missingLabel}</Checkbox>}
  </div>;
}

export function InventoryFilterSelect<T extends string | string[] | undefined>({ label, options, value, onChange, multiple }: {
  label: string;
  options: readonly { value: string; label: string }[];
  value: T;
  onChange: (value: T) => void;
  multiple?: boolean;
}) {
  return <div className="inventory-filter-field">
    <span>{label}</span>
    <Select<T> showSearch={{ optionFilterProp: 'label' }} allowClear mode={multiple ? 'multiple' : undefined} aria-label={label}
      value={value === '' ? undefined : value} onChange={onChange} options={[...options]}
      getPopupContainer={trigger => trigger.parentElement!} />
  </div>;
}

type InventoryField<T> = {
  label: string;
  value: T;
  initial: T;
  onApply: (value: T) => void;
  render: (value: T, update: (value: T) => void) => ReactNode;
  summary: (value: T) => string;
  chips?: (value: T) => FilterChip[];
  valid?: (value: T) => boolean;
  text?: boolean;
};

type FilterChip = { label: string; summary: string; clear: () => void };

type InventoryFilter = {
  label: string;
  summary: string;
  clear: () => void;
  chips: FilterChip[];
  button: (column?: boolean) => ReactNode;
};

export function inventoryField<T>(field: InventoryField<T>): InventoryFilter {
  const summary = field.summary(field.value);
  const clear = () => field.onApply(field.initial);
  return {
    label: field.label,
    summary, clear,
    chips: field.chips?.(field.value).filter(chip => chip.summary) ?? (summary ? [{ label: field.label, summary, clear }] : []),
    button: column => <InventoryFilterButton {...field} column={column} />,
  };
}

export function inventoryTextFilter(label: string, value: string, onApply: (value: string) => void) {
  return inventoryField({
    label, value, initial: '', onApply, text: true, summary: text => text.trim(),
    render: (draft, update) => <Input allowClear aria-label={label} value={draft} onChange={event => update(event.target.value)} />,
  });
}

export function inventoryDateFilter(label: string, value: InventoryDateRange, onApply: (value: InventoryDateRange) => void, missingLabel?: string) {
  return inventoryField({
    label, value, initial: {}, onApply, valid: validRange, summary: range => inventoryRangeSummary(range, missingLabel),
    render: (draft, update) => <InventoryDateFilter label={label} value={draft} onChange={update} missingLabel={missingLabel} />,
  });
}

export function inventoryNumberFilter(label: string, value: InventoryNumberRange, onApply: (value: InventoryNumberRange) => void, missingLabel: string, unit?: string) {
  return inventoryField({
    label, value, initial: {}, onApply, valid: validRange,
    summary: range => inventoryRangeSummary(range, missingLabel),
    render: (draft, update) => <InventoryRangeFilter label={label} value={draft} onChange={update} unit={unit} />,
  });
}

export function inventorySelectFilter<T extends string | string[] | undefined>(label: string, value: T, initial: T,
  onApply: (value: T) => void, options: readonly { value: string; label: string }[], hint?: string, chips?: (value: T) => FilterChip[]) {
  return inventoryField({
    label, value, initial, onApply, chips,
    summary: choice => {
      if (choice === initial || choice === undefined) return '';
      return (Array.isArray(choice) ? choice : [choice]).map(item => options.find(option => option.value === item)?.label ?? item).join(', ');
    },
    render: (draft, update) => <>
      {hint && <span className="inventory-context">{hint}</span>}
      <InventoryFilterSelect label={label} value={draft} onChange={next => update(next ?? initial)}
        options={options} multiple={Array.isArray(initial)} />
    </>,
  });
}

function InventoryFilterButton<T>({ column, label, value, initial, onApply, render, summary, text, valid }: InventoryField<T> & { column?: boolean }) {
  const { t } = useTranslation();
  const copy = useInventoryListCopy();
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState(value);
  const trigger = useRef<HTMLButtonElement>(null);
  const id = useId();
  const active = !!summary(value);
  const fieldLabel = t('inventoryAudit.filterField', { field: label });
  const canApply = !valid || valid(draft);
  const focusPanel = useCallback((panel: HTMLDivElement | null) => {
    if (open) panel?.querySelector<HTMLElement>('input:not([disabled]), button:not([disabled])')?.focus({ preventScroll: true });
  }, [open]);
  const finish = () => { setOpen(false); trigger.current?.focus(); };
  const changeOpen = (next: boolean) => {
    if (next) setDraft(value);
    setOpen(next);
  };
  return <Popover trigger="click" open={open} onOpenChange={changeOpen} placement={column ? 'bottomRight' : 'bottomLeft'}
    fresh destroyOnHidden content={<div ref={focusPanel} id={id} role="dialog" aria-label={fieldLabel} aria-hidden={!open || undefined}
      className="inventory-column-filter" onClick={event => event.stopPropagation()}
      onKeyDownCapture={event => {
        if (event.key !== 'Escape') return;
        event.preventDefault();
        event.stopPropagation();
        finish();
      }}>
      {render(draft, setDraft)}
      {!canApply && <span role="alert">{copy.invalidRange}</span>}
      <Space wrap>
        <Button size="small" onClick={() => setDraft(initial)}>{t('common.reset')}</Button>
        <Button size="small" onClick={finish}>{t('common.cancel')}</Button>
        <Button size="small" type="primary" disabled={!canApply} onClick={() => { onApply(draft); finish(); }}>{copy.apply}</Button>
      </Space>
    </div>}>
    <Button ref={trigger} size="small" className={column ? 'inventory-column-filter-trigger' : undefined}
      type={active ? 'primary' : column ? 'text' : 'default'} ghost={active} title={column ? fieldLabel : undefined}
      icon={text ? <SearchOutlined aria-hidden /> : <FilterOutlined aria-hidden />}
      aria-label={fieldLabel} aria-haspopup="dialog" aria-expanded={open} aria-controls={open ? id : undefined}
      aria-description={active ? summary(value) : undefined}
      onClick={event => event.stopPropagation()} onKeyDown={event => event.stopPropagation()}>
      {!column && label}
    </Button>
  </Popover>;
}

export function inventoryFilterTitle(filter: InventoryFilter) {
  return <span className="inventory-filter-title"><span>{filter.label}</span>{filter.button(true)}</span>;
}

export function InventoryFieldButtons({ filters }: { filters: InventoryFilter[] }) {
  return <Space wrap>{filters.map(filter => <span key={filter.label}>{filter.button()}</span>)}</Space>;
}

export function InventoryFilterTags({ filters }: { filters: InventoryFilter[] }) {
  const { t } = useTranslation();
  return <>{filters.flatMap(filter => filter.chips).map(chip => <Tag className="inventory-filter-chip" key={`${chip.label}:${chip.summary}`}>
    {chip.label}: {chip.summary}
    <button type="button" className="inventory-filter-remove" onClick={chip.clear}
      aria-label={`${t('cluster.remove')} · ${chip.label}: ${chip.summary}`}>×</button>
  </Tag>)}</>;
}
