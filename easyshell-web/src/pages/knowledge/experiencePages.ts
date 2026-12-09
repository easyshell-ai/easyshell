import { useCallback, useEffect, useRef, useState } from 'react';
import type { PageResponse } from '../../types';
import { failureMessage } from './remote';

const PAGE_SIZE = 30;

export function useExperiencePages<T extends { id: number }>(
  fetchPage: (page: number, size: number) => Promise<PageResponse<T>>,
  fallback: string,
) {
  const [data, setData] = useState<T[]>([]);
  const [nextPage, setNextPage] = useState<number | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const generation = useRef(0);

  const load = useCallback((page: number) => {
    const request = ++generation.current;
    return fetchPage(page, PAGE_SIZE).then(result => {
      if (request !== generation.current) return;
      setError('');
      setData(current => {
        if (page === 0) return result.content;
        const seen = new Set(current.map(item => item.id));
        return [...current, ...result.content.filter(item => !seen.has(item.id))];
      });
      setNextPage(page + 1 < result.totalPages ? page + 1 : null);
    }, failure => {
      if (request === generation.current) setError(failureMessage(failure, fallback));
    }).finally(() => {
      if (request === generation.current) setLoading(false);
    });
  }, [fetchPage, fallback]);

  useEffect(() => {
    void load(0);
    return () => { generation.current += 1; };
  }, [load]);

  const requestPage = useCallback((page: number) => {
    setLoading(true);
    setError('');
    return load(page);
  }, [load]);
  const reload = useCallback(() => requestPage(0), [requestPage]);
  return { data, loading, error, hasMore: nextPage !== null, reload,
    loadMore: () => nextPage === null ? undefined : requestPage(nextPage) };
}
