import { normalizeLanguage, type SupportedLanguage } from './localeResources';
import labels from './scanEvidence.json';

const translations: Record<SupportedLanguage, typeof labels['en-US']> = labels;

export function scanEvidenceLabels(language?: string) {
  return translations[normalizeLanguage(language)];
}
