import { useTranslation } from 'react-i18next';
import { normalizeLanguage, type SupportedLanguage } from '../../i18n/localeResources';
import { businessErrorCode } from '../../i18n/visibleError';
import type { ApiResponse } from '../../types';
import { checked } from './remote';
import translations from './skillLabels.json';

type SkillLabels = typeof translations['en-US'];
const labels: Record<SupportedLanguage, SkillLabels> = translations;

export function useSkillLabels() {
  const { i18n } = useTranslation();
  return labels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
}

export function checkedPackage<T>(response: ApiResponse<T>, labels: SkillLabels, fallback: string) {
  if (response.code !== 200) {
    switch (businessErrorCode(response)) {
      case 'SKILL_GITHUB_COMMIT_REQUIRED':
      case 'SKILL_GITHUB_SOURCE_INVALID': throw new Error(labels.githubHint);
      case 'SKILL_RESOURCE_PATH_INVALID': throw new Error(labels.invalidPath);
      case 'SKILL_IMPORT_TOO_LARGE': throw new Error(labels.limits);
      case 'SKILL_TEXT_INVALID': throw new Error(labels.invalidText);
    }
  }
  return checked(response, fallback);
}
