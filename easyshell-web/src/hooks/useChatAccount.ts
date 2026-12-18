import { useEffect, useState } from 'react';
import { getMe } from '../api/auth';
import { getSessionEpoch } from '../api/request';
import { useVerifiedSession } from '../contexts/verifiedSession';

/** Identity for composer storage only. Submission ownership is verified by the API. */
export function useChatAccount(epoch: number) {
  const verified = useVerifiedSession();
  const [fallback, setFallback] = useState<{ epoch: number; id: string }>();
  const id = verified ? String(verified.userId) : fallback?.epoch === epoch ? fallback.id : null;
  useEffect(() => {
    if (id || epoch !== getSessionEpoch()) return;
    // Standalone chat mounts have no layout provider. A failed lookup must not
    // leave a rejected or empty promise cached for the lifetime of the login.
    let disposed = false;
    let timer: number | undefined;
    let delay = 1000;
    const current = () => !disposed && getSessionEpoch() === epoch;
    const verify = async () => {
      try {
        const result = await getMe();
        if (!current() || result.code === 401 || result.code === 403) return;
        if (result.code === 200 && Number.isSafeInteger(result.data?.id) && result.data!.id > 0) {
          setFallback({ epoch, id: String(result.data!.id) });
          return;
        }
      } catch { /* Retry a temporary verification failure without restoring unowned data. */ }
      if (current()) {
        timer = window.setTimeout(verify, delay);
        delay = Math.min(delay * 2, 30_000);
      }
    };
    void verify();
    return () => { disposed = true; window.clearTimeout(timer); };
  }, [epoch, id]);
  return epoch === getSessionEpoch() ? id : null;
}
