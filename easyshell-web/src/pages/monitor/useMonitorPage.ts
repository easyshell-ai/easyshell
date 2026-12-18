import { useCallback, useEffect, useRef, useState } from 'react';
import { getMonitorPage, type MonitorPageData, type MonitorQuery } from '../../api/monitor';

interface Snapshot {
  query: MonitorQuery;
  data?: MonitorPageData;
  error?: string;
}

export function useMonitorPage(query: MonitorQuery) {
  const [snapshot, setSnapshot] = useState<Snapshot>();
  const [refreshing, setRefreshing] = useState(false);
  const refresh = useRef<(afterWrite: boolean) => void>(() => {});
  const reload = useCallback(() => refresh.current(false), []);
  const invalidate = useCallback(() => refresh.current(true), []);

  useEffect(() => {
    const controller = new AbortController();
    let pending = false;
    let dirty = false;
    const load = async (afterWrite = false) => {
      dirty ||= afterWrite;
      if (pending || document.hidden || controller.signal.aborted) return;
      dirty = false;
      pending = true;
      setRefreshing(true);
      try {
        const response = await getMonitorPage(query, controller.signal);
        if (controller.signal.aborted) return;
        if (response.code === 401 || response.code === 403) {
          setSnapshot({ query, error: 'errors.ACCESS_DENIED' });
        } else if (response.code === 404 || response.code === 410) {
          setSnapshot({ query, error: 'aiOps.referenceUnavailable' });
        } else if (response.code === 200 && response.data) {
          setSnapshot({ query, data: response.data });
        } else throw new Error();
      } catch {
        if (!controller.signal.aborted) setSnapshot(previous => ({
          query, data: previous?.query === query ? previous.data : undefined, error: 'monitor.loadFailed',
        }));
      } finally {
        pending = false;
        if (!controller.signal.aborted) {
          setRefreshing(false);
          if (dirty) void load();
        }
      }
    };
    refresh.current = load;
    const tick = () => void load();
    tick();
    const timer = window.setInterval(tick, 15000);
    document.addEventListener('visibilitychange', tick);
    return () => {
      controller.abort();
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [query]);

  const current = snapshot?.query === query ? snapshot : undefined;
  return { data: current?.data, error: current?.error, loading: !current, refreshing, reload, invalidate };
}
