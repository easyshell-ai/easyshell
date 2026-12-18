import { useContext } from 'react';
import { useSessionEpoch } from '../../hooks/useSessionOwner';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
export { useSessionOwner as useHostOwner } from '../../hooks/useSessionOwner';

/** Use as a React key so confirmation input cannot survive a change of account or target. */
export function useHostKey(...identity: unknown[]) {
  const session = useContext(VerifiedSessionContext);
  const epoch = useSessionEpoch();
  return JSON.stringify([epoch, session?.epoch === epoch ? session.userId : null, ...identity]);
}
