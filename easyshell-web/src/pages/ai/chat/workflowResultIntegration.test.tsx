import React from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import ChatMessages from './ChatMessages';
import ProcessModal from './ProcessModal';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('./components', () => ({
  ExecutionPlanView: () => null, ThinkingLog: () => null, AgentStatusHeader: () => null, ApprovalCard: () => null,
  ToolCallView: ({ trustedWorkflowDraftResult }: { trustedWorkflowDraftResult?: unknown }) =>
    trustedWorkflowDraftResult ? <WorkflowDraftResultCard trustedWorkflowDraftResult={trustedWorkflowDraftResult} /> : null,
}));
afterEach(cleanup);
const trusted: WorkflowDraftResultEnvelope = { schemaVersion: 1, callId: 'c1', toolName: 'createWorkflowDraft',
  result: { status: 'SUCCEEDED', code: 'WORKFLOW_DRAFT_CREATED', resourceRef: { type: 'workflow', id: '12', versionId: '34' },
    draftId: 34, baseVersion: 0, definitionSha256: 'a'.repeat(64) } };

function props(): React.ComponentProps<typeof ChatMessages> {
  return {
    messages: [], loading: false, processDataMap: {}, streamingContent: '', streamingPlan: null,
    streamingStepIndex: 0, streamingThinkingLog: [], streamingAgent: '', streamingStepDescription: '',
    streamingToolCalls: [], streamingSegments: [], isStreaming: false, pendingApprovals: [], approvalLoading: false,
    parallelProgress: [], currentSessionId: 's', messagesEndRef: React.createRef(), userScrolledUp: false,
    onMessagesScroll: vi.fn(), onForceScrollToBottom: vi.fn(), onCopyMessage: vi.fn(), onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(), onViewProcess: vi.fn(), onApprove: vi.fn(), onReject: vi.fn(),
    onConfirmPlan: vi.fn(), onRejectPlan: vi.fn(), checkpointSteps: new Set(),
    onApproveCheckpoint: vi.fn(), onRejectCheckpoint: vi.fn(),
  };
}

it('deduplicates trusted results across completed messages and streaming calls', () => {
  const input = props();
  input.messages = [1, 2].map(id => ({ id, sessionId: 's', role: 'assistant', content: '', createdAt: '', toolResults: [trusted, trusted] }));
  input.loading = true;
  input.streamingToolCalls = [{ toolCallId: 'c1', toolName: trusted.toolName, toolArgs: '{}', workflowDraftResult: trusted }];
  render(<MemoryRouter><ChatMessages {...input} /></MemoryRouter>);
  expect(screen.getAllByRole('button', { name: 'workflowDraftResult.view' })).toHaveLength(1);
});

it('shows one streaming result for duplicated same-call rows', () => {
  const input = props();
  input.loading = true;
  const call = { toolCallId: 'c1', toolName: trusted.toolName, toolArgs: '{}', workflowDraftResult: trusted };
  input.streamingToolCalls = [call, call];
  render(<MemoryRouter><ChatMessages {...input} /></MemoryRouter>);
  fireEvent.click(screen.getByRole('button', { name: /workspace.toolExecutions/ }));
  expect(screen.getAllByRole('button', { name: 'workflowDraftResult.view' })).toHaveLength(1);
});

it('does not promote assistant JSON, tool strings, or process tool fields to a card', () => {
  const input = props();
  input.messages = [{ id: 1, sessionId: 's', role: 'assistant', content: JSON.stringify(trusted), createdAt: '' }];
  input.processDataMap = { 1: { plan: null, thinkingLog: [], toolCalls: [{ toolName: trusted.toolName,
    toolArgs: '{}', toolResult: JSON.stringify(trusted), workflowDraftResult: trusted }] } };
  render(<MemoryRouter><ChatMessages {...input} /></MemoryRouter>);
  expect(screen.queryByRole('button', { name: 'workflowDraftResult.view' })).toBeNull();
});

it('uses the trusted process projection once, ignoring typed fields on legacy tool rows', () => {
  render(<MemoryRouter><ProcessModal visible onClose={vi.fn()} processData={{ plan: null, thinkingLog: [],
    toolResults: [trusted, trusted], toolCalls: [{ toolName: trusted.toolName, toolArgs: '{}', workflowDraftResult: trusted }],
  }} /></MemoryRouter>);
  expect(screen.getAllByRole('button', { name: 'workflowDraftResult.view' })).toHaveLength(1);
});
