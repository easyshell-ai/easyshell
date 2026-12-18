import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import request, { clearSession, getSessionEpoch } from '../../../api/request';
import * as api from '../../../api/resourceAgent';
import { useResourceSessionAdmission } from './useResourceSessionAdmission';

const originalAdapter = request.defaults.adapter;
const detail = vi.fn();
const legacy = { code: 200, data: { session: { id: 'a', resourceAgentId: null }, resourceAgent: null } };
const resource = {
  id: 'binding', resourceType: 'HOST', resourceId: 'host', resourceGeneration: 1, displayName: 'Production',
  qualification: { historyReadable: true, resourceState: 'ACTIVE', conversationAvailable: true,
    executionAvailable: false, reason: 'READ_ONLY_AVAILABLE' },
};
const bound = {
  code: 200, data: { session: { id: 'a', resourceAgentId: resource.id }, resourceAgent: resource },
};
const closed = { conversationAvailable: false, detail: null };

function delayed() {
  let resolve!: (value: unknown) => void;
  detail.mockReturnValueOnce(new Promise(done => { resolve = done; }));
  return (value: unknown) => resolve(value);
}

function mount() {
  return renderHook(({ id, route, epoch }) => useResourceSessionAdmission(id, route, epoch), {
    initialProps: { id: 'a' as string | null, route: 'first', epoch: getSessionEpoch() },
  });
}

function visibility(hidden: boolean) {
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(hidden);
  document.dispatchEvent(new Event('visibilitychange'));
}

beforeEach(() => {
  vi.useFakeTimers();
  detail.mockReset().mockResolvedValue(legacy);
  vi.spyOn(api, 'getResourceChatSessionDetail').mockImplementation(detail);
});

