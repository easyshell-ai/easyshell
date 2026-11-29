import type { SettingDefinitionVO } from '../../types';
export function replacementSecret(value: string | undefined): string | undefined {
  return value && value !== '***' ? value : undefined;
}
export function settingEditable(catalog: SettingDefinitionVO[], key: string, surface: string, model = ''): boolean {
  const definition = catalog.find(item => item.key === key);
  if (!definition || definition.supportStatus !== 'SUPPORTED' || !definition.writeSurfaces.includes(surface)) return false;
  const applicability = definition.applicability;
  const normalized = model.toLowerCase();
  return !applicability || !(applicability.excludedModels.some(item => item.toLowerCase() === normalized)
    || applicability.excludedModelPrefixes.some(item => normalized.startsWith(item.toLowerCase())));
}
