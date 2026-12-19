import { useState } from 'react';
import { Button, DatePicker, Input, Popover, Select, Space, type TableColumnType } from 'antd';
import { ArrowDownOutlined, ArrowUpOutlined, FilterOutlined, SearchOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import './listTools.css';

type Field<T> = {
  key: string;
  label: string;
  value: (row: T) => string | number | null | undefined;
  date?: boolean;
  options?: { label: string; value: string }[];
};
type Filter = string | [string, string];
type Sort = { key: string; descending: boolean };

/** Use only with a complete collection. Renderers and undisplayed row fields are never inspected. */
export function useListTools<T extends object>(items: readonly T[], fields: Field<T>[], onChange?: () => void) {
  const { t, i18n } = useTranslation();
  const [query, setQuery] = useState('');
  const [filters, setFilters] = useState<Record<string, Filter>>({});
  const [order, setOrder] = useState<Sort>();
  const term = query.trim().toLowerCase();
  const active = fields.filter(field => filters[field.key]);
  const sort = fields.find(field => field.key === order?.key);
  const text = (field: Field<T>, row: T) => {
    const raw = field.value(row);
    if (raw == null) return '';
    if (field.date) return dayjs(raw).isValid() ? dayjs(raw).format('YYYY-MM-DD HH:mm:ss') : '';
    return field.options?.find(option => option.value === String(raw))?.label ?? String(raw);
  };
  const rows = items.filter(row => (!term || fields.some(field => text(field, row).toLowerCase().includes(term)))
    && active.every(field => {
      const filter = filters[field.key];
      if (Array.isArray(filter)) {
        const date = text(field, row).slice(0, 10);
        return !!date && (!filter[0] || date >= filter[0]) && (!filter[1] || date <= filter[1]);
      }
      return field.options ? String(field.value(row)) === filter : text(field, row).toLowerCase().includes(filter.trim().toLowerCase());
    }));
  if (sort) {
    const collator = new Intl.Collator(i18n?.resolvedLanguage, { numeric: true, sensitivity: 'base' });
    rows.sort((a, b) => {
      const left = sort.value(a), right = sort.value(b);
      if (left == null || right == null) return Number(left == null) - Number(right == null);
      const comparison = typeof left === 'number' && typeof right === 'number' ? left - right
        : collator.compare(text(sort, a), text(sort, b));
      return order?.descending ? -comparison : comparison;
    });
  }
  function setFilter(key: string, value?: Filter) {
    setFilters(previous => ({ ...previous, [key]: value || '' }));
    onChange?.();
  }
  const toggle = (key: string) => {
    setOrder(order?.key !== key ? { key, descending: false } : order.descending ? undefined : { key, descending: true });
    onChange?.();
  };
  const input = (field: Field<T>) => {
    const value = filters[field.key];
    if (field.date) {
      const range = Array.isArray(value) ? value : ['', ''];
      return <DatePicker.RangePicker allowEmpty={[true, true]} format="YYYY-MM-DD"
        value={[range[0] ? dayjs(range[0]) : null, range[1] ? dayjs(range[1]) : null]}
        onChange={(_, dates) => setFilter(field.key, dates.some(Boolean) ? dates : undefined)} />;
    }
    return field.options ? <Select allowClear aria-label={field.label} value={value || undefined} options={field.options}
      onChange={next => setFilter(field.key, next)} /> : <Input allowClear aria-label={field.label} value={String(value || '')}
        onChange={e => setFilter(field.key, e.target.value)} />;
  };
  const panel = (columns: Field<T>[]) => <div className="es-list-filters" onKeyDown={e => e.stopPropagation()}>
    {columns.map(field => <div className="es-list-field" key={field.key}>
      <Button size="small" type="text" onClick={() => toggle(field.key)} aria-pressed={order?.key === field.key}
        icon={order?.key === field.key && order.descending ? <ArrowDownOutlined /> : <ArrowUpOutlined />}>{field.label}</Button>
      {input(field)}
    </div>)}
    <Button size="small" onClick={() => {
      if (columns === fields) { setFilters({}); setOrder(undefined); setQuery(''); }
      else { setFilter(columns[0].key); if (order?.key === columns[0].key) setOrder(undefined); return; }
      onChange?.();
    }}>{t('common.reset')}</Button>
  </div>;
  const column = (key: string): TableColumnType<T> => {
    const field = fields.find(item => item.key === key);
    if (!field) return {};
    return { key, title: field.label, sorter: true, showSorterTooltip: { target: 'sorter-icon' },
      sortOrder: order?.key === key ? order.descending ? 'descend' : 'ascend' : null,
      onHeaderCell: () => ({ onClick: () => toggle(key), onKeyDown: event => {
        if (event.key === 'Enter' && event.target === event.currentTarget) toggle(key);
      } }),
      filtered: !!filters[key], filterDropdown: () => panel([field]),
      filterIcon: () => field.options || field.date ? <FilterOutlined aria-label={`${t('listTools.filters')} · ${field.label}`} />
        : <SearchOutlined aria-label={`${t('listTools.filters')} · ${field.label}`} /> };
  };
  const search = (value: string) => { setQuery(value); onChange?.(); };
  const button = <Popover trigger="click" placement="bottomLeft" content={panel(fields)}>
    <Button icon={<FilterOutlined />} type={active.length ? 'primary' : 'default'}>{t('listTools.filters')}{active.length ? ` (${active.length})` : ''}</Button>
  </Popover>;
  const toolbar = <Space wrap className="es-list-tools">
    <Input allowClear prefix={<SearchOutlined />} value={query} onChange={event => search(event.target.value)}
      aria-label={t('listTools.search')} placeholder={t('listTools.search')} />{button}
  </Space>;
  return { rows, query, search, button, toolbar, column, filtered: !!term || !!active.length };
}
