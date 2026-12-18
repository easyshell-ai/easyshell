import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import request, { clearSession, getSessionEpoch } from '../api/request';
import { useChatTargets } from './useChatTargets';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

const targetPath = '/v1/cluster/chat-targets';
const hostPath = '/v1/host/list';
const host = { id: 'a', hostname: 'Current', ip: '192.0.2.1' };
const cluster = { id: 7, name: 'Shared', description: 'Current description', membershipRevision: 3, agentIds: ['a'] };
const ok = (data: unknown) => ({ code: 200, data });

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

it('joins shared and empty memberships in two GETs and uses only current host metadata', async () => {
  const targets = [cluster, { ...cluster, id: 8, description: null },
    { ...cluster, id: 9, agentIds: [], agents: [{ id: 'stale' }] }];
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ok(path === hostPath ? [host, { id: 'b' }] : targets));
  const hook = renderHook(() => useChatTargets(getSessionEpoch(), '1'));
  await act(async () => {});
  expect(get.mock.calls.map(([path]) => path).sort()).toEqual([targetPath, hostPath]);
  expect(hook.result.current.targetsStatus).toBe('ready');
  expect(hook.result.current.targetTreeData).toMatchObject([
    { value: 'cluster_7', children: [{ value: 'a', title: 'Current (192.0.2.1)' }] },
    { value: 'cluster_8', children: [{ value: 'a' }] },
    { value: 'cluster_9', children: [] },
    { value: 'ungrouped', children: [{ value: 'b' }] },
  ]);
  expect(hook.result.current.catalog?.clusters.get(7)).toEqual({
    id: 7, name: 'Shared', description: 'Current description', membershipRevision: 3, agents: [host],
  });
});

it.each([
  ['duplicate cluster', [cluster, cluster], [host]],
  ['duplicate host', [cluster], [host, host]],
  ['duplicate member', [{ ...cluster, agentIds: ['a', 'a'] }], [host]],
  ['missing member', [{ ...cluster, agentIds: ['a', 'unknown'] }], [host]],
  ['absent membership', [{ ...cluster, agentIds: undefined }], [host]],
  ['negative revision', [{ ...cluster, membershipRevision: -1 }], [host]],
  ['zero revision on empty cluster', [{ ...cluster, membershipRevision: 0, agentIds: [] }], [host]],
  ['fractional revision', [{ ...cluster, membershipRevision: 1.5 }], [host]],
  ['invalid id', [{ ...cluster, id: 0 }], [host]],
  ['blank host', [], [{ id: ' ' }]],
] as const)('rejects the entire catalog for %s', async (_label, targets, hosts) => {
  vi.spyOn(request, 'get').mockImplementation(async path => ok(path === hostPath ? hosts : targets));
  const hook = renderHook(() => useChatTargets(getSessionEpoch(), '1'));
  await act(async () => {});
  expect(hook.result.current).toMatchObject({ targetsStatus: 'error', targetTreeData: [], catalog: null });
});

it('keeps opaque IDs intact and uses distinct keys for groups and every shared host occurrence', async () => {
  const hosts = [{ id: 'cluster_7' }, { id: 'ungrouped' }, { id: 'cluster_opaque' }];
  const targets = [7, 8].map(id => ({ ...cluster, id, agentIds: ['cluster_7'] }));
  vi.spyOn(request, 'get').mockImplementation(async path => ok(path === hostPath ? hosts : targets));
  const hook = renderHook(() => useChatTargets(getSessionEpoch(), '1'));
  await act(async () => {});
  const tree = hook.result.current.targetTreeData;
  const keys = tree.flatMap(group => [group.key, ...group.children!.map(child => child.key)]);
  expect(new Set(keys).size).toBe(7);
  expect(tree.map(group => group.children!.map(child => child.value))).toEqual([
    ['cluster_7'], ['cluster_7'], ['ungrouped', 'cluster_opaque'],
  ]);
});

it.each(['account', 'epoch'])('rejects late replies after changing %s, including a return to the same user', async change => {
  let finish!: (data: unknown) => void;
  const delayed = new Promise(resolve => { finish = resolve; });
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ok(path === hostPath ? [host] : [cluster]));
  const hook = renderHook((id: string | null) => useChatTargets(getSessionEpoch(), id), { initialProps: '1' as string | null });
  await act(async () => {});
  expect(hook.result.current.targetsStatus).toBe('ready');
  hook.rerender(null);
  expect(hook.result.current.catalog).toBeUndefined();
  expect(get).toHaveBeenCalledTimes(2);
  get.mockImplementationOnce(async () => ok(await delayed));
  hook.rerender('1');
  expect(hook.result.current.targetsStatus).toBe('loading');
  expect(hook.result.current.targetTreeData).toEqual([]);
  const signal = get.mock.calls[2][1]?.signal;
  get.mockImplementation(async () => ok([]));
  if (change === 'epoch') clearSession();
  hook.rerender(change === 'account' ? '2' : '1');
  expect(signal?.aborted).toBe(true);
  await act(async () => {});
  await act(async () => finish([cluster]));
  expect(hook.result.current).toMatchObject({ targetsStatus: 'ready', targetTreeData: [], catalog: { hosts: [] } });
});