afterEach(() => {
  cleanup();
  request.defaults.adapter = originalAdapter;
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe('resource session admission', () => {
  it('recovers from a dropped read and a busy envelope in place, with no permission while retrying', async () => {
    detail.mockRejectedValueOnce(new Error('connection reset')).mockResolvedValueOnce({ code: 503 });
    const finish = delayed();
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason: 'temporary', retry: expect.any(Function) });
    await act(async () => { await vi.advanceTimersByTimeAsync(499); });
    expect(detail).toHaveBeenCalledOnce();
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(detail).toHaveBeenCalledTimes(2);
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    await act(async () => { finish(bound); });
    expect(hook.result.current).toMatchObject({ status: 'bound', detail: bound.data, conversationAvailable: true });
    expect(hook.result.current.retry).toBeUndefined();
    expect(detail.mock.calls.map(call => call[0])).toEqual(['a', 'a', 'a']);
  });

  it('bounds retries and coalesces explicit retry, online and foreground recovery', async () => {
    detail.mockResolvedValue({ code: 429 });
    const hook = mount();
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000); });
    expect(detail).toHaveBeenCalledTimes(4);
    const retry = hook.result.current.retry!;
    const finish = delayed();
    act(() => {
      retry();
      retry();
      window.dispatchEvent(new Event('online'));
      visibility(false);
    });
    expect(detail).toHaveBeenCalledTimes(5);
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    await act(async () => { finish(legacy); });
    await act(async () => { retry(); await vi.advanceTimersByTimeAsync(60_000); });
    expect(detail).toHaveBeenCalledTimes(5);
    expect(hook.result.current).toMatchObject({ status: 'legacy', conversationAvailable: true });
  });

  it('verifies a local server on entry and explicit retry even without a network interface', async () => {
    vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    detail.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce(bound);
    const hook = mount();
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    expect(detail).toHaveBeenCalledOnce();
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'temporary' });
    await act(async () => { hook.result.current.retry!(); });
    expect(detail).toHaveBeenCalledTimes(2);
    expect(hook.result.current).toMatchObject({ status: 'bound', detail: bound.data, conversationAvailable: true });
  });

  it('pauses hidden and offline, resumes without a timer and ignores a superseded grant', async () => {
    visibility(true);
    detail.mockRejectedValueOnce(new Error('network'));
    const old = delayed();
    const hook = mount();
    expect(detail).not.toHaveBeenCalled();
    await act(async () => { visibility(false); });
    expect(hook.result.current.reason).toBe('temporary');
    await act(async () => { visibility(true); await vi.advanceTimersByTimeAsync(30_000); });
    expect(detail).toHaveBeenCalledOnce();
    act(() => { visibility(false); });
    const oldSignal: AbortSignal = detail.mock.calls[1][1];
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    await act(async () => {
      window.dispatchEvent(new Event('offline'));
      await vi.advanceTimersByTimeAsync(30_000);
    });
    expect(oldSignal.aborted).toBe(true);
    expect(detail).toHaveBeenCalledTimes(2);
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'temporary' });
    online.mockReturnValue(true);
    detail.mockResolvedValueOnce({ code: 403 });
    await act(async () => { window.dispatchEvent(new Event('online')); });
    await act(async () => { old(legacy); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason: 'denied' });
  });

  it.each([
    [401, 'denied'], [403, 'denied'], [404, 'missing'], [410, 'missing'], [400, 'invalid'],
    [408, 'temporary'], [429, 'temporary'], [500, 'temporary'], [503, 'temporary'],
  ] as const)('classifies both resolved business and rejected HTTP %i responses as %s', async (status, reason) => {
    detail.mockResolvedValueOnce({ ...legacy, code: status })
      .mockRejectedValueOnce({ response: { status, data: { message: 'unavailable' } } });
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason });
    hook.rerender({ id: 'a', route: 'next', epoch: getSessionEpoch() });
    await act(async () => {});
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason });
    if (reason !== 'temporary') {
      expect(hook.result.current.retry).toBeUndefined();
      await act(async () => {
        visibility(true);
        visibility(false);
        window.dispatchEvent(new Event('online'));
        await vi.advanceTimersByTimeAsync(60_000);
      });
      expect(detail).toHaveBeenCalledTimes(2);
    }
  });

  it('retains an HTTP denial across the real 4xx interceptor despite a conflicting success body', async () => {
    vi.mocked(api.getResourceChatSessionDetail).mockRestore();
    request.defaults.adapter = async config => {
      throw Object.assign(new Error('Forbidden'), { config, response: { status: 403, data: { ...legacy } } });
    };
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason: 'denied' });
  });

  it('prioritizes a revoked business grant over a transient transport failure on recheck', async () => {
    detail.mockResolvedValueOnce(legacy)
      .mockRejectedValueOnce({ response: { status: 503, data: { code: 403, errorCode: 'ACCESS_DENIED' } } });
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current.status).toBe('legacy');
    await act(async () => {
      window.dispatchEvent(new Event('online'));
      await vi.advanceTimersByTimeAsync(60_000);
    });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'denied' });
    expect(detail).toHaveBeenCalledTimes(2);
  });

  it.each([
    null, {}, { session: { id: 'other' } },
    { session: { id: 'a', resourceAgentId: '' } },
    { session: { id: 'a', resourceAgentId: '  ' } },
    { session: { id: 'a', resourceAgentId: false } },
    { ...legacy.data, resourceAgent: resource },
    { ...bound.data, resourceAgent: null },
    { ...bound.data, resourceAgent: { ...resource, id: 'other' } },
    { ...bound.data, resourceAgent: { ...resource, resourceGeneration: 0 } },
    { ...bound.data, resourceAgent: { ...resource, qualification: { conversationAvailable: true } } },
    { ...bound.data, resourceAgent: { ...resource, qualification: { ...resource.qualification, conversationAvailable: 'false' } } },
    { ...bound.data, resourceAgent: { ...resource, qualification: { ...resource.qualification, reason: 'HOST_GENERATION_CHANGED' } } },
  ])('never falls back to legacy for malformed identity %#', async data => {
    detail.mockResolvedValueOnce({ code: 200, data });
    const hook = mount();
    await act(async () => { await vi.advanceTimersByTimeAsync(10_000); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'blocked', reason: 'invalid' });
    expect(detail).toHaveBeenCalledOnce();
  });

  it('honors omitted null bindings, but never treats an empty locator as a draft', async () => {
    detail.mockResolvedValueOnce({ code: 200, data: { session: { id: 'a', archivedAt: null } } });
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current.status).toBe('legacy');
    hook.rerender({ id: '', route: 'invalid', epoch: getSessionEpoch() });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'invalid' });
    hook.rerender({ id: null, route: 'draft', epoch: getSessionEpoch() });
    expect(hook.result.current.status).toBe('legacy');
    expect(detail).toHaveBeenCalledOnce();
  });

  it('rechecks a previous grant on foreground, preserves authorized history only, and purges on withdrawal', async () => {
    const archived = { ...resource, qualification: { ...resource.qualification,
      resourceState: 'ARCHIVED', conversationAvailable: false, reason: 'RESOURCE_ARCHIVED' } };
    const withdrawn = { ...archived, qualification: { ...archived.qualification, historyReadable: false } };
    detail.mockResolvedValueOnce(bound);
    const recheck = delayed();
    detail.mockResolvedValueOnce({ code: 200, data: { ...bound.data, resourceAgent: withdrawn } });
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current.conversationAvailable).toBe(true);
    act(() => { visibility(true); visibility(false); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    await act(async () => { recheck({ code: 200, data: { ...bound.data, resourceAgent: archived } }); });
    expect(hook.result.current).toMatchObject({ status: 'bound', conversationAvailable: false, detail: { resourceAgent: archived } });
    await act(async () => { window.dispatchEvent(new Event('online')); });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'denied' });
  });

  it('keeps a failed live resource probe history-only until a successful recheck of the same binding', async () => {
    const fallback = { ...resource, qualification: { ...resource.qualification,
      conversationAvailable: false, resourceState: 'UNAVAILABLE', reason: 'RESOURCE_LOOKUP_FAILED' } };
    detail.mockResolvedValueOnce({ code: 200, data: { ...bound.data, resourceAgent: fallback } })
      .mockResolvedValueOnce(bound);
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current).toMatchObject({ status: 'bound', conversationAvailable: false, detail: { resourceAgent: fallback } });
    await act(async () => { await vi.advanceTimersByTimeAsync(500); });
    expect(hook.result.current).toMatchObject({ status: 'bound', conversationAvailable: true, detail: bound.data });
  });

  it('rejects binding downgrade after a transient recheck and never reuses a stale retry', async () => {
    detail.mockResolvedValueOnce(bound).mockRejectedValueOnce(new Error('network'));
    const hook = mount();
    await act(async () => {});
    await act(async () => { visibility(true); visibility(false); });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'temporary' });
    const retry = hook.result.current.retry!;
    await act(async () => { retry(); });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'invalid' });
    await act(async () => { retry(); await vi.advanceTimersByTimeAsync(10_000); });
    expect(detail).toHaveBeenCalledTimes(3);
  });

  it('never reuses the first A grant when browser back restores the same route key', async () => {
    detail.mockResolvedValueOnce(legacy);
    const b = delayed();
    const fresh = delayed();
    const hook = mount();
    const epoch = getSessionEpoch();
    await act(async () => {});
    expect(hook.result.current.status).toBe('legacy');
    hook.rerender({ id: 'b', route: 'second', epoch });
    hook.rerender({ id: 'a', route: 'first', epoch });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    await act(async () => { b({ code: 200, data: { session: { id: 'b' } } }); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    await act(async () => { fresh(bound); });
    expect(hook.result.current.status).toBe('bound');
  });

  it('ignores an old retry and its late successful response after A-B-A revocation', async () => {
    detail.mockResolvedValueOnce({ code: 503 });
    const old = delayed();
    detail.mockResolvedValueOnce({ code: 404 }).mockResolvedValueOnce({ code: 403 });
    const hook = mount();
    const epoch = getSessionEpoch();
    await act(async () => {});
    const retry = hook.result.current.retry!;
    act(() => { retry(); });
    hook.rerender({ id: 'b', route: 'second', epoch });
    hook.rerender({ id: 'a', route: 'first', epoch });
    await act(async () => {});
    expect(hook.result.current.reason).toBe('denied');
    await act(async () => { old(legacy); retry(); await vi.advanceTimersByTimeAsync(10_000); });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'denied' });
    expect(detail).toHaveBeenCalledTimes(4);
  });

  it('withdraws immediately on account change and ignores old grants', async () => {
    detail.mockResolvedValueOnce(bound);
    const old = delayed();
    const hook = mount();
    await act(async () => {});
    expect(hook.result.current.detail).toEqual(bound.data);
    act(() => { clearSession(); });
    expect(hook.result.current).toMatchObject({ ...closed, status: 'loading' });
    hook.rerender({ id: 'a', route: 'second', epoch: getSessionEpoch() });
    act(() => { clearSession(); });
    detail.mockResolvedValueOnce({ code: 404 });
    hook.rerender({ id: 'a', route: 'third', epoch: getSessionEpoch() });
    await act(async () => { old(legacy); });
    expect(hook.result.current).toMatchObject({ ...closed, reason: 'missing' });
  });
});
