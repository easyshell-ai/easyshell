import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from '../../../api/aiTeam';
import { useTeamPage } from './useTeamPage';
import type { TeamReception, TeamSession, TeamTopic, TeamWork } from '../../../types/aiTeam';

const auth = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>() }));
vi.mock('../../../api/request', () => ({
  getSessionEpoch: () => auth.epoch,
  subscribeSessionEpoch: (fn: () => void) => { auth.listeners.add(fn); return () => auth.listeners.delete(fn); },
  sanitizeErrorMessage: (value: unknown) => typeof value === 'string' ? value : '',
}));
vi.mock('../../../api/aiTeam', () => ({
  getTeamSession: vi.fn(), getTeamParticipants: vi.fn(), getTeamTopics: vi.fn(), getTeamMessages: vi.fn(),
  getTeamWorkItems: vi.fn(), getTeamWorkItem: vi.fn(), cancelTeamWorkItem: vi.fn(),
  sendTeamMessage: vi.fn(), createTeamSession: vi.fn(), lookupTeamReception: vi.fn(), lookupTeamSessionCreation: vi.fn(),
}));
const ok = <T,>(data: T) => ({ code: 200, message: '', data });
const session: TeamSession = { id: 's', title: 'Team', mode: 'GROUP', resourceAgentId: null, coordinatorParticipantId: null, revision: '9007199254740993', archivedAt: null,
  qualification: { historyReadable: true, messageStoreAvailable: true, conversationAvailable: true, executionAvailable: false, reason: '' } };
