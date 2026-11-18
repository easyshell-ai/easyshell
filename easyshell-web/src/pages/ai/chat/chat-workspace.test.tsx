import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ChatSidebar from './ChatSidebar';
import { searchChatSessions } from '../../../api/sessionSearch';
import { SUGGESTED_PROMPTS } from './constants';
import type { AiChatAttachment } from '../../../types';

vi.mock('../../../components/conversation/MessageAttachments', () => ({ default: ({ attachments, sessionId }: { attachments?: AiChatAttachment[]; sessionId: string }) =>
  attachments?.length ? <div data-testid="message-attachments" data-session-id={sessionId}>{attachments.map(item => <span key={item.id}>{item.id}</span>)}</div> : null }));

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }) }));
vi.mock('../../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({
  status: 'empty', groups: [], failedProviders: [], configurationUnavailable: false,
}) }));
vi.mock('../../../api/sessionSearch', () => ({ searchChatSessions: vi.fn() }));
vi.mock('./components', () => ({
  ExecutionPlanView: () => null, ToolCallView: () => null, ThinkingLog: () => null,
  AgentStatusHeader: () => null, ApprovalCard: () => null,
}));
beforeEach(() => { localStorage.clear(); vi.mocked(searchChatSessions).mockResolvedValue({ code: 200, data: [] } as never); vi.stubGlobal('ResizeObserver', class {
  observe() {}
  unobserve() {}
  disconnect() {}
}); });
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

async function chooseMessageAction(index: number, name: string) {
  fireEvent.click(screen.getAllByRole('button', { name: /更多操作|workspace.messageMore/ })[index]);
  const visible = Array.from(document.querySelectorAll<HTMLElement>('.ant-dropdown'))
    .filter(node => !node.classList.contains('ant-dropdown-hidden')
      && !Array.from(node.classList).some(value => value.startsWith('ant-slide-up-leave')));
  fireEvent.click(await within(visible[visible.length - 1] || document.body).findByRole('menuitem', { name }));
}

