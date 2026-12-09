/* eslint-disable react-refresh/only-export-components -- The controls and hooks share one public table module. */
import {
  createContext, createElement, useContext, useEffect, useLayoutEffect, useRef, useState,
  type ReactNode, type Ref, type ThHTMLAttributes,
} from 'react';
import { Button, Checkbox, Grid, Popover, Radio, Table, type TableProps } from 'antd';
import { ArrowDownOutlined, ArrowUpOutlined, HolderOutlined, SettingOutlined } from '@ant-design/icons';
import type { TablePaginationConfig, TableRef } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { inventoryTableExperienceFor, type InventoryTableMessage } from '../../i18n/inventoryTableExperience';
import './InventoryAssetTable.css';

type Columns<T extends object> = NonNullable<TableProps<T>['columns']>;
type Density = NonNullable<TableProps<object>['size']>;

interface PreferenceOptions {
  preferenceKey: string;
  lockedColumns?: string[];
  legacyHiddenKey?: string;
  /** Translated labels for columns whose titles contain JSX. */
  columnLabels?: Record<string, string>;
  /** Separate compact preferences and keep the widths declared for the narrow layout. */
  compact?: boolean;
}

interface Preferences {
  hidden: string[];
  order: string[];
  widths: Record<string, number>;
  density?: Density;
}

interface ConnectedPreferences {
  value: Preferences;
  update: (apply: (previous: Preferences) => Preferences) => void;
}

interface InventoryAssetTableProps<T extends object> extends TableProps<T>, PreferenceOptions {
  preferences?: ConnectedPreferences;
  ref?: Ref<TableRef>;
}

const minimumWidth = 80;
const maximumWidth = 1200;
const defaultColumnWidth = 144;

export function inventoryActionColumn(compact: boolean) {
  return { width: compact ? 52 : 136, align: 'right' as const, className: 'inventory-action-cell' };
}

function useInventoryTableText() {
  const { t, i18n } = useTranslation();
  const fallback = inventoryTableExperienceFor(i18n?.resolvedLanguage ?? 'en-US');
  return (key: InventoryTableMessage, values?: Record<string, string | number>) =>
    t(`inventoryTableExperience.${key}`, { defaultValue: fallback[key], ...values });
}

function defaults(): Preferences {
  return { hidden: [], order: [], widths: {} };
}

function stringList(value: unknown): string[] {
  return Array.isArray(value) ? [...new Set(value.filter(item => typeof item === 'string'))] : [];
}

function readStorage(key?: string): unknown {
  if (!key) return undefined;
  try { return JSON.parse(localStorage.getItem(key) ?? 'null'); } catch { return undefined; }
}

function boundedWidth(width: number, min = minimumWidth) {
  return Math.max(min, Math.min(maximumWidth, Math.round(width)));
}

function readPreferences(key: string, legacyHiddenKey?: string): Preferences {
  const raw = readStorage(key);
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return { ...defaults(), hidden: stringList(readStorage(legacyHiddenKey)) };
  }
  const { hidden, order, widths, density } = raw as Partial<Preferences>;
  const entries = widths && typeof widths === 'object' && !Array.isArray(widths) ? Object.entries(widths) : [];
  return {
    hidden: stringList(hidden),
    order: stringList(order),
    widths: Object.fromEntries(entries.filter(([, width]) => Number.isFinite(width))
      .map(([column, width]) => [column, boundedWidth(width)])),
    density: density === 'large' || density === 'middle' || density === 'small' ? density : undefined,
  };
}

function usePreferenceState({ preferenceKey, legacyHiddenKey, compact }: PreferenceOptions): ConnectedPreferences {
  const key = `es-inventory-table:${preferenceKey}:${compact ? 'compact' : 'regular'}`;
  const [saved, setSaved] = useState(() => ({ key, value: readPreferences(key, legacyHiddenKey) }));
  if (saved.key !== key) setSaved({ key, value: readPreferences(key, legacyHiddenKey) });

  useEffect(() => {
    try { localStorage.setItem(saved.key, JSON.stringify(saved.value)); } catch { /* Storage is optional. */ }
  }, [saved]);

  return {
    value: saved.value,
    update: apply => setSaved(previous => ({ key, value: apply(previous.value) })),
  };
}

