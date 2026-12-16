import { normalizeLanguage, type SupportedLanguage } from '../i18n/localeResources';
import labels from '../i18n/capabilityQueries.json';

export const queryLabels: Record<SupportedLanguage, typeof labels['en-US']> = labels;

type OptionalText = string | null | undefined;

function lookup(values: Record<string, string>, key: OptionalText, fallback: string) {
  return key && Object.hasOwn(values, key) ? values[key] : fallback;
}

// Display labels only. Neither the catalog nor evidence should infer a registration from this list.
export function siteDomainLabel(domain: OptionalText, language?: string | null): string {
  const text = queryLabels[normalizeLanguage(language)];
  return lookup(text.domains, domain, text.otherDomain);
}

export function siteBasisLabel(basis: OptionalText, language?: string | null): string {
  const text = queryLabels[normalizeLanguage(language)];
  return lookup(text.bases, basis, text.otherBasis);
}
