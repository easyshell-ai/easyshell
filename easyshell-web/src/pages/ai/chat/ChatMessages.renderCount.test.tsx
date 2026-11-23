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
    onConfirmPlan: vi.fn(), onRejectPlan: vi.fn(), checkpointSteps: new Set(),
    onApproveCheckpoint: vi.fn(), onRejectCheckpoint: vi.fn(), onRevertMessage: vi.fn(), onBranchMessage: vi.fn(),
    questionHistory: [{
      id: 'q1', sessionId: 's1', question: 'pick a target', options: ['prod'], multiple: false,
      allowText: false, allowSkip: false, state: 'ANSWERED', version: 1, createdAt: '', expiresAt: '',
      answerValues: ['prod'],
    }],
  };
}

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
