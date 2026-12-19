import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import ChatMessages from './ChatMessages';
import { createLiveReplyStore } from './liveReplyStore';
import type { AiChatAttachment, ChatTargetRef } from '../../../types';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';

const counters = vi.hoisted(() => ({
  markdownByContent: new Map<string, number>(),
  attachments: 0,
  targetRefs: 0,
  draftCards: 0,
  toolCalls: 0,
}));

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../components/MarkdownContent', () => ({
  default: ({ content }: { content: string }) => {
    counters.markdownByContent.set(content, (counters.markdownByContent.get(content) ?? 0) + 1);
    return <span>{content}</span>;
  },
}));
vi.mock('../../../components/conversation/MessageAttachments', () => ({
  default: () => {
    counters.attachments += 1;
    return <span data-testid="attachments" />;
  },
}));
vi.mock('../../../components/conversation/MessageTargetRefs', () => ({
  default: () => {
    counters.targetRefs += 1;
    return <span data-testid="target-refs" />;
  },
}));
vi.mock('./WorkflowDraftResultCard', () => ({
  default: () => {
    counters.draftCards += 1;
    return <span data-testid="draft-card" />;
  },
}));
vi.mock('./components', () => ({
  ExecutionPlanView: () => null,
  AgentStatusHeader: () => null,
  ApprovalCard: () => null,
  ToolCallView: ({ toolName }: { toolName: string }) => {
    counters.toolCalls += 1;
    return <div data-testid="tool-call">{toolName}</div>;
  },
}));

