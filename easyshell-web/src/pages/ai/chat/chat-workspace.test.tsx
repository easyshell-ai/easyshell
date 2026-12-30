import { createRef, type ComponentProps } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import ChatMessages from './ChatMessages';
import { createLiveReplyStore } from './liveReplyStore';
import ChatInput from './ChatInput';
import type { AiChatAttachment } from '../../../types';

vi.mock('../../../components/conversation/MessageAttachments', () => ({ default: ({ attachments, sessionId }: { attachments?: AiChatAttachment[]; sessionId: string }) =>
  attachments?.length ? <div data-testid="message-attachments" data-session-id={sessionId}>{attachments.map(item => <span key={item.id}>{item.id}</span>)}</div> : null }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'empty', groups: [], failedProviders: [], configurationUnavailable: false,
}) }));
vi.mock('./components', () => ({
  ExecutionPlanView: () => null, ToolCallView: () => null, ThinkingLog: () => null,
  AgentStatusHeader: () => null, ApprovalCard: () => null,
}));
beforeEach(() => {
  localStorage.clear();
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

function messageProps(): ComponentProps<typeof ChatMessages> {
  return {
    messages: [], loading: false, processDataMap: {}, liveReply: createLiveReplyStore().reader, streamingPlan: null,
    streamingStepIndex: 0, streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingHasDelegate: false, isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'session', onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
  };
}

it('sends the selected suggestion to the composer', () => {
  const props = messageProps();
  render(<ChatMessages {...props} />);
  fireEvent.click(screen.getByRole('button', { name: 'chat.prompt1' }));
  expect(props.onSuggestedPrompt).toHaveBeenCalledWith('chat.prompt1');
});

it('keeps attachment metadata in optimistic user messages and refreshed history', () => {
  const props = messageProps();
  const attachment: AiChatAttachment = { id: 'opaque-file-id', name: 'log.txt', mediaType: 'text/plain', sizeBytes: 3,
    sessionId: null, messageId: null, parseStatus: 'TEXT_EXTRACTED', createdAt: '' };
  props.messages = [{ id: 1, sessionId: '', role: 'user', content: 'review logs', attachments: [attachment], createdAt: '' }];
  const view = render(<ChatMessages {...props} />);
  expect(screen.getByTestId('message-attachments').dataset.sessionId).toBe('session');
  expect(screen.getByText('opaque-file-id')).toBeTruthy();
  props.messages = [{ ...props.messages[0], sessionId: 'session', attachments: [{ ...attachment, sessionId: 'session', messageId: 1 }] }];
  view.rerender(<ChatMessages {...props} />);
  expect(screen.getByText('opaque-file-id')).toBeTruthy();
  view.rerender(<ChatMessages {...props} currentSessionId="elsewhere" />);
  expect(screen.queryByTestId('message-attachments')).toBeNull();
  props.messages = [{ ...props.messages[0], sessionId: 'branch', sourceSessionId: 'session' }];
  view.rerender(<ChatMessages {...props} currentSessionId="branch" />);
  expect(screen.getByTestId('message-attachments').dataset.sessionId).toBe('session');
});

it('masks user and assistant Markdown and copies only the displayed text', async () => {
  const props = messageProps();
  props.messages = [
    { id: 1, sessionId: 'session', role: 'user', content: 'password=user-secret', createdAt: '' },
    { id: 2, sessionId: 'session', role: 'assistant', content: '**token=assistant-secret**', createdAt: '' },
  ];
  render(<ChatMessages {...props} />);
  expect(screen.getByText('password=***')).toBeTruthy();
  expect(document.body.textContent).not.toContain('user-secret');
  expect(document.body.textContent).not.toContain('assistant-secret');
  fireEvent.click(screen.getAllByRole('button', { name: 'workspace.messageMore' })[1]);
  fireEvent.click(await screen.findByRole('menuitem', { name: 'chat.copy' }));
  expect(props.onCopyMessage).toHaveBeenCalledWith('**token=***');
  expect(props.messages[0].content).toBe('password=user-secret');
});

it('masks streaming Markdown and retains the jump-to-latest control', () => {
  const reply = createLiveReplyStore();
  reply.publish('password=stream-secret', []);
  const { container } = render(<ChatMessages {...messageProps()} loading liveReply={reply.reader} />);
  expect(screen.getByText('password=***')).toBeTruthy();
  const viewport = container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  viewport.scrollTop = 100;
  fireEvent.wheel(viewport, { deltaY: -20 });
  const jump = screen.getByRole('button', { name: 'workspace.jumpToLatest' });
  jump.focus();
  fireEvent.click(jump);
  expect(document.activeElement).toBe(viewport);
  expect(screen.queryByRole('button', { name: 'workspace.jumpToLatest' })).toBeNull();
});

it('preserves the historical process action without retrying', async () => {
  const props = messageProps();
  props.messages = [{ id: 2, sessionId: 'session', role: 'assistant', content: 'done', createdAt: '' }];
  props.processDataMap = { 2: { plan: null, thinkingLog: [], toolCalls: [] } };
  render(<ChatMessages {...props} />);
  fireEvent.click(screen.getByRole('button', { name: 'workspace.messageMore' }));
  const process = await screen.findByRole('menuitem', { name: 'chat.viewProcess' });
  expect(screen.queryByRole('menuitem', { name: 'chat.regenerate' })).toBeNull();
  fireEvent.click(process);
  expect(props.onViewProcess).toHaveBeenCalledWith(2);
  expect(props.onRetry).not.toHaveBeenCalled();
});

function inputProps(): ComponentProps<typeof ChatInput> {
  return {
    provider: 'default', model: 'default', enableTools: true, inputValue: 'draft', loading: false,
    isStreaming: false, targetTreeData: [], selectedTargetIds: [], loadingTargets: false,
    inputRef: createRef(), onProviderChange: vi.fn(), onModelChange: vi.fn(), onEnableToolsChange: vi.fn(),
    onInputChange: vi.fn(), onSelectedTargetIdsChange: vi.fn(), onSend: vi.fn(), onStop: vi.fn(), onKeyDown: vi.fn(),
  };
}

it('keeps credentials editable and sends without transforming the input', () => {
  const props = inputProps();
  render(<ChatInput {...props} inputValue="password=raw-secret" />);
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  expect(input.value).toBe('password=raw-secret');
  fireEvent.change(input, { target: { value: 'token=another-secret' } });
  expect(props.onInputChange).toHaveBeenCalledWith('token=another-secret');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
  expect(props.onSend).toHaveBeenCalledOnce();
});

it('stops a stream without sending the pending draft', () => {
  const props = inputProps();
  render(<ChatInput {...props} loading isStreaming />);
  fireEvent.click(screen.getByRole('button', { name: 'ai.chat.stop' }));
  expect(props.onStop).toHaveBeenCalledOnce();
  expect(props.onSend).not.toHaveBeenCalled();
});

it('hides the host chooser when scope locks but keeps the model and draft available', () => {
  const props = inputProps();
  const view = render(<ChatInput {...props} />);
  const chooser = { name: 'workspace.chooseTargets' };
  fireEvent.click(screen.getByRole('button', chooser));
  expect(screen.getByRole('combobox', { name: 'chat.selectTargets' })).toBeTruthy();
  view.rerender(<ChatInput {...props} resourceScopeLocked selectedTargetIds={['stale-host']} />);
  expect(screen.queryByRole('button', chooser)).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'chat.selectTargets' })).toBeNull();
  expect(screen.getByRole('combobox', { name: 'workspaceModels.label' })).toBeTruthy();
  expect(screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' }).value).toBe('draft');
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.sendMessage' }).disabled).toBe(false);
});
