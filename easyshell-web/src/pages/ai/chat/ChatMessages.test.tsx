import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import ChatMessages from './ChatMessages';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../components/MarkdownContent', () => ({ default: ({ content }: { content: string }) => <span data-testid="markdown">{content}</span> }));
vi.mock('./components', () => ({ ExecutionPlanView: () => null, ToolCallView: ({ toolName }: { toolName: string }) => <div data-testid="tool-call">{toolName}</div>, AgentStatusHeader: () => null, ApprovalCard: () => null }));
beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
function props(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [
      { id: 1, sessionId: 'source', role: 'user', content: 'password=secret', createdAt: '' },
      { id: 2, sessionId: 'source', role: 'assistant', content: 'done', createdAt: '' },
    ], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingThinkingLog: [], streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingSegments: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'source', messagesEndRef: React.createRef(), userScrolledUp: false,
    onMessagesScroll: vi.fn(), onForceScrollToBottom: vi.fn(), onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onConfirmPlan: vi.fn(), onRejectPlan: vi.fn(), checkpointSteps: new Set(),
    onApproveCheckpoint: vi.fn(), onRejectCheckpoint: vi.fn(), onRevertMessage: vi.fn(), onBranchMessage: vi.fn(),
  };
}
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
  expect(callbacks.onConfirmPlan).not.toHaveBeenCalled();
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
      { kind: 'text', text: 'segment **token=segment-secret**' },
      { kind: 'tool', toolCallId: 't1', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
    ] },
  ];
  render(<ChatMessages {...callbacks} loading streamingContent="stream **tail**" />);
  const markdown = screen.getAllByTestId('markdown').map(node => node.textContent);
  expect(markdown).toEqual(expect.arrayContaining(['plain **answer**', 'segment **token=***', 'stream **tail**']));
  expect(document.body.textContent).not.toContain('segment-secret');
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
    clusterName: 'prod', agentIds: ['b', 'c'], risk: 'membership changes',
  }];
  callbacks.onPlatformOperation = onPlatformOperation;
  render(<ChatMessages {...callbacks} />);
  expect(screen.getByText(/workspace\.platformOperation\.action\.add/)).toBeTruthy();
  expect(screen.getByText('b, c')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.confirm' }));
  expect(onPlatformOperation).toHaveBeenCalledWith('op-1', 'confirm');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.platformOperation.cancel' }));
  expect(onPlatformOperation).toHaveBeenCalledWith('op-1', 'reject');
});

it('renders cluster creation and update cards without a cluster id', () => {
  const callbacks = props();
  callbacks.pendingPlatformOperations = [
    { operationId: 'op-c', action: 'CREATE_CLUSTER', target: 'edge', name: 'edge' },
    { operationId: 'op-u', action: 'UPDATE_CLUSTER', target: 'prod → prod2', name: 'prod2' },
  ];
  callbacks.onPlatformOperation = vi.fn();
  render(<ChatMessages {...callbacks} />);
  expect(screen.getByText(/workspace\.platformOperation\.action\.create/)).toBeTruthy();
  expect(screen.getByText(/workspace\.platformOperation\.action\.update/)).toBeTruthy();
  expect(screen.getByText(/prod → prod2/)).toBeTruthy();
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