beforeEach(() => {
  counters.markdownByContent.clear();
  counters.attachments = 0;
  counters.targetRefs = 0;
  counters.draftCards = 0;
  counters.toolCalls = 0;
  vi.stubGlobal('ResizeObserver', class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const attachment = (id: string): AiChatAttachment => ({
  id, name: `${id}.txt`, mediaType: 'text/plain', sizeBytes: 1, sessionId: 's1',
  messageId: null, parseStatus: 'TEXT_EXTRACTED', createdAt: '',
});

const hostRef: ChatTargetRef = {
  type: 'HOST', id: '10', name: 'demo', generation: 1, sourceClusterId: null,
  sourceClusterName: null, membershipRevision: null,
};

const draftResult: WorkflowDraftResultEnvelope = {
  schemaVersion: 1, callId: 'draft-1', toolName: 'createWorkflowDraft',
  result: {
    status: 'SUCCEEDED', code: 'WORKFLOW_DRAFT_CREATED',
    resourceRef: { type: 'workflow', id: '7', versionId: '9' },
    draftId: 9, baseVersion: 0, definitionSha256: 'a'.repeat(64),
  },
};

function history(): ChatContextMessage[] {
  return [
    { id: 1, sessionId: 's1', role: 'user', content: 'question one', attachments: [attachment('a1')], refs: [hostRef], createdAt: '2026-11-18T10:00:00Z' },
    { id: 2, sessionId: 's1', role: 'assistant', content: 'answer one', createdAt: '2026-11-18T10:01:00Z' },
    { id: 3, sessionId: 's1', role: 'user', content: 'question two', attachments: [attachment('a2')], refs: [hostRef], createdAt: '2026-11-18T10:02:00Z' },
    { id: 4, sessionId: 's1', role: 'assistant', content: 'tool answer', createdAt: '2026-11-18T10:03:00Z', segments: [
      { kind: 'text', text: 'tool answer' },
      { kind: 'tool', toolCallId: 't1', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
    ] },
    { id: 5, sessionId: 's1', role: 'user', content: 'question three', attachments: [attachment('a3')], refs: [hostRef], createdAt: '2026-11-18T10:04:00Z' },
    { id: 6, sessionId: 's1', role: 'assistant', content: 'answer three', toolResults: [draftResult], createdAt: '2026-11-18T10:05:00Z' },
    { id: 7, sessionId: 's1', role: 'user', content: 'question four', attachments: [attachment('a4')], refs: [hostRef], createdAt: '2026-11-18T10:06:00Z' },
    { id: 8, sessionId: 's1', role: 'assistant', content: 'answer four', createdAt: '2026-11-18T10:07:00Z' },
  ];
}

const HISTORY_MARKDOWN = ['answer one', 'tool answer', 'answer three', 'answer four'] as const;
/** Only historical rows matter here; the live tail is expected to follow every token. */
const historyMarkdown = () => Object.fromEntries(
  HISTORY_MARKDOWN.map(content => [content, counters.markdownByContent.get(content) ?? 0]),
);

function props(liveReply = createLiveReplyStore().reader): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: history(), loading: true, processDataMap: {}, liveReply, streamingPlan: null,
    streamingStepIndex: 0, streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingHasDelegate: false, isStreaming: true, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 's1', onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onRevertMessage: vi.fn(), onBranchMessage: vi.fn(),
    questionHistory: [{
      id: 'q1', sessionId: 's1', question: 'pick a target', options: ['prod'], multiple: false,
      allowText: false, allowSkip: false, state: 'ANSWERED', version: 1, createdAt: '', expiresAt: '',
      answerValues: ['prod'],
    }],
  };
}

function longHistory(): ChatContextMessage[] {
  return Array.from({ length: 1200 }, (_, index) => ({
    id: index + 1, sessionId: 's1', role: index === 399 ? 'user' : 'background',
    createdAt: '', content: `History ${index + 1}`,
  }));
}

it('does not restore a stale prepend anchor over a return to the tail before scroll delivery', () => {
  const messages = longHistory().slice(0, 100);
  const input = { ...props(), questionHistory: [] };
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    return new DOMRect(0, 0, 640, this.dataset.historyRow ? 120 : 0);
  });
  const view = render(<ChatMessages {...input} messages={messages.slice(50)} hasOlderMessages />);
  const viewport = view.container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  Object.defineProperties(viewport, {
    clientHeight: { value: 600 },
    scrollHeight: { get: () => viewport.querySelectorAll('[data-history-row]').length * 120 },
  });
  fireEvent.scroll(viewport);
  view.rerender(<ChatMessages {...input} messages={messages} />);
  expect(viewport.scrollTop).toBe(6000);
  fireEvent.scroll(viewport);
  expect(viewport.dataset.following).toBe('false');

  viewport.scrollTop = 11400;
  view.rerender(<ChatMessages {...input} messages={[...messages, { ...messages[0], id: 101 }]} />);
  fireEvent.scroll(viewport);
  expect(viewport.dataset.following).toBe('true');
  expect(viewport.scrollTop).toBe(11400);
});