const topic: TeamTopic = { id: 't', sessionId: 's', title: 'Topic', coordinatorParticipantId: null, state: 'OPEN', revision: '9007199254740993' };
const reception: TeamReception = { receptionOperationId: 'r', sessionId: 's', requesterUserId: 'u', operationType: 'SEND_MESSAGE', status: 'ACCEPTED', createdAt: '', updatedAt: '', idempotencyExpiresAt: '', result: null, error: null };
const data = { topicId: 't', content: 'hello', expectedTopicRevision: topic.revision };
beforeEach(() => {
  vi.resetAllMocks(); auth.epoch += 1;
  vi.mocked(api.getTeamSession).mockResolvedValue(ok(session));
  vi.mocked(api.getTeamParticipants).mockResolvedValue(ok([]));
  vi.mocked(api.getTeamTopics).mockResolvedValue(ok([topic]));
  vi.mocked(api.getTeamMessages).mockResolvedValue(ok({ items: [], nextCursor: 'older', snapshotCursor: 'event-only', hasMore: true }));
  vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [], nextCursor: null, hasMore: false }));
  vi.mocked(api.sendTeamMessage).mockResolvedValue(ok(reception));
  vi.mocked(api.lookupTeamReception).mockResolvedValue(ok(reception));
});
afterEach(() => { cleanup(); vi.useRealTimers(); });
describe('team page authority and recovery', () => {
  it('refreshes derived usage warnings even when the root revision does not change', async () => {
    const work = { id: 'w', sessionId: 's', topicId: 't', state: 'RUNNING', outcome: null, revision: '1' } as TeamWork;
    vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [work], nextCursor: null, hasMore: false }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.works).toHaveLength(1));
    vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [{ ...work, usageOverReservation: true }], nextCursor: null, hasMore: false }));
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.works[0].usageOverReservation).toBe(true);
    vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [work], nextCursor: null, hasMore: false }));
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.works[0].usageOverReservation).toBe(true);
  });
  it('keeps the higher cancel revision when an older in-flight poll resolves afterwards', async () => {
    const work = { id: 'w', sessionId: 's', topicId: 't', state: 'RUNNING', outcome: null, revision: '9007199254740993' } as TeamWork;
    vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [work], nextCursor: null, hasMore: false }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.works).toHaveLength(1));
    let resolvePoll!: (value: Awaited<ReturnType<typeof api.getTeamWorkItems>>) => void;
    vi.mocked(api.getTeamWorkItems).mockReturnValueOnce(new Promise(done => { resolvePoll = done; }));
    let poll!: Promise<void> | undefined;
    act(() => { poll = hook.result.current.refresh(); });
    await waitFor(() => expect(api.getTeamWorkItems).toHaveBeenCalledTimes(2));
    vi.mocked(api.cancelTeamWorkItem).mockResolvedValue(ok({ ...work, revision: '9007199254740994', state: 'CANCELLING' }));
    await act(async () => { await hook.result.current.cancel('w'); });
    expect(hook.result.current.works[0].revision).toBe('9007199254740994');
    await act(async () => { resolvePoll(ok({ items: [work], nextCursor: null, hasMore: false })); await poll; });
    expect(hook.result.current.works[0]).toMatchObject({ revision: '9007199254740994', state: 'CANCELLING' });
    vi.mocked(api.getTeamWorkItem).mockResolvedValue(ok(work));
    await act(async () => { await hook.result.current.inspect('w'); });
    expect(hook.result.current.works[0].revision).toBe('9007199254740994');
  });
  it('retains omitted UNKNOWN, nonterminal and inspected details after the next send replaces reception refs', async () => {
    const base = { sessionId: 's', topicId: 't', revision: '12' };
    const works = [
      { ...base, id: 'unknown', state: 'FINISHED', outcome: 'UNKNOWN' },
      { ...base, id: 'running', state: 'RUNNING', outcome: null },
      { ...base, id: 'detail', state: 'FINISHED', outcome: 'COMPLETED' },
    ] as TeamWork[];
    vi.mocked(api.getTeamWorkItems).mockResolvedValueOnce(ok({ items: works, nextCursor: null, hasMore: false }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.works).toHaveLength(3));
    vi.mocked(api.getTeamWorkItem).mockResolvedValue(ok(works[2]));
    await act(async () => { await hook.result.current.inspect('detail'); });
    const applied = { ...reception, status: 'APPLIED' as const, result: { sessionId: 's', topicId: 't', messageId: 'm', participantId: null, workItemIds: [] } };
    vi.mocked(api.sendTeamMessage).mockResolvedValue(ok(applied));
    vi.mocked(api.lookupTeamReception).mockResolvedValue(ok(applied));
    await act(async () => { await hook.result.current.send(data); });
    expect(api.sendTeamMessage).toHaveBeenCalledTimes(1);
    expect(hook.result.current.works.map(work => work.id)).toEqual(['unknown', 'running', 'detail']);
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.works).toEqual(works);
  });
  it('never looks up an old write key after unmount and account change when its deferred POST rejects', async () => {
    let reject!: (error: Error) => void;
    vi.mocked(api.sendTeamMessage).mockReturnValueOnce(new Promise((_done, fail) => { reject = fail; }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.session).not.toBeNull());
    let sending!: Promise<boolean> | undefined;
    act(() => { sending = hook.result.current.send(data); });
    expect(api.sendTeamMessage).toHaveBeenCalledTimes(1);
    hook.unmount();
    auth.epoch += 1;
    await act(async () => { reject(new Error('late timeout')); await sending; });
    expect(api.lookupTeamReception).not.toHaveBeenCalled();
    expect(api.lookupTeamSessionCreation).not.toHaveBeenCalled();
  });
  it('counts every visibility refresh against the same automatic budget but allows manual refresh afterwards', async () => {
    vi.useFakeTimers();
    vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await act(async () => { await vi.advanceTimersByTimeAsync(0); });
    for (let i = 0; i < 160; i += 1) {
      await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
    }
    expect(api.getTeamSession).toHaveBeenCalledTimes(150);
    expect(hook.result.current.paused).toBe(true);
    await act(async () => { await vi.advanceTimersByTimeAsync(10000); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(150);
    await act(async () => { await hook.result.current.refresh(); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(151);
    await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(151);
    vi.restoreAllMocks();
  });
  it('uses original key after ACCEPTED and across remount; never automatically resends', async () => {
    const first = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(first.result.current.session?.id).toBe('s'));
    await act(async () => { await first.result.current.send(data); });
    const key = vi.mocked(api.sendTeamMessage).mock.calls[0][2];
    expect(api.sendTeamMessage).toHaveBeenCalledWith('s', data, key);
    expect(api.lookupTeamReception).toHaveBeenCalledWith('s', { operationType: 'SEND_MESSAGE', idempotencyKey: key });
    await act(async () => { await first.result.current.send(data); });
    first.unmount();
    const second = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(second.result.current.session?.id).toBe('s'));
    expect(api.sendTeamMessage).toHaveBeenCalledTimes(1);
    expect(api.lookupTeamReception).toHaveBeenLastCalledWith('s', { operationType: 'SEND_MESSAGE', idempotencyKey: key });
    expect(second.result.current.messages).toEqual([]);
    expect(api.getTeamMessages).toHaveBeenLastCalledWith('s', { topicId: 't', limit: 100 });
  });
  it('looks up an ambiguous timeout and only loads authoritative APPLIED work refs', async () => {
    vi.mocked(api.sendTeamMessage).mockRejectedValue(new Error('timeout'));
    const work = { id: 'w', sessionId: 's', topicId: 't', state: 'FINISHED', outcome: 'UNKNOWN', revision: '12' } as TeamWork;
    vi.mocked(api.lookupTeamReception).mockResolvedValue(ok({ ...reception, status: 'APPLIED', result: { sessionId: 's', topicId: 't', messageId: 'm', participantId: null, workItemIds: ['w'] } }));
    vi.mocked(api.getTeamWorkItem).mockResolvedValue(ok(work));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.session).not.toBeNull());
    await act(async () => { await hook.result.current.send(data); });
    expect(api.getTeamWorkItem).toHaveBeenCalledWith('s', 'w');
    expect(api.sendTeamMessage).toHaveBeenCalledTimes(1);
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.works).toEqual([work]);
  });
  it('rejects unregistered addresses, foreign replies and numeric revision drift', async () => {
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.session).not.toBeNull());
    await act(async () => {
      await hook.result.current.send({ ...data, mentions: [{ participantId: 'fake', purpose: 'ADDRESS' }] });
      await hook.result.current.send({ ...data, replyToMessageId: 'foreign' });
      await hook.result.current.send({ ...data, expectedTopicRevision: '9007199254740992' });
    });
    expect(api.sendTeamMessage).not.toHaveBeenCalled();
  });
  it('creates explicit global GROUP and renders real service errors without synthesizing a session', async () => {
    vi.mocked(api.createTeamSession).mockRejectedValue({ response: { status: 503, data: { message: 'team disabled' } } });
    vi.mocked(api.lookupTeamSessionCreation).mockRejectedValue(new Error('not found'));
    const created = vi.fn();
    const hook = renderHook(() => useTeamPage(null, null, created));
    await act(async () => { await hook.result.current.create(' My team '); });
    expect(api.createTeamSession).toHaveBeenCalledWith({ title: 'My team', mode: 'GROUP', resourceAgentId: null }, expect.any(String));
    expect(hook.result.current.error).toContain('503');
    expect(created).not.toHaveBeenCalled();
    expect(hook.result.current.session).toBeNull();
  });
  it('isolates unresolved creation keys across resource switches and ignores the old result', async () => {
    let resolve!: (value: ReturnType<typeof ok<TeamReception>>) => void;
    vi.mocked(api.createTeamSession).mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValue(ok({ ...reception, operationType: 'CREATE_SESSION' }));
    vi.mocked(api.lookupTeamSessionCreation).mockResolvedValue(ok({ ...reception, operationType: 'CREATE_SESSION' }));
    const created = vi.fn();
    const hook = renderHook(({ binding }) => useTeamPage(null, null, created, binding), { initialProps: { binding: 'resource-a' } });
    let first!: Promise<void> | undefined;
    act(() => { first = hook.result.current.create('A'); });
    hook.rerender({ binding: 'resource-b' });
    await act(async () => { await hook.result.current.create('B'); });
    const calls = vi.mocked(api.createTeamSession).mock.calls;
    expect(calls[0][0].resourceAgentId).toBe('resource-a');
    expect(calls[1][0].resourceAgentId).toBe('resource-b');
    expect(calls[0][1]).not.toBe(calls[1][1]);
    await act(async () => { resolve(ok({ ...reception, operationType: 'CREATE_SESSION', status: 'APPLIED', result: { sessionId: 'old', topicId: 't', messageId: null, participantId: null, workItemIds: [] } })); await first; });
    expect(created).not.toHaveBeenCalled();
    hook.rerender({ binding: 'resource-a' });
    await act(async () => { await hook.result.current.create('A again'); });
    expect(api.createTeamSession).toHaveBeenCalledTimes(2);
  });
  it('uses session detail and not the query binding for sending', async () => {
    vi.mocked(api.getTeamSession).mockResolvedValue(ok({ ...session, resourceAgentId: 'real-binding' }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn(), 'forged-binding'));
    await waitFor(() => expect(hook.result.current.session?.resourceAgentId).toBe('real-binding'));
    await act(async () => { await hook.result.current.send(data); });
    expect(api.sendTeamMessage).toHaveBeenCalledTimes(1);
    expect(api.createTeamSession).not.toHaveBeenCalled();
  });
  it('discards a response after topic switch and authentication epoch change', async () => {
    let resolve!: (value: ReturnType<typeof ok<TeamSession>>) => void;
    vi.mocked(api.getTeamSession).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(({ selected }) => useTeamPage('s', selected, vi.fn()), { initialProps: { selected: null as string | null } });
    await waitFor(() => expect(api.getTeamSession).toHaveBeenCalledTimes(1));
    hook.rerender({ selected: 'other' });
    await waitFor(() => expect(hook.result.current.session).not.toBeNull());
    await act(async () => { resolve(ok({ ...session, title: 'stale' })); });
    expect(hook.result.current.session?.title).toBe('Team');
    act(() => { auth.epoch += 1; auth.listeners.forEach(fn => fn()); });
    expect(hook.result.current.messages).toEqual([]);
  });
  it('pauses while hidden, polls at two seconds and stops after a bounded window', async () => {
    vi.useFakeTimers();
    let hidden = false;
    vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await act(async () => { await vi.advanceTimersByTimeAsync(0); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(1);
    hidden = true;
    await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(1);
    hidden = false;
    await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(2);
    await act(async () => { await vi.advanceTimersByTimeAsync(300000); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(150);
    expect(hook.result.current.paused).toBe(true);
    await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
    expect(api.getTeamSession).toHaveBeenCalledTimes(150);
    vi.restoreAllMocks();
  });
  it('uses authoritative cancel result even with execution unavailable and keeps UNKNOWN unresolved', async () => {
    const work = { id: 'w', sessionId: 's', topicId: 't', state: 'RUNNING', outcome: null, revision: '9007199254740993' } as TeamWork;
    vi.mocked(api.getTeamWorkItems).mockResolvedValue(ok({ items: [work], nextCursor: null, hasMore: false }));
    vi.mocked(api.cancelTeamWorkItem).mockResolvedValue(ok({ ...work, revision: '9007199254740994', state: 'CANCELLING' }));
    const hook = renderHook(() => useTeamPage('s', null, vi.fn()));
    await waitFor(() => expect(hook.result.current.works).toHaveLength(1));
    await act(async () => { await hook.result.current.cancel('w'); });
    expect(api.cancelTeamWorkItem).toHaveBeenCalledWith('s', 'w', { expectedRevision: '9007199254740993' });
    expect(hook.result.current.works[0].state).toBe('CANCELLING');
    vi.mocked(api.getTeamWorkItem).mockResolvedValue(ok({ ...work, revision: '9007199254740995', state: 'FINISHED', outcome: 'UNKNOWN' }));
    await act(async () => { await hook.result.current.inspect('w'); });
    expect(hook.result.current.works[0].outcome).toBe('UNKNOWN');
    expect(api.sendTeamMessage).not.toHaveBeenCalled();
    vi.mocked(api.cancelTeamWorkItem).mockResolvedValue({ code: 403, message: 'cancel denied', data: work });
    await act(async () => { await hook.result.current.cancel('w'); });
    expect(hook.result.current.error).toBe('cancel denied');
    expect(hook.result.current.works[0].outcome).toBe('UNKNOWN');
  });
});