function columnKey<T extends object>(column: Columns<T>[number]) {
  if ('children' in column) return undefined;
  return column.key != null ? String(column.key) : column.dataIndex == null ? undefined : String(column.dataIndex);
}

type Screens = ReturnType<typeof Grid.useBreakpoint>;

function isAtBreakpoint<T extends object>(column: Columns<T>[number], screens: Screens) {
  return !column.responsive || column.responsive.some(breakpoint => screens[breakpoint]);
}

interface ColumnSetting {
  key: string;
  label: string;
  segment: string[];
  active: string[];
}

function arrangeColumns<T extends object>(
  columns: Columns<T>, lockedColumns: string[], order: string[], screens: Screens, labels?: Record<string, string>,
) {
  const arranged: Columns<T> = [];
  const settings: ColumnSetting[] = [];
  const ranks = new Map(order.map((key, index) => [key, index]));
  let segment: { column: Columns<T>[number]; key: string }[] = [];

  // Identity, fixed columns and Ant's special columns stay in their original positions.
  // Only fields between the same anchors can be exchanged.
  function appendSegment() {
    segment.sort((a, b) => (ranks.get(a.key) ?? order.length) - (ranks.get(b.key) ?? order.length));
    const keys = segment.map(({ key }) => key);
    const active = segment.filter(({ column }) => isAtBreakpoint(column, screens)).map(({ key }) => key);
    for (const { column, key } of segment) {
      arranged.push(column);
      if (active.includes(key)) {
        const label = labels?.[key] ?? (typeof column.title === 'string' ? column.title : key);
        settings.push({ key, label, segment: keys, active });
      }
    }
    segment = [];
  }

  for (const column of columns) {
    const key = columnKey(column);
    if (key && !column.fixed && !column.hidden && !lockedColumns.includes(key)) {
      segment.push({ column, key });
    } else {
      appendSegment();
      arranged.push(column);
    }
  }
  appendSegment();
  return { arranged, settings };
}

function moveColumn(
  order: string[], { key, segment, active }: ColumnSetting, target: string,
) {
  const from = active.indexOf(key);
  const to = active.indexOf(target);
  if (from === to || to < 0) return order;
  const nextActive = [...active];
  nextActive.splice(from, 1);
  nextActive.splice(to, 0, key);
  // Responsive fields that are not shown today keep their slots.
  const nextSegment = segment.map(item => active.includes(item) ? nextActive.shift()! : item);
  return [...order.filter(item => !segment.includes(item)), ...nextSegment];
}

