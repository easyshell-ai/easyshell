import { useEffect, useEffectEvent, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ApiResponse, PageResponse } from '../../types';
import { useSessionOwner } from '../../hooks/useSessionOwner';
import { usePagedList, type ListField } from '../../components/common/useListTools';

export function useSettingsPage<T extends object>(read: (page: number, size: number, grid?: Record<string, string>) => Promise<ApiResponse<PageResponse<T>>>,
  size: number, errorKey: string, fields: ListField[]) {
  const current = useSessionOwner();
  const { t } = useTranslation();
  const showError = useEffectEvent(() => message.error(t(errorKey)));
  const [query, setQuery] = useState({ page: 0, size });
  const { grid, column, toolbar } = usePagedList<T>(fields, () => setQuery(prev => ({ ...prev, page: 0 })));
  const [result, setResult] = useState<{ query: typeof query; data: T[]; total: number }>();
  useEffect(() => {
    let active = true;
    const request = Object.keys(grid).length ? read(query.page, query.size, grid) : read(query.page, query.size);
    request.then(response => {
      if (!active || !current()) return;
      if (response.code !== 200 || !response.data) throw new Error('page');
      setResult({ query, data: response.data.content ?? [], total: response.data.totalElements ?? 0 });
    }).catch(() => {
      if (!active || !current()) return;
      setResult({ query, data: [], total: 0 });
      showError();
    });
    return () => { active = false; };
  }, [current, query, read, grid]);

  return {
    current, column, toolbar, page: query.page, pageSize: query.size, total: result?.total ?? 0,
    loading: query !== result?.query, data: query === result?.query ? result.data : [],
    changePage: (page: number, size: number) => setQuery({ page: page - 1, size }),
    refresh: (first = false) => setQuery(prev => ({ ...prev, page: first ? 0 : prev.page })),
  };
}
