import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import Transcript from './ChatMessages';
import request from '../../../api/request';
import { showPendingObjective } from '../../../utils/chatBackground';
import type { AiChatMessage } from '../../../types';
import { createLiveReplyStore } from './liveReplyStore';
import type { AiChatCompaction, StreamSegment } from './types';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('./components', async importOriginal => ({
  ...(await importOriginal<typeof import('./components')>()),
  ToolCallView: ({ toolName, approval, shellInvocation }: React.ComponentProps<typeof import('./components').ToolCallView>) => (
    <div data-testid="tool-call" data-inline-approval={approval ? `${approval.taskId}:${approval.status}` : ''}
      data-execution={shellInvocation ? `${shellInvocation.dispatchedTaskId}:${shellInvocation.executionStatus}` : undefined}>{toolName}</div>
  ),
  ApprovalCard: ({ approval, onApprove, onReject, loading }: {
    approval: { taskId: string; status: string };
    onApprove: (taskId: string) => void;
    onReject: (taskId: string) => void;
    loading?: boolean;
  }) => <div data-testid={`approval-${approval.taskId}`} data-loading={String(!!loading)}>
    <span>{approval.status}</span>
    {approval.status === 'pending' && <>
      <button onClick={() => onApprove(approval.taskId)}>approve</button>
      <button onClick={() => onReject(approval.taskId)}>reject</button>
    </>}
  </div>,
}));
beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals(); });
type TestProps = Omit<React.ComponentProps<typeof Transcript>, 'liveReply' | 'streamingHasDelegate'> & {
  streamingContent: string;
  streamingSegments: StreamSegment[];
  reasoningActive?: boolean;
};
function ChatMessages({ streamingContent, streamingSegments, reasoningActive, ...props }: TestProps) {
  const snapshot = { content: streamingContent, segments: streamingSegments, reasoningActive };
  return <Transcript {...props} liveReply={{ getSnapshot: () => snapshot, subscribe: () => () => {} }}
    streamingHasDelegate={streamingSegments.some(segment => segment.kind === 'tool' && segment.call.toolName === 'delegateTask')} />;
}

function props(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [
      { id: 1, sessionId: 'source', role: 'user', content: 'password=secret', createdAt: '' },
      { id: 2, sessionId: 'source', role: 'assistant', content: 'done', createdAt: '' },
    ], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingSegments: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'source', onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onRevertMessage: vi.fn(), onBranchMessage: vi.fn(),
  };
}

const thinking = 'ai.chat.thinking';

it('labels only the matching assistant reply with its confirmed model, including live and reopened operations chats', () => {
  const input = props();
  const setup = 'ops_config_test';
  const incident = 'ops_incident_test';
  const messages: AiChatMessage[] = [
    { ...input.messages[0], sessionId: setup, actualModel: 'untrusted-input' },
    { ...input.messages[1], sessionId: setup, actualModel: 'setup-model' },
    { ...input.messages[1], id: 3, sessionId: setup, content: 'Later reply', actualModel: 'follow-up-model' },
  ];
  const view = render(<ChatMessages {...input} currentSessionId={setup} messages={messages} />);
  expect(screen.getByText('setup-model').closest('article')?.textContent).toContain('done');
  expect(screen.getByText('follow-up-model').closest('article')?.textContent).toContain('Later reply');
  expect(screen.queryByText('untrusted-input')).toBeNull();
  view.rerender(<ChatMessages {...input} currentSessionId={incident} messages={messages} opsIncident />);
  expect(screen.queryByText('setup-model')).toBeNull();
  const reply = createLiveReplyStore();
  view.rerender(<Transcript {...input} currentSessionId={incident} messages={[]} opsIncident loading
    liveReply={reply.reader} streamingHasDelegate={false} />);
  act(() => reply.publish('', [], false, 'incident-model'));
  expect(screen.getByText('incident-model').closest('.workspace-live-reply')).toBeTruthy();
  view.rerender(<ChatMessages {...input} currentSessionId={setup} messages={messages} />);
  expect(screen.getByText('setup-model')).toBeTruthy();
  expect(screen.queryByText('incident-model')).toBeNull();
  view.rerender(<ChatMessages {...input} currentSessionId={setup}
    messages={[{ ...messages[1], actualModel: undefined, processData: '{"model":"guess"}' }]} />);
  expect(screen.queryByText('setup-model')).toBeNull();
  expect(screen.queryByText('guess')).toBeNull();
});

it('shows facts without an assistant body in both the stream and persisted history', () => {
  const input = props();
  const segment = { kind: 'facts' as const, facts: { sections: [{ header: [{ code: 'form_ready', fields: [] }], rows: [] }] } };
  const view = render(<ChatMessages {...input} loading streamingSegments={[segment]} />);
  expect(screen.getByText('chatFacts.form_ready')).toBeTruthy();
  const messages = [{ ...input.messages[1], content: '', segments: [segment] }];
  view.rerender(<ChatMessages {...input} messages={messages} trustedContextMessages={new Set(messages)} />);
  expect(screen.getAllByText('chatFacts.form_ready')).toHaveLength(1);
});

it('renders a subagent result as labeled plain text without author actions, tools or evidence', () => {
  const input = props();
  const body = '@record:ops:42 [Inspect](https://example.test)\n<button>Run</button>';
  const content = `${body}\npassword=secret`;
  input.messages[0].content = content;
  input.messages.push({
    id: 3, sessionId: 'source', role: 'background', content, createdAt: '',
    segments: [{ kind: 'tool', toolCallId: 'ignored', toolName: 'executeScript' }],
  });
  const read = vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: { items: [] } });
  render(<ChatMessages {...input} trustedContextMessages={new Set(input.messages)} />);

  const report = screen.getByRole('article', { name: 'workspace.subagentResult' });
  expect(within(report).getByText('workspace.subagentResult')).toBeTruthy();
  expect(report.matches('.workspace-user-message, .workspace-assistant-message')).toBe(false);
  expect(report.querySelector('.workspace-message-body')?.textContent).toBe(`${body}\npassword=***`);
  expect(report.querySelector('a, button, .workspace-message-actions, [data-testid="tool-call"]')).toBeNull();
  expect(fireEvent.contextMenu(report)).toBe(true);
  expect(screen.getAllByRole('button', { name: 'workspace.context.revert' })).toHaveLength(1);
  expect(read).not.toHaveBeenCalled();
});

it('shows only literal operations objectives and distinguishes task inputs from reports', () => {
  const input = props();
  const text = '@record:ops:42 [Inspect](https://example.test)\n<button>Run</button>';
  const task: AiChatMessage = {
    id: 1, sessionId: 'source', role: 'background', taskOrigin: 'OPS_CONFIGURE', createdAt: '',
    content: `${text}\npassword=secret`, segments: [{ kind: 'tool', toolName: 'executeScript' }],
  };
  const messages: AiChatMessage[] = [task,
    { ...task, id: 2, taskOrigin: 'DELEGATION', content: '' },
    { ...task, id: 3, taskOrigin: 'UNKNOWN', content: 'internal instructions' },
    { ...task, id: 4, taskOrigin: null, content: 'Report' },
    { ...task, id: 5, taskOrigin: 'OPS_MANUAL' },
  ];
  render(<ChatMessages {...input} messages={messages} trustedContextMessages={new Set(messages)} />);

  for (const name of ['workspace.taskOrigin.opsConfigure', 'workspace.taskOrigin.opsManual']) {
    const objective = screen.getByRole('article', { name });
    expect(objective.querySelector('.workspace-message-body')?.textContent).toBe(`${text}\npassword=***`);
  }
  for (const name of ['workspace.taskOrigin.delegation', 'workspace.taskOrigin.unknown']) {
    expect(screen.getByRole('article', { name }).textContent).toBe(name);
  }
  expect(within(screen.getByRole('article', { name: 'workspace.subagentResult' })).getByText('Report')).toBeTruthy();
  for (const row of screen.getAllByRole('article')) {
    expect(row.querySelector('a, button, .workspace-message-actions, [data-testid="tool-call"]')).toBeNull();
    expect(fireEvent.contextMenu(row)).toBe(true);
  }
});

it.each(['OPS_CONFIGURE', 'OPS_MANUAL'] as const)('hides the pending objective only for visible %s input in this session', taskOrigin => {
  const task: AiChatMessage = { id: 1, sessionId: 'source', role: 'background', taskOrigin,
    content: 'Monitor disk', createdAt: '' };
  expect(showPendingObjective([task], 'source')).toBe(false);
  expect(showPendingObjective([], 'source')).toBe(true);
  expect(showPendingObjective([{ ...task, content: '' }], 'source')).toBe(true);
  expect(showPendingObjective([{ ...task, taskOrigin: null }], 'source')).toBe(true);
  expect(showPendingObjective([{ ...task, role: 'user', taskOrigin: null }], 'source')).toBe(true);
  expect(showPendingObjective([{ ...task, taskOrigin: 'OPS_INCIDENT' }], 'source')).toBe(true);
  expect(showPendingObjective([task], 'another')).toBe(true);
  expect(showPendingObjective([{ ...task, sourceSessionId: 'parent' }], 'source')).toBe(true);
});