function TableSettings({ fields, controller, size }: {
  fields: ColumnSetting[];
  controller: ConnectedPreferences;
  size?: Density;
}) {
  const text = useInventoryTableText();
  const [open, setOpen] = useState(false);
  const opener = useRef<HTMLButtonElement | HTMLAnchorElement>(null);
  const panel = useRef<HTMLDivElement>(null);
  const dragging = useRef<ColumnSetting | null>(null);
  const movingButton = useRef<HTMLElement | null>(null);
  const { value, update } = controller;

  useEffect(() => {
    if (open) panel.current?.focus();
  }, [open]);
  useLayoutEffect(() => {
    movingButton.current?.focus({ preventScroll: true });
    movingButton.current = null;
  }, [value.order]);

  const label = text('settings');
  const densities = [
    { value: 'large', label: text('comfortable') },
    { value: 'middle', label: text('standard') },
    { value: 'small', label: text('dense') },
  ];
  const move = (field: ColumnSetting, target?: string) => {
    if (target) update(previous => ({ ...previous, order: moveColumn(previous.order, field, target) }));
  };

  return <Popover trigger="click" placement="bottomRight" open={open} onOpenChange={setOpen} title={label}
    content={open && <div ref={panel} className="inventory-table-settings" role="dialog" aria-label={label} tabIndex={-1}
      onKeyDown={event => {
        if (event.key !== 'Escape') return;
        event.stopPropagation();
        setOpen(false);
        opener.current?.focus();
      }}>
      <Radio.Group aria-label={text('density')} optionType="button" size="small" options={densities}
        value={value.density ?? size ?? 'large'}
        onChange={event => update(previous => ({ ...previous, density: event.target.value }))} />
      {fields.length > 0 && <div>
        <strong>{text('columns')}</strong>
        {fields.some(field => field.active.length > 1) && <p>{text('columnOrderHint')}</p>}
        <ul className="inventory-table-settings-fields">
          {fields.map(field => {
            const { key, label, active } = field;
            const index = active.indexOf(key);
            const neighbors = [
              { key: active[index - 1], label: text('moveUp', { column: label }), icon: <ArrowUpOutlined /> },
              { key: active[index + 1], label: text('moveDown', { column: label }), icon: <ArrowDownOutlined /> },
            ];
            return <li key={key}
              onDragOver={event => {
                if (dragging.current && dragging.current.key !== key && active.includes(dragging.current.key)) {
                  event.preventDefault();
                  event.dataTransfer.dropEffect = 'move';
                }
              }}
              onDrop={event => {
                const source = dragging.current;
                dragging.current = null;
                if (!source || !active.includes(source.key)) return;
                event.preventDefault();
                move(source, key);
              }}>
              {active.length > 1 && <span className="inventory-table-drag-grip" draggable aria-hidden
                onDragStart={event => {
                  dragging.current = field;
                  event.dataTransfer.effectAllowed = 'move';
                  event.dataTransfer.setData('text/plain', key);
                }}
                onDragEnd={() => { dragging.current = null; }}><HolderOutlined /></span>}
              <Checkbox checked={!value.hidden.includes(key)}
                onChange={event => {
                  const visible = event.target.checked;
                  update(previous => ({
                    ...previous,
                    hidden: visible ? previous.hidden.filter(item => item !== key) : [...previous.hidden, key],
                  }));
                }}>{label}</Checkbox>
              {active.length > 1 && <div className="inventory-table-move-buttons">
                {neighbors.map(neighbor => <Button key={neighbor.label} size="small" type="text" icon={neighbor.icon}
                  aria-label={neighbor.label} title={neighbor.label} aria-disabled={!neighbor.key}
                  onClick={event => {
                    if (!neighbor.key) return;
                    movingButton.current = event.currentTarget;
                    move(field, neighbor.key);
                  }} />)}
              </div>}
            </li>;
          })}
        </ul>
      </div>}
      <Button size="small" onClick={() => update(defaults)}>{text('reset')}</Button>
    </div>}>
    <Button ref={opener} icon={<SettingOutlined aria-hidden />} aria-haspopup="dialog" aria-expanded={open}>{label}</Button>
  </Popover>;
}

/** Render settingsTrigger in the page toolbar and pass tableProps to its InventoryAssetTable. */
export function useInventoryTablePreferences<T extends object>({ columns, size, ...options }: PreferenceOptions & {
  columns: Columns<T>;
  size?: Density;
}) {
  const preferences = usePreferenceState(options);
  const screens = Grid.useBreakpoint();
  const { settings } = arrangeColumns(columns, options.lockedColumns ?? [], preferences.value.order, screens, options.columnLabels);
  return {
    tableProps: { ...options, columns, size, preferences },
    settingsTrigger: <TableSettings fields={settings} controller={preferences} size={size} />,
  };
}

interface ResizeColumn {
  key: string;
  label: string;
  min: number;
  width: number;
}

