import { expect, it, vi } from 'vitest';
import { getChatSnapshot } from './chatSnapshot';
import request from './request';

vi.mock('./request', () => ({ default: { get: vi.fn() } }));

it('opts out of account work on each encoded session snapshot request', async () => {
  await getChatSnapshot('chat/a?b');
  expect(request.get).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/chat%2Fa%3Fb/snapshot', {
    params: { includeWork: false },
  });
});
