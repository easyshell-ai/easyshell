import { act, cleanup, renderHook } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import request, { clearSession, getSessionEpoch } from '../api/request';
import { VerifiedSessionContext } from '../contexts/verifiedSession';
import { approvalRequest, pageApprovalCandidate, useAutoApprovePolicy, useMcpApproval, type AutoApprovePolicy } from './useAutoApprovePolicy';

const path = '/v1/ai/auto-approve';
const legacyKey = 'easyshell-chat-auto-approve:user:1';
const manual = { mode: 'OFF', levels: [], version: 2 };
const page: AutoApprovePolicy = { enabled: true, mode: 'frontend', levels: ['LOW'] };
const server = { mode: 'BACKEND', levels: ['HIGH'], version: 4 };
const ok = (data: unknown) => ({ code: 200, data });

function mount(sessionId: string | null, userId = 1) {
  const onError = vi.fn();
  let session = { epoch: getSessionEpoch(), userId };
  const hook = renderHook(({ id, enabled, view }) => useAutoApprovePolicy(onError, enabled, id, view), {
    initialProps: { id: sessionId, enabled: true, view: 0 },
    wrapper: ({ children }: PropsWithChildren) =>
      <VerifiedSessionContext.Provider value={session}>{children}</VerifiedSessionContext.Provider>,
  });
  function select(id: string | null, enabled = true, view = 0) {
    hook.rerender({ id, enabled, view });
  }
  function signIn(userId: number) {
    act(() => { clearSession(); });
    session = { epoch: getSessionEpoch(), userId };
    select(sessionId);
  }
  return { ...hook, signIn, select, onError };
}

afterEach(() => {
  cleanup();
  localStorage.removeItem(legacyKey);
  vi.restoreAllMocks();
});

