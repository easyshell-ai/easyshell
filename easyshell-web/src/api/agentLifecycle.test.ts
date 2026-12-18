import { beforeEach, describe, expect, it, vi } from 'vitest';
import request from './request';
import { migrateConnection, prepareModeSwitch, updateAgentConfig } from './agentLifecycle';

const transport = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn(), post: vi.fn() }));
vi.mock('./request', () => ({ default: transport }));

describe('generation-bound host requests', () => {
  beforeEach(() => { vi.resetAllMocks(); });

  it('rejects unsafe generation and missing switch method before transport', () => {
    expect(() => updateAgentConfig('host', {}, 0)).toThrow(RangeError);
    expect(() => migrateConnection('host', { targetUrl: 'https://new.example.com', confirm: true,
      expectedGeneration: Number.MAX_SAFE_INTEGER + 1 })).toThrow(RangeError);
    expect(() => prepareModeSwitch('host', { targetMode: 'bound', confirm: true, expectedGeneration: 7 } as never))
      .toThrow(TypeError);
    expect(request.put).not.toHaveBeenCalled();
    expect(request.post).not.toHaveBeenCalled();
  });

  it('keeps the generation out of editable config values', async () => {
    await updateAgentConfig('host#1', { heartbeatInterval: 45 }, 7);
    expect(request.put).toHaveBeenCalledExactlyOnceWith('/v1/host/host%231/agent-config',
      { heartbeatInterval: 45 }, { headers: { 'X-Host-Generation': '7' } });
  });

  it('sends the reviewed generation and method without looking up commands in the install list', async () => {
    transport.post.mockResolvedValue({ code: 200, message: '', data: {
      id: 'one', agentId: 'host#1', generation: 7, command: 'one-time-command',
    } });
    const switched = await prepareModeSwitch('host#1', {
      targetMode: 'bound', confirm: true, expectedAutomatic: false, expectedGeneration: 7,
    });
    await migrateConnection('host#1', { targetUrl: 'https://new.example.com', confirm: true, expectedGeneration: 7 });
    expect(request.post).toHaveBeenNthCalledWith(1, '/v1/host/host%231/mode-switch', {
      targetMode: 'bound', confirm: true, expectedAutomatic: false, expectedGeneration: 7,
    }, expect.anything());
    expect(request.post).toHaveBeenNthCalledWith(2, '/v1/host/host%231/connection-migration', {
      targetUrl: 'https://new.example.com', confirm: true, expectedGeneration: 7,
    }, expect.anything());
    expect(switched.data.status).toBe('WAITING');
    expect(request.get).not.toHaveBeenCalled();
  });
});
