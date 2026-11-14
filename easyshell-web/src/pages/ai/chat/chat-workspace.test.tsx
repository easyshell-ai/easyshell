import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ChatSidebar from './ChatSidebar';
import { SUGGESTED_PROMPTS } from './constants';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }) }));
vi.mock('./components', () => ({
  ExecutionPlanView: () => null, ToolCallView: () => null, ThinkingLog: () => null,
  AgentStatusHeader: () => null, ApprovalCard: () => null,
}));
beforeEach(() => vi.stubGlobal('ResizeObserver', class {
  observe() {}
  unobserve() {}
  disconnect() {}
}));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

function messageProps(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingThinkingLog: [], streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'session', messagesEndRef: React.createRef(), userScrolledUp: false,
    onMessagesScroll: vi.fn(), onForceScrollToBottom: vi.fn(), onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onConfirmPlan: vi.fn(), onRejectPlan: vi.fn(), checkpointSteps: new Set(),
    onApproveCheckpoint: vi.fn(), onRejectCheckpoint: vi.fn(),
  };
}

it('renders suggested prompts as native buttons', () => {
  const props = messageProps();
  render(<ChatMessages {...props} />);
  const suggestion = screen.getByRole('button', { name: SUGGESTED_PROMPTS[0].text });
  fireEvent.click(suggestion);
  expect(props.onSuggestedPrompt).toHaveBeenCalledWith(SUGGESTED_PROMPTS[0].text);
});

it('masks user and assistant Markdown, copies displayed text, and exposes no regenerate action', () => {
  const props = messageProps();
  props.messages = [
    { id: 1, sessionId: 'session', role: 'user', content: 'password=user-secret', createdAt: '' },
    { id: 2, sessionId: 'session', role: 'assistant', content: '**token=assistant-secret**', createdAt: '' },
  ];
  render(<ChatMessages {...props} />);
  expect(screen.getByText('password=***')).toBeTruthy();
  expect(document.body.textContent).not.toContain('user-secret');
  expect(document.body.textContent).not.toContain('assistant-secret');
  fireEvent.click(screen.getByRole('button', { name: 'chat.copy' }));
  expect(props.onCopyMessage).toHaveBeenCalledWith('**token=***');
  expect(screen.queryByRole('button', { name: 'chat.regenerate' })).toBeNull();
  expect(props.messages[0].content).toBe('password=user-secret');
});

it('masks streaming Markdown and retains the jump-to-latest control', () => {
  const props = messageProps();
  render(<ChatMessages {...props} loading streamingContent="password=stream-secret" userScrolledUp />);
  expect(screen.getByText('password=***')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '回到最新消息' }));
  expect(props.onForceScrollToBottom).toHaveBeenCalledOnce();
});

it('preserves the historical process action without retrying', () => {
  const props = messageProps();
  props.messages = [{ id: 2, sessionId: 'session', role: 'assistant', content: 'done', createdAt: '' }];
  props.processDataMap = { 2: { plan: null, thinkingLog: [], toolCalls: [] } };
  render(<ChatMessages {...props} />);
  fireEvent.click(screen.getByRole('button', { name: 'chat.viewProcess' }));
  expect(props.onViewProcess).toHaveBeenCalledWith(2);
  expect(props.onRetry).not.toHaveBeenCalled();
});

it('keeps credentials editable and sends without transforming the input', () => {
  const onInputChange = vi.fn();
  const onSend = vi.fn();
  render(<ChatInput provider="default" model="default" enableTools inputValue="password=raw-secret" loading={false} isStreaming={false} targetTreeData={[]} selectedTargetIds={[]} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={onInputChange} onSelectedTargetIdsChange={vi.fn()} onSend={onSend} onStop={vi.fn()} onKeyDown={vi.fn()} />);
  const input = screen.getByRole('textbox', { name: '消息输入' }) as HTMLTextAreaElement;
  expect(input.value).toBe('password=raw-secret');
  fireEvent.change(input, { target: { value: 'token=another-secret' } });
  expect(onInputChange).toHaveBeenCalledWith('token=another-secret');
  fireEvent.click(screen.getByRole('button', { name: '发送消息' }));
  expect(onSend).toHaveBeenCalledOnce();
  expect(screen.getByRole('switch', { name: 'chat.tools' })).toBeTruthy();
});

it('masks session titles and uses a keyboard-operable session button', () => {
  const onSelectSession = vi.fn();
  render(<ChatSidebar sessions={[{ id: 'one', title: 'password=title-secret', provider: '', messageCount: 1, createdAt: '', updatedAt: 'today' }]} currentSessionId="one" loadingSessions={false} onSelectSession={onSelectSession} onNewChat={vi.fn()} onDeleteSession={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'password=*** today' }));
  expect(onSelectSession).toHaveBeenCalledWith('one');
  expect(document.body.innerHTML).not.toContain('title-secret');
});

it('hides resource scope controls while retaining model selection and message composition', () => {
  render(<ChatInput resourceScopeLocked provider="default" model="default" enableTools inputValue="Inspect" loading={false} isStreaming={false} targetTreeData={[]} selectedTargetIds={['stale-host']} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={vi.fn()} onSelectedTargetIdsChange={vi.fn()} onSend={vi.fn()} onStop={vi.fn()} onKeyDown={vi.fn()} />);
  expect(screen.queryByRole('switch', { name: 'chat.tools' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'chat.selectTargets' })).toBeNull();
  expect(screen.getByRole('combobox', { name: '模型提供商' })).toBeTruthy();
  expect(screen.getByRole('combobox', { name: '模型' })).toBeTruthy();
  expect(screen.getByRole('textbox', { name: '消息输入' })).toBeTruthy();
  expect((screen.getByRole('button', { name: '发送消息' }) as HTMLButtonElement).disabled).toBe(false);
});
