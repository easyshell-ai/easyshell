import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from './request';
import {
  createTeamSession, createTeamTopic, getTeamEvents, getTeamMessages, getTeamParticipants,
  getTeamReception, getTeamSession, getTeamTopics, inviteTeamParticipant, leaveTeamParticipant,
  lookupTeamReception, lookupTeamSessionCreation, sendTeamMessage,
  cancelTeamWorkItem, getTeamCall, getTeamRun, getTeamWorkItem, getTeamWorkItems,
} from './aiTeam';
import type { TeamPage, TeamMessage, TeamReception, TeamEvent, TeamWork, TeamCall, TeamRun } from '../types/aiTeam';

const originalAdapter = request.defaults.adapter;
afterEach(() => { request.defaults.adapter = originalAdapter; });
const id = 's/一?#%';
const base = '/api/v1/ai/team/sessions/s%2F%E4%B8%80%3F%23%25';
const revision = '9007199254740993';
const reception: TeamReception = {
  receptionOperationId: 'receive-1', sessionId: id, requesterUserId: revision,
  operationType: 'SEND_MESSAGE', status: 'APPLIED', createdAt: '2026-11-14T00:00:00Z',
  updatedAt: '2026-11-14T00:00:00Z', idempotencyExpiresAt: '2026-11-15T00:00:00Z',
  result: { sessionId: id, messageId: revision, topicId: 'topic-1', participantId: null, workItemIds: ['work-1'] },
  error: null,
};
function capture(data: unknown = reception) {
  const calls: InternalAxiosRequestConfig[] = [];
  request.defaults.adapter = ((config) => {
    calls.push(config);
    return Promise.resolve({ status: 200, statusText: 'OK', headers: {}, config,
      data: { code: 200, message: 'OK', data } });
  }) satisfies AxiosAdapter;
  return calls;
}

