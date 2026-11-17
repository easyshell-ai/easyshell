import React from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import ChatMessages from './ChatMessages';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../components/MarkdownContent', () => ({ default: ({ content }: { content: string }) => <span>{content}</span> }));
vi.mock('./components', () => ({ ExecutionPlanView: () => null, ToolCallView: () => null, AgentStatusHeader: () => null, ApprovalCard: () => null }));
beforeEach(() => vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} }));
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
function props(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [
      { id: 1, sessionId: 'source', role: 'user', content: 'password=secret', createdAt: '' },
      { id: 2, sessionId: 'source', role: 'assistant', content: 'done', createdAt: '' },
    ], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingThinkingLog: [], streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 'source', messagesEndRef: React.createRef(), userScrolledUp: false,
    onMessagesScroll: vi.fn(), onForceScrollToBottom: vi.fn(), onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onConfirmPlan: vi.fn(), onRejectPlan: vi.fn(), checkpointSteps: new Set(),
    onApproveCheckpoint: vi.fn(), onRejectCheckpoint: vi.fn(), onRevertMessage: vi.fn(), onBranchMessage: vi.fn(),
  };
}
it('offers BEFORE for user messages and THROUGH for completed assistant replies without mutating history', () => {
  const callbacks = props();
  render(<ChatMessages {...callbacks} />);
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.branchBefore' }));
  expect(callbacks.onBranchMessage).toHaveBeenCalledWith(1, 'BEFORE');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.branchThrough' }));
  expect(callbacks.onBranchMessage).toHaveBeenCalledWith(2, 'THROUGH');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.revert' }));
  expect(callbacks.onRevertMessage).toHaveBeenCalledWith(1);
  expect(callbacks.messages).toHaveLength(2);
  expect(callbacks.onConfirmPlan).not.toHaveBeenCalled();
  fireEvent.click(screen.getAllByRole('button', { name: 'chat.copy' })[0]);
  expect(callbacks.onCopyMessage).toHaveBeenCalledWith('password=***');
});
it.each([{ loading: true }, { isStreaming: true }, { contextActionsDisabled: true }])('disables mutations for active or read-only conversations: %j', state => {
  const callbacks = props();
  render(<ChatMessages {...callbacks} {...state} />);
  for (const name of ['branchBefore', 'branchThrough', 'revert']) {
    const button = screen.getByRole('button', { name: `workspace.context.${name}` }) as HTMLButtonElement;
    expect(button.disabled).toBe(true);
    fireEvent.click(button);
  }
  expect(callbacks.onBranchMessage).not.toHaveBeenCalled();
  expect(callbacks.onRevertMessage).not.toHaveBeenCalled();
});
it('does not offer THROUGH for an assistant envelope followed by another assistant', () => {
  const callbacks = props();
  callbacks.messages.splice(1, 0, { id: 3, sessionId: 'source', role: 'assistant', content: 'intermediate', createdAt: '' });
  render(<ChatMessages {...callbacks} />);
  expect(screen.getAllByRole('button', { name: 'workspace.context.branchThrough' })).toHaveLength(1);
});