function messageProps(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingThinkingLog: [], streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingSegments: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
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

it('masks user and assistant Markdown, copies displayed text, and exposes no regenerate action', async () => {
  const props = messageProps();
  props.messages = [
    { id: 1, sessionId: 'session', role: 'user', content: 'password=user-secret', createdAt: '' },
    { id: 2, sessionId: 'session', role: 'assistant', content: '**token=assistant-secret**', createdAt: '' },
  ];
  render(<ChatMessages {...props} />);
  expect(screen.getByText('password=***')).toBeTruthy();
  expect(document.body.textContent).not.toContain('user-secret');
  expect(document.body.textContent).not.toContain('assistant-secret');
  await chooseMessageAction(1, 'chat.copy');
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

it('preserves the historical process action without retrying', async () => {
  const props = messageProps();
  props.messages = [{ id: 2, sessionId: 'session', role: 'assistant', content: 'done', createdAt: '' }];
  props.processDataMap = { 2: { plan: null, thinkingLog: [], toolCalls: [] } };
  render(<ChatMessages {...props} />);
  await chooseMessageAction(0, 'chat.viewProcess');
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
  expect(screen.queryByRole('switch', { name: 'chat.tools' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'chat.selectTargets' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.chooseTargets' }));
  expect(screen.getByRole('combobox', { name: 'chat.selectTargets' })).toBeTruthy();
  expect(screen.getByRole('button', { name: '常见凭据仅在消息展示中遮罩；输入与发送内容保持原样。' })).toBeTruthy();
  expect(document.querySelector('.workspace-input-note')).toBeNull();
});

it('offers stop instead of send during streaming', () => {
  const onStop = vi.fn();
  const onSend = vi.fn();
  render(<ChatInput provider="default" model="default" enableTools inputValue="draft" loading isStreaming targetTreeData={[]} selectedTargetIds={[]} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={vi.fn()} onSelectedTargetIdsChange={vi.fn()} onSend={onSend} onStop={onStop} onKeyDown={vi.fn()} />);
  expect(screen.queryByRole('button', { name: '发送消息' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'ai.chat.stop' }));
  expect(onStop).toHaveBeenCalledOnce();
  expect(onSend).not.toHaveBeenCalled();
});

it('masks session titles and uses a keyboard-operable session button', () => {
  const onSelectSession = vi.fn();
  render(<ChatSidebar sessions={[{ id: 'one', title: 'password=title-secret', provider: '', messageCount: 1, createdAt: '', updatedAt: 'today' }]} currentSessionId="one" loadingSessions={false} onSelectSession={onSelectSession} onNewChat={vi.fn()} onDeleteSession={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'password=***' }));
  expect(onSelectSession).toHaveBeenCalledWith('one');
  expect(document.body.innerHTML).not.toContain('title-secret');
});

it('searches titles and message content without changing or deleting the active conversation', async () => {
  const onSelectSession = vi.fn();
  const onDeleteSession = vi.fn();
  vi.mocked(searchChatSessions).mockResolvedValue({ code: 200, data: [{
    sessionId: '1', title: 'Release review', snippet: 'release checklist content', archived: false,
  }] } as never);
  const sessions = ['Disk inspection', 'Release review'].map((title, index) => ({
    id: String(index), title, provider: '', messageCount: 1, createdAt: '', updatedAt: 'today',
  }));
  render(<ChatSidebar sessions={sessions} currentSessionId="0" loadingSessions={false} onSelectSession={onSelectSession} onNewChat={vi.fn()} onDeleteSession={onDeleteSession} />);
  fireEvent.click(screen.getByRole('button', { name: '搜索会话' }));
  fireEvent.change(screen.getByRole('textbox', { name: '搜索会话' }), { target: { value: 'release' } });
  expect(await screen.findByText('release checklist content')).toBeTruthy();
  expect(onSelectSession).not.toHaveBeenCalled();
  expect(onDeleteSession).not.toHaveBeenCalled();
  fireEvent.click(document.querySelector(".workspace-search-result")!);
  expect(onSelectSession).toHaveBeenCalledWith('1');
});

it('hides resource scope controls while retaining model selection and message composition', () => {
  render(<ChatInput resourceScopeLocked provider="default" model="default" enableTools inputValue="Inspect" loading={false} isStreaming={false} targetTreeData={[]} selectedTargetIds={['stale-host']} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={vi.fn()} onSelectedTargetIdsChange={vi.fn()} onSend={vi.fn()} onStop={vi.fn()} onKeyDown={vi.fn()} />);
  expect(screen.queryByRole('switch', { name: 'chat.tools' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'chat.selectTargets' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: '模型提供商' })).toBeNull();
  expect(screen.getByRole('combobox', { name: 'workspaceModels.label' })).toBeTruthy();
  expect(screen.getByRole('textbox', { name: '消息输入' })).toBeTruthy();
  expect((screen.getByRole('button', { name: '发送消息' }) as HTMLButtonElement).disabled).toBe(false);
});

it('keeps archived conversations separate and restores them from the row menu', async () => {
  const onUpdateSession = vi.fn();
  const base = { provider: '', messageCount: 1, createdAt: '', updatedAt: 'today' };
  render(<ChatSidebar
    sessions={[
      { ...base, id: 'active', title: 'Active conversation' },
      { ...base, id: 'archived', title: 'Archived conversation', archivedAt: '2026-11-17 12:00:00' },
    ]}
    currentSessionId={null} loadingSessions={false}
    onSelectSession={vi.fn()} onNewChat={vi.fn()} onDeleteSession={vi.fn()}
    onUpdateSession={onUpdateSession} />);
  expect(screen.getByText('Active conversation')).toBeTruthy();
  expect(screen.getByText('Active conversation').closest('section')?.getAttribute('aria-label')).not.toBe('workspace.archived');
  expect(screen.getByText('Archived conversation').closest('section')?.getAttribute('aria-label')).toBe('workspace.archived');
  fireEvent.click(screen.getAllByRole('button', { name: 'workspace.moreActions' })[1]);
  fireEvent.click(await screen.findByText('workspace.restoreArchived'));
  expect(onUpdateSession).toHaveBeenCalledWith('archived', { archived: false });
});

it('shows five conversations by default and loads more on demand', () => {
  const sessions = Array.from({ length: 7 }, (_, index) => ({
    id: `limit-${index}`, title: `Limit conversation ${index}`, provider: '',
    messageCount: 1, createdAt: '', updatedAt: 'today',
  }));
  render(<ChatSidebar sessions={sessions} currentSessionId={null} loadingSessions={false}
    onSelectSession={vi.fn()} onNewChat={vi.fn()} onDeleteSession={vi.fn()} />);
  expect(screen.getByText('Limit conversation 0')).toBeTruthy();
  expect(screen.getByText('Limit conversation 4')).toBeTruthy();
  expect(screen.queryByText('Limit conversation 5')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.loadMore' }));
  expect(screen.getByText('Limit conversation 5')).toBeTruthy();
  expect(screen.getByText('Limit conversation 6')).toBeTruthy();
});