it('windows 1200 rows in both directions and keeps a detached anchor through resize, prepend and live growth', () => {
  const reply = createLiveReplyStore();
  const messages = longHistory();
  const input = { ...props(reply.reader), messages, questionHistory: [], hasOlderMessages: true, onLoadOlderMessages: vi.fn() };
  const heights = new Map<string, number>();
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    const key = this.dataset.historyRow;
    return new DOMRect(0, 0, 640, key ? heights.get(key) ?? 120 : 0);
  });
  const observers = new Set<() => void>();
  vi.stubGlobal('ResizeObserver', class {
    callback: () => void;
    constructor(callback: () => void) { this.callback = callback; }
    observe(element: HTMLElement) { if (element.dataset.historyRow) observers.add(this.callback); }
    unobserve() {}
    disconnect() { observers.delete(this.callback); }
  });
  const view = render(<ChatMessages {...input} />);
  const viewport = view.container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  Object.defineProperties(viewport, { clientHeight: { value: 600 }, scrollHeight: { value: 150_000 } });
  const scroll = (top: number) => {
    viewport.scrollTop = top;
    fireEvent.scroll(viewport);
    expect(viewport.querySelectorAll('article').length).toBeLessThan(80);
  };
  expect(screen.getByText('History 1200')).toBeTruthy();
  expect(screen.queryByText('History 1')).toBeNull();
  scroll(120 * 399 + 35);
  const anchor = screen.getByText('History 400');
  const action = anchor.closest('article')!.querySelector('button')!;
  action.focus();
  heights.set('message:399', 220);
  heights.set('message:401', 260);
  act(() => observers.forEach(callback => callback()));
  expect(viewport.scrollTop).toBe(120 * 399 + 35 + 100);
  scroll(0);
  expect(input.onLoadOlderMessages).toHaveBeenCalledOnce();
  expect(document.activeElement).toBe(action);
  expect(screen.getByText('History 1')).toBeTruthy();
  scroll(145);
  heights.set('message:1201', 350);
  view.rerender(<ChatMessages {...input} hasOlderMessages={false} messages={[
    { ...messages[0], id: 1201, content: 'Earlier page' }, ...messages,
    { ...messages[0], id: 1202, content: 'Later page' },
  ]} />);
  act(() => reply.publish('New live tail', []));
  expect(screen.getByText('New live tail')).toBeTruthy();
  expect(viewport.scrollTop).toBe(145 + 350);
  scroll(120 * 850);
  expect(screen.getByText('History 850')).toBeTruthy();
  expect(screen.queryByText('History 1')).toBeNull();
  scroll(149_400);
  expect(screen.getByText('Later page')).toBeTruthy();
  expect(viewport.dataset.following).toBe('true');
});

