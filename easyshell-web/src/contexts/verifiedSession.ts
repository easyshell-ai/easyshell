import { createContext, useContext, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

export interface VerifiedSession {
  epoch: number;
  userId: number;
}

/** Only the layout's successful /auth/me response can supply this identity. */
export const VerifiedSessionContext = createContext<VerifiedSession | null>(null);

export function useVerifiedSession(): VerifiedSession | null {
  const session = useContext(VerifiedSessionContext);
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  return session?.epoch === epoch && Number.isSafeInteger(session.userId) && session.userId > 0
    ? session : null;
}
