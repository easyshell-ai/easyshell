export const ruleEditorPath = '/cluster/rules/new';
export const officialTemplateGroup = 'Official templates';

// These three official starters use English labels and descriptions in every locale.
export const officialRuleTemplates = [
  {
    key: 'shell',
    type: 'SHELL',
    label: 'Shell',
    description: 'Select a script from the library or write your own and set an output comparison. Selecting this starter does not run a script.',
  },
  {
    key: 'software-tag',
    type: 'TAG',
    label: 'Software Tag Detection',
    description: 'Match hosts that already have a software tag. Choose an existing tag to complete the condition.',
  },
  {
    key: 'operating-system',
    type: 'UBUNTU',
    label: 'Operating System',
    description: 'Match Ubuntu hosts using collected operating-system facts. This example checks Ubuntu specifically.',
  },
] as const;

export type OfficialRuleTemplate = (typeof officialRuleTemplates)[number];

export function getOfficialRuleTemplate(key: string | null) {
  return officialRuleTemplates.find(template => template.key === key);
}