it('queries inherited answers in the active branch and provisional answers only by verified run ID', async () => {
  const input = props();
  const branch = 'branch';
  const provisional = { ...input.messages[1], id: Date.now(), sessionId: branch, content: 'Local answer' };
  const messages = [...input.messages, provisional];
  const trusted = new Set(input.messages);
  const read = vi.spyOn(request, 'get').mockResolvedValue({ code: 200, data: { items: [] } });
  try {
    const view = render(<ChatMessages {...input} currentSessionId={branch} messages={messages} trustedContextMessages={trusted} />);
    expect(read).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'Sources and tools' }));
    expect(await screen.findByText('No sources were recorded for this reply.')).toBeTruthy();
    expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/branch/evidence',
      expect.objectContaining({ params: { messageId: 2 } }));
    view.rerender(<ChatMessages {...input} currentSessionId={branch} messages={messages} trustedContextMessages={trusted}
      terminalReply={{ sessionId: branch, message: provisional, runId: 'server-run' }} />);
    expect(read).toHaveBeenLastCalledWith('/v1/ai/chat/sessions/branch/evidence',
      expect.objectContaining({ params: { runId: 'server-run' } }));
    expect(read).toHaveBeenCalledTimes(2);
  } finally {
    read.mockRestore();
  }
});

const receiptResponse = { code: 200, data: { items: [
  { kind: 'ACTION', value: { domain: 'SECURITY_SCAN', status: 'COMPLETED', ref: 'security_scan:83', canStop: false, coverage: 'COMPLETE' } },
  { kind: 'TRACE', value: { iteration: 7, called: ['scan'] } },
] } };

