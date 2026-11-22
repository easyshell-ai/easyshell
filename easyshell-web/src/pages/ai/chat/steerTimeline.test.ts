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
