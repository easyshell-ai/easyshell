import { afterEach, beforeAll, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import type { InternalAxiosRequestConfig } from 'axios';
import request, { getSessionEpoch } from '../../api/request';
import type { SecurityFindingDetail } from '../../api/security';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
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
  sessionStorage.clear();
  vi.useRealTimers();
  request.defaults.adapter = originalAdapter;
});

const prefix = 'security.findingUx.scripts.';
const path = '/v1/security/findings/3/script-generations/VERIFY';
const receipt = { id: 14, findingId: 3, version: 2, kind: 'VERIFY', sha256: 'b'.repeat(64) };
const completed = { findingId: 3, kind: 'VERIFY', status: 'COMPLETED', runId: 'first', sessionId: 'session', receipt };

function cards(id: number, userId: number | null = 1) {
  return <VerifiedSessionContext.Provider value={userId === null ? null : { userId, epoch: getSessionEpoch() }}>
    <MemoryRouter><FindingScripts findingId={id} finding={{ id } as SecurityFindingDetail}
      hasVerification={false} onAddToChat={vi.fn()} /></MemoryRouter>
  </VerifiedSessionContext.Provider>;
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

it('restores a waiting generation only for the same verified account, finding and kind, with the original attempt', async () => {
  const replies = vi.fn()
    .mockReturnValueOnce({ ...completed, status: 'WAITING_INPUT' })
    .mockReturnValueOnce({ ...completed, runId: 'successor' })
    .mockReturnValueOnce({ ...completed, sessionId: 'other' })
    .mockReturnValueOnce(completed);
  const { generate, requests } = await mount(replies, () => [receipt]);
  fireEvent.click(generate);
  await screen.findByText(prefix + 'aiGen.waitingInputTitle');
  cleanup();

  const { rerender } = render(cards(3, null));
  const button = (await screen.findByText(prefix + 'verify.generateBtn')).closest('button')!;
  expect(button.disabled).toBe(true);
  rerender(cards(3, 2));
  expect(button.disabled).toBe(false);
  rerender(cards(4));
  await screen.findByText(prefix + 'verify.generateBtn');
  expect(requests).toHaveLength(1);

  rerender(cards(3));
  const check = await screen.findByText(prefix + 'aiGen.reQuerySubmissionBtn');
  expect(screen.getByText(prefix + 'verify.generateBtn').closest('button')?.disabled).toBe(true);
  expect(screen.getByText(prefix + 'remediate.generateBtn').closest('button')?.disabled).toBe(false);
  await act(async () => { fireEvent.click(check); });
  expect(screen.queryByText(prefix + 'aiGen.completedSaved')).toBeNull();
  fireEvent.click(check);
  await screen.findByText(prefix + 'aiGen.completedSaved');
  cleanup();
  render(cards(3));
  expect((await screen.findByText(prefix + 'verify.generateBtn')).closest('button')?.disabled).toBe(false);
  const key = requests[0].headers.get('Idempotency-Key');
  expect(requests.map(r => [r.method, r.url, r.headers.get('Idempotency-Key')])).toEqual(
    ['post', 'get', 'get', 'get'].map(method => [method, path, key]),
  );
});

it('persists the key before POST resolves and rechecks an unknown outcome across remounts', async () => {
  let resolve!: (value: unknown) => void;
  const pending = new Promise(done => { resolve = done; });
  const replies = vi.fn().mockReturnValueOnce(pending)
    .mockReturnValueOnce({ ...completed, status: 'UNKNOWN', sessionId: null, runId: null })
    .mockReturnValueOnce({ ...completed, status: 'WAITING_INPUT' });
  const { generate, requests } = await mount(replies);
  fireEvent.click(generate);
  cleanup();
  render(cards(3));
  await screen.findByText(prefix + 'aiGen.reQuerySubmissionBtn');
  await act(async () => { resolve(completed); });
  cleanup();
  render(cards(3));
  await screen.findByText(prefix + 'aiGen.waitingInputTitle');
  expect(requests.map(r => r.method)).toEqual(['post', 'get', 'get']);
  expect(new Set(requests.map(r => r.headers.get('Idempotency-Key'))).size).toBe(1);
});
