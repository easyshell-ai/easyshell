import { act, renderHook } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { useListTools, usePagedList } from './useListTools';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key, i18n: { resolvedLanguage: 'en-US' } }) }));

it('keeps sorting stable, accepts the entire final day and resets combined filters', () => {
  const rows = [
    { name: 'host10', time: '2026-03-08T23:59:59', status: 'ok' },
    { name: 'host2', time: '2026-03-08T00:00:00', status: 'ok' },
    { name: 'host1', time: '2026-03-09T00:00:00', status: 'ok' },
    { name: 'host3', time: '2026-03-08T03:00:00', status: 'not_ok' },
  ];
  const { result } = renderHook(() => useListTools(rows, [
    { key: 'name', label: 'Name', value: row => row.name },
    { key: 'time', label: 'Time', value: row => row.time, date: true },
    { key: 'status', label: 'Status', value: row => row.status, options: [{ value: 'ok', label: 'Healthy' }] },
  ]));
  act(() => {
    result.current.setFilter('time', ['2026-03-08', '2026-03-08']);
    result.current.setFilter('status', 'ok');
    result.current.search('HOST');
    result.current.column('name').onHeaderCell?.({}).onClick?.({} as never);
  });
  expect(result.current.rows.map(row => row.name)).toEqual(['host2', 'host10']);
  act(() => result.current.reset());
  expect(result.current.rows).toEqual(rows);
  expect(result.current.order).toBeUndefined();
});

it('sends local midnight boundaries rather than a fixed 24-hour duration', () => {
  const { result } = renderHook(() => usePagedList([{ key: 'createdAt', label: 'Date', date: true }]));
  act(() => result.current.setFilter('createdAt', ['2026-03-08', '2026-03-08']));
  expect(result.current.grid).toEqual({
    'grid.createdAt.from': new Date(2026, 2, 8).toISOString(),
    'grid.createdAt.to': new Date(2026, 2, 9).toISOString(),
  });
});
