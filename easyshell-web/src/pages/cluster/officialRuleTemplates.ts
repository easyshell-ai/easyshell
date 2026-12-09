import type { RuleCondition } from '../../types/clusterRules';

export const ruleEditorPath = '/cluster/rules/new';
export const officialTemplateGroup = 'Official templates';

// These three official starters use English labels and descriptions in every locale.
export const officialRuleTemplates = [
  {
    key: 'shell',
    condition: { type: 'SHELL' },
    label: 'Shell',
    description: 'Select a script from the library or write your own, then enter text to find in the output. Selecting this starter does not run a script.',
  },
  {
    key: 'software-tag',
    condition: { type: 'SOFTWARE_TAG' },
    label: 'Software Tag Detection',
    description: 'Match a phrase in tags already assigned to the host. This template does not probe the host or add tags.',
  },
  {
    key: 'operating-system',
    condition: { type: 'OPERATING_SYSTEM', fact: { text: 'Ubuntu' } },
    label: 'Operating System',
    description: 'Match a distribution using collected operating-system facts. This example starts with Ubuntu.',
  },
] as const satisfies readonly { key: string; condition: RuleCondition; label: string; description: string }[];

export type OfficialRuleTemplate = (typeof officialRuleTemplates)[number];

export function getOfficialRuleTemplate(key: string | null) {
  return officialRuleTemplates.find(template => template.key === key);
}
