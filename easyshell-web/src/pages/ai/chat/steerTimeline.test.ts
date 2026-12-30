import { describe, expect, it } from 'vitest';
import type { AgentEvent, AiChatMessage } from '../../../types';
import { appendSteerApplied, applySteerAdmitted } from './steerTimeline';

const existing: AiChatMessage = { id: 7, sessionId: 'chat', role: 'user', content: 'original secret', createdAt: '' };

describe('appendSteerApplied', () => {
  it('inserts the original event text under the server message id', () => {
    const result = appendSteerApplied([], {
      type: 'STEER_APPLIED', messageId: 7, content: 'token=super-secret',
    }, 'chat');

    expect(result.inserted).toBe(true);
    expect(result.messages).toEqual([{
      id: 7, sessionId: 'chat', role: 'user', content: 'token=super-secret', createdAt: expect.any(String),
    }]);
  });

  it('does not insert the same message id twice when events replay', () => {
    const first = appendSteerApplied([], { type: 'STEER_APPLIED', messageId: 7, content: 'hello' }, 'chat');
    const replay = appendSteerApplied(first.messages, { type: 'STEER_APPLIED', messageId: 7, content: 'hello' }, 'chat');

    expect(replay.inserted).toBe(false);
    expect(replay.messages).toHaveLength(1);
  });

  it('inserts before a final assistant row that was persisted after the steer', () => {
    const assistant: AiChatMessage = {
      id: 43, sessionId: 'chat', role: 'assistant', content: 'final answer',
      createdAt: '2026-11-18T10:01:00.000Z',
    };
    const result = appendSteerApplied([
      { id: 1, sessionId: 'chat', role: 'user', content: 'initial', createdAt: '2026-11-18T10:00:00.000Z' },
      assistant,
    ], { type: 'STEER_APPLIED', messageId: 42, content: 'steer me' }, 'chat', '2026-11-18T10:02:00.000Z');

    expect(result.inserted).toBe(true);
    expect(result.messages.map(message => message.id)).toEqual([1, 42, 43]);
    expect(Date.parse(result.messages[1].createdAt)).toBeLessThan(Date.parse(assistant.createdAt));
  });

  it('appends after a previous assistant turn when the steer is the newest row', () => {
    const result = appendSteerApplied([
      { id: 1, sessionId: 'chat', role: 'user', content: 'initial', createdAt: '2026-11-18T10:00:00.000Z' },
      { id: 2, sessionId: 'chat', role: 'assistant', content: 'previous', createdAt: '2026-11-18T10:01:00.000Z' },
    ], { type: 'STEER_APPLIED', messageId: 42, content: 'steer me' }, 'chat', '2026-11-18T10:02:00.000Z');

    expect(result.messages.map(message => message.id)).toEqual([1, 2, 42]);
  });

  it('keeps steered message after persisted rows even when client UTC clock lags server LocalDateTime', () => {
    const result = appendSteerApplied([
      { id: 10, sessionId: 'chat', role: 'user', content: 'initial', createdAt: '2026-11-23T21:40:00' },
      { id: 11, sessionId: 'chat', role: 'assistant', content: 'working', createdAt: '2026-11-23T21:41:00' },
    ], { type: 'STEER_APPLIED', messageId: 12, content: 'send now steer' }, 'chat', '2026-11-23T12:41:05.000Z');

    expect(result.messages.map(message => message.id)).toEqual([10, 11, 12]);
    expect(Date.parse(result.messages[2].createdAt)).toBeGreaterThan(Date.parse('2026-11-23T21:41:00'));
  });

  it('does not duplicate a message already restored by a snapshot or history reload', () => {
    const result = appendSteerApplied([existing], { type: 'STEER_APPLIED', messageId: 7, content: 'hello' }, 'chat');

    expect(result.inserted).toBe(false);
    expect(result.messages).toEqual([existing]);
  });

  it('ignores events without a message id, content or the steer type', () => {
    expect(appendSteerApplied([], { type: 'STEER_APPLIED', content: 'hello' }, 'chat').inserted).toBe(false);
    expect(appendSteerApplied([], { type: 'STEER_APPLIED', messageId: 7 }, 'chat').inserted).toBe(false);
    expect(appendSteerApplied([], { type: 'CONTENT', messageId: 7, content: 'hello' }, 'chat').inserted).toBe(false);
  });
});

