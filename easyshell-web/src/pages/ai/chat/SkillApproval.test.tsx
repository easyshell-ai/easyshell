import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import type { ChatQuestion } from '../../../api/questions';
import { getSkillSnapshot } from '../../../api/skillLifecycle';
import { PendingQuestionCard, QuestionHistoryCard } from './ChatQuestionsDock';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../api/skillLifecycle', () => ({ getSkillSnapshot: vi.fn() }));

const source = 'function main(input) { return input.items.length; }';
const skillExecution = {
  skillId: 'ext_1', revision: 4, name: 'report', path: 'scripts/count.js', language: 'javascript',
  digest: 'aa628d02413da6f32ffdd0c5ad8416544a49b41d418d2177fddb3b649a35aba1', inputJson: '{"items":[1,2,3]}',
};
const approval: ChatQuestion = {
  id: 'q1', version: 1, sessionId: 'chat', runId: 'r1', question: skillExecution.path, state: 'PENDING',
  requestType: 'SKILL_APPROVAL', options: ['APPROVE_SKILL'], allowText: false, allowSkip: false, multiple: false,
  createdAt: '2026-12-24T00:00:00Z', expiresAt: '2026-12-24T01:00:00Z', skillExecution,
};
afterEach(() => { cleanup(); vi.resetAllMocks(); });

it('reviews the pinned script and input but sends only the one-time decision', async () => {
  const onDecide = vi.fn();
  vi.mocked(getSkillSnapshot).mockResolvedValue({ code: 200, message: '', data: {
    revision: { revision: 4, digest: 'snapshot', createdAt: approval.createdAt, version: null },
    definitionJson: JSON.stringify({ files: { 'scripts/count.js': source } }),
  } });
  render(<PendingQuestionCard question={approval} currentSessionId="chat" busy={false} onDecide={onDecide} />);
  expect(screen.getByText(skillExecution.path)).toBeTruthy();
  expect(screen.getByText(skillExecution.inputJson)).toBeTruthy();
  expect(getSkillSnapshot).not.toHaveBeenCalled();
  expect(screen.getByRole('button', { name: 'questions.skillOnce' }).hasAttribute('disabled')).toBe(true);
  fireEvent.click(screen.getByText('questions.skillSource'));
  expect(await screen.findByText(source)).toBeTruthy();
  expect(getSkillSnapshot).toHaveBeenCalledWith('ext_1', 4);
  expect(onDecide).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'questions.skillOnce' }));
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q1', { action: 'ANSWER', values: ['APPROVE_SKILL'], expectedVersion: 1 });
});

it.each([
  ['unavailable', null, skillExecution.digest],
  ['different', source + ' // changed', skillExecution.digest],
  ['redacted', 'const token = "fixture";', 'f620bf009d76984c024ee2c67afe2d144e8bea07bf10794fc31d171589bb52a3'],
] as const)('only permits rejection if the source is %s', async (_, text, hash) => {
  const onDecide = vi.fn();
  if (text === null) vi.mocked(getSkillSnapshot).mockRejectedValueOnce(new Error());
  else vi.mocked(getSkillSnapshot).mockResolvedValueOnce({ code: 200, message: '', data: {
    revision: { revision: 4, digest: 'snapshot', createdAt: approval.createdAt, version: null },
    definitionJson: JSON.stringify({ files: { 'scripts/count.js': text } }),
  } });
  render(<PendingQuestionCard question={{ ...approval, skillExecution: { ...skillExecution, digest: hash } }}
    currentSessionId="chat" busy={false} onDecide={onDecide} />);
  fireEvent.click(screen.getByText('questions.skillSource'));
  expect(await screen.findByRole('alert')).toHaveProperty('textContent', 'questions.skillUnverified');
  expect(screen.getByRole('button', { name: 'questions.skillOnce' }).hasAttribute('disabled')).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: 'questions.reject' }));
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q1', { action: 'REJECT', expectedVersion: 1 });
});

it('blocks incomplete, foreign, and automatically approved execution prompts', () => {
  const onDecide = vi.fn();
  const card = (change: Partial<ChatQuestion>) => <PendingQuestionCard question={{ ...approval, ...change }}
    currentSessionId="chat" busy={false} onDecide={onDecide} />;
  const view = render(card({ skillExecution: null }));
  for (const change of [{ skillExecution: null }, { sessionId: 'other' }, { options: ['APPROVE_LOOKUP'] },
    { automaticallyApproved: true }, { skillExecution: { ...skillExecution, inputJson: '[]' } },
    { skillExecution: { ...skillExecution, inputJson: '{"password":"private"}' } }]) {
    view.rerender(card(change));
    expect(screen.getByRole('button', { name: 'questions.skillOnce' }).hasAttribute('disabled')).toBe(true);
  }
  fireEvent.click(screen.getByRole('button', { name: 'questions.reject' }));
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q1', { action: 'REJECT', expectedVersion: 1 });
  view.rerender(card({ requestType: 'ASK' }));
  expect(screen.queryByText('questions.skillOnce')).toBeNull();
});

it('does not replay inputs or raw decision identifiers in history', () => {
  render(<QuestionHistoryCard question={{ ...approval, state: 'ANSWERED', answerValues: approval.options }} currentSessionId="chat" />);
  expect(screen.getByText('questions.skillApproved')).toBeTruthy();
  expect(screen.queryByText('APPROVE_SKILL')).toBeNull();
  expect(screen.queryByText(skillExecution.inputJson)).toBeNull();
});
