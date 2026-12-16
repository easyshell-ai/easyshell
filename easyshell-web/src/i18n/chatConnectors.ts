import { normalizeLanguage, type SupportedLanguage } from './localeResources';
import labels from './chatConnectors.json';

const translations: Record<SupportedLanguage, typeof labels['en-US']> = labels;

export function chatConnectorLabels(language?: string) {
  return translations[normalizeLanguage(language)];
}