interface ResizeContextValue {
  cell: NonNullable<NonNullable<TableProps<object>['components']>['header']>['cell'];
  columns: Map<string, ResizeColumn>;
  preview: (column: ResizeColumn, width: number) => void;
  cancel: () => void;
  commit: (column: ResizeColumn, width: number) => void;
}

const ResizeContext = createContext<ResizeContextValue | null>(null);

function ResizeHandle({ column, resize }: { column: ResizeColumn; resize: ResizeContextValue }) {
  const text = useInventoryTableText();
  const label = text('resize', { column: column.label });
  const drag = useRef<{ id: number; width: number; x: number; direction: number } | null>(null);
  const measure = (handle: HTMLElement) => {
    const cell = handle.closest('th');
    return {
      width: cell?.getBoundingClientRect().width || column.width,
      direction: cell && getComputedStyle(cell).direction === 'rtl' ? -1 : 1,
    };
  };

  return <span className="inventory-table-resize" role="separator" tabIndex={0}
    aria-orientation="vertical" aria-label={label} aria-valuemin={column.min} aria-valuemax={maximumWidth}
    aria-valuenow={boundedWidth(column.width, column.min)} title={label}
    onPointerDown={event => {
      if (event.button !== 0 || drag.current) return;
      event.preventDefault();
      event.stopPropagation();
      event.currentTarget.focus({ preventScroll: true });
      drag.current = { ...measure(event.currentTarget), id: event.pointerId, x: event.clientX };
      event.currentTarget.setPointerCapture?.(event.pointerId);
    }}
    onPointerMove={event => {
      const start = drag.current;
      if (!start || start.id !== event.pointerId) return;
      event.stopPropagation();
      resize.preview(column, start.width + (event.clientX - start.x) * start.direction);
    }}
    onPointerUp={event => {
      const start = drag.current;
      if (!start || start.id !== event.pointerId) return;
      event.stopPropagation();
      drag.current = null;
      if (start.x === event.clientX) resize.cancel();
      else resize.commit(column, start.width + (event.clientX - start.x) * start.direction);
    }}
    onPointerCancel={event => {
      if (drag.current?.id !== event.pointerId) return;
      drag.current = null;
      resize.cancel();
    }}
    onLostPointerCapture={event => {
      if (drag.current?.id !== event.pointerId) return;
      drag.current = null;
      resize.cancel();
    }}
    onClick={event => event.stopPropagation()}
    onDoubleClick={event => event.stopPropagation()}
    onKeyDown={event => {
      // Even Enter/Space must not reach Ant's keyboard sorter.
      event.stopPropagation();
      const { width, direction } = measure(event.currentTarget);
      const step = event.shiftKey ? 48 : 16;
      switch (event.key) {
        case 'ArrowLeft':
          resize.commit(column, width - step * direction);
          break;
        case 'ArrowRight':
          resize.commit(column, width + step * direction);
          break;
        case 'Home':
          resize.commit(column, column.min);
          break;
        case 'End':
          resize.commit(column, maximumWidth);
          break;
        default:
          return;
      }
      event.preventDefault();
    }} />;
}

function InventoryHeaderCell({ children, 'data-inventory-resize-key': key, ...props }: ThHTMLAttributes<HTMLTableCellElement> & {
  'data-inventory-resize-key'?: string;
}) {
  const resize = useContext(ResizeContext);
  const column = key ? resize?.columns.get(key) : undefined;
  const cell = resize?.cell ?? 'th';
  if (!column || !resize) return createElement(cell, props, children);
  return createElement(cell, props, children, <ResizeHandle column={column} resize={resize} />);
}

function pixelWidth(width: Columns<object>[number]['width'] | undefined, fallback: number) {
  if (typeof width === 'number' && Number.isFinite(width)) return width;
  if (typeof width === 'string' && /^\d+(\.\d+)?px$/.test(width)) return parseFloat(width);
  return fallback;
}

