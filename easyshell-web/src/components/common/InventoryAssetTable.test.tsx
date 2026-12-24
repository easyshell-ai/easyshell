import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { TableProps } from 'antd';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useState, type ThHTMLAttributes } from 'react';
import { InventoryAssetTable, InventoryCardFooter, inventoryPagination, useInventoryCardAppend, useInventoryTablePreferences } from './InventoryAssetTable';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (_key: string, options: { defaultValue: string } & Record<string, string>) =>
      options.defaultValue.replace(/\{\{(\w+)\}\}/g, (_, name: string) => options[name]),
  }),
}));

beforeEach(() => {
  localStorage.clear();
  vi.stubGlobal('ResizeObserver', class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
  vi.stubGlobal('matchMedia', (media: string) => ({
    media,
    matches: media.includes('min-width'),
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

interface Row { id: number; name: string; status: string; ip: string; zone: string }

const rows: Row[] = Array.from({ length: 48 }, (_, index) => ({
  id: index + 1, name: `Host ${index + 1}`, status: 'Online', ip: `192.0.2.${index + 1}`, zone: 'West',
}));

const columns: NonNullable<TableProps<Row>['columns']> = [
  { title: 'Name', key: 'name', dataIndex: 'name' },
  { title: 'IP', key: 'ip', dataIndex: 'ip', width: 160, sorter: true, filters: [{ text: 'Sample', value: 'sample' }] },
  { title: <span>Connection</span>, key: 'status', dataIndex: 'status', width: 144 },
  { title: 'Zone', key: 'zone', dataIndex: 'zone', width: 100, responsive: ['lg'] },
  { title: 'Actions', key: 'actions', width: 95, fixed: 'right', render: (_, row) => <button>Open {row.name}</button> },
];

function TableFixture({ compact = false, preferenceKey = 'test-table', total = 1, onChange }: {
  compact?: boolean;
  preferenceKey?: string;
  total?: number;
  onChange?: TableProps<Row>['onChange'];
}) {
  const settings = useInventoryTablePreferences<Row>({
    columns, compact, preferenceKey, legacyHiddenKey: 'legacy', lockedColumns: ['name'],
    columnLabels: { status: 'Connection state' },
  });
  const [page, setPage] = useState({ current: 1, pageSize: 20 });
  return <>
    <div data-testid="toolbar">{settings.settingsTrigger}</div>
    <InventoryAssetTable<Row> {...settings.tableProps} dataSource={rows.slice(0, total)} rowKey="id"
      onChange={onChange} scroll={compact ? undefined : { x: 650 }}
      pagination={inventoryPagination({ ...page, total, compact, onChange: (current, pageSize) => setPage({ current, pageSize }) })} />
  </>;
}

function headerOrder() {
  return within(screen.getByRole('table')).getAllByRole('columnheader').map(header => header.textContent);
}

function settingsPanel() {
  fireEvent.click(within(screen.getByTestId('toolbar')).getByRole('button', { name: 'Table settings' }));
  return within(screen.getByRole('dialog', { name: 'Table settings' }));
}

describe('inventory asset tables', () => {
  it('migrates legacy visibility and persists visibility, order, density and widths without unlocking core columns', () => {
    localStorage.setItem('legacy', JSON.stringify(['status', 'name', 'actions']));
    const first = render(<TableFixture />);
    expect(headerOrder()).toEqual(['Name', 'IP', 'Zone', 'Actions']);
    expect(screen.getByRole('button', { name: 'Open Host 1' })).toBeTruthy();

    const settings = settingsPanel();
    expect(settings.queryByRole('checkbox', { name: 'Name' })).toBeNull();
    expect(settings.queryByRole('checkbox', { name: 'Actions' })).toBeNull();
    fireEvent.click(settings.getByRole('checkbox', { name: 'Connection state' }));
    fireEvent.click(settings.getByRole('button', { name: 'Move Connection state up' }));
    expect(document.activeElement).toBe(settings.getByRole('button', { name: 'Move Connection state up' }));
    fireEvent.click(settings.getByRole('radio', { name: 'Compact' }));
    expect(headerOrder()).toEqual(['Name', 'Connection', 'IP', 'Zone', 'Actions']);
    expect(screen.getByRole('columnheader', { name: 'Actions' }).className).toContain('ant-table-cell-fix-end');

    fireEvent.keyDown(screen.getByRole('separator', { name: 'Resize Connection state' }), { key: 'ArrowRight' });
    expect(screen.getByRole('separator', { name: 'Resize Connection state' }).getAttribute('aria-valuenow')).toBe('160');
    first.unmount();

    const reopened = render(<TableFixture />);
    expect(headerOrder()).toEqual(['Name', 'Connection', 'IP', 'Zone', 'Actions']);
    expect(screen.getByRole('table').closest('.ant-table-small')).toBeTruthy();
    expect(screen.getByRole('separator', { name: 'Resize Connection state' }).getAttribute('aria-valuenow')).toBe('160');
    reopened.rerender(<TableFixture compact />);
    expect(headerOrder()).toEqual(['Name', 'IP', 'Zone', 'Actions']);
    expect(screen.queryByRole('separator', { name: 'Resize IP' })).toBeNull();
    reopened.rerender(<TableFixture preferenceKey="other-table" />);
    expect(headerOrder()).toEqual(['Name', 'IP', 'Zone', 'Actions']);
    reopened.rerender(<TableFixture />);

    fireEvent.click(settingsPanel().getByRole('button', { name: 'Restore defaults' }));
    expect(headerOrder()).toEqual(['Name', 'IP', 'Connection', 'Zone', 'Actions']);
    expect(screen.getByRole('table').closest('.ant-table-small')).toBeNull();
    expect(screen.getByRole('separator', { name: 'Resize Connection state' }).getAttribute('aria-valuenow')).toBe('144');
    reopened.unmount();
    render(<TableFixture />);
    expect(headerOrder()).toEqual(['Name', 'IP', 'Connection', 'Zone', 'Actions']);
  });

  it('supports dragging order while keyboard and pointer resizing never invoke the sortable filter header', () => {
    const onChange = vi.fn();
    render(<TableFixture onChange={onChange} />);
    const settings = settingsPanel();
    const from = settings.getByRole('checkbox', { name: 'IP' }).closest('li')!;
    const to = settings.getByRole('checkbox', { name: 'Zone' }).closest('li')!;
    const dataTransfer = { setData: vi.fn(), dropEffect: '', effectAllowed: '' };
    fireEvent.dragStart(from.querySelector('[draggable]')!, { dataTransfer });
    expect(fireEvent.dragOver(to, { dataTransfer })).toBe(false);
    fireEvent.drop(to, { dataTransfer });
    expect(headerOrder()).toEqual(['Name', 'Connection', 'Zone', 'IP', 'Actions']);

    const splitter = screen.getByRole('separator', { name: 'Resize IP' });
    fireEvent.pointerDown(splitter, { pointerId: 1, clientX: 160, button: 0 });
    fireEvent.pointerMove(splitter, { pointerId: 1, clientX: 0 });
    expect(splitter.getAttribute('aria-valuenow')).toBe('80');
    fireEvent.pointerCancel(splitter, { pointerId: 1 });
    expect(splitter.getAttribute('aria-valuenow')).toBe('160');
    // A second drag with the same mouse reuses its active pointer ID.
    fireEvent.pointerDown(splitter, { pointerId: 1, clientX: 160, button: 0 });
    fireEvent.pointerMove(splitter, { pointerId: 1, clientX: 200 });
    fireEvent.pointerUp(splitter, { pointerId: 1, clientX: 200 });
    fireEvent.click(splitter);
    fireEvent.keyDown(splitter, { key: 'Enter', keyCode: 13 });
    expect(splitter.getAttribute('aria-valuenow')).toBe('200');
    expect(onChange).not.toHaveBeenCalled();
    expect(screen.queryByText('Sample')).toBeNull();

    fireEvent.click(screen.getByRole('columnheader', { name: /IP/ }));
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange.mock.calls[0][3].action).toBe('sort');
  });

  it('shows bottom totals and supports numbered desktop and compact page jumping', () => {
    const { rerender } = render(<TableFixture total={48} />);
    expect(screen.getByText('1–20 / 48')).toBeTruthy();
    fireEvent.click(within(screen.getByTitle('3')).getByRole('button'));
    expect(screen.getByText('41–48 / 48')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Open Host 41' })).toBeTruthy();

    rerender(<TableFixture total={48} compact />);
    const jump = screen.getByRole('textbox');
    fireEvent.change(jump, { target: { value: '2' } });
    fireEvent.keyUp(jump, { key: 'Enter', keyCode: 13 });
    expect(screen.getByText('21–40 / 48')).toBeTruthy();

    rerender(<TableFixture total={16} compact />);
    expect(screen.getByText('16 total')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Open Host 1' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Next Page' })).toBeNull();
    rerender(<TableFixture total={0} compact />);
    expect(screen.getByText('0 total')).toBeTruthy();
  });

  it('forwards custom header components, header attributes and row selection on the standalone wrapper', () => {
    const onSelect = vi.fn();
    render(<InventoryAssetTable<Row> preferenceKey="standalone" dataSource={rows.slice(0, 1)} rowKey="id" pagination={false}
      columns={[{ title: 'Name', dataIndex: 'name', key: 'name', onHeaderCell: () => ({ title: 'Custom title' }) }]}
      components={{ header: { cell: (props: ThHTMLAttributes<HTMLTableCellElement>) => <th {...props} data-testid="custom-cell" /> } }}
      rowSelection={{ onChange: onSelect }} />);
    expect(screen.getByTitle('Custom title').getAttribute('data-testid')).toBe('custom-cell');
    expect(screen.getByRole('separator', { name: 'Resize Name' }).closest('th')).toBe(screen.getByTitle('Custom title'));
    fireEvent.click(within(screen.getByRole('row', { name: /Host 1/ })).getByRole('checkbox'));
    expect(onSelect.mock.calls[0][0]).toEqual([1]);
  });
});

function CardFixture({ total = 48, filter = false }: { total?: number; filter?: boolean }) {
  const records = rows.slice(0, total);
  const { visibleCount, loadMore } = useInventoryCardAppend({ total, resetKey: Number(filter) });
  const shown = records.slice(0, visibleCount);
  const [selected, setSelected] = useState<number[]>([]);
  return <>
    <button onClick={() => setSelected(shown.map(row => row.id))}>Select shown</button>
    <span>{selected.length} selected</span>
    {shown.map(row => <article key={row.id}>{row.name}</article>)}
    <InventoryCardFooter shown={visibleCount} total={total} onLoadMore={loadMore} />
  </>;
}

describe('card append', () => {
  it('keeps the existing card nodes and selection when adding batches, then resets on an intentional filter change', async () => {
    const { rerender } = render(<CardFixture />);
    const first = screen.getByText('Host 1');
    expect(screen.getByRole('status').textContent).toBe('Showing 20 / 48');
    fireEvent.click(screen.getByRole('button', { name: 'Select shown' }));
    await act(async () => fireEvent.click(screen.getByRole('button', { name: 'Load more' })));
    expect(screen.getByRole('status').textContent).toBe('Showing 40 / 48');
    expect(screen.getByText('Host 1')).toBe(first);
    expect(screen.getByText('20 selected')).toBeTruthy();
    rerender(<CardFixture total={44} />);
    expect(screen.getByRole('status').textContent).toBe('Showing 40 / 44');
    await act(async () => fireEvent.click(screen.getByRole('button', { name: 'Load more' })));
    expect(screen.getByRole('status').textContent).toBe('Showing all 44');
    expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
    expect(screen.getAllByRole('article')).toHaveLength(44);
    rerender(<CardFixture total={44} filter />);
    expect(screen.getAllByRole('article')).toHaveLength(20);
    expect(screen.getByText('20 selected')).toBeTruthy();
  });

  it('keeps a single pending request and allows retry in place', async () => {
    let rejectLoad: (reason: Error) => void = () => {};
    const firstLoad = new Promise<void>((_, reject) => { rejectLoad = reject; });
    const load = vi.fn().mockReturnValueOnce(firstLoad).mockResolvedValueOnce(undefined);
    render(<InventoryCardFooter shown={20} total={48} onLoadMore={load} />);
    const button = screen.getByRole('button', { name: 'Load more' });
    fireEvent.click(button);
    fireEvent.click(button);
    expect(load).toHaveBeenCalledTimes(1);
    expect(button.className).toContain('ant-btn-loading');
    await act(async () => rejectLoad(new Error('offline')));
    expect(screen.getByRole('alert').textContent).toBe('Could not load more items.');
    expect(screen.getByRole('button', { name: 'Retry' })).toBe(button);
    fireEvent.click(button);
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(load).toHaveBeenCalledTimes(2);
  });
});
