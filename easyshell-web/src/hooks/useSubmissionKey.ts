import { useState, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { normalizeLanguage } from '../i18n/localeResources';
import translations from '../i18n/submissionRecovery.json';
import { newIdempotencyKey } from '../utils/idempotencyKey';

// The storage event does not fire in the tab that cleared the reservation.
const listeners = new Set<() => void>();
function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

// Store only the lookup identity, scoped to this tab, operator and business entry.
export function useSubmissionKey(kind: 'plan' | 'scan', actor?: number, draftId?: string) {
  const { i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const marker = draftId ? `easyshell:${kind}-pending:${actor}:${draftId}` : `easyshell:${kind}-pending:${actor}`;
  const [submission, setSubmission] = useState(() => {
    let stored: string | null = null;
    try {
      if (actor) stored = sessionStorage.getItem(marker);
    } catch {
      // A failed reservation below prevents an untrackable submission.
    }
    return {
      key: draftId ?? stored ?? newIdempotencyKey(),
      pending: draftId ? stored === '1' : !!stored,
    };
  });
  const value = draftId ? '1' : submission.key;
  const pending = useSyncExternalStore(subscribe, () => {
    if (!submission.pending) return false;
    try {
      return sessionStorage.getItem(marker) === value;
    } catch {
      return true;
    }
  });
  const reserve = () => {
    if (!actor) return false;
    try {
      if (sessionStorage.getItem(marker)) return false;
      sessionStorage.setItem(marker, value);
      // A reopened editor may have observed an earlier request roll back.
      if (submission.pending) setSubmission({ ...submission, pending: false });
      return true;
    } catch {
      return false;
    }
  };
  const clear = () => {
    try {
      // A delayed response must not retire a later submission.
      if (sessionStorage.getItem(marker) !== value) return;
      sessionStorage.removeItem(marker);
    } catch {
      // The next mount can safely look up an already resolved receipt.
      return;
    }
    listeners.forEach(listener => listener());
  };
  const startNew = () => {
    if (draftId) return;
    clear();
    setSubmission({ key: newIdempotencyKey(), pending: false });
  };
  return { key: submission.key, pending, reserve, clear, startNew, copy };
}
