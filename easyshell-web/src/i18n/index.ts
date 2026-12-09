import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import LanguageDetector from 'i18next-browser-languagedetector';
import { loadLocale, normalizeLanguage, type SupportedLanguage } from './localeResources';

export type { SupportedLanguage } from './localeResources';
export { loadLocale, normalizeLanguage, SUPPORTED_LANGUAGES } from './localeResources';

const FALLBACK_LANGUAGE: SupportedLanguage = 'en-US';

const detectedLanguage: SupportedLanguage = normalizeLanguage(
  localStorage.getItem('locale') || navigator.language,
);

async function initialize(): Promise<void> {
  const [current, fallback] = await Promise.all([
    loadLocale(detectedLanguage),
    detectedLanguage === FALLBACK_LANGUAGE ? Promise.resolve(null) : loadLocale(FALLBACK_LANGUAGE),
  ]);
  const resources: Record<string, { translation: Record<string, unknown> }> = {
    [detectedLanguage]: { translation: current },
  };
  if (fallback) resources[FALLBACK_LANGUAGE] = { translation: fallback };

  await i18n
    .use(LanguageDetector)
    .use(initReactI18next)
    .init({
      resources,
      lng: detectedLanguage,
      fallbackLng: FALLBACK_LANGUAGE,
      interpolation: { escapeValue: false },
      parseMissingKeyHandler: (_key, fallback, options) => fallback
        ?? i18n.getResource(options?.lng || i18n.language, 'translation', 'common.unknown')
        ?? i18n.getResource(FALLBACK_LANGUAGE, 'translation', 'common.unknown')
        ?? '—',
      detection: {
        order: ['localStorage', 'navigator'],
        lookupLocalStorage: 'locale',
      },
    });
}

/** Resolves once the initial language bundle is loaded and i18next is ready to render. */
export const i18nReady = initialize().then(() => {
  const applyDocumentLanguage = (language: string) => {
    if (typeof document !== 'undefined') document.documentElement.lang = language;
  };
  applyDocumentLanguage(detectedLanguage);
  i18n.on('languageChanged', applyDocumentLanguage);
});

export default i18n;