describe('scoped approvals', () => {
  it('keeps incident shells out of ordinary page approval even with the same source and risk', () => {
    const ordinary = { id: 'task', name: 'Shell', sessionId: 'ops_incident_ordinary', source: 'ai_auto',
      canConfirm: true, riskLevel: 'LOW', approvalStatus: 'pending' };
    const levels = new Set(['LOW']);
    expect(pageApprovalCandidate(ordinary, ordinary.sessionId, levels)).toBe(true);
    const incident = { ...ordinary, opsSession: 'INCIDENT' as const, sessionId: 'opaque' };
    expect(pageApprovalCandidate(incident, incident.sessionId, levels)).toBe(false);
  });

  it('keeps each unsent chat or investigation local and discards consent even on draft → draft', async () => {
    localStorage.setItem(legacyKey, JSON.stringify(page));
    const get = vi.spyOn(request, 'get');
    const put = vi.spyOn(request, 'put');
    const { result, select, signIn } = mount(null);
    expect(result.current.ready).toBe(true);
    expect(approvalRequest(result.current.policy)).toBeUndefined();
    await act(async () => { await result.current.setPolicy(page); });
    expect(approvalRequest(result.current.policy)).toEqual({ mode: 'FRONTEND', levels: ['LOW'] });
    const previous = result.current;
    select(null, true, 1);
    expect(approvalRequest(result.current.policy)).toBeUndefined();
    expect(await previous.setPolicy(page)).toBe(false);
    await act(async () => { await result.current.setPolicy({ ...page, mode: 'backend' }); });
    expect(approvalRequest(result.current.policy)).toEqual({ mode: 'BACKEND', levels: ['LOW'] });
    signIn(2);
    expect(result.current.policy.enabled).toBe(false);
    expect(get).not.toHaveBeenCalled();
    expect(put).not.toHaveBeenCalled();
    expect(localStorage.getItem(legacyKey)).toBe(JSON.stringify(page));
  });

  it('never reads or writes before the operator and the active view are verified', async () => {
    const get = vi.spyOn(request, 'get').mockResolvedValue(ok(server));
    const put = vi.spyOn(request, 'put');
    const { result, select, signIn } = mount('chat', 0);
    expect(await result.current.setPolicy(page)).toBe(false);
    expect(get).not.toHaveBeenCalled();
    signIn(1);
    await act(async () => {});
    expect(result.current.policy.mode).toBe('backend');
    const captured = result.current;
    select('chat', false);
    expect(result.current.ready).toBe(false);
    expect(await captured.setPolicy(page)).toBe(false);
    expect(put).not.toHaveBeenCalled();
    expect(get).toHaveBeenCalledExactlyOnceWith(path, { params: { sessionId: 'chat' } });
  });

  it.each([null, { ...server, version: undefined }, { ...server, version: -1 }, { ...server, version: 0 },
    { ...server, levels: ['UNKNOWN'] }, { ...manual, levels: ['UNKNOWN'] },
    { ...manual, mode: 'FRONTEND', levels: [] }])('never uses cached consent when a read is unverified: %j', async value => {
    localStorage.setItem(legacyKey, JSON.stringify(page));
    vi.spyOn(request, 'get').mockResolvedValue(ok(value));
    const { result } = mount('chat');
    await act(async () => {});
    expect(result.current.ready).toBe(false);
    expect(result.current.failed).toBe(true);
    expect(result.current.policy.enabled).toBe(false);
    expect(await result.current.setPolicy(page)).toBe(false);
  });

  it('drops a late read after returning to the same session or changing accounts', async () => {
    let release!: (value: unknown) => void;
    const get = vi.spyOn(request, 'get').mockImplementationOnce(() => new Promise(resolve => { release = resolve; }))
      .mockResolvedValue(ok(manual));
    const { result, select, signIn } = mount('a');
    select('b');
    expect(result.current.ready).toBe(false);
    await act(async () => {});
    expect(get).toHaveBeenLastCalledWith(path, { params: { sessionId: 'b' } });
    select('a');
    await act(async () => { release(ok(server)); });
    expect(result.current.version).toBe(2);
    expect(result.current.policy.enabled).toBe(false);
    const beforeLogout = result.current;
    signIn(2);
    await act(async () => {});
    expect(await beforeLogout.setPolicy(page)).toBe(false);
    expect(result.current.policy.enabled).toBe(false);
  });

  it('persists both page and server decisions with the loaded version and rejects stale controls', async () => {
    vi.spyOn(request, 'get').mockResolvedValue(ok(manual));
    const put = vi.spyOn(request, 'put').mockResolvedValueOnce(ok({ ...approvalRequest(page), version: 3 }))
      .mockResolvedValueOnce(ok(server)).mockResolvedValueOnce(ok({ ...manual, version: 5 }));
    const { result } = mount('chat');
    await act(async () => {});
    const original = result.current;
    await act(async () => {
      const saving = original.setPolicy(page);
      expect(original.isCurrent()).toBe(false);
      expect(await original.setPolicy({ ...page, mode: 'backend' })).toBe(false);
      expect(await saving).toBe(true);
    });
    expect(result.current.policy).toEqual(page);
    expect(await original.setPolicy(page)).toBe(false);
    await act(async () => { await result.current.setPolicy({ ...page, levels: ['HIGH'], mode: 'backend' }); });
    await act(async () => { await result.current.setPolicy({ ...result.current.policy, enabled: false }); });
    expect(put.mock.calls).toEqual([
      [path, { mode: 'FRONTEND', levels: ['LOW'], version: 2 }, { params: { sessionId: 'chat' } }],
      [path, { mode: 'BACKEND', levels: ['HIGH'], version: 3 }, { params: { sessionId: 'chat' } }],
      [path, { mode: 'OFF', levels: [], version: 4 }, { params: { sessionId: 'chat' } }],
    ]);
    expect(result.current.policy.enabled).toBe(false);
    expect(result.current.version).toBe(5);
    expect(localStorage.getItem(legacyKey)).toBeNull();
  });

  it('requires a fresh read after a conflicting revocation and never restores the old policy', async () => {
    vi.spyOn(request, 'get').mockResolvedValueOnce(ok({ ...approvalRequest(page), version: 1 })).mockResolvedValue(ok(manual));
    const put = vi.spyOn(request, 'put').mockResolvedValue({ code: 409 });
    const { result, onError } = mount('chat');
    await act(async () => {});
    await act(async () => { await result.current.setPolicy({ ...page, enabled: false }); });
    expect(onError).toHaveBeenCalledOnce();
    expect(result.current.ready).toBe(false);
    expect(result.current.policy.enabled).toBe(false);
    await act(async () => { result.current.reload(); });
    expect(result.current.version).toBe(2);
    expect(result.current.policy.enabled).toBe(false);
    expect(put).toHaveBeenCalledOnce();
  });

  it('discards a delayed save and its errors on account change', async () => {
    vi.spyOn(request, 'get').mockResolvedValue(ok(manual));
    let release!: (value: unknown) => void;
    vi.spyOn(request, 'put').mockImplementationOnce(() => new Promise(resolve => { release = resolve; }));
    const { result, signIn, onError } = mount('chat');
    await act(async () => {});
    act(() => { void result.current.setPolicy(page); });
    expect(result.current.saving).toBe(true);
    signIn(2);
    await act(async () => { release({ code: 409 }); });
    expect(onError).not.toHaveBeenCalled();
    expect(result.current.ready).toBe(true);
    expect(result.current.policy.enabled).toBe(false);
  });

  it('keeps MCP independent, scopes it to the existing chat and ignores its old controls', async () => {
    const user = { epoch: getSessionEpoch(), userId: 1 };
    const get = vi.spyOn(request, 'get').mockResolvedValue(ok({ enabled: false, version: 7 }));
    const put = vi.spyOn(request, 'put').mockResolvedValue(ok({ enabled: true, version: 8 }));
    const { result, rerender } = renderHook(id => useMcpApproval(id), {
      initialProps: '',
      wrapper: ({ children }: PropsWithChildren) =>
        <VerifiedSessionContext.Provider value={user}>{children}</VerifiedSessionContext.Provider>,
    });
    expect(get).not.toHaveBeenCalled();
    rerender('alpha');
    await act(async () => {});
    const captured = result.current;
    expect(get).toHaveBeenCalledExactlyOnceWith(`${path}/external-mcp`, { params: { sessionId: 'alpha' } });
    await act(async () => { await captured.save({ enabled: true, version: 7 }); });
    expect(result.current.data?.enabled).toBe(true);
    rerender('beta');
    expect(result.current.data).toBeUndefined();
    await act(async () => {});
    expect(result.current.data?.enabled).toBe(false);
    expect(await captured.save({ enabled: true, version: 7 })).toBe(false);
    expect(put).toHaveBeenCalledExactlyOnceWith(`${path}/external-mcp`, { enabled: true, version: 7 }, { params: { sessionId: 'alpha' } });
  });
});