describe('team API wire contract through the real Axios request wrapper', () => {
  const work: TeamWork = {
    id: 'work-1', sessionId: id, topicId: 'topic-1', state: 'FINISHED', outcome: 'UNKNOWN',
    revision, activeRunId: 'run-1', callsAdmitted: '1', reservedTokens: revision,
    consumedTokens: '0', createdAt: '2026-11-14T00:00:00Z', deadlineAt: '2026-11-14T00:02:00Z',
  };

  it('queries work pages without inventing a history watermark', async () => {
    const page = { items: [work], nextCursor: 'work/page', hasMore: false };
    const calls = capture(page);
    const response = await getTeamWorkItems(id, { topicId: 't/一', cursor: 'page?+&', limit: 12, ...{ scope: {}, actor: 'fake' } });
    const url = new URL(request.getUri(calls[0]), 'http://localhost');
    expect(url.pathname).toBe(`${base}/work-items`);
    expect(Object.fromEntries(url.searchParams)).toEqual({ topicId: 't/一', cursor: 'page?+&', limit: '12' });
    expect(calls[0].method).toBe('get');
    expect(calls[0].data).toBeUndefined();
    expect(response.data).toEqual(page);
    expect(response.data).not.toHaveProperty('snapshotCursor');
  });

  it.each([
    { name: 'work', call: () => getTeamWorkItem(id, 'w/a?#%'), suffix: '/work-items/w%2Fa%3F%23%25',
      data: work },
    { name: 'run', call: () => getTeamRun(id, 'w/a?#%', 'r/a?#%'),
      suffix: '/work-items/w%2Fa%3F%23%25/runs/r%2Fa%3F%23%25',
      data: { id: 'run-1', workItemId: 'work-1', attempt: revision, state: 'FINISHED', outcome: 'UNKNOWN', revision,
        startedAt: null, finishedAt: null } satisfies TeamRun },
    { name: 'call', call: () => getTeamCall(id, 'w/a?#%', 'r/a?#%', 'c/a?#%'),
      suffix: '/work-items/w%2Fa%3F%23%25/runs/r%2Fa%3F%23%25/calls/c%2Fa%3F%23%25',
      data: { id: 'call-1', runId: 'run-1', workItemId: 'work-1', kind: 'MODEL', status: 'UNKNOWN', revision,
        usageStatus: 'UNKNOWN', settlementState: 'RESERVED', reservedTokens: revision, settledTokens: '0',
        usageRevision: revision, startedAt: null, finishedAt: null } satisfies TeamCall },
  ])('reads $name through the full encoded relationship path without retrying UNKNOWN', async ({ call, suffix, data }) => {
    const calls = capture(data);
    const response = await call();
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('get');
    expect(request.getUri(calls[0])).toBe(`${base}${suffix}`);
    expect(calls[0].data).toBeUndefined();
    expect(calls[0].headers.has('Idempotency-Key')).toBe(false);
    expect(response.data).toEqual(data);
  });

  it('cancels only with string expectedRevision and returns Work without claiming confirmed cancellation', async () => {
    const calls = capture(work);
    const response = await cancelTeamWorkItem(id, 'w/a?#%', {
      expectedRevision: revision, ...{ actor: 'fake', sourceIp: 'private', scope: {}, reason: 'fake' },
    });
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('post');
    expect(request.getUri(calls[0])).toBe(`${base}/work-items/w%2Fa%3F%23%25/cancel`);
    expect(JSON.parse(calls[0].data)).toEqual({ expectedRevision: revision });
    expect(calls[0].headers.has('Idempotency-Key')).toBe(false);
    expect(response.data).toEqual(work);
    expect(response.data.outcome).toBe('UNKNOWN');
    expect(response.data).not.toHaveProperty('receptionOperationId');
  });

  it.each([
    { name: 'session', call: () => getTeamSession(id), path: base },
    { name: 'participants', call: () => getTeamParticipants(id), path: `${base}/participants` },
    { name: 'topics', call: () => getTeamTopics(id), path: `${base}/topics` },
    { name: 'reception', call: () => getTeamReception(id, 'r/a?#%'), path: `${base}/reception-operations/r%2Fa%3F%23%25` },
  ])('reads $name without a request body or write key', async ({ call, path }) => {
    const calls = capture();
    await call();
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('get');
    expect(request.getUri(calls[0])).toBe(path);
    expect(calls[0].data).toBeUndefined();
    expect(calls[0].headers.has('Idempotency-Key')).toBe(false);
  });

  it('sends only public message fields and nested ADDRESS fields, preserving string revisions', async () => {
    const calls = capture();
    const data = {
      topicId: 'topic-1', content: '@Security please check', expectedTopicRevision: revision,
      mentions: [{ participantId: 'seat-1', purpose: 'ADDRESS' as const, sender: 'fake', scope: {} }],
      replyToMessageId: revision, sender: { kind: 'AGENT' }, initiatorUserId: 'fake',
      scope: {}, workItemId: 'fake', runId: 'fake', provenance: {}, kind: 'RESULT',
    };
    const response = await sendTeamMessage(id, data, 'original-write-key');
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('post');
    expect(request.getUri(calls[0])).toBe(`${base}/messages`);
    expect(calls[0].headers.get('Idempotency-Key')).toBe('original-write-key');
    expect(JSON.parse(calls[0].data)).toEqual({
      topicId: 'topic-1', content: '@Security please check', expectedTopicRevision: revision,
      mentions: [{ participantId: 'seat-1', purpose: 'ADDRESS' }], replyToMessageId: revision,
    });
    expect(response.data).toEqual(reception);
    expect(response.data.status).toBe('APPLIED');
    expect(response.data.result?.workItemIds).toEqual(['work-1']);
    expect(response.data).not.toHaveProperty('modelComplete');
  });

  it('keeps plain text mentions as text and does not manufacture member recipients', async () => {
    const calls = capture();
    await sendTeamMessage(id, { topicId: 'topic-1', content: '@Security', expectedTopicRevision: revision }, 'key');
    expect(JSON.parse(calls[0].data)).toEqual({
      topicId: 'topic-1', content: '@Security', mentions: [], expectedTopicRevision: revision,
    });
  });

  it.each([
    { name: 'create', path: '/api/v1/ai/team/sessions',
      call: () => createTeamSession({ title: 'Group', mode: 'GROUP', resourceAgentId: null, ...{ scope: {}, sender: 'fake' } }, 'key'),
      body: { title: 'Group', mode: 'GROUP', resourceAgentId: null } },
    { name: 'invite', path: `${base}/participants`,
      call: () => inviteTeamParticipant(id, { registeredIdentityRef: 'registry-1', expectedRevision: revision, ...{ agentIdentityId: 'fake', scope: {} } }, 'key'),
      body: { registeredIdentityRef: 'registry-1', expectedRevision: revision } },
    { name: 'leave', path: `${base}/participants/p%2Fa%3F%23%25/leave`,
      call: () => leaveTeamParticipant(id, 'p/a?#%', { expectedRevision: revision, ...{ userId: 'fake' } }, 'key'),
      body: { expectedRevision: revision } },
    { name: 'topic', path: `${base}/topics`,
      call: () => createTeamTopic(id, { title: 'Capacity', expectedRevision: revision, ...{ scope: {} } }, 'key'),
      body: { title: 'Capacity', expectedRevision: revision } },
  ])('serializes only allowed $name fields with a write key', async ({ call, path, body }) => {
    const calls = capture();
    await call();
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('post');
    expect(request.getUri(calls[0])).toBe(path);
    expect(calls[0].headers.get('Idempotency-Key')).toBe('key');
    expect(JSON.parse(calls[0].data)).toEqual(body);
  });

  it.each([
    { name: 'history', call: getTeamMessages, suffix: 'messages' },
    { name: 'events', call: getTeamEvents, suffix: 'events' },
  ])('whitelists $name query filters and preserves independent page cursors', async ({ call, suffix }) => {
    const page: TeamPage<TeamMessage> = { items: [], nextCursor: 'older/page', hasMore: true, snapshotCursor: 'events/watermark' };
    const calls = capture(page);
    const query = { topicId: 't/一', cursor: 'cursor?+&', limit: 25, scope: {}, userId: 'fake' };
    const response = await call(id, query);
    const url = new URL(request.getUri(calls[0]), 'http://localhost');
    expect(url.pathname).toBe(`${base}/${suffix}`);
    expect(Object.fromEntries(url.searchParams)).toEqual({ topicId: 't/一', cursor: 'cursor?+&', limit: '25' });
    expect(calls[0].method).toBe('get');
    expect(calls[0].data).toBeUndefined();
    expect(response.data).toEqual(page);
    expect(response.data.nextCursor).not.toBe(response.data.snapshotCursor);
  });

  it.each([
    { name: 'session operation', path: `${base}/reception-operations/by-idempotency-key`,
      call: () => lookupTeamReception(id, { operationType: 'SEND_MESSAGE', idempotencyKey: 'secret?key&value', ...{ scope: {} } }),
      body: { operationType: 'SEND_MESSAGE', idempotencyKey: 'secret?key&value' } },
    { name: 'session creation', path: '/api/v1/ai/team/reception-operations/by-idempotency-key',
      call: () => lookupTeamSessionCreation('secret?key&value'), body: { idempotencyKey: 'secret?key&value' } },
  ])('looks up $name by POST body without leaking the lookup key to URL or headers', async ({ call, path, body }) => {
    const calls = capture();
    await call();
    expect(calls).toHaveLength(1);
    expect(calls[0].method).toBe('post');
    expect(request.getUri(calls[0])).toBe(path);
    expect(calls[0].headers.has('Idempotency-Key')).toBe(false);
    expect(JSON.parse(calls[0].data)).toEqual(body);
  });

  it('preserves actual call refs and large sequence numbers without inferring execution completion', async () => {
    const event: TeamEvent = {
      schemaVersion: 1, eventId: 'event-1', sessionId: id, seq: revision,
      occurredAt: '2026-11-14T00:00:00Z', topicId: 'topic-1', actor: null,
      type: 'call.changed', payload: { workItemId: 'work-1', runId: 'run-1', callId: 'call-1',
        topicId: 'topic-1', revision, callKind: 'MODEL', status: 'SUCCEEDED',
        speakerParticipantId: 'seat-1', speakerAgentIdentityId: 'identity-1', usageStatus: 'REPORTED',
        settlementState: 'SETTLED', settledModelCalls: '1', settledTokens: revision, reservedTokens: '0' },
    };
    capture({ items: [event], nextCursor: 'resume', hasMore: false, snapshotCursor: 'resume' });
    const response = await getTeamEvents(id);
    expect(response.data.items).toEqual([event]);
    expect(response.data.items[0]).not.toHaveProperty('platformState');
  });
});