function InventoryTableView<T extends object>({ columns, components, compact, lockedColumns = [], columnLabels, preferences,
  scroll, size, rowSelection, pagination, tableLayout, ...props
}: Omit<InventoryAssetTableProps<T>, 'preferenceKey' | 'legacyHiddenKey'> & { preferences: ConnectedPreferences }) {
  const [preview, setPreview] = useState<{ key: string; width: number } | null>(null);
  const screens = Grid.useBreakpoint();
  const { value, update } = preferences;
  const { arranged, settings } = arrangeColumns(columns ?? [], lockedColumns, value.order, screens, columnLabels);
  const adjustable = new Map(settings.map(field => [field.key, field]));
  const resizeColumns = new Map<string, ResizeColumn>();
  let hasCustomWidth = false;
  let tableWidth = rowSelection ? pixelWidth(rowSelection.columnWidth, 44) : 0;

  const displayed = arranged.map(column => {
    const key = columnKey(column);
    const field = key && adjustable.get(key);
    const visible = !column.hidden && isAtBreakpoint(column, screens);
    if (field && value.hidden.includes(field.key)) return { ...column, hidden: true };
    if (visible) tableWidth += pixelWidth(column.width, defaultColumnWidth);
    if (!field || compact || !visible) return column;
    const min = boundedWidth('minWidth' in column ? column.minWidth ?? minimumWidth : minimumWidth);
    const baseWidth = pixelWidth(column.width, defaultColumnWidth);
    const preference = preview?.key === field.key ? preview.width : value.widths[field.key];
    const width = typeof preference === 'number' ? boundedWidth(preference, min) : undefined;
    if (width !== undefined) {
      hasCustomWidth = true;
      tableWidth += width - baseWidth;
    }
    resizeColumns.set(field.key, { key: field.key, width: width ?? baseWidth, min, label: field.label });
    return {
      ...column,
      width: width ?? column.width,
      onHeaderCell: current => ({ ...column.onHeaderCell?.(current), 'data-inventory-resize-key': field.key }),
    };
  }) satisfies Columns<T>;

  const resize: ResizeContextValue = {
    cell: components?.header?.cell,
    columns: resizeColumns,
    preview: (column, width) => setPreview({ key: column.key, width: boundedWidth(width, column.min) }),
    cancel: () => setPreview(null),
    commit: (column, width) => {
      setPreview(null);
      update(previous => ({ ...previous, widths: { ...previous.widths, [column.key]: boundedWidth(width, column.min) } }));
    },
  };
  // Supply enough scrollable space for the requested widths without shrinking the page's existing scroll budget.
  const effectiveScroll = hasCustomWidth && (scroll?.x == null || scroll.x === 'max-content' || typeof scroll.x === 'number')
    ? { ...scroll, x: Math.max(typeof scroll?.x === 'number' ? scroll.x : 0, tableWidth) }
    : scroll;
  const zeroTotal = pagination && pagination.className?.includes('inventory-pagination') && pagination.total === 0;

  return <ResizeContext.Provider value={resize}>
    <Table<T> {...props} columns={columns ? displayed : undefined} rowSelection={rowSelection}
      components={resizeColumns.size ? { ...components, header: { ...components?.header, cell: InventoryHeaderCell } } : components}
      size={value.density ?? size} scroll={effectiveScroll} tableLayout={tableLayout ?? (hasCustomWidth ? 'fixed' : undefined)}
      pagination={pagination} />
    {zeroTotal && <div className="inventory-pagination-empty"><InventoryPaginationTotal total={0} /></div>}
  </ResizeContext.Provider>;
}

function SelfManagedTable<T extends object>({ preferenceKey, legacyHiddenKey, compact, ...props }: InventoryAssetTableProps<T>) {
  const preferences = usePreferenceState({ preferenceKey, legacyHiddenKey, compact });
  return <InventoryTableView<T> {...props} compact={compact} preferences={preferences} />;
}

