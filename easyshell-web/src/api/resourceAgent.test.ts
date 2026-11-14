import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from './request';
import {
  createResourceChatSession,
  getResourceAgent,
  getResourceChatSessionDetail,
  getResourceChatSessions,
  resolveResourceAgent,
} from './resourceAgent';
import type { ResourceAgentVO, ResourceChatSessionDetailVO } from '../types/resourceAgent';

const originalAdapter = request.defaults.adapter;
afterEach(() => { request.defaults.adapter = originalAdapter; });

function captureResponse(data: unknown) {
  const requests: InternalAxiosRequestConfig[] = [];
  request.defaults.adapter = ((config) => {
    requests.push(config);
    return Promise.resolve({ status: 200, statusText: 'OK', headers: {}, config,
      data: { code: 200, message: 'OK', data } });
  }) satisfies AxiosAdapter;
  return requests;
}

const resource: ResourceAgentVO = {
  id: 'resource-1', resourceType: 'HOST', resourceId: 'host-1', resourceGeneration: 3,
  displayName: 'Host employee', templateKey: 'host-employee',
  qualification: { historyReadable: true, resourceState: 'ACTIVE',
    conversationAvailable: true, executionAvailable: false, reason: 'READ_ONLY_AVAILABLE' },
};
const detail: ResourceChatSessionDetailVO = {
  session: { id: 'session-1', resourceAgentId: resource.id, mode: 'DIRECT', teamManaged: false,
    teamSchemaVersion: null, teamEnabledAt: null, archivedAt: null, revision: 0,
    title: 'Capacity', provider: null, messageCount: 0, createdAt: null, updatedAt: null },
  resourceAgent: resource,
};

describe('resource agent API through the real request wrapper', () => {
  it('resolves only a resource locator and preserves read-only qualification', async () => {
    const requests = captureResponse(resource);
    const locator = { resourceType: 'HOST' as const, resourceId: 'host/一',
      scope: { hosts: ['other'] }, userId: 42, sourceIp: 'private' };
    const response = await resolveResourceAgent(locator);
    expect(requests).toHaveLength(1);
    expect(requests[0].method).toBe('post');
    expect(request.getUri(requests[0])).toBe('/api/v1/ai/resource-agents/resolve');
    expect(JSON.parse(requests[0].data)).toEqual({ resourceType: 'HOST', resourceId: 'host/一' });
    expect(response.data).toEqual(resource);
  });

  it.each([
    { name: 'identity', call: getResourceAgent, path: '/api/v1/ai/resource-agents/seat%2F%E4%B8%80%3F%23%25', data: resource },
    { name: 'history', call: getResourceChatSessions, path: '/api/v1/ai/resource-agents/seat%2F%E4%B8%80%3F%23%25/sessions', data: [detail.session] },
    { name: 'session detail', call: getResourceChatSessionDetail, path: '/api/v1/ai/chat/sessions/seat%2F%E4%B8%80%3F%23%25', data: detail },
  ])('GETs $name with an encoded opaque ID and no write body', async ({ call, path, data }) => {
    const requests = captureResponse(data);
    const response = await call('seat/一?#%');
    expect(requests).toHaveLength(1);
    expect(requests[0].method).toBe('get');
    expect(request.getUri(requests[0])).toBe(path);
    expect(requests[0].data).toBeUndefined();
    expect(response.data).toEqual(data);
  });

  it('creates a session with only title under the encoded resource identity', async () => {
    const requests = captureResponse(detail);
    const input = { title: 'Capacity', resourceAgentId: 'different', scope: {}, userIP: 'private' };
    const response = await createResourceChatSession('seat/一?#%', input);
    expect(requests).toHaveLength(1);
    expect(requests[0].method).toBe('post');
    expect(request.getUri(requests[0])).toBe('/api/v1/ai/resource-agents/seat%2F%E4%B8%80%3F%23%25/sessions');
    expect(JSON.parse(requests[0].data)).toEqual({ title: 'Capacity' });
    expect(response.data).toEqual(detail);
  });

  it('preserves structured qualification failures without starting another request', async () => {
    const requests: InternalAxiosRequestConfig[] = [];
    const envelope = { code: 409, message: 'Conversation unavailable', data: null };
    request.defaults.adapter = ((config) => {
      requests.push(config);
      return Promise.reject(Object.assign(new Error('Conflict'), {
        config, response: { status: 409, data: envelope },
      }));
    }) satisfies AxiosAdapter;
    await expect(createResourceChatSession('resource-1', { title: null })).resolves.toEqual(envelope);
    expect(requests).toHaveLength(1);
  });
});
