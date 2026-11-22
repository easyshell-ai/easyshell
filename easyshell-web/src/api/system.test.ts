import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from './request';
import { createUser, getUserDirectory, getUserList, resetUserPassword } from './system';

const originalAdapter = request.defaults.adapter;
let captured: InternalAxiosRequestConfig | undefined;

function ok<T>(config: InternalAxiosRequestConfig, data: T) {
  return Promise.resolve({
    data: { code: 200, message: '', data },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  });
}

afterEach(() => {
  request.defaults.adapter = originalAdapter;
  captured = undefined;
});

describe('account administration API token handling', () => {
  it('sends the setup token only as a header on account administration reads', async () => {
    request.defaults.adapter = ((config: InternalAxiosRequestConfig) => {
      captured = config;
      return ok(config, []);
    }) as AxiosAdapter;

    await getUserList('synthetic-installation-proof');

    expect(captured?.url).toBe('/v1/user/list');
    expect(captured?.url).not.toContain('synthetic-installation-proof');
    expect(captured?.params).toBeUndefined();
    expect(captured?.headers['X-EasyShell-Setup-Token']).toBe('synthetic-installation-proof');
  });

  it('sends the token on mutations and keeps it out of the URL', async () => {
    request.defaults.adapter = ((config: InternalAxiosRequestConfig) => {
      captured = config;
      return ok(config, { id: 2, username: 'new-account' });
    }) as AxiosAdapter;

    await createUser({ username: 'new-account', password: 'synthetic-password' }, 'synthetic-installation-proof');
    expect(captured?.url).toBe('/v1/user');
    expect(captured?.headers['X-EasyShell-Setup-Token']).toBe('synthetic-installation-proof');

    await resetUserPassword(2, { newPassword: 'another-password' }, 'synthetic-installation-proof');
    expect(captured?.url).toBe('/v1/user/2/password');
    expect(captured?.url).not.toContain('synthetic-installation-proof');
    expect(captured?.headers['X-EasyShell-Setup-Token']).toBe('synthetic-installation-proof');
  });

  it('returns the deployment 503 envelope so the gate can explain missing configuration', async () => {
    request.defaults.adapter = ((config: InternalAxiosRequestConfig) => Promise.reject(Object.assign(new Error('unavailable'), {
      config,
      response: { status: 503, data: { code: 503, message: 'Account administration credential is not configured.', data: null } },
    }))) as AxiosAdapter;

    const result = await getUserList('synthetic-installation-proof');
    expect(result.code).toBe(503);
    expect(result.message).toContain('not configured');
  });

  it('never sends the setup token to the ordinary user directory', async () => {
    request.defaults.adapter = ((config: InternalAxiosRequestConfig) => {
      captured = config;
      return ok(config, [{ id: 3, username: 'active-user', status: 1 }]);
    }) as AxiosAdapter;

    const result = await getUserDirectory();
    expect(result.code).toBe(200);
    expect(captured?.url).toBe('/v1/user/directory');
    expect(captured?.headers['X-EasyShell-Setup-Token']).toBeUndefined();
  });
});
