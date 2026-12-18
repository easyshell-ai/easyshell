import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from './request';
import { getChatContext, revertChatContext, restoreChatContext, commitChatContext, forkChatContext } from './chatContext';
import { getChatMessagesPage } from './ai';

const originalAdapter = request.defaults.adapter;
afterEach(() => { request.defaults.adapter = originalAdapter; });

describe('message context API contract', () => {
  it('pins older reads even at revision zero and probes only the specified assistant', async () => {
    const calls: InternalAxiosRequestConfig[] = [];
    request.defaults.adapter = async config => {
      calls.push(config);
      return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: {} } };
    };
    await getChatMessagesPage('source/id', { beforeId: 23, expectedRevision: 0, limit: 50 });
    await getChatContext('source/id', undefined, 77);
    expect(calls.map(call => [call.url, call.params])).toEqual([
      ['/v1/ai/chat/sessions/source%2Fid/messages/page', { beforeId: 23, expectedRevision: 0, limit: 50 }],
      ['/v1/ai/chat/context/source%2Fid', { assistantId: 77 }],
    ]);
  });

  it('uses the controller paths, revision bodies and explicit branch boundaries', async () => {
    const calls: InternalAxiosRequestConfig[] = [];
    request.defaults.adapter = (async config => {
      calls.push(config);
      return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: { sessionId: 'branch' } } };
    }) satisfies AxiosAdapter;
    const controller = new AbortController();
    await getChatContext('source/id', controller.signal);
    await revertChatContext('source/id', 21, 7);
    await restoreChatContext('source/id', 8);
    await commitChatContext('source/id', 8);
    await forkChatContext('source/id', 21, 'BEFORE', 9, 'fork-fixed-request-key');
    await forkChatContext('source/id', 22, 'THROUGH', 9, 'fork-next-request-key');
    expect(calls.map(call => [call.method, call.url])).toEqual([
      ['get', '/v1/ai/chat/context/source%2Fid'],
      ['post', '/v1/ai/chat/context/source%2Fid/revert'],
      ['post', '/v1/ai/chat/context/source%2Fid/restore'],
      ['post', '/v1/ai/chat/context/source%2Fid/commit'],
      ['post', '/v1/ai/chat/context/source%2Fid/fork'],
      ['post', '/v1/ai/chat/context/source%2Fid/fork'],
    ]);
    expect(calls[0].signal).toBe(controller.signal);
    expect(calls.slice(1).map(call => JSON.parse(call.data))).toEqual([
      { messageId: 21, expectedRevision: 7 }, { expectedRevision: 8 }, { expectedRevision: 8 },
      { messageId: 21, boundary: 'BEFORE', expectedRevision: 9 },
      { messageId: 22, boundary: 'THROUGH', expectedRevision: 9 },
    ]);
    expect(calls[4].headers.get('Idempotency-Key')).toBe('fork-fixed-request-key');
  });

  it('preserves conflict envelopes and never automatically retries a mutation', async () => {
    let attempts = 0;
    request.defaults.adapter = async config => {
      attempts++;
      return { status: 409, statusText: 'Conflict', headers: {}, config, data: { code: 409, message: 'busy' } };
    };
    expect((await revertChatContext('source', 1, 0)).code).toBe(409);
    expect(attempts).toBe(1);
    request.defaults.adapter = async () => { attempts++; throw new Error('offline'); };
    await expect(forkChatContext('source', 1, 'BEFORE', 0, 'stable-fork-request-key')).rejects.toThrow('offline');
    expect(attempts).toBe(2);
  });
});
