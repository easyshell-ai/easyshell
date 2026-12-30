import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { ChatQuestion } from '../../../api/questions';
import { ChatQuestionTimelineCard } from './ChatQuestionsDock';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

const ask: ChatQuestion = {
  id: 'q', sessionId: 's', version: 7, requestType: 'ASK', state: 'PENDING',
  question: 'Choose a host', options: [], multiple: false, allowText: true, allowSkip: true, createdAt: '', expiresAt: '',
};
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });
const answer = () => screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'questions.text' });
const submit = () => button('questions.submit');

beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.useRealTimers(); });

it('keeps soft and hard question breaks through history without altering code, lists or table rows', () => {
  const question = { ...ask, question: '**First**\nSecond  \nThird\r\nFourth\n\n- A\n- B\n\nKey | Value\n--- | ---\na | `x || y`' };
  const card = (state: ChatQuestion['state']) => <ChatQuestionTimelineCard question={{ ...question, state }}
    currentSessionId="s" busy={false} onDecide={vi.fn()} />;
  const view = render(card('PENDING'));
  for (const state of ['PENDING', 'ANSWERED'] as const) {
    view.rerender(card(state));
    expect(view.container.querySelectorAll('p br')).toHaveLength(3);
    expect(view.container.querySelector('p strong')?.textContent).toBe('First');
    expect(view.container.querySelectorAll('li')).toHaveLength(2);
    expect(view.container.querySelector('td code')?.textContent).toBe('x || y');
  }
});

it('reveals the focused field after a keyboard resize and stops correcting the scroll on blur', () => {
  vi.useFakeTimers();
  const view = render(<div className="ai-chat-messages"><ChatQuestionTimelineCard question={ask}
    currentSessionId="s" busy={false} onDecide={vi.fn()} /></div>);
  const viewport = view.container.firstElementChild as HTMLElement;
  const field = answer();
  let height = 412;
  vi.spyOn(viewport, 'getBoundingClientRect').mockImplementation(() => new DOMRect(0, 174, 375, height));
  vi.spyOn(field, 'getBoundingClientRect').mockImplementation(() => new DOMRect(24, 368 - viewport.scrollTop, 327, 60));
  vi.spyOn(field.closest('.workspace-question-card')!, 'getBoundingClientRect')
    .mockImplementation(() => new DOMRect(12, 0 - viewport.scrollTop, 351, 466));
  act(() => field.focus());
  act(() => vi.advanceTimersByTime(60));
  expect(viewport.scrollTop).toBe(0);
  height = 92;
  fireEvent.resize(window);
  viewport.scrollTop = 300;
  act(() => vi.advanceTimersByTime(60));
  expect(document.activeElement).toBe(field);
  expect(field.getBoundingClientRect().top).toBeGreaterThanOrEqual(viewport.getBoundingClientRect().top);
  expect(field.getBoundingClientRect().bottom).toBeLessThanOrEqual(viewport.getBoundingClientRect().bottom);
  act(() => field.blur());
  viewport.scrollTop = 300;
  fireEvent.resize(window);
  act(() => vi.advanceTimersByTime(60));
  expect(viewport.scrollTop).toBe(300);
});

it('renders masked Markdown before and after a text-only answer, without loading images or interpreting the reply', () => {
  const onDecide = vi.fn();
  const question = { ...ask, question: '## **Target**\n\n- `host-a`\n- password=sensitive\n\n![remote](https://example.org/tracker)' };
  const view = render(<ChatQuestionTimelineCard question={question} currentSessionId="s" busy={false} onDecide={onDecide} />);
  const checkPrompt = () => {
    expect(screen.getByRole('heading', { name: 'Target' }).querySelector('strong')).toBeTruthy();
    expect(screen.getByText('host-a', { selector: 'li code' })).toBeTruthy();
    expect(view.container.innerHTML).not.toContain('sensitive');
    expect(view.container.querySelector('img')).toBeNull();
  };
  checkPrompt();
  expect(screen.queryByText('questions.single')).toBeNull();
  expect(answer().placeholder).toBe('questions.answerPlaceholder');
  fireEvent.change(answer(), { target: { value: '  \n' } });
  expect(submit().disabled).toBe(true);
  const text = '**custom**\nsecond line';
  fireEvent.change(answer(), { target: { value: `  ${text} ` } });
  fireEvent.click(submit());
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q', { action: 'ANSWER', values: [], text, expectedVersion: 7 });
  view.rerender(<ChatQuestionTimelineCard question={{ ...question, state: 'ANSWERED', answerText: `${text} token=sensitive` }}
    currentSessionId="s" busy={false} onDecide={onDecide} />);
  checkPrompt();
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(view.container.textContent).toContain(`${text} token=***`);
});

it('keeps exact multi-select values alongside a custom answer, locks while busy and resets on revision', () => {
  const onDecide = vi.fn();
  const options = ['node-1', 'node-2', 'Other (specify)'];
  const card = (busy: boolean, version = ask.version) => <ChatQuestionTimelineCard
    question={{ ...ask, options, version, multiple: true }} currentSessionId="s" busy={busy} onDecide={onDecide} />;
  const view = render(card(false));
  for (const option of [...options, options[1]]) fireEvent.click(button(option));
  fireEvent.change(answer(), { target: { value: 'node-3' } });
  fireEvent.click(submit());
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q', {
    action: 'ANSWER', values: [options[0], options[2]], text: 'node-3', expectedVersion: 7,
  });
  view.rerender(card(true));
  expect(answer().disabled && button(options[0]).disabled).toBe(true);
  view.rerender(card(false));
  expect(answer().value).toBe('node-3');
  view.rerender(card(false, 8));
  expect(answer().value).toBe('');
  expect(submit().disabled).toBe(true);
});

it('allows switching from a single choice to a typed answer without retaining the previous choice', () => {
  const onDecide = vi.fn();
  render(<ChatQuestionTimelineCard question={{ ...ask, options: ['A', 'B'] }} currentSessionId="s" busy={false} onDecide={onDecide} />);
  fireEvent.click(button('A'));
  fireEvent.click(button('B'));
  expect(button('A').getAttribute('aria-pressed')).toBe('false');
  fireEvent.click(button('B'));
  expect(submit().disabled).toBe(true);
  fireEvent.change(answer(), { target: { value: 'C' } });
  fireEvent.click(submit());
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q', { action: 'ANSWER', values: [], text: 'C', expectedVersion: 7 });
});

it('keeps MCP review literal and submits only the provided approval value', () => {
  const onDecide = vi.fn();
  const question = { ...ask, requestType: 'MCP_APPROVAL', question: '**review**', options: ['APPROVE_MCP'], allowText: false };
  render(<ChatQuestionTimelineCard question={question} currentSessionId="s" busy={false} onDecide={onDecide} />);
  expect(screen.getByText(question.question)).toBeTruthy();
  expect(screen.queryByRole('textbox')).toBeNull();
  fireEvent.click(button('approval.approve'));
  expect(onDecide).toHaveBeenCalledExactlyOnceWith('q', { action: 'ANSWER', values: question.options, expectedVersion: 7 });
});