export function InventoryAssetTable<T extends object>(props: InventoryAssetTableProps<T>) {
  const { preferenceKey, legacyHiddenKey, preferences, ...table } = props;
  return preferences
    ? <InventoryTableView<T> {...table} preferences={preferences} />
    : <SelfManagedTable<T> {...table} preferenceKey={preferenceKey} legacyHiddenKey={legacyHiddenKey} />;
}

function InventoryPaginationTotal({ total, range }: { total: number; range?: [number, number] }) {
  const text = useInventoryTableText();
  return range
    ? text('paginationRange', { start: range[0], end: range[1], total })
    : text('paginationTotal', { total });
}

/** Bottom pagination for an already filtered local result set. */
export function inventoryPagination({
  current, pageSize, total, onChange, compact, pageSizeOptions = [10, 20, 50, 100],
}: Pick<TablePaginationConfig, 'current' | 'total' | 'onChange' | 'pageSizeOptions'> & {
  current: number;
  pageSize: number;
  total: number;
  compact?: boolean;
}): TablePaginationConfig {
  const multiple = total > pageSize;
  return {
    current, pageSize, total, onChange, pageSizeOptions,
    placement: ['bottomEnd'],
    className: 'inventory-pagination',
    itemRender: multiple ? undefined : () => null,
    size: compact ? 'small' : undefined,
    simple: !!compact && multiple,
    showSizeChanger: multiple || pageSizeOptions.some(option => Number(option) < total),
    showQuickJumper: !compact && multiple,
    showTotal: (count, range) => <InventoryPaginationTotal total={count} range={multiple ? range : undefined} />,
  };
}

/** Slice filtered, sorted rows at visibleCount; selection is owned entirely by the caller. */
export function useInventoryCardAppend({ total, pageSize = 20, resetKey }: {
  total: number;
  pageSize?: number;
  resetKey?: string | number;
}) {
  const [append, setAppend] = useState({ limit: pageSize, pageSize, resetKey });
  if (append.resetKey !== resetKey || append.pageSize !== pageSize) setAppend({ limit: pageSize, pageSize, resetKey });
  return {
    visibleCount: Math.min(total, append.limit),
    loadMore: () => setAppend(previous => ({
      ...previous,
      limit: Math.max(previous.limit, Math.min(total, previous.limit + pageSize)),
    })),
    reset: () => setAppend({ limit: pageSize, pageSize, resetKey }),
  };
}

export function InventoryCardFooter({ shown, total, onLoadMore }: {
  shown: number;
  total: number;
  onLoadMore: () => void | Promise<void>;
}) {
  const text = useInventoryTableText();
  const [status, setStatus] = useState<'idle' | 'pending' | 'failed'>('idle');
  const pending = useRef(false);
  const announcement = useRef<HTMLSpanElement>(null);
  const restoreFocus = useRef(false);
  const done = shown >= total;
  useLayoutEffect(() => {
    if (done && restoreFocus.current && document.activeElement === document.body) {
      announcement.current?.focus({ preventScroll: true });
    }
  }, [done]);

  if (!total) return null;
  let action: ReactNode;
  if (!done) {
    const label = text(status === 'failed' ? 'retryLoadMore' : 'loadMore');
    action = <Button loading={status === 'pending'} aria-busy={status === 'pending'} aria-label={label} onClick={async event => {
      if (pending.current) return;
      restoreFocus.current = document.activeElement === event.currentTarget;
      pending.current = true;
      setStatus('pending');
      try {
        await onLoadMore();
        setStatus('idle');
      } catch {
        setStatus('failed');
      } finally {
        pending.current = false;
      }
    }}>{label}</Button>;
  }

  return <div className="inventory-card-footer">
    <span ref={announcement} role="status" tabIndex={-1}>
      {text(done ? 'cardsAllShown' : 'cardsShown', { shown, total })}
    </span>
    {!done && status === 'failed' && <span className="inventory-card-footer-error" role="alert">{text('loadMoreError')}</span>}
    {action}
  </div>;
}
