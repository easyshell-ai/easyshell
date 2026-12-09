import { useCallback, useEffect, useRef, useState } from 'react';
import i18n from 'i18next';
import { sanitizeErrorMessage } from '../../api/request';
import { visibleError } from '../../i18n/visibleError';
import type { ApiResponse } from '../../types';

export function checked<T>(response: ApiResponse<T>, fallback: string): T {
  if (response.code !== 200) throw new Error(visibleError(i18n.t, sanitizeErrorMessage(response.message), fallback, response.errorCode));
  return response.data;
}

export function failureMessage(error: unknown, fallback: string): string {
  return error instanceof Error ? visibleError(i18n.t, sanitizeErrorMessage(error.message), fallback) : fallback;
}

export type Remote<T> = ReturnType<typeof useRemote<T>>;

export function useRemote<T>(load: () => Promise<T>, enabled: boolean, fallback: string) {
  const [data, setData] = useState<T>();
  const [loading, setLoading] = useState(enabled);
  const [error, setError] = useState('');
  const generation = useRef(0);

  const reload = useCallback(async () => {
    const request = ++generation.current;
    setLoading(true);
    setError('');
    try {
      const next = await load();
      if (request === generation.current) setData(next);
    } catch (failure) {
      if (request === generation.current) setError(failureMessage(failure, fallback));
    } finally {
      if (request === generation.current) setLoading(false);
    }
  }, [load, fallback]);

  useEffect(() => {
    if (enabled) void reload();
    return () => { generation.current += 1; };
  }, [enabled, reload]);

  return { data, loading, error, reload };
}
