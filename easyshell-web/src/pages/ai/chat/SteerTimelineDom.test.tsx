import { act, render } from '@testing-library/react';
import { beforeAll, describe, expect, it, vi } from 'vitest';
import ChatMessages from './ChatMessages';
import { createLiveReplyStore } from './liveReplyStore';
import { appendSteerApplied, applySteerAdmitted } from './steerTimeline';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { PendingChatMessage, StreamSegment } from './types';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: vi.fn().mockImplementation((query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })),
  });
});

function domOrderOf(container: HTMLElement, needles: string[]): number[] {
  const text = container.textContent || '';
  return needles.map(needle => text.indexOf(needle));
}

describe('ChatMessages steer timeline real DOM order', () => {
  const baseProps = {
    currentSessionId: 'chat_492',
    loading: true,
    isStreaming: true,
    processDataMap: {},
    streamingPlan: null,
    streamingStepIndex: -1,
    streamingAgent: '',
    streamingStepDescription: '',
    streamingToolCalls: [],
    streamingHasDelegate: false,
    pendingApprovals: [],
    approvalLoading: false,
    parallelProgress: [],
    checkpointSteps: new Set<number>(),
    onCopyMessage: vi.fn(),
    onRetry: vi.fn(),
    onSuggestedPrompt: vi.fn(),
    onViewProcess: vi.fn(),
    onApprove: vi.fn(),
    onReject: vi.fn(),
    onConfirmPlan: vi.fn(),
    onRejectPlan: vi.fn(),
    onApproveCheckpoint: vi.fn(),
    onRejectCheckpoint: vi.fn(),
  };

  it('keeps pre-steer tools above submitted steer, admitted steer, post-steer live tokens, and refreshed history', () => {
    const liveReply = createLiveReplyStore();
    const preSteerSegments: StreamSegment[] = [
      { kind: 'text', text: '我先获取主机列表，看看各主机磁盘使用情况。' },
      { kind: 'tool', call: { toolCallId: 'c1', toolName: 'listHosts', toolArgs: '{}', toolResult: '2 hosts' } },
      { kind: 'text', text: '两台主机磁盘都在 93.6%，我再拉一下历史趋势。' },
      { kind: 'tool', call: { toolCallId: 'c2', toolName: 'getHostMetrics', toolArgs: '{}', toolResult: '93.6%' } },
    ];
    liveReply.publish('我先获取主机列表，看看各主机磁盘使用情况。两台主机磁盘都在 93.6%，我再拉一下历史趋势。', preSteerSegments);

    const initialMessages: ChatContextMessage[] = [
      { id: 654, sessionId: 'chat_492', role: 'user', content: '看一下磁盘占用', createdAt: '2026-11-23T22:40:29' },
    ];
    const submittedSteer: PendingChatMessage = {
      id: -1,
      sessionId: 'chat_492',
      role: 'user',
      content: '等下',
      createdAt: '2026-11-23T22:40:34',
      pendingState: 'sending',
      afterLiveReply: true,
      submittedAt: Date.now(),
      baselineMessageIds: [654],
    };

    // Phase 1: Steer submitted while pre-steer assistant tools/text are live — must appear AFTER LiveReply.
    const { container, rerender } = render(
      <ChatMessages
        {...baseProps}
        messages={initialMessages}
        pendingMessages={[submittedSteer]}
        liveReply={liveReply.reader}
      />,
    );
    const phase1Indices = domOrderOf(container, [
      '看一下磁盘占用',
      '我先获取主机列表',
      'listHosts',
      '两台主机磁盘都在 93.6%',
      'getHostMetrics',
      '等下',
    ]);
    expect(phase1Indices.every(idx => idx >= 0)).toBe(true);
    for (let i = 1; i < phase1Indices.length; i += 1) {
      expect(phase1Indices[i]).toBeGreaterThan(phase1Indices[i - 1]);
    }

    // Phase 2: STEER_ADMITTED seals A1 (id=655) and persists U2 (id=656), then post-steer tokens stream into LiveReply.
    const admitted = applySteerAdmitted(initialMessages, {
      type: 'STEER_ADMITTED',
      iteration: 3,
      messageId: 655,
      content: '我先获取主机列表，看看各主机磁盘使用情况。两台主机磁盘都在 93.6%，我再拉一下历史趋势。',
      sealedCreatedAt: '2026-11-23T22:40:34.100',
      segments: [
        { kind: 'text', text: '我先获取主机列表，看看各主机磁盘使用情况。' },
        { kind: 'tool', toolCallId: 'c1', toolName: 'listHosts', toolArgs: '{}', toolResult: '2 hosts' },
        { kind: 'text', text: '两台主机磁盘都在 93.6%，我再拉一下历史趋势。' },
        { kind: 'tool', toolCallId: 'c2', toolName: 'getHostMetrics', toolArgs: '{}', toolResult: '93.6%' },
      ],
      admittedSteers: [{ messageId: 656, content: '等下', createdAt: '2026-11-23T22:40:34.200' }],
    }, 'chat_492');

    act(() => {
      liveReply.publish('', []);
    });
    rerender(
      <ChatMessages
        {...baseProps}
        messages={admitted.messages}
        pendingMessages={[]}
        liveReply={liveReply.reader}
      />,
    );

    // Stream tokens into post-steer LiveReply via external store (without re-passing messages prop).
    act(() => {
      liveReply.publish('好的，我先停在这里，', [{ kind: 'text', text: '好的，我先停在这里，' }]);
    });
    act(() => {
      liveReply.publish('好的，我先停在这里，随时等你指示。', [{ kind: 'text', text: '好的，我先停在这里，随时等你指示。' }]);
    });

    const phase2Indices = domOrderOf(container, [
      '看一下磁盘占用',
      '我先获取主机列表',
      'listHosts',
      '两台主机磁盘都在 93.6%',
      'getHostMetrics',
      '等下',
      '好的，我先停在这里，随时等你指示。',
    ]);
    expect(phase2Indices.every(idx => idx >= 0)).toBe(true);
    for (let i = 1; i < phase2Indices.length; i += 1) {
      expect(phase2Indices[i]).toBeGreaterThan(phase2Indices[i - 1]);
    }

    // Phase 3: Phase B STEER_APPLIED and run completion / full refresh keep exact same DOM order with no duplicates.
    const confirmed = appendSteerApplied(admitted.messages, {
      type: 'STEER_APPLIED',
      messageId: 656,
      content: '等下',
    }, 'chat_492');
    const refreshed: ChatContextMessage[] = [
      ...confirmed.messages,
      { id: 657, sessionId: 'chat_492', role: 'assistant', content: '好的，我先停在这里，随时等你指示。', createdAt: '2026-11-23T22:40:36.900' },
    ];
    rerender(
      <ChatMessages
        {...baseProps}
        loading={false}
        isStreaming={false}
        messages={refreshed}
        pendingMessages={[]}
        liveReply={liveReply.reader}
      />,
    );

    const phase3Indices = domOrderOf(container, [
      '看一下磁盘占用',
      '我先获取主机列表',
      'listHosts',
      '两台主机磁盘都在 93.6%',
      'getHostMetrics',
      '等下',
      '好的，我先停在这里，随时等你指示。',
    ]);
    expect(phase3Indices.every(idx => idx >= 0)).toBe(true);
    for (let i = 1; i < phase3Indices.length; i += 1) {
      expect(phase3Indices[i]).toBeGreaterThan(phase3Indices[i - 1]);
    }
    expect((container.textContent || '').match(/等下/g)?.length).toBe(1);
    expect((container.textContent || '').match(/listHosts/g)?.length).toBe(1);
  });

  it('preserves multi-steer order, compact recovery tail, and anchored approval row without moving pre-steer tools', () => {
    const liveReply = createLiveReplyStore();
    const messages: ChatContextMessage[] = [
      { id: 1, sessionId: 'chat_multi', role: 'user', content: '开始巡检', createdAt: '2026-11-24T10:00:00' },
      {
        id: 2,
        sessionId: 'chat_multi',
        role: 'assistant',
        content: '准备执行清理脚本',
        createdAt: '2026-11-24T10:00:01',
        segments: [
          { kind: 'text', text: '准备执行清理脚本' },
          {
            kind: 'tool',
            toolCallId: 'call-script-1',
            toolName: 'executeScript',
            toolArgs: '{"script":"du -sh /var/log"}',
            toolResult: 'PENDING_CONFIRMATION task_1234567890abcdef',
            approvalTaskId: 'task_1234567890abcdef',
          },
        ],
      },
      { id: 3, sessionId: 'chat_multi', role: 'user', content: '先只看日志目录', createdAt: '2026-11-24T10:00:02' },
      { id: 4, sessionId: 'chat_multi', role: 'assistant', content: '已缩小到日志目录。', createdAt: '2026-11-24T10:00:03' },
      { id: 5, sessionId: 'chat_multi', role: 'user', content: '再加一句总结', createdAt: '2026-11-24T10:00:04' },
    ];
    // Simulate compact recovery tail for the final unsealed segment after ring truncation.
    liveReply.publish('最终总结：仅检查了日志目录。', [{ kind: 'text', text: '最终总结：仅检查了日志目录。' }]);

    const { container } = render(
      <ChatMessages
        {...baseProps}
        currentSessionId="chat_multi"
        messages={messages}
        pendingMessages={[]}
        liveReply={liveReply.reader}
        approvalHistory={[{
          taskId: 'task_1234567890abcdef',
          name: 'Inspect /var/log usage',
          state: 'SUCCESS',
          approvalStatus: 'approved',
          riskLevel: 'MEDIUM',
          createdAt: '2026-11-24T10:00:01',
          toolCallId: 'call-script-1',
          assistantMessageId: 2,
        }]}
      />,
    );

    const indices = domOrderOf(container, [
      '开始巡检',
      '准备执行清理脚本',
      'executeScript',
      'Inspect /var/log usage',
      '先只看日志目录',
      '已缩小到日志目录。',
      '再加一句总结',
      '最终总结：仅检查了日志目录。',
    ]);
    expect(indices.every(idx => idx >= 0)).toBe(true);
    for (let i = 1; i < indices.length; i += 1) {
      expect(indices[i]).toBeGreaterThan(indices[i - 1]);
    }
  });
});
