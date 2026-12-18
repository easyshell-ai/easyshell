import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import ChatMessages from './ChatMessages';
import { createLiveReplyStore } from './liveReplyStore';
import ChatInput from './ChatInput';
import ChatSidebar from './ChatSidebar';
import { searchChatSessions } from '../../../api/sessionSearch';
import type { AiChatAttachment } from '../../../types';

vi.mock('../../../components/conversation/MessageAttachments', () => ({ default: ({ attachments, sessionId }: { attachments?: AiChatAttachment[]; sessionId: string }) =>
  attachments?.length ? <div data-testid="message-attachments" data-session-id={sessionId}>{attachments.map(item => <span key={item.id}>{item.id}</span>)}</div> : null }));

vi.mock('react-i18next', async () => {
  const bundle = (await import('../../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: Record<string, unknown>) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    const fallback = typeof options?.defaultValue === 'string' ? options.defaultValue : key;
    if (typeof value !== 'string') return fallback;
    return Object.entries(options || {}).reduce((text, [name, item]) => name === 'defaultValue' ? text : text.replaceAll(`{{${name}}}`, String(item)), value);
  };
  return { useTranslation: () => ({ t: translate }) };
});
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
    messages: [], loading: false, processDataMap: {}, liveReply: createLiveReplyStore().reader, streamingPlan: null,
    streamingStepIndex: 0, streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingHasDelegate: false, isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'session', onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
  };
}

it('renders suggested prompts as native buttons', () => {
  const props = messageProps();
  render(<ChatMessages {...props} />);
  const suggestion = screen.getByRole('button', { name: '检查所有服务器的系统状态' });
  fireEvent.click(suggestion);
  expect(props.onSuggestedPrompt).toHaveBeenCalledWith('检查所有服务器的系统状态');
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
  await chooseMessageAction(1, '复制');
  expect(props.onCopyMessage).toHaveBeenCalledWith('**token=***');
  expect(screen.queryByRole('button', { name: 'chat.regenerate' })).toBeNull();
  expect(props.messages[0].content).toBe('password=user-secret');
});

it('masks streaming Markdown and retains the jump-to-latest control', () => {
  const props = messageProps();
  const reply = createLiveReplyStore();
  reply.publish('password=stream-secret', []);
  const { container } = render(<ChatMessages {...props} loading liveReply={reply.reader} />);
  expect(screen.getByText('password=***')).toBeTruthy();
  const viewport = container.querySelector<HTMLDivElement>('.ai-chat-messages')!;
  viewport.scrollTop = 100;
  fireEvent.wheel(viewport, { deltaY: -20 });
  const jump = screen.getByRole('button', { name: '回到最新消息' });
  jump.focus();
  fireEvent.click(jump);
  expect(document.activeElement).toBe(viewport);
  expect(screen.queryByRole('button', { name: '回到最新消息' })).toBeNull();
});

it('preserves the historical process action without retrying', async () => {
  const props = messageProps();
  props.messages = [{ id: 2, sessionId: 'session', role: 'assistant', content: 'done', createdAt: '' }];
  props.processDataMap = { 2: { plan: null, thinkingLog: [], toolCalls: [] } };
  render(<ChatMessages {...props} />);
  await chooseMessageAction(0, '查看执行过程');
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
  fireEvent.click(screen.getByRole('button', { name: '选择主机' }));
  expect(screen.getByRole('combobox', { name: '选择目标主机/集群' })).toBeTruthy();
  expect(screen.queryByRole('button', { name: '消息展示时隐藏可识别的凭据，不影响你正常输入和发送。' })).toBeNull();
  expect(document.querySelector('.workspace-input-note')).toBeNull();
});

it('offers stop instead of send during streaming', () => {
  const onStop = vi.fn();
  const onSend = vi.fn();
  render(<ChatInput provider="default" model="default" enableTools inputValue="draft" loading isStreaming targetTreeData={[]} selectedTargetIds={[]} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={vi.fn()} onSelectedTargetIdsChange={vi.fn()} onSend={onSend} onStop={onStop} onKeyDown={vi.fn()} />);
  expect(screen.queryByRole('button', { name: '发送消息' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '停止响应' }));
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

it('retains the open search, folded projects, selection and sidebar scroll on setup discovery', () => {
  const props = { currentSessionId: 'original', loadingSessions: false, onSelectSession: vi.fn(),
    onDeleteSession: vi.fn(), onNewChat: vi.fn() };
  const row = { provider: '', messageCount: 1, createdAt: '', updatedAt: 'today' };
  const original = { ...row, id: 'original', title: 'Source' };
  const project = { ...row, id: 'project', title: 'Project session', workspaceClusterId: 7 };
  const setup = { ...row, id: 'setup', title: 'Setup session' };
  const sidebar = (global: typeof original[]) => <ChatSidebar {...props} sessions={[...global, project]} groups={[
    { key: 'global', title: 'Global', sessions: global },
    { key: 'cluster_7', title: 'Project', sessions: [project], onSelect: vi.fn() },
  ]} />;
  const view = render(sidebar([original]));
  const list = view.container.querySelector<HTMLElement>('.ai-chat-sidebar-list')!;
  const toggle = list.querySelector<HTMLButtonElement>('.workspace-project-heading [aria-expanded]')!;
  fireEvent.click(toggle);
  fireEvent.click(screen.getByRole('button', { name: '搜索会话' }));
  const input = screen.getByRole('textbox', { name: '搜索会话' });
  fireEvent.change(input, { target: { value: 'release' } });
  list.scrollTop = 73;
  view.rerender(sidebar([setup, original]));
  expect(screen.getByDisplayValue('release')).toBe(input);
  expect(list.querySelector('.workspace-project-heading [aria-expanded]')?.getAttribute('aria-expanded')).toBe('false');
  expect(list.querySelector('[aria-current="page"]')?.textContent?.trim()).toBe('Source');
  expect(within(list).getAllByText('Setup session')).toHaveLength(1);
  expect(view.container.querySelector('.ai-chat-sidebar-list')?.scrollTop).toBe(73);
  expect(props.onSelectSession).not.toHaveBeenCalled();
});

it('hides resource scope controls while retaining model selection and message composition', () => {
  render(<ChatInput resourceScopeLocked provider="default" model="default" enableTools inputValue="Inspect" loading={false} isStreaming={false} targetTreeData={[]} selectedTargetIds={['stale-host']} loadingTargets={false} inputRef={React.createRef()} onProviderChange={vi.fn()} onModelChange={vi.fn()} onEnableToolsChange={vi.fn()} onInputChange={vi.fn()} onSelectedTargetIdsChange={vi.fn()} onSend={vi.fn()} onStop={vi.fn()} onKeyDown={vi.fn()} />);
  expect(screen.queryByRole('switch', { name: 'chat.tools' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: 'chat.selectTargets' })).toBeNull();
  expect(screen.queryByRole('combobox', { name: '模型提供商' })).toBeNull();
  expect(screen.getByRole('combobox', { name: '模型' })).toBeTruthy();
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
  expect(screen.getByText('Active conversation').closest('section')?.getAttribute('aria-label')).not.toBe('已归档');
  expect(screen.getByText('Archived conversation').closest('section')?.getAttribute('aria-label')).toBe('已归档');
  fireEvent.click(screen.getAllByRole('button', { name: '更多操作' })[1]);
  fireEvent.click(await screen.findByText('恢复会话'));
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
  fireEvent.click(screen.getByRole('button', { name: '加载更多' }));
  expect(screen.getByText('Limit conversation 5')).toBeTruthy();
  expect(screen.getByText('Limit conversation 6')).toBeTruthy();
});
