import { describe, expect, it } from 'vitest';
import type { AiChatMessage } from '../../../types';
import { appendSteerApplied } from './steerTimeline';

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
