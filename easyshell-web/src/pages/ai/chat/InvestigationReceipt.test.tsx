import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import request, { clearSession } from '../../../api/request';
import translations from '../../../i18n/investigationReceipt.json';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import EvidenceCards from './EvidenceCards';
import InvestigationReceipt, { type InvestigationProgress } from './InvestigationReceipt';

const locale = vi.hoisted(() => ({ language: 'en-US' }));
vi.mock('../../../i18n', () => ({ default: { language: 'en-US', t: (key: string) => key } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n: locale, t: (key: string) => key }) }));

const action = { domain: 'SECURITY_SCAN', status: 'RUNNING', ref: 'security_scan:123', canStop: true, coverage: 'COMPLETE' };
const ok = (data: unknown) => ({ code: 200, data });
const record = (fields = {}) => ok({ ...action, version: 3, ...fields });
const copy = translations['en-US'];
const read = () => vi.spyOn(request, 'get').mockResolvedValue(record());
const post = () => vi.spyOn(request, 'post').mockRejectedValue(new Error('private error'));
const button = (name: string) => screen.getByRole('button', { name });
const status = () => screen.getByRole('status').textContent;
const refresh = () => fireEvent.click(button('common.refresh'));
const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

function pending() {
  let resolve!: (response: unknown) => void;
  const promise = new Promise(done => { resolve = done; });
  return { promise, finish: (response: unknown) => act(async () => { resolve(response); }) };
}

