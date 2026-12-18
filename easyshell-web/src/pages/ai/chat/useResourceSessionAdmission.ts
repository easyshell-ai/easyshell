import { useLayoutEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { getResourceChatSessionDetail } from '../../../api/resourceAgent';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { ApiResponse } from '../../../types';
import type { ResourceChatSessionDetailVO } from '../../../types/resourceAgent';

export interface ResourceSessionAdmission {
  sessionId: string | null;
  status: 'loading' | 'legacy' | 'bound' | 'blocked';
  conversationAvailable: boolean;
  detail: ResourceChatSessionDetailVO | null;
  reason?: 'temporary' | 'denied' | 'missing' | 'invalid';
  retry?: () => void;
}

type Reason = NonNullable<ResourceSessionAdmission['reason']>;
type Failure = { code?: unknown; errorCode?: unknown };
const RETRY_DELAYS = [500, 1000, 2000];

function blocked(sessionId: string, reason: Reason): ResourceSessionAdmission {
  return { sessionId, status: 'blocked', conversationAvailable: false, detail: null, reason };
}

function failureReason(body: Failure | null | undefined, status?: number): Reason {
  const codes = [status, body?.code];
  const error = body?.errorCode;
  if (codes.includes(401) || codes.includes(403) || error === 'ACCESS_DENIED'
      || error === 'FORBIDDEN' || error === 'UNAUTHORIZED') return 'denied';
  if (codes.includes(404) || codes.includes(410) || error === 'NOT_FOUND' || error === 'SESSION_NOT_FOUND') return 'missing';
  if (codes.some(code => typeof code === 'number' && (code === 408 || code === 425 || code === 429
      || (code >= 500 && code <= 599)))) return 'temporary';
  return 'invalid';
}

function rejectionReason(error: unknown): Reason {
  const failure = error as (Failure & { status?: number; response?: { status?: number; data?: Failure } }) | null;
  const status = failure?.response?.status ?? failure?.status;
  const body = failure?.response?.data ?? failure;
  if (!status && typeof body?.code !== 'number' && !body?.errorCode) return 'temporary';
  return failureReason(body, status);
}

function validId(id: unknown): id is string {
  return typeof id === 'string' && id.length > 0 && id.trim() === id;
}

function admissionFor(sessionId: string, response: ApiResponse<ResourceChatSessionDetailVO>): ResourceSessionAdmission {
  if (response?.code !== 200 || response.errorCode) return blocked(sessionId, failureReason(response));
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
      publish(loading);
      let admission: ResourceSessionAdmission;
      try {
        admission = admissionFor(target, await getResourceChatSessionDetail(target, controller.signal));
      } catch (error) {
        admission = blocked(target, rejectionReason(error));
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
      if (document.hidden) publish(loading);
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
