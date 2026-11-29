import { afterEach, describe, expect, it } from 'vitest';
import type { AxiosAdapter } from 'axios';
import request from './request';
import { completeSetup } from './setup';

const originalAdapter = request.defaults.adapter;
afterEach(() => { request.defaults.adapter = originalAdapter; });
describe('setup deployment errors through the real request wrapper', () => {
  it('preserves a safe structured 503 deployment hint without storing the setup token', async () => {
    request.defaults.adapter = ((config) => Promise.reject(Object.assign(new Error('unavailable'), {
      config, response: { status: 503, data: { code: 503, message: 'Configure EASYSHELL_SETUP_TOKEN before completing setup.', data: null } },
    }))) as AxiosAdapter;
    const result = await completeSetup({ setupToken: 'temporary-deployment-proof', username: 'first-user', password: 'new-password', externalUrl: 'https://example.com' });
    expect(result).toEqual({ code: 503, data: null, message: 'Configure EASYSHELL_SETUP_TOKEN before completing setup.' });
    expect(sessionStorage.getItem('setupToken')).toBeNull();
    expect(localStorage.getItem('setupToken')).toBeNull();
  });
  it('continues rejecting non-setup 503 responses', async () => {
    request.defaults.adapter = ((config) => Promise.reject(Object.assign(new Error('unavailable'), {
      config, response: { status: 503, data: { code: 503, message: 'Internal failure', data: null } },
    }))) as AxiosAdapter;
    await expect(request.get('/v1/task')).rejects.toThrow('unavailable');
  });
  it('removes internal paths and stack details from setup deployment hints', async () => {
    request.defaults.adapter = ((config) => Promise.reject(Object.assign(new Error('unavailable'), {
      config, response: { status: 503, data: { code: 503, message: 'Setup unavailable at /srv/private/config com.example.SetupException: internal details', data: null } },
    }))) as AxiosAdapter;
    const result = await completeSetup({ setupToken: 'transient-proof', username: 'first-user', password: 'new-password', externalUrl: 'https://example.com' });
    expect(result.message).not.toContain('/srv/private');
    expect(result.message).not.toContain('SetupException');
    expect(result.message).not.toContain('transient-proof');
  });
});
