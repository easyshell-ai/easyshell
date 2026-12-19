import { useLayoutEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { getResourceChatSessionDetail } from '../../../api/resourceAgent';
import { readFailure, type ReadFailure } from '../../../api/readFailure';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { ApiResponse } from '../../../types';
import type { ResourceChatSessionDetailVO } from '../../../types/resourceAgent';

export interface ResourceSessionAdmission {
  sessionId: string | null;
  status: 'loading' | 'legacy' | 'bound' | 'blocked';
  conversationAvailable: boolean;
  detail: ResourceChatSessionDetailVO | null;
  /** Presentation only, never a grant for dispatch or approval. */
  preview?: Pick<ResourceSessionAdmission, 'status' | 'detail' | 'conversationAvailable'>;
  reason?: ReadFailure;
  retry?: () => void;
}

const RETRY_DELAYS = [500, 1000, 2000];

function blocked(sessionId: string, reason: ReadFailure): ResourceSessionAdmission {
  return { sessionId, status: 'blocked', conversationAvailable: false, detail: null, reason };
}

function validId(id: unknown): id is string {
  return typeof id === 'string' && id.length > 0 && id.trim() === id;
}

function admissionFor(sessionId: string, response: ApiResponse<ResourceChatSessionDetailVO>): ResourceSessionAdmission {
  if (response?.code !== 200 || response.errorCode) return blocked(sessionId, readFailure(response));
  const detail = response.data;
  if (detail?.session?.id !== sessionId) return blocked(sessionId, 'invalid');
  const binding = detail.session.resourceAgentId;
  const resource = detail.resourceAgent;
  // The server omits null fields. Empty, malformed or one-sided bindings are not legacy.
  if (binding == null && resource == null) {
    return { sessionId, status: 'legacy', conversationAvailable: true, detail: null };
  }
  if (!validId(binding) || resource?.id !== binding || !validId(resource.resourceId)
      || (resource.resourceType !== 'HOST' && resource.resourceType !== 'CLUSTER')
      || !Number.isSafeInteger(resource.resourceGeneration)
      || resource.resourceGeneration < (resource.resourceType === 'HOST' ? 1 : 0)) return blocked(sessionId, 'invalid');
  const qualification = resource.qualification;
  if (qualification?.historyReadable === false) return blocked(sessionId, 'denied');
  if (qualification?.historyReadable !== true || typeof qualification.conversationAvailable !== 'boolean'
      || typeof qualification.executionAvailable !== 'boolean'
      || (qualification.conversationAvailable && (qualification.reason !== 'READ_ONLY_AVAILABLE'
        || (qualification.resourceState !== undefined && qualification.resourceState !== 'ACTIVE')))) {
    return blocked(sessionId, 'invalid');
  }
  return { sessionId, status: 'bound', conversationAvailable: qualification.conversationAvailable, detail };
}

/** Only a fresh lookup in this navigation can grant access, even on back/forward A-B-A. */
export function useResourceSessionAdmission(sessionId: string | null, routeKey: string, epoch: number): ResourceSessionAdmission {
  const account = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const view = useMemo(() => ({ sessionId, routeKey, epoch }), [sessionId, routeKey, epoch]);
  const [result, setResult] = useState<{ view: typeof view; admission: ResourceSessionAdmission }>();
  const loading = useMemo<ResourceSessionAdmission>(() => ({
    sessionId, status: 'loading', conversationAvailable: false, detail: null,
  }), [sessionId]);

  useLayoutEffect(() => {
    if (!validId(sessionId) || account !== epoch) return;
    const target = sessionId;
    let disposed = false;
    let terminal = false;
    let attempt = 0;
    let sequence = 0;
    let timer: number | undefined;
    let controller: AbortController | undefined;
    let identity: string | undefined;
    const current = () => !disposed && !terminal && epoch === getSessionEpoch();
    const cancel = () => {
      ++sequence;
      window.clearTimeout(timer);
      controller?.abort();
      controller = undefined;
    };
    const publish = (admission: ResourceSessionAdmission) => setResult({ view, admission });
    const checking = () => setResult(previous => {
      const last = previous?.view === view ? previous.admission : undefined;
      if (last?.status === 'loading') return previous;
      if (last?.status !== 'legacy' && last?.status !== 'bound') return { view, admission: loading };
      return { view, admission: { ...loading, preview: last } };
    });
    const schedule = () => {
      if (document.hidden || navigator.onLine === false || attempt >= RETRY_DELAYS.length) return;
      const request = sequence;
      timer = window.setTimeout(() => {
        if (sequence === request) void check();
      }, RETRY_DELAYS[attempt++]);
    };
    const temporary = () => {
      const request = sequence;
      const retry = () => {
        if (!current() || sequence !== request || document.hidden || controller) return;
        attempt = 0;
        void check();
      };
      publish({ ...blocked(target, 'temporary'), retry });
      schedule();
    };
    async function check() {
      if (!current() || document.hidden || controller) return;
      window.clearTimeout(timer);
      const request = ++sequence;
      // A local server may be reachable even when the browser reports no network.
      // Only suppress scheduled retries. A fresh view or explicit retry can check.
      controller = new AbortController();
      checking();
      let admission: ResourceSessionAdmission;
      try {
        admission = admissionFor(target, await getResourceChatSessionDetail(target, controller.signal));
      } catch (error) {
        // An unclassified transport rejection may retry admission, but never preserves a grant.
        const unclassified = error instanceof Error && !('code' in error || 'response' in error
          || 'status' in error || 'errorCode' in error);
        admission = blocked(target, unclassified ? 'temporary' : readFailure(error));
      }
      if (!current() || sequence !== request) return;
      controller = undefined;
      if (document.hidden) return;
      if (admission.reason === 'temporary') return temporary();
      // A session's binding is immutable. Keep only its identity, never a prior grant.
      if (admission.status !== 'blocked') {
        const resource = admission.detail?.resourceAgent;
        const nextIdentity = resource ? JSON.stringify([resource.id, resource.resourceType, resource.resourceId,
          resource.resourceGeneration]) : 'legacy';
        if (identity !== undefined && identity !== nextIdentity) admission = blocked(target, 'invalid');
        identity = nextIdentity;
      }
      terminal = admission.status === 'blocked';
      publish(admission);
      // A failed live probe can still return an authoritative, history-only binding.
      if (admission.detail?.resourceAgent?.qualification.reason === 'RESOURCE_LOOKUP_FAILED') schedule();
      else attempt = 0;
    }
    const pause = () => {
      if (!current()) return;
      cancel();
      if (document.hidden) checking();
      else temporary();
    };
    const resume = () => { void check(); };
    const visibility = () => { if (document.hidden) pause(); else resume(); };
    document.addEventListener('visibilitychange', visibility);
    window.addEventListener('offline', pause);
    window.addEventListener('online', resume);
    resume();
    return () => {
      disposed = true;
      cancel();
      document.removeEventListener('visibilitychange', visibility);
      window.removeEventListener('offline', pause);
      window.removeEventListener('online', resume);
    };
  }, [account, epoch, loading, sessionId, view]);

  if (epoch !== account) return loading;
  if (sessionId === null) return { sessionId, status: 'legacy', conversationAvailable: true, detail: null };
  if (!validId(sessionId)) return blocked(sessionId, 'invalid');
  return result?.view === view ? result.admission : loading;
}
