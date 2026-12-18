import { useTranslation } from 'react-i18next';
import { normalizeLanguage, type SupportedLanguage } from './localeResources';
import labels from './chatEvidence.json';

export const evidenceLabels: Record<SupportedLanguage, typeof labels['en-US']> = labels;

export function useEvidenceLabels() {
  const { i18n } = useTranslation();
  return evidenceLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
}
