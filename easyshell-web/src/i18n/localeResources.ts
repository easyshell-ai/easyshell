export type SupportedLanguage = 'zh-CN' | 'en-US';

const localeLoaders: Record<SupportedLanguage, () => Promise<{ default: Record<string, unknown> }>> = {
  'zh-CN': () => import('./locales/zh-CN.json'),
  'en-US': () => import('./locales/en-US.json'),
};

export async function loadLocale(language: SupportedLanguage): Promise<Record<string, unknown>> {
  return (await localeLoaders[language]()).default;
}
