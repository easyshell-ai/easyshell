import { createInstance } from 'i18next';
import { expect, it } from 'vitest';
import type { AiChatMessage, ChatFacts } from '../types';
import { chatFactsText, chatMessageText } from './chatFacts';
import en from '../i18n/locales/en-US.json';
import zh from '../i18n/locales/zh-CN.json';

const facts: ChatFacts = { sections: [{
  header: [{ code: 'snapshot', fields: [
    { kind: 'DOMAIN', value: 'HOST' }, { kind: 'UNKNOWN' }, { kind: 'MISSING' }, { kind: 'VALUE', value: 'UTC' },
  ] }], rows: [[{ code: 'installation', fields: [
    { kind: 'VALUE', value: 'edge-a' }, { kind: 'VALUE', value: '9007199254740993' },
  ] }]],
}] };

it('relocalizes the same projection without translating model text or treating missing values as zero', async () => {
  const i18n = createInstance();
  await i18n.init({ lng: 'en', resources: { en: { translation: en }, zh: { translation: zh } } });
  const message: Pick<AiChatMessage, 'role' | 'content' | 'segments'> = {
    role: 'assistant', content: 'chatFacts.day', segments: [{ kind: 'text', text: 'chatFacts.day' }, { kind: 'facts', facts }],
  };
  expect(chatMessageText(message, i18n.t)).toBe('chatFacts.day\n\nHosts: Unknown · As of Not recorded (UTC)\n• Host edge-a, generation 9007199254740993');
  await i18n.changeLanguage('zh');
  const translated = chatMessageText(message, i18n.t);
  expect(translated).toContain('chatFacts.day');
  expect(translated).toContain('主机 edge-a，第 9007199254740993 代');
  expect(translated).toContain(zh.chatFacts.unknown_value);
  expect(chatFactsText({ sections: [{ header: [{ code: 'new_code', fields: [] }], rows: [] }] }, i18n.t)).toBe(zh.chatFacts.unknown);
  expect(chatMessageText({ ...message, role: 'user' }, i18n.t)).toBe('chatFacts.day');
});
