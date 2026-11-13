import { expect, it } from 'vitest';
import { replacementSecret, settingEditable } from './settingMetadata';
import type { SettingDefinitionVO } from '../../types';
it('omits untouched masks and empty credentials but accepts replacements containing three stars', () => {
  expect(replacementSecret('***')).toBeUndefined();
  expect(replacementSecret('')).toBeUndefined();
  expect(replacementSecret('new***credential')).toBe('new***credential');
});
it('uses supplied model applicability and write surfaces, failing closed for unknown keys', () => {
  const catalog = [{ key: 'sampling', supportStatus: 'SUPPORTED', writeSurfaces: ['AI_CONFIG'], applicability: {
    modelKey: 'provider.model', excludedModels: ['ExactModel'], excludedModelPrefixes: ['Reasoning-'], whenExcluded: 'OMITTED',
  } }] as SettingDefinitionVO[];
  expect(settingEditable(catalog, 'sampling', 'AI_CONFIG', 'exactmodel')).toBe(false);
  expect(settingEditable(catalog, 'sampling', 'AI_CONFIG', 'REASONING-123')).toBe(false);
  expect(settingEditable(catalog, 'sampling', 'AI_CONFIG', 'other')).toBe(true);
  expect(settingEditable(catalog, 'sampling', 'GENERIC', 'other')).toBe(false);
  expect(settingEditable(catalog, 'unknown', 'AI_CONFIG')).toBe(false);
});