describe('applySteerAdmitted', () => {
  it('does not replace a saved model or attach one to a foreign or non-assistant row on replay', () => {
    const event: AgentEvent = { type: 'STEER_ADMITTED', messageId: 2, content: 'part' };
    const saved: AiChatMessage = { id: 2, sessionId: 's', role: 'assistant', content: 'part', createdAt: '' };
    for (const message of [{ ...saved, actualModel: 'saved' }, { ...saved, sessionId: 'other' },
      { ...saved, sourceSessionId: 'parent' }, { ...saved, actualModel: null },
      { ...saved, role: 'user' as const }]) {
      const history = [message];
      expect(applySteerAdmitted(history, event, 's', '', 'live').messages).toBe(history);
    }
  });

  it('seals pre-steer assistant with tool segments before inserting the admitted user steer', () => {
    const initial: AiChatMessage[] = [
      { id: 654, sessionId: 'chat_492', role: 'user', content: '看一下磁盘占用', createdAt: '2026-11-23T22:40:29' },
    ];
    const result = applySteerAdmitted(initial, {
      type: 'STEER_ADMITTED',
      iteration: 3,
      messageId: 655,
      content: '我先获取主机列表，看看各主机磁盘使用情况。两台主机磁盘都在 93.6%。',
      sealedCreatedAt: '2026-11-23T22:40:34.100',
      segments: [
        { kind: 'text', text: '我先获取主机列表，看看各主机磁盘使用情况。' },
        { kind: 'tool', toolCallId: 'c1', toolName: 'listHosts', toolArgs: '{}', toolResult: '2 hosts' },
        { kind: 'text', text: '两台主机磁盘都在 93.6%。' },
        { kind: 'tool', toolCallId: 'c2', toolName: 'getHostMetrics', toolArgs: '{}', toolResult: '93.6%' },
      ],
      admittedSteers: [
        { messageId: 656, content: '等下', createdAt: '2026-11-23T22:40:34.200' },
      ],
    }, 'chat_492');

    expect(result.inserted).toBe(true);
    expect(result.messages.map(m => [m.id, m.role, m.content])).toEqual([
      [654, 'user', '看一下磁盘占用'],
      [655, 'assistant', '我先获取主机列表，看看各主机磁盘使用情况。两台主机磁盘都在 93.6%。'],
      [656, 'user', '等下'],
    ]);
    expect(result.messages[1].segments?.map(s => s.kind)).toEqual(['text', 'tool', 'text', 'tool']);

    // Duplicate replay and subsequent Phase B STEER_APPLIED must be idempotent.
    const dup = applySteerAdmitted(result.messages, {
      type: 'STEER_ADMITTED',
      iteration: 3,
      messageId: 655,
      content: '我先获取主机列表，看看各主机磁盘使用情况。两台主机磁盘都在 93.6%。',
      admittedSteers: [{ messageId: 656, content: '等下', createdAt: '2026-11-23T22:40:34.200' }],
    }, 'chat_492');
    expect(dup.inserted).toBe(false);
    expect(dup.messages).toHaveLength(3);

    const applied = appendSteerApplied(result.messages, {
      type: 'STEER_APPLIED',
      messageId: 656,
      content: '等下',
    }, 'chat_492');
    expect(applied.inserted).toBe(false);
    expect(applied.messages).toHaveLength(3);
  });

  it('handles multiple steers in one run without reordering earlier sealed segments', () => {
    const step1 = applySteerAdmitted(
      [{ id: 1, sessionId: 'c', role: 'user', content: 'start', createdAt: '2026-11-24T10:00:00' }],
      {
        type: 'STEER_ADMITTED',
        iteration: 2,
        messageId: 2,
        content: 'part 1',
        sealedCreatedAt: '2026-11-24T10:00:01',
        admittedSteers: [{ messageId: 3, content: 'steer 1', createdAt: '2026-11-24T10:00:02' }],
      },
      'c',
    );
    const step2 = applySteerAdmitted(
      step1.messages,
      {
        type: 'STEER_ADMITTED',
        iteration: 3,
        messageId: 4,
        content: 'part 2',
        sealedCreatedAt: '2026-11-24T10:00:03',
        admittedSteers: [{ messageId: 5, content: 'steer 2', createdAt: '2026-11-24T10:00:04' }],
      },
      'c',
    );
    expect(step2.messages.map(m => [m.id, m.role, m.content])).toEqual([
      [1, 'user', 'start'],
      [2, 'assistant', 'part 1'],
      [3, 'user', 'steer 1'],
      [4, 'assistant', 'part 2'],
      [5, 'user', 'steer 2'],
    ]);
  });
});
