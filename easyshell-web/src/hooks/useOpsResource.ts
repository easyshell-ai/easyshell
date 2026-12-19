import { useCallback, useEffect, useState } from 'react';
import type { ApiResponse } from '../types';

interface Resource<T> {
  load: () => Promise<ApiResponse<T>>;
  revision: number;
  data?: T;
  error: boolean;
}

export function useOpsResource<T>(load: () => Promise<ApiResponse<T>>, interval?: number, enabled = true) {
  const [resource, setResource] = useState<Resource<T>>();
  const [revision, setRevision] = useState(0);
  const reload = useCallback(() => setRevision(current => current + 1), []);

  useEffect(() => {
    if (!enabled) return;
    let active = true;
    let pending = false;
    const refresh = async () => {
      if (!active || pending) return;
      pending = true;
      try {
        const response = await load();
        if (response.code !== 200 || response.data == null) throw new Error();
        if (active) setResource({ load, revision, data: response.data, error: false });
      } catch {
        if (active) setResource(previous => ({ load, revision, data: previous?.load === load ? previous.data : undefined, error: true }));
      } finally {
        pending = false;
      }
    };
    void refresh();
    const timer = interval && window.setInterval(() => { if (!document.hidden) void refresh(); }, interval);
    return () => { active = false; window.clearInterval(timer); };
  }, [load, revision, interval, enabled]);

  const current = resource?.load === load ? resource : undefined;
  const settled = current?.revision === revision;
  return {
    data: current?.data,
    loading: !settled && current?.data === undefined,
    refreshing: !settled,
    error: settled && current.error,
    stale: current?.error === true,
    reload,
  };
}
