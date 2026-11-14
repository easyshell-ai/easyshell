import { useEffect, useState } from 'react';
import { getResourceChatSessionDetail } from '../../../api/resourceAgent';
import { getSessionEpoch } from '../../../api/request';
import type { ResourceChatSessionDetailVO } from '../../../types/resourceAgent';

export interface ResourceSessionAdmission {
  sessionId: string | null;
  status: 'loading' | 'legacy' | 'bound' | 'blocked';
  conversationAvailable: boolean;
  detail: ResourceChatSessionDetailVO | null;
}

/** A route/epoch mismatch is loading immediately, before the effect can run. */
export function useResourceSessionAdmission(sessionId: string | null, routeKey: string, epoch: number): ResourceSessionAdmission {
  const [result, setResult] = useState<{
    sessionId: string; routeKey: string; epoch: number; admission: ResourceSessionAdmission;
  } | null>(null);

  useEffect(() => {
    if (!sessionId || epoch !== getSessionEpoch()) return;
    let active = true;
    const finish = (admission: ResourceSessionAdmission) => {
      if (active && epoch === getSessionEpoch()) setResult({ sessionId, routeKey, epoch, admission });
    };
    getResourceChatSessionDetail(sessionId).then(response => {
      const detail = response.data;
      if (response.code !== 200 || detail?.session?.id !== sessionId || detail.session.mode === 'GROUP' || detail.session.teamManaged) {
        finish({ sessionId, status: 'blocked', conversationAvailable: false, detail: null });
        return;
      }
      if (!detail.session.resourceAgentId) {
        // Only an authoritative, unbound legacy session can retain global behavior.
        finish({ sessionId, status: detail.resourceAgent ? 'blocked' : 'legacy', conversationAvailable: !detail.resourceAgent, detail: null });
        return;
      }
      const resource = detail.resourceAgent;
      if (!resource || resource.id !== detail.session.resourceAgentId || !resource.qualification) {
        finish({ sessionId, status: 'blocked', conversationAvailable: false, detail: null });
        return;
      }
      finish({ sessionId, status: 'bound', conversationAvailable: resource.qualification.conversationAvailable === true, detail });
    }).catch(() => finish({ sessionId, status: 'blocked', conversationAvailable: false, detail: null }));
    return () => { active = false; };
  }, [sessionId, routeKey, epoch]);

  if (!sessionId) return { sessionId: null, status: 'legacy', conversationAvailable: true, detail: null };
  if (result?.sessionId === sessionId && result.routeKey === routeKey && result.epoch === epoch && epoch === getSessionEpoch()) return result.admission;
  return { sessionId, status: 'loading', conversationAvailable: false, detail: null };
}
