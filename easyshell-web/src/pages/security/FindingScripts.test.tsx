import { afterEach, beforeAll, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import type { InternalAxiosRequestConfig } from 'axios';
import request from '../../api/request';
import type { SecurityFindingDetail } from '../../api/security';
import FindingScripts from './FindingScripts';

vi.mock('react-i18next', async importOriginal => {
  const original = await importOriginal<typeof import('react-i18next')>();
  const t = (key: string) => key;
  return { ...original, useTranslation: () => ({ t }) };
});

const originalAdapter = request.defaults.adapter;
beforeAll(() => {
  vi.stubGlobal('matchMedia', () => ({
    matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {},
  }));
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  return () => { vi.unstubAllGlobals(); };
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  request.defaults.adapter = originalAdapter;
});

const prefix = 'security.findingUx.scripts.';
const path = '/v1/security/findings/3/script-generations/VERIFY';
const receipt = { id: 14, findingId: 3, version: 2, kind: 'VERIFY', sha256: 'b'.repeat(64) };
const completed = { findingId: 3, kind: 'VERIFY', status: 'COMPLETED', runId: 'first', sessionId: 'session', receipt };

function cards(id: number) {
  return <MemoryRouter><FindingScripts findingId={id} finding={{ id } as SecurityFindingDetail}
    hasVerification={false} onAddToChat={vi.fn()} /></MemoryRouter>;
}

async function mount(reply: (config: InternalAxiosRequestConfig) => unknown, versions: () => unknown = () => []) {
  const requests: InternalAxiosRequestConfig[] = [];
  request.defaults.adapter = async config => {
    let data;
    if (config.method === 'get' && config.url?.endsWith('/script-versions')) data = await versions();
    else if (config.method === 'get' && config.url?.endsWith('/attempts')) data = { items: [] };
    else {
      requests.push(config);
      data = await reply(config);
    }
    return { config, status: 200, statusText: 'OK', headers: {}, data: { code: 200, message: '', data } };
  };
  const { rerender } = render(cards(3));
  const generate = (await screen.findByText(prefix + 'verify.generateBtn')).closest('button')!;
  return { requests, generate, rerender };
}

it('recovers a lost POST only by keyed GET, waits in the bound session and verifies the saved version', async () => {
  let calls = 0;
  const versions = vi.fn().mockReturnValueOnce([]).mockReturnValue([receipt]);
  const { requests, generate } = await mount(() => {
    if (++calls === 1) throw new Error();
    return calls === 2 ? { ...completed, status: 'WAITING_INPUT' } : completed;
  }, versions);
  fireEvent.click(generate);
  const check = await screen.findByText(prefix + 'aiGen.reQuerySubmissionBtn');
  expect(generate.disabled).toBe(true);
  fireEvent.click(generate);
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
  expect(requests).toHaveLength(1);
  await act(async () => { fireEvent.click(check); fireEvent.click(check); });
  expect(screen.getByText(prefix + 'aiGen.openSessionLink').closest('a')?.getAttribute('href')).toBe('/ai/chat?session=session');
  expect(document.querySelector('a[href="/approvals"]')).toBeNull();
  expect(versions).toHaveBeenCalledTimes(1);
  await act(async () => { await vi.advanceTimersByTimeAsync(3000); });
  expect(screen.getByText(prefix + 'aiGen.completedSaved')).toBeTruthy();
  expect(versions).toHaveBeenCalledTimes(2);
  await act(async () => { await vi.advanceTimersByTimeAsync(6000); });
  const key = requests[0].headers.get('Idempotency-Key');
  expect(key).toBeTruthy();
  expect(requests.map(r => [r.method, r.baseURL, r.url, r.data, r.headers.get('Idempotency-Key')])).toEqual(
    ['post', 'get', 'get'].map(method => [method, '/api', path, undefined, key]),
  );
});

it('does not use a stale listing to verify a receipt', async () => {
  const versions = vi.fn().mockReturnValueOnce([receipt]).mockReturnValue([{ ...receipt, version: 3 }]);
  const { generate } = await mount(() => completed, versions);
  fireEvent.click(generate);
  await screen.findByText(prefix + 'aiGen.completedEmptyTitle');
  expect(versions).toHaveBeenCalledTimes(2);
  expect(screen.queryByText(prefix + 'aiGen.completedSaved')).toBeNull();
});

it('preserves HTTP denial even when the envelope resembles a success', async () => {
  const { requests } = await mount(config => {
    throw { config, response: { status: 403, data: { code: 200, data: completed } } };
  });
  fireEvent.click(screen.getByText(prefix + 'remediate.generateBtn'));
  await screen.findByText('errors.ACCESS_DENIED');
  expect(screen.queryByText(prefix + 'aiGen.reQuerySubmissionBtn')).toBeNull();
  expect(requests.map(r => r.url)).toEqual(['/v1/security/findings/3/script-generations/REMEDIATE']);
});

it('does not retain a cached version or claim a save when the listing denies access', async () => {
  const versions = vi.fn().mockReturnValueOnce([receipt]).mockRejectedValue({ response: { status: 403 } });
  const { generate } = await mount(() => completed, versions);
  fireEvent.click(generate);
  await screen.findByText('errors.ACCESS_DENIED');
  expect(screen.queryByTestId('finding-script-card-verify')).toBeNull();
  expect(screen.queryByText(prefix + 'aiGen.completedSaved')).toBeNull();
});

it('drops a late submission after switching findings', async () => {
  let resolve!: (value: unknown) => void;
  const result = new Promise(done => { resolve = done; });
  const { requests, generate, rerender } = await mount(() => result);
  fireEvent.click(generate);
  rerender(cards(4));
  await act(async () => { resolve(completed); });
  expect(requests[0].signal?.aborted).toBe(true);
  expect(screen.queryByText(prefix + 'aiGen.completedSaved')).toBeNull();
  expect(screen.queryByText(prefix + 'aiGen.openSessionLink')).toBeNull();
});
