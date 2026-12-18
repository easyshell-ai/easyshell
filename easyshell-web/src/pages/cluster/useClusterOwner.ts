import { getSessionEpoch } from '../../api/request';
import { useVerifiedSession } from '../../contexts/verifiedSession';
export { useSessionOwner as useClusterOwner } from '../../hooks/useSessionOwner';

export function useClusterAccountKey() {
  const session = useVerifiedSession();
  return `${session?.epoch ?? getSessionEpoch()}:${session?.userId ?? ''}`;
}
