import type { TFunction } from 'i18next';
import type { AiChatMessage, ChatFact, ChatFacts } from '../types';
import { maskChatSecrets } from './chatDisplay';

function factText(fact: ChatFact, t: TFunction): string {
  if (!/^[a-z][a-z_]*$/.test(fact?.code) || !Array.isArray(fact.fields)) return t('chatFacts.unknown');
  const params: Record<string, string> = {};
  for (const [index, field] of fact.fields.entries()) {
    const key = `v${index}`;
    switch (field?.kind) {
      case 'VALUE':
        if (typeof field.value !== 'string') return t('chatFacts.unknown');
        params[key] = field.value;
        break;
      case 'DOMAIN':
        if (!/^[A-Z_]+$/.test(field.value)) return t('chatFacts.unknown');
        params[key] = t(`chatFacts.domain_${field.value.toLowerCase()}`, { defaultValue: t('chatFacts.unknown_value') });
        break;
      case 'MISSING': params[key] = t('chatFacts.missing'); break;
      case 'UNKNOWN': params[key] = t('chatFacts.unknown_value'); break;
      default: return t('chatFacts.unknown');
    }
  }
  return t(`chatFacts.${fact.code}`, { ...params, defaultValue: t('chatFacts.unknown') });
}

/** Kept as plain text: projected labels and identifiers are never Markdown or translation keys. */
export function chatFactsText(facts: ChatFacts, t: TFunction): string {
  const line = (parts: ChatFact[]) => Array.isArray(parts) && parts.length
    ? parts.map(part => factText(part, t)).join(' · ') : t('chatFacts.unknown');
  if (!Array.isArray(facts?.sections) || !facts.sections.length) return t('chatFacts.unknown');
  return maskChatSecrets(facts.sections.map(section => {
    if (!Array.isArray(section?.rows)) return t('chatFacts.unknown');
    return [line(section.header), ...section.rows.map(row => `• ${line(row)}`)].join('\n');
  }).join('\n\n'));
}

export function chatMessageText(message: Pick<AiChatMessage, 'role' | 'content' | 'segments'>, t: TFunction): string {
  if (message.role !== 'assistant' || !message.segments?.some(s => s.kind === 'facts')) return message.content;
  return message.segments.map(s => s.kind === 'facts' && s.facts ? chatFactsText(s.facts, t)
    : s.kind === 'text' ? s.text : '').filter(Boolean).join('\n\n');
}
