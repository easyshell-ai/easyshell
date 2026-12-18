import { useCallback, useLayoutEffect, useMemo, useRef } from 'react';
import { getSessionEpoch } from '../../api/request';

/** A committed view owns actions separately from its refresh sequence. */
export function useWorkflowOwner(scope?: unknown) {
  const view = useMemo(() => ({ scope, epoch: getSessionEpoch() }), [scope]);
  const active = useRef<typeof view | null>(null);
  useLayoutEffect(() => {
    active.current = view;
    return () => { active.current = null; };
  }, [view]);
  return useCallback(() => active.current === view && view.epoch === getSessionEpoch(), [view]);
}