it('recovers only the receipt under a persisted question after cancellation, leaving live and terminal output to the run', async () => {
  const input = props();
  const messages = [{ ...input.messages[0], content: 'Investigate' }];
  const transcript = { ...input, messages, trustedContextMessages: new Set(messages) };
  const read = vi.spyOn(request, 'get').mockResolvedValue(receiptResponse);
  const view = render(<ChatMessages {...transcript} loadingMessages />);
  view.rerender(<ChatMessages {...transcript} isStreaming />);
  view.rerender(<ChatMessages {...transcript} loading streamingRunId="run-1" streamingContent="Looking" />);
  expect(screen.getAllByRole('button', { name: /Sources and tools/ })).toHaveLength(1);
  expect(read).not.toHaveBeenCalled();
  view.rerender(<ChatMessages {...transcript} terminalReply={{ sessionId: 'source', runId: 'run-1' }} />);
  expect(await screen.findByRole('button', { name: /Security scans #83/ })).toBeTruthy();
  expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/source/evidence',
    expect.objectContaining({ params: { runId: 'run-1' } }));

  view.rerender(<ChatMessages {...transcript} />);
  const toggle = await screen.findByRole('button', { name: /Security scans #83/ });
  expect(screen.getByText('Investigate').closest('article')?.nextElementSibling?.contains(toggle)).toBe(true);
  fireEvent.click(toggle);
  expect(screen.getByRole('link', { name: 'View investigation (read-only)' }).getAttribute('href'))
    .toBe('/security/scans/83?view=evidence');
  expect(screen.queryByText(/Step 7/)).toBeNull();
  expect(read).toHaveBeenCalledTimes(2);
  expect(read).toHaveBeenLastCalledWith('/v1/ai/chat/sessions/source/evidence',
    expect.objectContaining({ params: { messageId: 1 } }));
});

it('uses full context turn boundaries across page slices and loads only unanswered users and the latest answer', async () => {
  const input = props();
  const [question, answer] = input.messages;
  const history = Array.from({ length: 10 }, (_, i) => [
    { ...question, id: i * 3 + 1 }, { ...answer, id: i * 3 + 2, role: 'tool' as const }, { ...answer, id: i * 3 + 3 },
  ]).flat();
  const cancelled = { ...question, id: 31, content: 'Cancelled turn' };
  const messages = [...history, cancelled, { ...question, id: 32 }, { ...answer, id: 33 }];
  const trustedContextMessages = new Set(messages);
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(receiptResponse)
    .mockResolvedValue({ code: 200, data: { items: [] } });
  const view = render(<ChatMessages {...input} messages={[messages[31]]} trustedContextMessages={trustedContextMessages} hasOlderMessages />);
  expect(read).not.toHaveBeenCalled();
  view.rerender(<ChatMessages {...input} messages={messages.slice(-3)} trustedContextMessages={trustedContextMessages} hasOlderMessages />);
  const toggle = await screen.findByRole('button', { name: /Security scans #83/ });
  fireEvent.click(toggle);
  view.rerender(<ChatMessages {...input} messages={messages.slice(-3)} trustedContextMessages={trustedContextMessages} loadingOlderMessages />);
  view.rerender(<ChatMessages {...input} messages={messages} trustedContextMessages={new Set(messages)} />);
  expect(screen.getByRole('button', { name: /Security scans #83/, expanded: true })).toBe(toggle);
  expect(read.mock.calls.map(([, config]) => config?.params)).toEqual([{ messageId: 31 }, { messageId: 33 }]);
});

it('never probes pending, inherited, foreign, invalid or untrusted user identities', () => {
  const input = props();
  const user = input.messages[0];
  const pending = { ...user, id: -1, pendingState: 'sending' as const, submittedAt: 0, baselineMessageIds: [] };
  const messages = [
    { ...user, sourceSessionId: 'parent' }, { ...user, id: 2, sessionId: 'other' }, { ...user, id: 3, toolName: 'scan' },
    { ...user, id: Number.MAX_SAFE_INTEGER + 1 }, { ...user, id: 0 }, { ...pending, id: 4 },
  ];
  const read = vi.spyOn(request, 'get').mockResolvedValue(receiptResponse);
  const view = render(<ChatMessages {...input} messages={[user]} />);
  view.rerender(<ChatMessages {...input} messages={[...messages, { ...user, id: 5 }]}
    trustedContextMessages={new Set([...messages, { ...user, id: 5 }, pending])} pendingMessages={[pending]} />);
  expect(read).not.toHaveBeenCalled();
});

it('aborts an unanswered lookup on session change and hands off to an answer when it arrives', async () => {
  const input = props();
  const question = input.messages[0];
  let release!: (response: typeof receiptResponse) => void;
  const read = vi.spyOn(request, 'get').mockImplementationOnce(() => new Promise(resolve => { release = resolve; }))
    .mockResolvedValueOnce({ code: 200, data: { items: [] } }).mockResolvedValueOnce(receiptResponse);
  const view = render(<ChatMessages {...input} messages={[question]} trustedContextMessages={new Set([question])} />);
  const signal = read.mock.calls[0][1]?.signal;
  const other = input.messages.map(message => ({ ...message, sessionId: 'other' }));
  view.rerender(<ChatMessages {...input} currentSessionId="other" messages={[other[0]]}
    trustedContextMessages={new Set([other[0]])} terminalReply={{ sessionId: 'source', runId: 'previous' }} />);
  expect(signal?.aborted).toBe(true);
  await act(async () => release(receiptResponse));
  expect(screen.queryByRole('button', { name: /Sources and tools/ })).toBeNull();
  view.rerender(<ChatMessages {...input} currentSessionId="other" messages={other} trustedContextMessages={new Set(other)} />);
  const toggle = await screen.findByRole('button', { name: /Security scans #83/ });
  expect(toggle.closest('.workspace-assistant-message')).toBeTruthy();
  expect(read.mock.calls.map(([path, config]) => [path, config?.params])).toEqual([
    ['/v1/ai/chat/sessions/source/evidence', { messageId: 1 }],
    ['/v1/ai/chat/sessions/other/evidence', { messageId: 1 }],
    ['/v1/ai/chat/sessions/other/evidence', { messageId: 2 }],
  ]);
});

it('shows investigation progress after tool evidence and a terminal timeout without a live spinner', () => {
  const input = { ...props(), currentSessionId: 'opaque-timeout-fixture', opsIncident: true };
  const view = render(<ChatMessages {...input} loading
    streamingSegments={[{ kind: 'tool', call: { toolName: 'readOpsIncident', toolArgs: '{}' } }]} />);
  expect(screen.getByText('workspace.investigationRunning')).toBeTruthy();
  expect(screen.getByTestId('tool-call')).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading reasoningActive
    streamingSegments={[{ kind: 'tool', call: { toolName: 'readOpsIncident', toolArgs: '{}' } }]} />);
  expect(screen.getByRole('status').textContent).toBe('workspace.investigationRunning');
  expect(screen.getByTestId('tool-call')).toBeTruthy();
  const failure = { sessionId: input.currentSessionId, runId: 'r', status: 'FAILED' as const, errorCode: 'MODEL_STREAM_TIMEOUT' };
  view.rerender(<ChatMessages {...input} runState={{ ...failure, finalized: false }} />);
  expect(screen.queryByText('errors.MODEL_STREAM_TIMEOUT')).toBeNull();
  view.rerender(<ChatMessages {...input} runState={{ ...failure, sessionId: 'other' }} />);
  expect(screen.queryByText('errors.MODEL_STREAM_TIMEOUT')).toBeNull();
  view.rerender(<ChatMessages {...input} runState={failure} />);
  expect(screen.getByText('workspace.investigationFailed')).toBeTruthy();
  expect(screen.getByText('errors.MODEL_STREAM_TIMEOUT')).toBeTruthy();
  expect(screen.queryByText('workspace.investigationRunning')).toBeNull();
});

it('announces the initial wait outside the busy reply, then clears it when the run is no longer loading', () => {
  const input = { ...props(), messages: [] };
  const view = render(<ChatMessages {...input} />);
  const status = screen.getByRole('status');
  expect(status.textContent).toBe('');
  view.rerender(<ChatMessages {...input} loading />);
  expect(screen.getByRole('status')).toBe(status);
  expect(within(status).getByText(thinking)).toBeTruthy();
  expect(status.closest('[aria-busy="true"]')).toBeNull();
  expect(status.querySelector('.typing-dots')?.getAttribute('aria-hidden')).toBe('true');
  expect(view.container.querySelector('.workspace-message[aria-busy="true"]')).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading liveReplySelected={false} />);
  expect(screen.queryByText(thinking)).toBeNull();
  view.rerender(<ChatMessages {...input} />);
  expect(screen.queryByText(thinking)).toBeNull();
  expect(view.container.querySelector('.workspace-message[aria-busy="true"]')).toBeNull();
});

it('uses only progress from the rendered content path, not whitespace or a bare delegation marker', () => {
  const input = props();
  const delegate = { kind: 'tool' as const, call: { toolName: 'delegateTask', toolArgs: '{}' } };
  const fallbackTool = { toolName: 'listHosts', toolArgs: '{}' };
  const blank = { kind: 'text' as const, text: ' \n\t' };
  const view = render(<ChatMessages {...input} loading streamingContent={blank.text} />);
  expect(screen.getByText(thinking)).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading streamingContent="unused answer" streamingToolCalls={[fallbackTool]}
    streamingSegments={[blank, delegate]} />);
  expect(screen.getByText(thinking)).toBeTruthy();
  expect(screen.queryByText('unused answer')).toBeNull();
  expect(screen.queryByText('listHosts')).toBeNull();
  view.rerender(<ChatMessages {...input} loading streamingSegments={[{ kind: 'text', text: 'live answer' }]} />);
  expect(screen.getByText('live answer')).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading streamingSegments={[{ kind: 'tool', call: fallbackTool }]} />);
  expect(screen.getByTestId('tool-call').textContent).toBe('listHosts');
  expect(screen.queryByText(thinking)).toBeNull();
  view.rerender(<ChatMessages {...input} loading streamingToolCalls={[fallbackTool]} />);
  expect(screen.getByText('listHosts')).toBeTruthy();
  expect(screen.queryByText(thinking)).toBeNull();
});

it.each(['fallback', 'segments'] as const)('uses actual Markdown output in the %s wait slot', path => {
  const input = props();
  function reply(content: string) {
    return <ChatMessages {...input} loading streamingContent={content}
      streamingSegments={path === 'segments' ? [{ kind: 'text', text: content }] : []} />;
  }
  const view = render(reply('[ref]: /docs'));
  const output = () => view.container.querySelector('.workspace-live-reply > .markdown-container');
  expect(output()).not.toBeNull();
  expect(output()?.matches(':empty')).toBe(true);
  expect(screen.getByText(thinking)).toBeTruthy();
  expect(view.container.querySelector('.workspace-live-reply + .workspace-reply-status')).toBe(screen.getByRole('status'));

  // Verify what the real renderer emits; Chromium covers the cue's CSS visibility.
  view.rerender(reply('#'));
  expect(output()?.querySelector('h2:empty')).toBeTruthy();
  expect(output()?.matches(':empty')).toBe(false);
  view.rerender(reply('# Heading text'));
  expect(output()?.querySelector('h2')?.textContent).toBe('Heading text');
  // A rule still counts with no text, even alongside an empty heading.
  view.rerender(reply('#\n\n***'));
  expect(output()?.querySelector('h2:empty + hr')).toBeTruthy();
  expect(output()?.textContent?.trim()).toBe('');
  view.rerender(reply('<div>escaped content</div>'));
  expect(output()?.childElementCount).toBe(0);
  expect(output()?.textContent).toBe('<div>escaped content</div>');
  expect(output()?.matches(':empty')).toBe(false);
});

it('replaces the initial wait with an actual plan or agent header, not a hidden step description', () => {
  const input = props();
  const view = render(<ChatMessages {...input} loading streamingStepDescription="hidden step" />);
  expect(screen.getByText(thinking)).toBeTruthy();
  expect(screen.queryByText('hidden step')).toBeNull();
  view.rerender(<ChatMessages {...input} loading streamingAgent="executor" />);
  expect(screen.getByText('executor')).toBeTruthy();
  expect(screen.queryByText(thinking)).toBeNull();
  view.rerender(<ChatMessages {...input} loading streamingPlan={{ summary: 'live plan', steps: [] }} />);
  expect(screen.getByText('live plan')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'ai.chat.confirm_plan' })).toBeNull();
  expect(screen.queryByRole('button', { name: 'ai.chat.reject_plan' })).toBeNull();
  expect(screen.queryByText(thinking)).toBeNull();
});


it('keeps another conversation pending approvals out of the current decision dock', () => {
  const callbacks = props();
  callbacks.pendingApprovals = [{
    taskId: 'task_foreign', sessionId: 'other-session', description: 'run elsewhere',
    status: 'pending', createdAt: '2026-11-18T10:01:00',
  }];
  const view = render(<ChatMessages {...callbacks} />);
  expect(screen.queryByTestId('approval-task_foreign')).toBeNull();
  expect(view.container.querySelector('.workspace-shell-approval-dock')).toBeNull();
});

it('anchors a decided approval to its live tool call instead of stacking it above the reply', () => {
  const callbacks = props();
  const call = { toolCallId: 'call-live-1', toolName: 'executeScript', toolArgs: '{"cmd":"true"}' };
  const approval = {
    taskId: 'task_live', sessionId: 'source', runId: 'suspended-run',
    toolCallId: 'call-live-1', description: 'run it', status: 'approved' as const,
    createdAt: '2026-11-18T10:01:00',
  };
  callbacks.streamingToolCalls = [call];
  callbacks.liveApprovals = [approval];
  callbacks.pendingApprovals = [approval];
  const view = render(<ChatMessages {...callbacks} loading isStreaming
    streamingSegments={[{ kind: 'tool', call, approvalTaskId: 'task_live' }]} />);
  expect(view.container.querySelector('[data-approval-task-id="task_live"]')).toBeNull();
  expect(screen.getByTestId('tool-call').getAttribute('data-inline-approval')).toBe('task_live:approved');
});

it.each([
  ['The AI has called `read` 3 times with the same arguments. It may be stuck in a loop. Continue or stop?', ['Continue', 'Stop']],
  ['AI 已经第 3 次用同样的参数调用 `read`，可能陷入了循环。继续还是停止？', ['继续', '停止']],
])('preserves stored question text and options even when they resemble retired prompts', (question, options) => {
  const input = props();
  const item = {
    id: 'repeat', sessionId: input.currentSessionId, question, options,
    multiple: false, allowText: false, allowSkip: false, state: 'PENDING' as const, version: 1, createdAt: '', expiresAt: '',
  };
  const decide = vi.fn().mockResolvedValue(true);
  render(<ChatMessages {...input} pendingQuestions={[item]} onDecideQuestion={decide} />);
  const code = screen.getByText('read', { selector: 'code' });
  expect(code.closest('.workspace-question-text')?.textContent).toBe(question.replaceAll('`', ''));
  expect(screen.queryByRole('textbox', { name: 'questions.text' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: options[1] }));
  fireEvent.click(screen.getByRole('button', { name: 'questions.submit' }));
  expect(decide).toHaveBeenCalledWith('repeat', { action: 'ANSWER', values: [options[1]], text: undefined, expectedVersion: 1 });
});

it('ignores snapshot-only approval cards and questions from older runs of the same session', () => {
  const input = props();
  const approval = { taskId: 'approval', description: 'Approve?', status: 'pending' as const, canConfirm: true };
  const question = {
    id: 'question', sessionId: input.currentSessionId, runId: 'prior', question: 'Need input?', options: ['yes'],
    multiple: false, allowText: false, allowSkip: true, state: 'PENDING' as const, version: 1, createdAt: '', expiresAt: '',
  };
  const onDecideQuestion = vi.fn();
  const view = render(<ChatMessages {...input} loading pendingQuestions={[question]} pendingApprovals={[approval]}
    onDecideQuestion={onDecideQuestion} />);
  expect(screen.getByText('Need input?')).toBeTruthy();
  expect(screen.getByTestId('approval-approval')).toBeTruthy();
  expect(screen.getByText(thinking)).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading streamingRunId="current" pendingQuestions={[question]}
    pendingApprovals={[approval]} onDecideQuestion={onDecideQuestion} />);
  expect(screen.getByText(thinking)).toBeTruthy();
  view.rerender(<ChatMessages {...input} loading streamingRunId="current" pendingQuestions={[{ ...question, runId: 'current' }]}
    pendingApprovals={[approval]} onDecideQuestion={onDecideQuestion} />);
  expect(screen.getByRole('button', { name: 'questions.skip' })).toBeTruthy();
  expect(screen.queryByText(thinking)).toBeNull();
  view.rerender(<ChatMessages {...input} loading liveApprovals={[approval]} pendingApprovals={[approval]} />);
  expect(screen.getByRole('button', { name: 'approve' })).toBeTruthy();
  expect(screen.queryByText(thinking)).toBeNull();
  view.rerender(<ChatMessages {...input} loading liveApprovals={[approval]} pendingApprovals={[approval]}
    approvalHistory={[{ taskId: 'approval', name: 'Approve?', approvalStatus: 'approved', state: 'SUCCESS' }]} />);
  expect(screen.queryByRole('button', { name: 'approve' })).toBeNull();
  expect(screen.getByText(thinking)).toBeTruthy();
});

it('replaces the wait with the live platform operation card', () => {
  render(<ChatMessages {...props()} loading onPlatformOperation={vi.fn()}
    pendingPlatformOperations={[{ operationId: 'op', action: 'CREATE_CLUSTER', target: 'edge', name: 'edge' }]} />);
  expect(screen.getByRole('button', { name: 'workspace.platformOperation.confirm' })).toBeTruthy();
  expect(screen.queryByText(thinking)).toBeNull();
});
it('offers BEFORE for user messages and THROUGH for completed assistant replies without mutating history', async () => {
  const callbacks = props();
  render(<ChatMessages {...callbacks} />);
  const more = () => screen.getAllByRole('button', { name: 'workspace.messageMore' });
  const openMenu = () => {
    const menus = document.querySelectorAll<HTMLElement>('.ant-dropdown:not(.ant-dropdown-hidden):not(.ant-dropdown-leave)');
    const visible = Array.from(document.querySelectorAll<HTMLElement>('.ant-dropdown'))
      .filter(node => !node.classList.contains('ant-dropdown-hidden')
        && !Array.from(node.classList).some(name => name.startsWith('ant-slide-up-leave')));
    return within(visible[visible.length - 1] || menus[menus.length - 1] || document.body);
  };
  const choose = async (name: string) => { fireEvent.click(await openMenu().findByRole('menuitem', { name })); };
  fireEvent.click(more()[0]);
  await choose('workspace.context.branchBefore');
  expect(callbacks.onBranchMessage).toHaveBeenCalledWith(1, 'BEFORE');
  fireEvent.click(more()[1]);
  await choose('workspace.context.branchThrough');
  expect(callbacks.onBranchMessage).toHaveBeenCalledWith(2, 'THROUGH');
  fireEvent.click(more()[0]);
  await choose('workspace.context.revert');
  expect(callbacks.onRevertMessage).toHaveBeenCalledWith(1);
  expect(callbacks.messages).toHaveLength(2);
  fireEvent.click(more()[0]);
  await choose('chat.copy');
  expect(callbacks.onCopyMessage).toHaveBeenCalledWith('password=***');
});
it.each([{ loading: true }, { isStreaming: true }, { contextActionsDisabled: true }])('disables mutations for active or read-only conversations: %j', async state => {
  const callbacks = props();
  render(<ChatMessages {...callbacks} {...state} />);
  for (const name of ['branchBefore', 'revert']) {
    fireEvent.click(screen.getAllByRole('button', { name: 'workspace.messageMore' })[0]);
    const visible = Array.from(document.querySelectorAll<HTMLElement>('.ant-dropdown'))
      .filter(node => !node.classList.contains('ant-dropdown-hidden')
        && !Array.from(node.classList).some(value => value.startsWith('ant-slide-up-leave')));
    fireEvent.click(await within(visible[visible.length - 1] || document.body).findByRole('menuitem', { name: `workspace.context.${name}` }));
  }
  expect(callbacks.onBranchMessage).not.toHaveBeenCalled();
  expect(callbacks.onRevertMessage).not.toHaveBeenCalled();
});
it('does not offer THROUGH for an assistant envelope followed by another assistant', async () => {
  const callbacks = props();
  callbacks.messages.splice(1, 0, { id: 3, sessionId: 'source', role: 'assistant', content: 'intermediate', createdAt: '' });
  render(<ChatMessages {...callbacks} />);
  fireEvent.click(screen.getAllByRole('button', { name: 'workspace.messageMore' })[1]);
  const visible = Array.from(document.querySelectorAll<HTMLElement>('.ant-dropdown'))
    .filter(node => !node.classList.contains('ant-dropdown-hidden')
      && !Array.from(node.classList).some(value => value.startsWith('ant-slide-up-leave')));
  const menu = within(visible[visible.length - 1] || document.body);
  expect(await menu.findByRole('menuitem', { name: 'chat.copy' })).toBeTruthy();
  expect(menu.queryByRole('menuitem', { name: 'workspace.context.branchThrough' })).toBeNull();
});
it('opens the same actions from the message context menu', async () => {
  const callbacks = props();
  render(<ChatMessages {...callbacks} />);
  fireEvent.contextMenu(screen.getByText('password=***'));
  expect(await screen.findByRole('menuitem', { name: 'chat.copy' })).toBeTruthy();
  expect(screen.getByRole('menuitem', { name: 'workspace.context.revert' })).toBeTruthy();
});

it('folds only consecutive tool calls and places the child-agent line after delegation', () => {
  const call = (toolCallId: string, toolName: string) => ({ toolCallId, toolName, toolArgs: '{}' });
  const callbacks = props();
  callbacks.loading = true;
  callbacks.isStreaming = true;
  callbacks.streamingSegments = [
    { kind: 'text', text: 'start' },
    { kind: 'tool', call: call('1', 'listHosts') },
    { kind: 'tool', call: call('2', 'getTaskDetail') },
    { kind: 'text', text: 'middle' },
    { kind: 'tool', call: call('3', 'executeScript') },
    { kind: 'tool', call: call('4', 'delegateTask') },
  ];
  const view = render(<ChatMessages {...callbacks} childSessions={<div data-testid="child-line" />} />);
  expect(view.container.querySelectorAll('.workspace-tool-group')).toHaveLength(1);
  expect(screen.getAllByTestId('tool-call').map(node => node.textContent)).toEqual(['executeScript']);
  expect(screen.getByTestId('child-line')).toBeTruthy();
  const text = view.container.textContent || '';
  expect(text.indexOf('start')).toBeLessThan(text.indexOf('middle'));
  expect(text.indexOf('middle')).toBeLessThan(text.indexOf('executeScript'));
  const childLine = screen.getByTestId('child-line');
  expect(screen.getByTestId('tool-call').compareDocumentPosition(childLine) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

it('renders completed turn segments in order and keeps the child line below delegation', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'inspect', createdAt: '2026-11-18T10:00:00Z' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'after', createdAt: '2026-11-18T10:01:00Z',
      segments: [
        { kind: 'text', text: 'start' },
        { kind: 'tool', toolCallId: 't1', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
        { kind: 'tool', toolCallId: 't2', toolName: 'getHostMetrics', toolArgs: '{}', toolResult: 'ok' },
        { kind: 'text', text: 'middle' },
        { kind: 'tool', toolCallId: 't3', toolName: 'executeScript', toolArgs: '{}', toolResult: 'ok' },
        { kind: 'tool', toolCallId: 't4', toolName: 'delegateTask', toolArgs: '{}', toolResult: '{"childSessionId":"child"}' },
        { kind: 'text', text: 'after' },
      ] },
    { id: 3, sessionId: 'source', role: 'user', content: 'next request', createdAt: '2026-11-18T10:02:00Z' },
    { id: 4, sessionId: 'source', role: 'assistant', content: 'new answer', createdAt: '2026-11-18T10:03:00Z' },
  ];
  const view = render(<ChatMessages {...callbacks} childSessions={<div data-testid="child-line" />} />);
  expect(view.container.querySelectorAll('.workspace-tool-group')).toHaveLength(1);
  expect(screen.getByTestId('tool-call').textContent).toBe('executeScript');
  const text = view.container.textContent || '';
  expect(text.indexOf('start')).toBeLessThan(text.indexOf('middle'));
  expect(text.indexOf('middle')).toBeLessThan(text.indexOf('executeScript'));
  const childLine = screen.getByTestId('child-line');
  const execute = screen.getByTestId('tool-call');
  const nextRequest = screen.getByText('next request');
  expect(execute.compareDocumentPosition(childLine) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(childLine.compareDocumentPosition(nextRequest) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(childLine.compareDocumentPosition(screen.getByText('after')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

it('renders plain, segmented and streaming assistant text through MarkdownContent', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'question', createdAt: '' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'plain **answer**', createdAt: '' },
    { id: 3, sessionId: 'source', role: 'assistant', content: 'segmented', createdAt: '', segments: [
      { kind: 'text', text: 'segment `token=segment-secret`' },
      { kind: 'tool', toolCallId: 't1', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
    ] },
  ];
  const view = render(<ChatMessages {...callbacks} loading streamingContent="stream **tail**" />);
  expect(Array.from(view.container.querySelectorAll('.markdown-container p')).map(node => node.textContent))
    .toEqual(['plain answer', 'segment token=***', 'stream tail']);
  expect(screen.getByText('token=***').tagName).toBe('CODE');
  expect(screen.getByText('tail').tagName).toBe('STRONG');
  expect(document.body.textContent).not.toContain('segment-secret');
});

it.each(['plain', 'segmented'])('keeps %s Markdown images out of the live and reopened DOM while preserving text links', mode => {
  const input = props();
  const [question, answer] = input.messages;
  const reply = createLiveReplyStore();
  const handoff = '/host?credentialId=31&attemptId=47';
  const text = `[查看卸载进度](${handoff}) [Guide](https://docs.example.test/guide)\n\n`
    + '![remote](https://images.example.test/pixel.png) ![local][preview]\n\n[preview]: /preview.png';
  const tool = { toolName: 'searchKnowledge', toolArgs: '{}', toolResult: 'done' };
  const live = render(<Transcript {...input} messages={[question]} loading isStreaming
    liveReply={reply.reader} streamingHasDelegate={false} />);
  const publish = (content: string) => act(() => reply.publish(content, mode === 'segmented'
    ? [{ kind: 'tool', call: tool }, { kind: 'text', text: content }] : []));
  const check = (row: HTMLElement) => {
    expect(within(row).getByRole('link', { name: '查看卸载进度' }).getAttribute('href')).toBe(handoff);
    expect(within(row).getByRole('link', { name: 'Guide' }).getAttribute('href')).toBe('https://docs.example.test/guide');
    expect(row.querySelector('img')).toBeNull();
    expect(document.querySelector('link[as="image"]')).toBeNull();
  };
  publish(text.slice(0, text.indexOf('pixel.png')));
  publish(text);
  check(live.container.querySelector<HTMLElement>('.workspace-live-reply')!);
  live.unmount();

  const stored = { ...answer, content: text, segments: mode === 'segmented'
    ? [{ kind: 'tool' as const, ...tool }, { kind: 'text' as const, text }] : undefined };
  const reopened = render(<ChatMessages {...input} messages={[question, stored]} />);
  check(reopened.container.querySelector<HTMLElement>('.workspace-assistant-message')!);
});

it('anchors legacy child sessions at their creation turn instead of the transcript bottom', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'delegate please', createdAt: '2026-11-18T10:00:00Z' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'delegated', createdAt: '2026-11-18T10:01:00Z' },
    { id: 3, sessionId: 'source', role: 'user', content: 'later question', createdAt: '2026-11-18T10:05:00Z' },
    { id: 4, sessionId: 'source', role: 'assistant', content: 'later answer', createdAt: '2026-11-18T10:06:00Z' },
  ];
  render(<ChatMessages {...callbacks} childAnchorAt="2026-11-18T10:00:30Z" childSessions={<div data-testid="child-line" />} />);
  const childLine = screen.getByTestId('child-line');
  const delegated = screen.getByText('delegated');
  const later = screen.getByText('later question');
  expect(delegated.compareDocumentPosition(childLine) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(childLine.compareDocumentPosition(later) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

it('renders a platform operation card with exact targets and forwards both decisions', () => {
  const callbacks = props();
  const onPlatformOperation = vi.fn();
  callbacks.pendingPlatformOperations = [{
    operationId: 'op-1', title: '加入集群', action: 'ADD_CLUSTER_MEMBERS', target: 'prod', clusterId: 3,
    clusterName: 'prod', agentIds: ['b', 'c'], existingAgentIds: ['a'], generations: { a: 3, b: 1, c: 4 }, membershipRevision: 2,
  }];
  callbacks.onPlatformOperation = onPlatformOperation;
  render(<ChatMessages {...callbacks} loading streamingSegments={[
    { kind: 'text', text: 'Before approval' }, { kind: 'platformOperation', operationId: 'op-1' },
    { kind: 'text', text: 'After approval' },
  ]} />);
  const card = screen.getByText(/workspace\.platformOperation\.action\.add/);
  expect(screen.getByText('Before approval').compareDocumentPosition(card) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(card.compareDocumentPosition(screen.getByText('After approval')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(screen.getByText('b, c')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.confirm' }));
  expect(onPlatformOperation).toHaveBeenCalledWith('op-1', 'confirm');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.cancel' }));
  expect(onPlatformOperation).toHaveBeenCalledWith('op-1', 'reject');
});

it('shows the exact outbound notification as inert, keyboard-scrollable text with the channel, risk and expiry', () => {
  const decide = vi.fn();
  const notificationMessage = '[WARN]  <img src="test"> [link](https://example.org)\n\t'.padEnd(4094, 'x') + '  ';
  const expiresAt = new Date(Date.now() + 60_000).toISOString().replace('Z', '123456Z');
  const op = { operationId: 'notice', action: 'SEND_NOTIFICATION', target: 'wechat-work',
    notificationMessage, expiresAt, risk: 'EXTERNAL_DELIVERY' };
  render(<ChatMessages {...props()} loading pendingPlatformOperations={[op]} onPlatformOperation={decide}
    streamingSegments={[{ kind: 'platformOperation', operationId: 'notice' }]} />);
  expect(screen.getByText('workspace.platformOperation.action.sendNotification: wechat-work')).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.riskExternalDelivery')).toBeTruthy();
  expect(screen.getByText(/workspace\.confirmationExpiry/).querySelector('time')?.dateTime).toBe(expiresAt);
  const preview = screen.getByRole('region', { name: 'workspace.platformOperation.notificationMessage' });
  expect(preview.textContent).toBe(notificationMessage);
  expect(preview.childElementCount).toBe(0);
  expect(preview.tabIndex).toBe(0);
  expect(decide).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.confirm' }));
  expect(decide).toHaveBeenCalledExactlyOnceWith('notice', 'confirm');
});

it('keeps incomplete, invalid and expired notification reviews rejectable only', () => {
  const decide = vi.fn();
  const op = { action: 'SEND_NOTIFICATION', target: 'slack', notificationMessage: '[INFO] hello',
    risk: 'EXTERNAL_DELIVERY', expiresAt: new Date(Date.now() + 60_000).toISOString() };
  const invalid = [
    { notificationMessage: undefined }, { notificationMessage: '  ' }, { notificationMessage: 'x'.repeat(4097) },
    { target: 'unknown' }, { target: 'slack,discord' }, { target: 'SLACK' }, { risk: 'OTHER' },
    { expiresAt: '2099-02-30T00:00:00Z' }, { expiresAt: '2099' }, { expiresAt: undefined },
    { expiresAt: new Date(Date.now() - 1).toISOString() },
  ].map((patch, index) => ({ ...op, ...patch, operationId: `notice-${index}` }));
  render(<ChatMessages {...props()} pendingPlatformOperations={invalid} onPlatformOperation={decide} />);
  const confirms = screen.getAllByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' });
  expect(confirms).toHaveLength(invalid.length);
  expect(confirms.every(button => button.disabled)).toBe(true);
  expect(screen.getByText('workspace.platformOperation.rulePreviewExpired')).toBeTruthy();
  screen.getAllByRole('button', { name: 'workspace.platformOperation.cancel' }).forEach(button => fireEvent.click(button));
  expect(decide.mock.calls).toEqual(invalid.map(op => [op.operationId, 'reject']));
});

it('expires a notification while open and rechecks the deadline before a delayed timer fires', () => {
  vi.useFakeTimers();
  try {
    const decide = vi.fn();
    const requests = [1000, 2000].map(delay => ({ operationId: String(delay), action: 'SEND_NOTIFICATION',
      target: 'telegram', notificationMessage: '[INFO] test', risk: 'EXTERNAL_DELIVERY',
      expiresAt: new Date(Date.now() + delay).toISOString() }));
    render(<ChatMessages {...props()} pendingPlatformOperations={requests} onPlatformOperation={decide} />);
    const [first, second] = screen.getAllByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' });
    act(() => vi.advanceTimersByTime(1000));
    expect(first.disabled).toBe(true);
    expect(second.disabled).toBe(false);
    vi.setSystemTime(Date.now() + 1000);
    fireEvent.click(second);
    expect(decide).not.toHaveBeenCalled();
    expect(second.disabled).toBe(true);
  } finally { vi.useRealTimers(); }
});

it('renders the new descriptions including an explicit clear on manual cluster approval', () => {
  const callbacks = props();
  callbacks.pendingPlatformOperations = [
    { operationId: 'op-c', action: 'CREATE_CLUSTER', target: 'edge', name: 'edge', description: 'new description' },
    { operationId: 'op-u', action: 'UPDATE_CLUSTER', clusterId: 7, target: 'prod → prod2', currentName: 'prod', name: 'prod2', description: '' },
  ];
  callbacks.onPlatformOperation = vi.fn();
  render(<ChatMessages {...callbacks} />);
  expect(screen.getByText(/workspace\.platformOperation\.action\.create/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.action\.update/)).toBeTruthy();
  expect(screen.getByText(/prod → prod2/)).toBeTruthy();
  expect(screen.getByText(/new description/)).toBeTruthy();
  expect(screen.getByText(/workspace.platformOperation.ruleEmptyDescription/)).toBeTruthy();
});

it('keeps rejection available when a manual deletion lacks its exact reviewed generation', () => {
  const op = { operationId: 'del', action: 'DELETE_CLUSTER', target: 'edge', clusterName: 'edge', clusterId: 7,
    membershipRevision: 2, fieldCount: 1, valueCount: 2, memberIds: ['a', 'b'] };
  const callbacks = props();
  const decide = vi.fn();
  const { rerender } = render(<ChatMessages {...callbacks} pendingPlatformOperations={[{ ...op, generations: { a: 1 } }]}
    onPlatformOperation={decide} />);
  const confirm = () => screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' });
  expect(confirm().disabled).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.cancel' }));
  expect(decide).toHaveBeenCalledExactlyOnceWith('del', 'reject');
  rerender(<ChatMessages {...callbacks} pendingPlatformOperations={[{ ...op, generations: { a: 1, b: 2 } }]}
    onPlatformOperation={decide} />);
  expect(confirm().disabled).toBe(false);
  expect(screen.getByText('a, b')).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.removedFields')).toBeTruthy();
});

it('shows the server preview on the rule-cluster approval card before sending a decision', () => {
  const callbacks = props();
  const onPlatformOperation = vi.fn();
  callbacks.pendingPlatformOperations = [{
    operationId: 'rule-op', action: 'UPDATE_RULE_CLUSTER', target: 'Ubuntu Fleet',
    ruleConditions: ['(Ubuntu)'], description: '',
    schedule: 'Daily 09:00 Asia/Shanghai', executorId: 7, clusterId: 32, ruleVersion: 2,
    ruleCounts: { add: 2, remove: 0, retain: 5, unknown: 1 },
    expiresAt: new Date(Date.now() + 60_000).toISOString(), taskReferencesComplete: false,
  }];
  render(<ChatMessages {...callbacks} onPlatformOperation={onPlatformOperation} />);
  expect(screen.getByText(/workspace\.platformOperation\.action\.updateRule/)).toBeTruthy();
  expect(screen.getByText('(Ubuntu)')).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.ruleEmptyDescription/)).toBeTruthy();
  expect(screen.getByText(/Daily 09:00 Asia\/Shanghai/)).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.ruleExpectedAdds: 2')).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.ruleReferencesIncomplete')).toBeTruthy();
  expect(onPlatformOperation).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.confirm' }));
  expect(onPlatformOperation).toHaveBeenCalledExactlyOnceWith('rule-op', 'confirm');
});

it('shows only visible membership links for rule deletion, even when the server includes counts', () => {
  const callbacks = props();
  callbacks.pendingPlatformOperations = [{
    operationId: 'delete-rule', action: 'DELETE_RULE_CLUSTER', target: 'Old rule', clusterId: 32,
    ruleVersion: 5, visibleMemberCount: 2, taskReferencesComplete: false,
    ruleCounts: { add: 0, remove: 2, retain: 0, unknown: 0 },
    expiresAt: new Date(Date.now() + 60_000).toISOString(),
  }];
  render(<ChatMessages {...callbacks} onPlatformOperation={vi.fn()} />);
  expect(screen.getByText('workspace.platformOperation.ruleVisibleMembers')).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.riskDelete')).toBeTruthy();
  expect(screen.queryByText(/workspace\.platformOperation\.ruleExpectedRemoves/)).toBeNull();
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' }).disabled).toBe(false);
});

it('disables confirmation for expired and incomplete rule approvals', () => {
  const callbacks = props();
  callbacks.pendingPlatformOperations = [
    { operationId: 'old-rule', action: 'DELETE_RULE_CLUSTER', target: 'Old rule',
      ruleVersion: 5, visibleMemberCount: 2, expiresAt: new Date(Date.now() - 500).toISOString() },
    { operationId: 'incomplete-rule', action: 'CREATE_RULE_CLUSTER', target: 'Draft',
      expiresAt: new Date(Date.now() + 60_000).toISOString() },
  ];
  render(<ChatMessages {...callbacks} onPlatformOperation={vi.fn()} />);
  expect(screen.getByText('workspace.platformOperation.rulePreviewExpired')).toBeTruthy();
  expect(screen.getByText('workspace.platformOperation.rulePreviewUnavailable')).toBeTruthy();
  expect(screen.getAllByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' })
    .every(button => button.disabled)).toBe(true);
});

it('renders host add and remove cards with authentication and record-only warnings', () => {
  const callbacks = props();
  callbacks.pendingPlatformOperations = [
    { operationId: 'op-h', action: 'ADD_HOST', target: 'root@10.0.0.5:22', authMethod: 'key', attachmentName: 'id_rsa' },
    { operationId: 'op-r', action: 'REMOVE_HOST', target: 'demo (10.0.0.7)', detail: 'platform-record-only' },
  ];
  callbacks.onPlatformOperation = vi.fn();
  render(<ChatMessages {...callbacks} />);
  expect(screen.getByText(/workspace\.platformOperation\.action\.addHost/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.auth\.key/)).toBeTruthy();
  expect(screen.getByText(/id_rsa/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.action\.removeHost/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.recordOnly/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.riskRemoveHost/)).toBeTruthy();
});

it('shows a hover timestamp for each message', () => {
  const callbacks = props();
  callbacks.messages[0].createdAt = '2026-11-18T12:35:14';
  const view = render(<ChatMessages {...callbacks} />);
  expect(view.container.querySelectorAll('time')).toHaveLength(1);
  expect(view.container.querySelector('time')?.getAttribute('dateTime')).toBe('2026-11-18T12:35:14');
});

it('keeps questions inline and moves the Shell decision from the bottom dock to its timeline slot', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'before turn', createdAt: '2026-11-18T10:00:00' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'answer', createdAt: '2026-11-18T10:02:00' },
  ];
  const pendingQuestion = {
    id: 'q_1', sessionId: 'source', question: 'Need input?', options: ['yes'], multiple: false,
    allowText: true, allowSkip: true, state: 'PENDING' as const, version: 1,
    createdAt: '2026-11-18T10:00:30', expiresAt: '2026-11-18T11:00:00',
  };
  callbacks.pendingQuestions = [pendingQuestion];
  callbacks.pendingApprovals = [{
    taskId: 'task_a', description: 'run it', status: 'pending', createdAt: '2026-11-18T10:01:00',
  }];
  const onDecide = vi.fn().mockResolvedValue(true);
  callbacks.onDecideQuestion = onDecide;
  const view = render(<ChatMessages {...callbacks} />);

  const before = screen.getByText('before turn');
  const question = view.container.querySelector('[data-question-id="q_1"]')!;
  const approval = view.container.querySelector('[data-approval-task-id="task_a"]')!;
  const answer = screen.getByText('answer');
  expect(before.compareDocumentPosition(question) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(approval.closest('.workspace-shell-approval-dock')).toBeTruthy();
  expect(approval.closest('.ai-chat-messages')).toBeNull();
  expect(answer.compareDocumentPosition(approval) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(screen.getByTestId('approval-task_a').textContent).toContain('pending');

  fireEvent.click(screen.getByRole('button', { name: 'yes' }));
  fireEvent.click(screen.getByRole('button', { name: 'questions.submit' }));
  expect(onDecide).toHaveBeenCalledWith('q_1', {
    action: 'ANSWER', values: ['yes'], text: undefined, expectedVersion: 1,
  });
  fireEvent.click(screen.getByRole('button', { name: 'approve' }));
  expect(callbacks.onApprove).toHaveBeenCalledWith('task_a');

  callbacks.pendingQuestions = [];
  callbacks.questionHistory = [{ ...pendingQuestion, state: 'ANSWERED', answerValues: ['yes'] }];
  callbacks.pendingApprovals = [];
  callbacks.approvalHistory = [{ taskId: 'task_a', name: 'run it', state: 'SUCCESS', approvalStatus: 'approved',
    createdAt: '2026-11-18T10:01:00' }];
  view.rerender(<ChatMessages {...callbacks} />);

  expect(view.container.querySelectorAll('[data-question-id="q_1"]')).toHaveLength(1);
  expect(view.container.querySelectorAll('[data-approval-task-id="task_a"]')).toHaveLength(1);
  expect(screen.getByText('questions.answered')).toBeTruthy();
  expect(screen.getByTestId('approval-task_a').textContent).toContain('approved');
  expect(screen.queryByRole('button', { name: 'approve' })).toBeNull();
  const movedQuestion = view.container.querySelector('[data-question-id="q_1"]')!;
  const movedApproval = view.container.querySelector('[data-approval-task-id="task_a"]')!;
  expect(movedApproval.closest('.ai-chat-messages')).toBeTruthy();
  expect(view.container.querySelector('.workspace-shell-approval-dock')).toBeNull();
  expect(before.compareDocumentPosition(movedQuestion) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(movedQuestion.compareDocumentPosition(movedApproval) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(movedApproval.compareDocumentPosition(answer) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

it('keeps the question after its live assistant text and at the same tool slot after answer and recovery', () => {
  const input = props();
  const user = { id: 1, sessionId: 'source', role: 'user' as const, content: 'Start', createdAt: '2026-12-14T10:00:00' };
  const question = {
    id: 'question-2', sessionId: 'source', runId: 'run-before', question: 'Confirm the selection?', options: ['yes'],
    state: 'PENDING' as const, version: 1, createdAt: '2026-12-14T02:00:10Z', expiresAt: '',
    multiple: false, allowText: false, allowSkip: false,
  };
  const call = { toolCallId: 'call-2', toolName: 'askUser', toolArgs: '{}', questionId: question.id };
  const before = 'Before this question';
  const view = render(<ChatMessages {...input} loading messages={[user]} streamingRunId={question.runId}
    streamingToolCalls={[call]} streamingSegments={[{ kind: 'text', text: before }, { kind: 'tool', call }]}
    pendingQuestions={[question]} />);
  const located = () => screen.getByText(question.question).closest('.workspace-timeline-card')!;
  expect(located().closest('.workspace-live-reply')).toBeTruthy();
  expect(screen.getByText(before).compareDocumentPosition(located()) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(screen.queryByText('askUser')).toBeNull();

  const paused = { id: 2, sessionId: 'source', role: 'assistant' as const, content: before,
    createdAt: '2026-12-14T10:00:10',
    segments: [{ kind: 'text' as const, text: before }, { kind: 'tool' as const, ...call }] };
  const resolved = { ...question, state: 'ANSWERED' as const, version: 2, answerValues: ['yes'] };
  view.rerender(<ChatMessages {...input} loading messages={[user, paused]} streamingRunId="run-after"
    streamingSegments={[{ kind: 'text', text: 'Resumed in the same conversation' }]}
    pendingQuestions={[question]} questionHistory={[resolved]} />);
  expect(located().closest('.workspace-assistant-message')).toBeTruthy();
  expect(within(located() as HTMLElement).getByText('questions.answered')).toBeTruthy();
  expect(located().compareDocumentPosition(screen.getByText('Resumed in the same conversation')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(view.container.querySelectorAll('[data-question-id="question-2"]')).toHaveLength(1);
});

it('shows an optimistic send-now turn immediately and removes it after persistence', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'prior user', createdAt: '2026-11-18T10:00:00' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'prior answer', createdAt: '2026-11-18T10:01:00' },
  ];
  const pending = {
    id: -1, sessionId: 'source', role: 'user' as const, content: 'send now',
    createdAt: '2026-11-18T10:01:30', pendingState: 'sending' as const,
    submittedAt: Date.parse('2026-11-18T10:01:30'), baselineMessageIds: [1, 2],
  };
  callbacks.pendingMessages = [pending];
  const view = render(<ChatMessages {...callbacks} />);

  expect(screen.getByText('send now')).toBeTruthy();
  expect(screen.getByText('workspace.queue.sending')).toBeTruthy();

  callbacks.messages = [
    ...callbacks.messages,
    { id: 3, sessionId: 'source', role: 'user', content: 'send now', createdAt: '2026-11-18T10:01:31' },
  ];
  // Even if both projections are present for one render, the persisted row wins.
  view.rerender(<ChatMessages {...callbacks} />);
  expect(screen.getAllByText('send now')).toHaveLength(1);
  expect(screen.queryByText('workspace.queue.sending')).toBeNull();
});

it('renders an approved approval only once when pending and history both contain it', () => {
  const callbacks = props();
  callbacks.pendingApprovals = [{
    taskId: 'task_a', description: 'run it', status: 'pending', createdAt: '2026-11-18T10:01:00',
  }];
  callbacks.approvalHistory = [{ taskId: 'task_a', name: 'run it', state: 'SUCCESS',
    approvalStatus: 'approved', createdAt: '2026-11-18T10:01:00' }];
  const view = render(<ChatMessages {...callbacks} />);

  expect(view.container.querySelectorAll('[data-approval-task-id="task_a"]')).toHaveLength(1);
  expect(screen.getByTestId('approval-task_a').textContent).toContain('approved');
  expect(screen.queryByRole('button', { name: 'approve' })).toBeNull();
});

it('anchors inline tool approval status only to matching (sessionId, runId, toolCallId) and isolates per-card loading', () => {
  const callbacks = props();
  const matchingTool = { kind: 'tool' as const, call: { toolCallId: 'call-1', toolName: 'executeScript', toolArgs: '{}' } };
  const otherCall = { kind: 'tool' as const, call: { toolCallId: 'call-2', toolName: 'executeScript', toolArgs: '{}' } };
  render(<ChatMessages
    {...callbacks}
    loading
    streamingRunId="run-current"
    streamingSegments={[matchingTool, { kind: 'text', text: 'between' }, otherCall]}
    decidingApprovalTaskIds={new Set(['task_1'])}
    pendingApprovals={[
      {
        taskId: 'task_1', description: 'restart', status: 'pending', canConfirm: true,
        sessionId: 'source', runId: 'run-current', toolCallId: 'call-1',
      },
      {
        taskId: 'task_stale_run', description: 'old run same callId', status: 'pending', canConfirm: true,
        sessionId: 'source', runId: 'run-previous', toolCallId: 'call-2',
      },
    ]}
  />);

  const tools = screen.getAllByTestId('tool-call');
  expect(tools[0].getAttribute('data-inline-approval')).toBe('task_1:pending');
  expect(tools[1].getAttribute('data-inline-approval')).toBe('');
  // Per-task loading only marks task_1 while task_stale_run remains independent.
  expect(screen.getByTestId('approval-task_1').getAttribute('data-loading')).toBe('true');
  expect(screen.getByTestId('approval-task_stale_run').getAttribute('data-loading')).toBe('false');
  // Action buttons live only in the bottom dock, never duplicated inside the tool row.
  expect(within(tools[0]).queryByRole('button', { name: 'approve' })).toBeNull();
});

it('anchors refreshed historical approvals onto their original tool row without duplicating floating cards', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'restart nginx', createdAt: '2026-11-23T10:00:00' },
    {
      id: 2, sessionId: 'source', role: 'assistant', content: 'Done', createdAt: '2026-11-23T10:01:00',
      segments: [
        { kind: 'text', text: 'Checking service' },
        { kind: 'tool', toolCallId: 'call-hist-1', toolName: 'executeScript', toolArgs: '{"script":"systemctl restart nginx"}', toolResult: 'ok' },
        { kind: 'text', text: 'Second command' },
        { kind: 'tool', toolCallId: 'call-hist-2', toolName: 'executeScript', toolArgs: '{"script":"df -h"}', toolResult: 'ok', approvalTaskId: 'task_seg_anchor' },
      ],
    },
  ];
  callbacks.approvalHistory = [
    {
      taskId: 'task_msg_anchor', name: 'Restart nginx', state: 'SUCCESS', approvalStatus: 'approved',
      riskLevel: 'HIGH', createdAt: '2026-11-23T10:00:30',
      runId: 'run-1', toolCallId: 'call-hist-1', assistantMessageId: 2, dispatchedTaskId: 'task_exec_1',
    },
    {
      taskId: 'task_seg_anchor', name: 'Check disk', state: 'CANCELLED', approvalStatus: 'rejected',
      riskLevel: 'MEDIUM', createdAt: '2026-11-23T10:00:40',
    },
    {
      taskId: 'task_legacy_unanchored', name: 'Legacy command', state: 'SUCCESS', approvalStatus: 'approved',
      riskLevel: 'HIGH', createdAt: '2026-11-23T10:00:50',
    },
  ];

  const view = render(<ChatMessages {...callbacks} />);
  const tools = screen.getAllByTestId('tool-call');
  expect(tools).toHaveLength(2);
  expect(tools[0].getAttribute('data-inline-approval')).toBe('task_msg_anchor:approved');
  expect(tools[1].getAttribute('data-inline-approval')).toBe('task_seg_anchor:rejected');

  // Anchored historical approvals must NOT render duplicate standalone timeline cards.
  expect(view.container.querySelector('[data-approval-task-id="task_msg_anchor"]')).toBeNull();
  expect(view.container.querySelector('[data-approval-task-id="task_seg_anchor"]')).toBeNull();
  // Legacy unanchored historical approvals still render as non-interactive fallback cards.
  expect(view.container.querySelector('[data-approval-task-id="task_legacy_unanchored"]')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'approve' })).toBeNull();
});

it('hydrates each same-name stored tool row with its own execution fact after reload', () => {
  const callbacks = props();
  callbacks.messages = [{
    id: 2, sessionId: 'source', role: 'assistant', content: 'Done', createdAt: '2026-11-23T10:01:00',
    segments: ['call-first', 'call-second'].map(toolCallId => ({
      kind: 'tool', toolCallId, toolName: 'executeScript', toolArgs: '{"command":"echo same"}',
      toolResult: '{"status":"WAITING_APPROVAL"}',
    })),
  }];
  const view = render(<ChatMessages {...callbacks} />);
  fireEvent.click(screen.getByRole('button', { name: /workspace.toolExecutions/ }));
  expect(screen.getAllByTestId('tool-call').every(row => !row.hasAttribute('data-execution'))).toBe(true);
  callbacks.shellInvocations = [
    { invocationId: 'call-second', assistantMessageId: 2, toolName: 'executeScript', command: 'echo same',
      dispatchedTaskId: 'task_second', executionStatus: 'FAILED', receiptAvailable: true },
    { invocationId: 'call-first', assistantMessageId: 2, toolName: 'executeScript', command: 'echo same',
      dispatchedTaskId: 'task_first', executionStatus: 'SUCCESS', receiptAvailable: true },
  ];
  view.rerender(<ChatMessages {...callbacks} />);
  expect(screen.getAllByTestId('tool-call').map(row => row.getAttribute('data-execution')))
    .toEqual(['task_first:SUCCESS', 'task_second:FAILED']);
});

it('never flashes the New Chat welcome screen when an existing session is loading its history', () => {
  const callbacks = props();
  callbacks.messages = [];
  callbacks.currentSessionId = 'parent-session-1';
  const view = render(<ChatMessages {...callbacks} loadingMessages />);
  expect(screen.queryByText('workspace.welcomeTitle')).toBeNull();

  view.rerender(<ChatMessages {...callbacks} currentSessionId="" loadingMessages={false} />);
  expect(screen.getByText('workspace.welcomeTitle')).toBeTruthy();
});

it('keeps another session approvals out of the parent transcript and dock', () => {
  const callbacks = props();
  callbacks.currentSessionId = 'parent-session';
  callbacks.pendingApprovals = [
    { taskId: 'task_child_done', description: 'Child shell', status: 'approved', sessionId: 'child-session' },
    { taskId: 'task_child_pending', description: 'Child pending', status: 'pending', canConfirm: true, sessionId: 'child-session' },
  ];
  const view = render(<ChatMessages {...callbacks} />);
  expect(screen.queryByTestId('approval-task_child_pending')).toBeNull();
  expect(view.container.querySelector('[data-approval-task-id="task_child_done"]')).toBeNull();
  expect(screen.queryByTestId('approval-task_child_done')).toBeNull();

  view.rerender(<ChatMessages {...callbacks} currentSessionId="child-session" />);
  expect(screen.getByTestId('approval-task_child_pending')).toBeTruthy();
  expect(screen.getByTestId('approval-task_child_pending').textContent).toContain('pending');
});

function compactionFixture(overrides: Partial<AiChatCompaction> = {}): AiChatCompaction {
  return {
    id: 5, sessionId: 'source', status: 'FAILED', reason: 'MANUAL',
    summary: null, keepFromMessageId: null, coveredToMessageId: null,
    provider: null, model: null, tokensBefore: null, tokensAfter: null,
    error: 'provider timeout', createdAt: '2026-11-27T10:00:00', updatedAt: '2026-11-27T10:00:01',
    ...overrides,
  };
}

it('loads older messages from the top control and preserves the reading anchor', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 3, sessionId: 'source', role: 'user', content: 'third', createdAt: '2026-11-18T10:02:00Z' },
    { id: 4, sessionId: 'source', role: 'assistant', content: 'fourth', createdAt: '2026-11-18T10:03:00Z' },
  ];
  callbacks.hasOlderMessages = true;
  const onLoadOlderMessages = vi.fn();
  const view = render(<ChatMessages {...callbacks} onLoadOlderMessages={onLoadOlderMessages} />);
  const viewport = view.container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  Object.defineProperty(viewport, 'scrollHeight', { configurable: true, value: 400 });
  viewport.scrollTop = 120;

  fireEvent.click(screen.getByRole('button', { name: 'workspace.history.loadEarlier' }));
  expect(onLoadOlderMessages).toHaveBeenCalledOnce();

  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'first', createdAt: '2026-11-18T10:00:00Z' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'second', createdAt: '2026-11-18T10:01:00Z' },
    ...callbacks.messages,
  ];
  callbacks.hasOlderMessages = false;
  Object.defineProperty(viewport, 'scrollHeight', { configurable: true, value: 600 });
  view.rerender(<ChatMessages {...callbacks} onLoadOlderMessages={onLoadOlderMessages} />);

  expect(viewport.scrollTop).toBe(320);
  expect(screen.getByText('first')).toBeTruthy();
});

it('auto-loads older messages when the viewport reaches the top', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 3, sessionId: 'source', role: 'user', content: 'third', createdAt: '2026-11-18T10:02:00Z' },
    { id: 4, sessionId: 'source', role: 'assistant', content: 'fourth', createdAt: '2026-11-18T10:03:00Z' },
  ];
  callbacks.hasOlderMessages = true;
  const onLoadOlderMessages = vi.fn();
  const view = render(<ChatMessages {...callbacks} onLoadOlderMessages={onLoadOlderMessages} />);
  const viewport = view.container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  Object.defineProperty(viewport, 'scrollHeight', { configurable: true, value: 400 });
  Object.defineProperty(viewport, 'clientHeight', { configurable: true, value: 200 });
  viewport.scrollTop = 0;

  fireEvent.scroll(viewport);
  expect(onLoadOlderMessages).toHaveBeenCalledOnce();
});

it('renders a failed compaction as read-only notice without hiding transcript rows', () => {
  const callbacks = props();
  callbacks.messages = [
    { id: 1, sessionId: 'source', role: 'user', content: 'earlier question', createdAt: '2026-11-18T10:00:00Z' },
    { id: 2, sessionId: 'source', role: 'assistant', content: 'earlier answer', createdAt: '2026-11-18T10:01:00Z' },
  ];
  const view = render(<ChatMessages {...callbacks} compaction={compactionFixture()} />);
  expect(view.getByText('workspace.compaction.failed')).toBeTruthy();
  expect(screen.getByText('earlier question')).toBeTruthy();
  expect(screen.getByText('earlier answer')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();
});