beforeEach(() => {
  locale.language = 'en-US';
  vi.useFakeTimers();
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('directs an unbound request to verification without starting, stopping or polling anything', async () => {
  const get = read();
  const send = post();
  render(<InvestigationReceipt value={{ domain: action.domain, status: 'UNKNOWN', coverage: 'PARTIAL', canStop: false }} />);
  expect(status()).toContain(copy.states.UNKNOWN);
  expect(status()).toContain(copy.verify);
  expect(screen.getByRole('link').getAttribute('href')).toBe('/security');
  expect(screen.queryByRole('button')).toBeNull();
  await advance(30000);
  expect(get).not.toHaveBeenCalled();
  expect(send).not.toHaveBeenCalled();
});

it('rejects malformed identities, domains, states and coverage before issuing requests or exposing controls', () => {
  const get = read();
  const send = post();
  const invalid = ['0', '-1', '001', '1.2', '1e3', '9007199254740992', '1:2', '3?start=true', '../8', '9/stop']
    .map(id => ({ ref: `security_scan:${id}` }));
  render(<>{[...invalid, { ref: 'ops:123' }, { domain: 'SECURITY_REPORT' }, { status: 'toString' }, { coverage: 'INVALID' }]
    .map((fields, i) => <InvestigationReceipt key={i} value={{ ...action, ...fields }} />)}</>);
  expect(screen.queryByRole('link')).toBeNull();
  expect(screen.queryByRole('button')).toBeNull();
  expect(get).not.toHaveBeenCalled();
  expect(send).not.toHaveBeenCalled();
});

it.each(['UNKNOWN', 'PENDING'])('distinguishes %s from execution, counts only recorded receipts and never infers stop access', async status => {
  const get = read().mockResolvedValueOnce(record({
    status: 'RUNNING', coverage: 'PARTIAL', targetCount: 3, targetsWithSuccessfulReceipt: null,
    minimumTargetsWithSuccessfulReceipt: 1, canStop: true, asOf: '2026-12-14T06:00:00Z',
    title: 'hidden', url: 'https://invalid.test', logs: 'hidden', scanId: 99,
  })).mockResolvedValueOnce(record({ status: 'PARTIAL', targetCount: 3, targetsWithSuccessfulReceipt: 0 }));
  const send = post();
  render(<InvestigationReceipt value={{ ...action, status, canStop: false }} />);
  const region = screen.getByRole('status');
  expect(region.getAttribute('aria-atomic')).toBe('true');
  expect(region.textContent).toContain(copy.states[status as 'PENDING' | 'UNKNOWN']);
  const link = screen.getByRole('link', { name: copy.view });
  expect(link.getAttribute('href')).toBe('/security/scans/123?view=evidence');
  link.focus();
  await advance(0);
  expect(get).toHaveBeenCalledExactlyOnceWith('/v1/ai/activity/records/security_scan%3A123', { signal: expect.any(AbortSignal) });
  expect(region.textContent).toContain('Running');
  expect(region.textContent).toContain('Partial coverage');
  expect(screen.getByText('Targets with a successful receipt').nextElementSibling?.textContent).toBe('≥ 1');
  expect(screen.getByText('Targets').nextElementSibling?.textContent).toBe('3');
  expect(document.querySelector('time')?.dateTime).toBe('2026-12-14T06:00:00Z');
  expect(document.body.textContent).not.toMatch(/hidden|invalid\.test|99|%/);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  await advance(5000);
  expect(region.textContent).toContain('Partially completed');
  expect(region.textContent).not.toContain('Partial coverage');
  expect(screen.getByText('Targets with a successful receipt').nextElementSibling?.textContent).toBe('0');
  expect(document.activeElement).toBe(link);
  await advance(30000);
  expect(get).toHaveBeenCalledTimes(2);
  expect(send).not.toHaveBeenCalled();
});

it.each(['CANCELLED', 'FAILED', 'PARTIAL', 'COMPLETED'])('refreshes %s only on demand, with no stop even for an inconsistent grant', async status => {
  const result = pending();
  const get = read().mockReturnValueOnce(result.promise);
  render(<InvestigationReceipt value={{ ...action, status }} />);
  await advance(10000);
  expect(get).not.toHaveBeenCalled();
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  refresh();
  const loading = button('common.loading');
  expect(loading.getAttribute('aria-busy')).toBe('true');
  fireEvent.click(loading);
  await result.finish(record({ status, targetCount: 2 }));
  expect(screen.getByText('Targets').nextElementSibling?.textContent).toBe('2');
  await advance(10000);
  expect(get).toHaveBeenCalledOnce();
});

it.each([true, false])('keeps the actual disclosure in sync through refresh, collapse and reopen (latest: %s)', async latest => {
  const value = Object.freeze({ ...action, ref: 'security_scan:83', coverage: 'PARTIAL' });
  const running = { ref: value.ref, version: 7, targetCount: 10, targetsWithSuccessfulReceipt: 2, asOf: '2026-11-22T01:03:00Z' };
  const completed = { ...running, status: 'COMPLETED', version: 8, targetsWithSuccessfulReceipt: 10, asOf: '2026-11-22T01:10:00Z' };
  const get = read().mockResolvedValueOnce(ok({ items: [{ kind: 'ACTION', value }] }))
    .mockResolvedValueOnce(record(running)).mockResolvedValueOnce(record(completed))
    .mockResolvedValueOnce(record({ ...running, coverage: 'PARTIAL' }));
  const send = post();
  render(<EvidenceCards sessionId="global-contract" messageId={17} latest={latest} />);
  await advance(0);
  const toggle = screen.getByRole('button', { name: /Sources and tools/ });
  if (latest) expect(toggle.textContent).toContain('Security scans #83: RUNNING · Partial coverage');
  else expect(get).not.toHaveBeenCalled();
  fireEvent.click(toggle);
  await advance(0);
  expect(toggle.textContent).toBe('Sources and tools · Security scans #83: RUNNING');
  expect(get).toHaveBeenLastCalledWith('/v1/ai/activity/records/security_scan%3A83', { signal: expect.any(AbortSignal) });
  const control = button('common.refresh');
  control.focus();
  refresh();
  await advance(0);
  const finalSummary = 'Sources and tools · Security scans #83: COMPLETED';
  expect(toggle.textContent).toBe(finalSummary);
  expect(document.activeElement).toBe(control);
  expect(status()).toContain('Completed');
  expect(status()).not.toMatch(/Running|Partial coverage/);
  toggle.focus();
  fireEvent.click(toggle);
  expect(toggle.getAttribute('aria-expanded')).toBe('false');
  expect(toggle.textContent).toBe(finalSummary);
  expect(screen.queryByRole('status')).toBeNull();
  await advance(15000);
  fireEvent.click(toggle);
  expect(document.activeElement).toBe(toggle);
  expect(toggle.textContent).toBe(finalSummary);
  expect(status()).toContain('Completed');
  expect(screen.getByText('Targets with a successful receipt').nextElementSibling?.textContent).toBe('10');
  expect(document.querySelector('time')?.dateTime).toBe(completed.asOf);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  await advance(15000);
  expect(get).toHaveBeenCalledTimes(3);
  refresh();
  await advance(0);
  expect(status()).toContain(copy.stale);
  expect(toggle.textContent).toBe(finalSummary);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  expect(send).not.toHaveBeenCalled();
});

it('keeps a manually corrected terminal status on reopen without reactivating the scan', async () => {
  const value = { ...action, status: 'PARTIAL', coverage: 'PARTIAL', canStop: false };
  const get = read().mockResolvedValueOnce(ok({ items: [{ kind: 'ACTION', value }] }))
    .mockResolvedValueOnce(record({ status: 'COMPLETED', version: 8 }));
  const send = post();
  render(<EvidenceCards sessionId="s" messageId={24} actionsOnly />);
  await advance(0);
  const toggle = screen.getByRole('button', { name: /Security scans #123/ });
  fireEvent.click(toggle);
  expect(status()).toContain(copy.states.PARTIAL);
  refresh();
  await advance(0);
  fireEvent.click(toggle);
  fireEvent.click(toggle);
  await advance(10000);
  expect(toggle.textContent).toBe('Sources and tools · Security scans #123: COMPLETED');
  expect(status()).toContain(copy.states.COMPLETED);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  expect(get).toHaveBeenCalledTimes(2);
  expect(send).not.toHaveBeenCalled();
});

it('keeps concurrent live updates separate and drops them on a different response with the same scan ID', async () => {
  const other = { ...action, ref: 'security_scan:84', canStop: false };
  const next = pending();
  const get = read().mockResolvedValueOnce(ok({ items: [
    { kind: 'ACTION', value: action }, { kind: 'ACTION', value: other },
  ] })).mockResolvedValueOnce(record({ status: 'WAITING', coverage: 'PARTIAL' }))
    .mockResolvedValueOnce(record({ ref: other.ref, status: 'FAILED' }))
    .mockResolvedValueOnce(record({ status: 'COMPLETED', version: 4 }))
    .mockResolvedValueOnce(ok({ items: [{ kind: 'ACTION', value: { ...action, status: 'PENDING', canStop: false } }] }))
    .mockReturnValueOnce(next.promise);
  const send = post();
  const view = render(<EvidenceCards sessionId="s" runId="first" latest />);
  await advance(0);
  const toggle = screen.getByRole('button', { name: /Sources and tools/ });
  fireEvent.click(toggle);
  await advance(0);
  expect(toggle.textContent).toBe('Sources and tools · Security scans #123: WAITING · Partial coverage · Security scans #84: FAILED');
  const link = screen.getByRole('link', { description: 'Security investigation #123' });
  link.focus();
  await advance(5000);
  expect(toggle.textContent).toBe('Sources and tools · Security scans #123: COMPLETED · Security scans #84: FAILED');
  expect(document.activeElement).toBe(link);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  view.rerender(<EvidenceCards sessionId="s" runId="second" latest />);
  await advance(0);
  expect(toggle.textContent).toBe('Sources and tools · Security scans #123: PENDING');
  expect(status()).toContain(copy.states.PENDING);
  await next.finish(record({ ref: other.ref, status: 'COMPLETED', canStop: true }));
  expect(toggle.textContent).toBe('Sources and tools · Security scans #123: PENDING');
  expect(status()).toContain(copy.stale);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  expect(get).toHaveBeenCalledTimes(6);
  expect(send).not.toHaveBeenCalled();
});

it('never publishes superseded or detached reads and scopes restored progress to the scan and account', async () => {
  const superseded = pending();
  const detached = pending();
  const get = read().mockReturnValueOnce(superseded.promise)
    .mockResolvedValueOnce(record({ status: 'WAITING', coverage: 'PARTIAL' })).mockReturnValueOnce(detached.promise);
  const send = post();
  const publish = vi.fn<(next: InvestigationProgress) => void>();
  const view = render(<InvestigationReceipt value={action} onProgress={publish} />);
  refresh();
  await advance(0);
  await superseded.finish(record({ status: 'FAILED', version: 8 }));
  expect(publish).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ status: 'WAITING', coverage: 'PARTIAL' }));
  const saved = publish.mock.calls[0][0];
  await advance(5000);
  view.unmount();
  expect(get.mock.calls[2][1]?.signal?.aborted).toBe(true);
  await detached.finish(record({ status: 'CANCELLED', version: 9 }));
  expect(publish).toHaveBeenCalledOnce();
  const other = render(<InvestigationReceipt value={{ ...action, ref: 'security_scan:42' }} progress={saved} />);
  expect(status()).toContain('#42 · Running');
  other.unmount();
  act(() => clearSession());
  render(<InvestigationReceipt value={{ ...action, canStop: false }} progress={saved} />);
  expect(status()).toContain('#123 · Running');
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  await advance(0);
  expect(send).not.toHaveBeenCalled();
});

it('detaches hidden and offscreen reads, ignores late records and stops polling on unmount', async () => {
  let intersect!: (visible: boolean) => void;
  const disconnect = vi.fn();
  vi.stubGlobal('IntersectionObserver', class {
    constructor(callback: (entries: { isIntersecting: boolean }[]) => void) {
      intersect = visible => callback([{ isIntersecting: visible }]);
    }
    observe() {}
    disconnect = disconnect;
  });
  const visibility = vi.spyOn(document, 'visibilityState', 'get');
  const slow = pending();
  const get = read().mockReturnValueOnce(slow.promise);
  const send = post();
  const view = render(<InvestigationReceipt value={action} />);
  await advance(10000);
  expect(get).not.toHaveBeenCalled();
  act(() => intersect(true));
  await advance(15000);
  expect(get).toHaveBeenCalledOnce();
  visibility.mockReturnValue('hidden');
  fireEvent(document, new Event('visibilitychange'));
  expect(get.mock.calls[0][1]?.signal?.aborted).toBe(true);
  await advance(15000);
  expect(get).toHaveBeenCalledOnce();
  visibility.mockReturnValue('visible');
  fireEvent(document, new Event('visibilitychange'));
  await slow.finish(record({ status: 'FAILED' }));
  expect(status()).toContain('Running');
  act(() => intersect(false));
  await advance(15000);
  expect(get).toHaveBeenCalledTimes(2);
  act(() => intersect(true));
  view.unmount();
  expect(disconnect).toHaveBeenCalled();
  expect(get.mock.calls[2][1]?.signal?.aborted).toBe(true);
  await advance(15000);
  expect(get).toHaveBeenCalledTimes(3);
  expect(send).not.toHaveBeenCalled();
});

it('keeps confirmation independent of reply stop, blur and Escape, and waits for a verified final state', async () => {
  const earlier = pending();
  const response = pending();
  const get = read().mockReturnValueOnce(earlier.promise).mockResolvedValueOnce(record({ status: 'CANCELLED' }));
  const send = post().mockReturnValueOnce(response.promise);
  render(<InvestigationReceipt value={action} />);
  expect(screen.getByText(copy.independent)).toBeTruthy();
  const trigger = button(copy.stop);
  fireEvent.click(trigger);
  expect(document.activeElement).toBe(button('common.cancel'));
  const panel = screen.getByRole('group', { name: 'Stop investigation #123?' });
  expect(panel.textContent).toContain(copy.impact);
  fireEvent.blur(window);
  fireEvent.keyDown(button('common.cancel'), { key: 'Escape' });
  expect(document.activeElement).toBe(trigger);
  expect(screen.queryByRole('group')).toBeNull();
  fireEvent.click(trigger);
  fireEvent.click(button('common.cancel'));
  expect(send).not.toHaveBeenCalled();
  fireEvent.click(trigger);
  const confirm = button(copy.confirmStop);
  fireEvent.click(confirm);
  fireEvent.click(confirm);
  expect(send).toHaveBeenCalledExactlyOnceWith('/v1/security/scans/123/stop');
  expect(get.mock.calls[0][1]?.signal?.aborted).toBe(true);
  expect(status()).toContain(copy.sending);
  expect(document.activeElement).toBe(button('common.refresh'));
  refresh();
  await advance(15000);
  expect(get).toHaveBeenCalledOnce();
  await response.finish(ok({ id: 123, status: 'RUNNING', version: 3 }));
  await earlier.finish(record({ status: 'COMPLETED' }));
  expect(status()).toContain(copy.requested);
  expect(status()).not.toMatch(/Cancelled|Completed/);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  await advance(5000);
  expect(status()).toContain('Cancelled');
  expect(status()).not.toContain(copy.requested);
  await advance(15000);
  expect(get).toHaveBeenCalledTimes(2);
  expect(send).toHaveBeenCalledOnce();
});

it('displays the actual outcome if an investigation finishes before the stop takes effect', async () => {
  const get = read().mockResolvedValue(record({ status: 'WAITING' }));
  const send = post().mockResolvedValue(ok({ id: 123, status: 'COMPLETED', version: 4 }));
  render(<InvestigationReceipt value={{ ...action, status: 'PENDING' }} />);
  await advance(0);
  fireEvent.click(button(copy.stop));
  fireEvent.click(button(copy.confirmStop));
  await advance(15000);
  expect(status()).toContain('Completed');
  expect(status()).not.toContain('Cancelled');
  expect(get).toHaveBeenCalledOnce();
  expect(send).toHaveBeenCalledOnce();
});

it('identifies each action to screen readers and stops only the selected investigation', async () => {
  read().mockResolvedValueOnce(record()).mockResolvedValueOnce(record({ ref: 'security_scan:42' }));
  const send = post().mockResolvedValue(ok({ id: 42, status: 'CANCELLED', version: 4 }));
  render(<>
    <InvestigationReceipt value={action} />
    <InvestigationReceipt value={{ ...action, ref: 'security_scan:42' }} />
  </>);
  await advance(0);
  const description = 'Security investigation #42';
  expect(screen.getByRole('link', { description }).getAttribute('href')).toBe('/security/scans/42?view=evidence');
  fireEvent.click(screen.getByRole('button', { name: copy.stop, description }));
  expect(screen.getByRole('group', { name: 'Stop investigation #42?', description: copy.impact })).toBeTruthy();
  fireEvent.click(button(copy.confirmStop));
  await advance(0);
  expect(send).toHaveBeenCalledExactlyOnceWith('/v1/security/scans/42/stop');
  expect(screen.getAllByRole('status').map(region => region.textContent)).toEqual([
    'Security investigation #123 · Running', 'Security investigation #42 · Cancelled',
  ]);
});

it('does not transfer confirmation, requests or results to another identity or account', async () => {
  const late = pending();
  const get = read().mockResolvedValueOnce(record()).mockResolvedValue(record({ ref: 'security_scan:42', status: 'WAITING' }));
  const send = post().mockReturnValueOnce(late.promise);
  const view = render(<InvestigationReceipt value={action} />);
  await advance(0);
  fireEvent.click(button(copy.stop));
  fireEvent.click(button(copy.confirmStop));
  view.rerender(<InvestigationReceipt value={{ ...action, ref: 'security_scan:42' }} />);
  await late.finish(ok({ id: 123, status: 'CANCELLED' }));
  expect(status()).toContain('#42');
  expect(status()).toContain(copy.states.WAITING);
  fireEvent.click(button(copy.stop));
  act(() => clearSession());
  expect(screen.queryByRole('button')).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
  await advance(10000);
  expect(get).toHaveBeenCalledTimes(2);
  expect(send).toHaveBeenCalledOnce();
});

it.each([
  { domain: 'TASK' }, { ref: 'security_scan:9' }, { status: 'STOPPED' }, { coverage: 'UNAVAILABLE' },
  { targetCount: -1 }, { targetCount: 1, targetsWithSuccessfulReceipt: 2 }, { asOf: 'bad' }, { version: 2 },
  { version: '4' },
])('retains only last known facts on an invalid or obsolete read: %o', async fields => {
  const get = read().mockResolvedValueOnce(record()).mockResolvedValueOnce(record({ status: 'FAILED', ...fields }));
  render(<InvestigationReceipt value={action} />);
  await advance(5000);
  expect(status()).toContain(copy.stale);
  expect(status()).toContain('Running');
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  refresh();
  await advance(0);
  expect(get).toHaveBeenCalledTimes(3);
  expect(status()).not.toContain(copy.stale);
});

it.each([
  undefined, { code: 500, message: 'private error' }, ok({ id: 9, status: 'CANCELLED' }),
  ok({ id: '123', status: 'CANCELLED' }), ok({ id: 123, status: 'UNKNOWN' }), ok({ id: 123, status: 'CANCELLED', version: 2 }),
])('checks an uncertain stop only by GET without trusting the response: %o', async response => {
  const get = read().mockResolvedValueOnce(record()).mockResolvedValue(record({ status: 'CANCELLED' }));
  const send = post();
  if (response) send.mockResolvedValueOnce(response);
  render(<InvestigationReceipt value={action} />);
  await advance(0);
  fireEvent.click(button(copy.stop));
  fireEvent.click(button(copy.confirmStop));
  await advance(10000);
  expect(status()).toContain(copy.uncertain);
  expect(status()).not.toMatch(/private|Cancelled/);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  refresh();
  await advance(0);
  expect(status()).toContain('Cancelled');
  expect(get).toHaveBeenCalledTimes(2);
  expect(send).toHaveBeenCalledOnce();
});

it('does not restore a denied stop from shared progress even when it contains canStop', async () => {
  read();
  const send = post().mockResolvedValue({ code: 403, message: 'private error' });
  render(<InvestigationReceipt value={action} />);
  await advance(0);
  fireEvent.click(button(copy.stop));
  fireEvent.click(button(copy.confirmStop));
  await advance(10000);
  expect(status()).toContain(copy.denied);
  expect(screen.queryByRole('button', { name: copy.stop })).toBeNull();
  expect(send).toHaveBeenCalledOnce();
});

it('renders the normalized language and includes stop, recovery and lifecycle copy for every locale', () => {
  locale.language = 'zh-Hant';
  render(<InvestigationReceipt value={{ ...action, status: 'COMPLETED' }} />);
  expect(status()).toContain(translations['zh-TW'].title);
  for (const { code } of SUPPORTED_LANGUAGES) {
    const { states, ...labels } = translations[code];
    expect(Object.keys(translations[code]).sort()).toEqual(Object.keys(copy).sort());
    expect(Object.keys(states).sort()).toEqual(Object.keys(copy.states).sort());
    expect(labels.confirm).toContain('{id}');
    expect([...Object.values(states), ...Object.values(labels)].every(label => !!label.trim())).toBe(true);
  }
});
