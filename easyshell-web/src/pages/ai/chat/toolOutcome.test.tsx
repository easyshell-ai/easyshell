import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import labels from '../../../i18n/toolOutcome.json';
import { matchingToolOutcome, type ToolOutcome } from './toolOutcome';
import { ToolCallView } from './components';
import ChatMessages from './ChatMessages';
import { createLiveReplyStore } from './liveReplyStore';
import ProcessModal from './ProcessModal';

const i18n = vi.hoisted(() => ({ language: 'en-US' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n, t: (key: string) => key }) }));
vi.mock('./EvidenceCards', () => ({ default: () => null }));
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  i18n.language = 'en-US';
});

const receipt: ToolOutcome = { invocationId: 'a:1', toolName: 'notebook', status: 'SUCCEEDED', code: 'NOTE_SAVED' };
const call = { toolCallId: 'a:1', toolName: 'notebook', toolArgs: '{}', toolOutcome: receipt };

it('rejects unrecognized, malformed and mismatched receipts', () => {
  for (const bad of [null, [], JSON.stringify(receipt), { ...receipt, status: 'COMPLETED' }, { ...receipt, status: 'constructor' },
    { ...receipt, status: 'succeeded' }, { ...receipt, title: 'Succeeded' }, { ...receipt, code: undefined },
    { ...receipt, code: 'untrusted text' }, { ...receipt, code: 'A'.repeat(97) }, { ...receipt, invocationId: 'a:2' },
    { ...receipt, toolName: 'Notebook' }]) {
    expect(matchingToolOutcome(bad, call.toolCallId, call.toolName)).toBeUndefined();
  }
  expect(matchingToolOutcome(receipt, undefined, call.toolName)).toBeUndefined();
  expect(matchingToolOutcome(receipt, call.toolCallId, undefined)).toBeUndefined();
});

it('localizes the eight business states in the existing header, even without callback text', () => {
  const statuses: ToolOutcome['status'][] = ['ACCEPTED', 'SUCCEEDED', 'WAITING', 'FAILED', 'UNKNOWN', 'TIMED_OUT', 'REJECTED', 'CANCELLED'];
  const view = render(<ToolCallView {...call} active />);
  for (const { code } of SUPPORTED_LANGUAGES) {
    i18n.language = code;
    expect(new Set(Object.values(labels[code])).size).toBe(8);
    for (const status of statuses) {
      view.rerender(<ToolCallView {...call} active toolOutcome={{ ...receipt, status }} />);
      expect(view.container.querySelector('.tool-call-status')?.textContent).toBe(labels[code][status]);
    }
  }
  expect(view.container.textContent).not.toContain(receipt.code);
});

it('renders only matching sealed outcomes in grouped and single rows, keeping legacy completion neutral', () => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  const segment = { ...call, kind: 'tool' as const, partStatus: 'COMPLETED' as const, toolResult: JSON.stringify(receipt) };
  const view = render(<ChatMessages currentSessionId="s" messages={[{
    id: 1, sessionId: 's', role: 'assistant', createdAt: '', content: 'FAILED', segments: [
      segment, { ...segment, toolCallId: 'other' }, { kind: 'text', text: 'FAILED' },
      { ...segment, toolName: 'sessionTodos' }, { kind: 'text', text: 'SUCCEEDED' },
      { ...segment, toolCallId: 'last', toolOutcome: { ...receipt, invocationId: 'last', status: 'REJECTED' } },
    ],
  }]} loading={false} processDataMap={{}} liveReply={createLiveReplyStore().reader} streamingPlan={null}
    streamingStepIndex={0} streamingAgent="" streamingStepDescription="" streamingToolCalls={[]} streamingHasDelegate={false}
    isStreaming={false} pendingApprovals={[]} approvalLoading={false} parallelProgress={[]} onCopyMessage={vi.fn()}
    onRetry={vi.fn()} onSuggestedPrompt={vi.fn()} onViewProcess={vi.fn()} onApprove={vi.fn()} onReject={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: /workspace.toolExecutions/ }));
  expect(Array.from(view.container.querySelectorAll('.tool-call-status'), node => node.textContent)).toEqual([
    labels['en-US'].SUCCEEDED, 'components.toolCall.received', 'components.toolCall.received', labels['en-US'].REJECTED,
  ]);
});

it('keeps pending decisions, verified approvals and shell receipts ahead of a contradictory tool outcome', () => {
  const approval = { taskId: 't', description: 'Succeeded', status: 'pending' as const };
  const view = render(<ToolCallView {...call} approval={approval} />);
  expect(view.container.querySelector('.tool-call-status')).toBeNull();
  view.rerender(<ToolCallView {...call} approval={{ ...approval, status: 'rejected' }} />);
  expect(view.container.querySelector('.tool-call-status')?.textContent).toBe('components.approval.rejected');
  const shell = { ...call, toolName: 'executeScript', toolOutcome: { ...receipt, toolName: 'executeScript' } };
  view.rerender(<ToolCallView {...shell} shellHistory shellInvocation={{ invocationId: 'a:1', toolName: 'executeScript',
    command: '', executionStatus: 'FAILED', receiptAvailable: true, dispatchedTaskId: 'task' }} />);
  expect(view.container.querySelector('.tool-call-status')?.textContent).toBe('workspace.shellStatus.failed');
});

it('keeps forged process rows neutral and uses the original sealed delegation receipt and parameters together', () => {
  const processData = { plan: null, thinkingLog: [], toolCalls: [{ ...call, toolResult: JSON.stringify(receipt) }] };
  const view = render(<ProcessModal visible processData={processData} onClose={vi.fn()} />);
  expect(screen.getByText('components.toolCall.received')).toBeTruthy();
  const toolOutcome = { ...receipt, toolName: 'delegateTask', status: 'ACCEPTED' as const, code: 'CHILD_ADMITTED' };
  view.rerender(<ProcessModal visible processData={processData} onClose={vi.fn()} assistantSegments={[
    { ...call, kind: 'tool', toolName: 'delegateTask', toolOutcome },
  ]} />);
  expect(screen.getByText(labels['en-US'].ACCEPTED)).toBeTruthy();
  expect(screen.queryByText('notebook')).toBeNull();
  expect(screen.queryByText(labels['en-US'].SUCCEEDED)).toBeNull();
});
