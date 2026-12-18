import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { normalizeLanguage, type SupportedLanguage } from '../../i18n/localeResources';
import translations from './documentLabels.json';

export type DocumentLabels = typeof translations['en-US'];
const labels: Record<SupportedLanguage, DocumentLabels> = translations;

export function useDocumentLabels() {
  const { i18n } = useTranslation();
  return labels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
}

type Load<T> = (signal: AbortSignal) => Promise<T>;

// Bind the visible result to the exact draft/query, including during the debounce interval.
export function useKnowledgeRequest<T>(load: Load<T> | null, delay = 0) {
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{ load: Load<T>; attempt: number; data?: T; failed?: boolean }>();
  useEffect(() => {
    if (!load) return;
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      try {
        const data = await load(controller.signal);
        if (!controller.signal.aborted) setResult({ load, attempt, data });
      } catch {
        if (!controller.signal.aborted) setResult({ load, attempt, failed: true });
      }
    }, delay);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [load, delay, attempt]);

  const current = load && result?.load === load && result.attempt === attempt ? result : undefined;
  return { data: current?.data, failed: current?.failed, pending: !!load && !current, retry: () => setAttempt(n => n + 1) };
}
