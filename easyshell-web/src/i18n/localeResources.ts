import { aiInventoryCapabilitiesFor } from './aiInventoryCapabilities';
import { classificationGuideFor } from './classificationGuide';
import { inventoryAuditFor } from './inventoryAudit';
import { inventoryAppearanceFor } from './inventoryAppearance';
import { inventoryBatchExperienceFor } from './inventoryBatchExperience';
import { inventoryDetailExperienceFor } from './inventoryDetailExperience';
import { inventoryListExperienceFor } from './inventoryListExperience';
import { inventoryTableExperienceFor } from './inventoryTableExperience';
import { monitorRules } from './monitorRules';
import { planRules } from './planRules';
import opsPlanForm from './opsPlanForm.json';
import { scheduledRuns } from './scheduledRuns';
import { calendarLabels } from './scheduleCalendar';
import listTools from './listTools.json';
import opsControls from './opsControls.json';

export type SupportedLanguage =
  | 'zh-CN' | 'zh-TW' | 'en-US'
  | 'ja-JP' | 'ko-KR' | 'de-DE' | 'fr-FR' | 'es-ES' | 'pt-BR' | 'ru-RU';

export interface LanguageOption {
  code: SupportedLanguage;
  label: string;
  native: string;
}

export const SUPPORTED_LANGUAGES: LanguageOption[] = [
  { code: 'zh-CN', label: 'Chinese (Simplified)', native: '简体中文' },
  { code: 'zh-TW', label: 'Chinese (Traditional)', native: '繁體中文' },
  { code: 'en-US', label: 'English', native: 'English' },
  { code: 'ja-JP', label: 'Japanese', native: '日本語' },
  { code: 'ko-KR', label: 'Korean', native: '한국어' },
  { code: 'de-DE', label: 'German', native: 'Deutsch' },
  { code: 'fr-FR', label: 'French', native: 'Français' },
  { code: 'es-ES', label: 'Spanish', native: 'Español' },
  { code: 'pt-BR', label: 'Portuguese (Brazil)', native: 'Português (Brasil)' },
  { code: 'ru-RU', label: 'Russian', native: 'Русский' },
];

const localeLoaders: Record<SupportedLanguage, () => Promise<{ default: Record<string, unknown> }>> = {
  'zh-CN': () => import('./locales/zh-CN.json'),
  'zh-TW': () => import('./locales/zh-TW.json'),
  'en-US': () => import('./locales/en-US.json'),
  'ja-JP': () => import('./locales/ja-JP.json'),
  'ko-KR': () => import('./locales/ko-KR.json'),
  'de-DE': () => import('./locales/de-DE.json'),
  'fr-FR': () => import('./locales/fr-FR.json'),
  'es-ES': () => import('./locales/es-ES.json'),
  'pt-BR': () => import('./locales/pt-BR.json'),
  'ru-RU': () => import('./locales/ru-RU.json'),
};

/** Maps a browser/store value to a supported code; never falls through to an unloaded bundle. */
export function normalizeLanguage(value: string | null | undefined): SupportedLanguage {
  const raw = (value || '').trim();
  if (!raw) return 'en-US';
  const exact = SUPPORTED_LANGUAGES.find(item => item.code.toLowerCase() === raw.toLowerCase());
  if (exact) return exact.code;
  const lower = raw.toLowerCase().replace('_', '-');
  if (lower.startsWith('zh-hant') || lower === 'zh-tw' || lower === 'zh-hk') return 'zh-TW';
  if (lower.startsWith('zh')) return 'zh-CN';
  const prefix = lower.split('-')[0];
  const byPrefix = SUPPORTED_LANGUAGES.find(item => item.code.toLowerCase().startsWith(`${prefix}-`));
  return byPrefix?.code ?? 'en-US';
}

export async function loadLocale(language: SupportedLanguage): Promise<Record<string, unknown>> {
  return {
    ...(await localeLoaders[language]()).default,
    listTools: listTools[language],
    opsControls: opsControls[language],
    aiInventoryCapabilities: aiInventoryCapabilitiesFor(language),
    classificationGuide: classificationGuideFor(language),
    inventoryAudit: inventoryAuditFor(language),
    inventoryAppearance: inventoryAppearanceFor(language),
    inventoryBatchExperience: inventoryBatchExperienceFor(language),
    inventoryDetailExperience: inventoryDetailExperienceFor(language),
    inventoryListExperience: inventoryListExperienceFor(language),
    inventoryTableExperience: inventoryTableExperienceFor(language),
    monitorRules: monitorRules[language],
    planRules: planRules[language],
    opsPlanForm: opsPlanForm[language],
    scheduledRuns: scheduledRuns[language],
    calendar: calendarLabels(language),
  };
}
