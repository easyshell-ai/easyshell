import { useState } from 'react';
import { Button, Checkbox, DatePicker, Popover } from 'antd';
import { SettingOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs, { type Dayjs } from 'dayjs';
import './InventoryTableControls.css';

export type InventoryDateRange = [Dayjs | null, Dayjs | null] | null;

function parseDate(value?: string | null) {
  if (!value) return null;
  const date = dayjs(value);
  return date.isValid() ? date : null;
}

export function displayInventoryDate(value?: string | null) {
  return parseDate(value)?.format('YYYY-MM-DD HH:mm') ?? '—';
}

export function compareInventoryDates(first?: string | null, second?: string | null) {
  return (parseDate(first)?.valueOf() ?? 0) - (parseDate(second)?.valueOf() ?? 0);
}

export function matchesInventoryRange(value: string | null | undefined, range: InventoryDateRange) {
  if (!range) return true;
  const date = parseDate(value);
  return !!date && (!range[0] || !date.isBefore(range[0], 'day')) && (!range[1] || !date.isAfter(range[1], 'day'));
}

export function InventoryDateFilter({ label, value, onChange }: {
  label: string;
  value: InventoryDateRange;
  onChange: (next: InventoryDateRange) => void;
}) {
  const { t } = useTranslation();
  return <div className="inventory-date-field" role="group" aria-label={label}>
    <span>{label}</span>
    <DatePicker.RangePicker value={value} onChange={onChange} format="YYYY-MM-DD"
      placeholder={[t('inventoryTable.startDate'), t('inventoryTable.endDate')]} />
  </div>;
}

export function useInventoryColumns(key: string) {
  const [hidden, setHidden] = useState<string[]>(() => {
    try {
      const value: unknown = JSON.parse(localStorage.getItem(key) ?? '[]');
      return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : [];
    } catch {
      return [];
    }
  });
  const update = (value: string[]) => {
    setHidden(value);
    try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* The current view still works. */ }
  };
  return [hidden, update] as const;
}

export function InventoryColumnPicker({ columns, hidden, onChange }: {
  columns: { key: string; label: string }[];
  hidden: string[];
  onChange: (hidden: string[]) => void;
}) {
  const { t } = useTranslation();
  return <Popover trigger="click" placement="bottomRight" title={t('inventoryTable.columns')}
    content={<div className="inventory-column-picker">
      {columns.map(column => <Checkbox key={column.key} checked={!hidden.includes(column.key)}
        onChange={event => onChange(event.target.checked ? hidden.filter(key => key !== column.key) : [...hidden, column.key])}>
        {column.label}
      </Checkbox>)}
      <Button type="link" size="small" onClick={() => onChange([])}>{t('common.reset')}</Button>
    </div>}>
    <Button icon={<SettingOutlined aria-hidden />}>{t('inventoryTable.columns')}</Button>
  </Popover>;
}