it('finds an unmounted public message, keeps a pending tool form, and reverts by the original ID', () => {
  const messages = longHistory();
  messages[1] = { ...messages[1], taskOrigin: 'DELEGATION', content: 'private launch text' };
  messages[2] = { ...messages[2], role: 'assistant', content: '', segments: [
    { kind: 'tool', toolName: 'askUser', toolCallId: 'ask', questionId: 'q1' },
  ] };
  const input = props();
  const question = { ...input.questionHistory![0], state: 'PENDING' as const, allowText: true };
  const view = render(<ChatMessages {...input} loading={false} isStreaming={false} messages={messages}
    pendingQuestions={[question]} />);
  const viewport = view.container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  const draft = screen.getByRole('textbox', { name: 'questions.text' }) as HTMLTextAreaElement;
  fireEvent.change(draft, { target: { value: 'draft' } });
  expect(screen.queryByText('History 400')).toBeNull();
  fireEvent.keyDown(viewport, { key: 'f', ctrlKey: true });
  const search = screen.getByRole('searchbox');
  fireEvent.change(search, { target: { value: 'private launch text' } });
  expect(screen.getByText('0 / 0')).toBeTruthy();
  fireEvent.change(search, { target: { value: 'history 400' } });
  expect(screen.getByText('1 / 1')).toBeTruthy();
  fireEvent.keyDown(search, { key: 'Escape' });
  expect(document.activeElement).toBe(viewport);
  expect(draft.isConnected && draft.value).toBe('draft');
  expect(viewport.querySelectorAll('[data-question-id="q1"]')).toHaveLength(1);
  expect(screen.getByText('History 400')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.revert' }));
  expect(input.onRevertMessage).toHaveBeenCalledWith(400);
});

/**
 * Before WEB-03 every stream token re-rendered all eight historical rows: after 2000 tokens the
 * Markdown counters were 2000 per assistant row (measured on the pre-change implementation).
 * After WEB-03 each historical row renders once and stays at 1 for the whole 2000-token stream.
 */
it('keeps 8 historical rows at 1 render each through a 2000-token stream (before: 2000, after: 1)', () => {
  const reply = createLiveReplyStore();
  const input = props(reply.reader);
  let content = 'token-0 ';
  reply.publish(content, []);
  const view = render(<ChatMessages {...input} />);

  const markdownBefore = historyMarkdown();
  expect(markdownBefore).toEqual({
    'answer one': 1, 'tool answer': 1, 'answer three': 1, 'answer four': 1,
  });
  expect(counters.attachments).toBe(4);
  expect(counters.targetRefs).toBe(4);
  expect(counters.draftCards).toBe(1);
  expect(counters.toolCalls).toBe(1);
  expect(screen.getAllByTestId('attachments')).toHaveLength(4);
  expect(screen.getAllByTestId('target-refs')).toHaveLength(4);
  expect(screen.getByText('pick a target')).toBeTruthy();

  for (let token = 1; token < 2000; token += 1) {
    content += `token-${token} `;
    act(() => reply.publish(content, []));
  }

  // Historical rows must not re-render once per token; all counters stay at their first-render values.
  expect(historyMarkdown()).toEqual(markdownBefore);
  expect(counters.attachments).toBe(4);
  expect(counters.targetRefs).toBe(4);
  expect(counters.draftCards).toBe(1);
  expect(counters.toolCalls).toBe(1);
  // The streaming tail still receives the newest content and renders it as Markdown.
  expect(view.container.textContent).toContain('token-1999');
  expect(counters.markdownByContent.get(content)).toBe(1);
});

it('does not recheck live approval provenance on text-only updates', () => {
  const reply = createLiveReplyStore();
  const input = props(reply.reader);
  const approval = { taskId: 'live', description: 'Awaiting confirmation', status: 'pending' as const };
  const liveApprovals = [approval];
  const matchApproval = vi.spyOn(liveApprovals, 'some');
  const active = { ...input, liveApprovals, pendingApprovals: [approval], streamingRunId: 'run', onDecideQuestion: vi.fn() };
  const view = render(<ChatMessages {...active} />);
  expect(matchApproval).toHaveBeenCalledOnce();
  expect(screen.queryByText('ai.chat.thinking')).toBeNull();

  for (const text of ['Hi', 'Hi there']) {
    act(() => reply.publish(text, []));
  }
  expect(matchApproval).toHaveBeenCalledOnce();
  expect(screen.getByText('Hi there')).toBeTruthy();

  act(() => reply.publish('', []));
  view.rerender(<ChatMessages {...active}
    pendingApprovals={[{ ...approval, taskId: 'snapshot-only' }]} />);
  expect(matchApproval).toHaveBeenCalledTimes(2);
  expect(screen.getByText('ai.chat.thinking')).toBeTruthy();
});

it('keeps rows stable when only callback identity changes and re-renders only the copied row', async () => {
  const input = props();
  const firstCopy = vi.fn();
  const latestCopy = vi.fn();
  input.onCopyMessage = firstCopy;
  const view = render(<ChatMessages {...input} />);
  const markdownBefore = historyMarkdown();
  const attachmentsBefore = counters.attachments;
  const targetRefsBefore = counters.targetRefs;

  // A new parent callback must not invalidate memoized rows; the ref keeps the action current.
  view.rerender(<ChatMessages {...input} onCopyMessage={latestCopy} />);
  expect(historyMarkdown()).toEqual(markdownBefore);
  expect(counters.attachments).toBe(attachmentsBefore);
  expect(counters.targetRefs).toBe(targetRefsBefore);

  fireEvent.contextMenu(screen.getByText('question one'));
  fireEvent.click(await screen.findByRole('menuitem', { name: 'chat.copy' }));
  expect(firstCopy).not.toHaveBeenCalled();
  expect(latestCopy).toHaveBeenCalledWith('question one');
  // Only the copied user row re-renders for its "copied" label; the other rows stay put.
  expect(counters.attachments).toBe(attachmentsBefore + 1);
  expect(counters.targetRefs).toBe(targetRefsBefore + 1);
  expect(historyMarkdown()).toEqual(markdownBefore);
});
