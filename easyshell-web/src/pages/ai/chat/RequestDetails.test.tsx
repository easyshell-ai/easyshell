import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import type { ChatRequestDetail } from '../../../api/chatRequestDetails';
import request, { clearSession } from '../../../api/request';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import RequestDetails from './RequestDetails';
import translations from './requestDetails.json';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ i18n: { language: 'en-US' }, t: (key: string) => key }) }));

const labels = translations['en-US'];
const target = { sessionId: 'session #1', messageId: 72 };
const sha256 = 'a'.repeat(64);
const detail: ChatRequestDetail = {
  ...target, runId: 'run-3', turnId: 'turn-2', attemptNo: 3, step: 0, total: 2, iteration: 1, retry: 0,
  mode: 'PLAN', model: 'historical-model', provider: 'provider', delivery: 'UNKNOWN', outcome: 'UNKNOWN',
  estimate: { messages: 29, media: 10, definitions: 11, output: 90, window: 240 }, compacted: true,
  inputs: [
    { kind: 'MESSAGE', status: 'INCLUDED', text: '[read](https://example.invalid)' },
    { kind: 'CONFIGURATION_OBJECTIVE', status: 'INCLUDED', text: 'Inspect disk' },
    { kind: 'MESSAGE', status: 'UNAVAILABLE', text: 'forbidden-message' },
    { kind: 'ATTACHMENT', status: 'WITHHELD', text: 'forbidden-attachment' },
  ],
  instructions: [
    { content: '<img src=x>\n***', sources: [
      { module: 'base', id: 'agent', version: 4, visibility: 'INCLUDED', sha256 },
      { module: 'custom', id: 'policy', version: null, visibility: 'WITHHELD', sha256 },
    ] },
    { content: 'forbidden-instruction', sources: [{ module: 'custom', id: 'role', visibility: 'WITHHELD', sha256 }] },
  ],
  schemaBytes: 131, bindingRevision: 9, offerDigest: sha256,
  tools: [
    { name: 'lookup', contractVersion: 2, sha256, visibility: 'INCLUDED',
      description: '<script>test()</script>', inputSchema: '{"type":"object"}' },
    { name: 'hidden', contractVersion: 1, sha256, visibility: 'WITHHELD',
      description: 'forbidden-description', inputSchema: 'forbidden-schema' },
  ],
};
const success = (overrides: Partial<ChatRequestDetail> = {}) => ({ code: 200, data: { ...detail, ...overrides } });
const get = () => vi.spyOn(request, 'get').mockRejectedValue(new Error('Unexpected read'));
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });

function delayed() {
  let resolve!: (response: unknown) => void;
  const promise = new Promise(done => { resolve = done; });
  return { promise, finish: (response: unknown) => act(async () => { resolve(response); }) };
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

it('reads only the requested step, separates estimated and reported tokens and keeps historical data inert', async () => {
  const read = get().mockResolvedValueOnce(success()).mockResolvedValueOnce(success({
    step: 1, retry: 1, retryInstruction: '<a href="/">repeat</a>', mode: 'BUILD', delivery: 'SENT',
    outcome: 'REPORTED', reported: { input: 42, output: 0 }, estimate: null,
  })).mockResolvedValueOnce(success({ delivery: 'NOT_SENT', outcome: 'NOT_SENT' }));
  const { container } = render(<RequestDetails {...target} />);
  await screen.findByText(labels.UNKNOWN);
  expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/session%20%231/messages/72/requests', {
    params: { step: 0 }, signal: expect.any(AbortSignal), reject4xxEnvelope: true,
  });
  expect(button(labels.previous).disabled).toBe(true);
  for (const text of ['Step 0', 'Mode: PLAN', 'Iteration 1', 'Attempt 3', 'Retry 0', 'Compacted context',
    'Inspect disk', 'User message', 'Configuration objective', 'Attachment', 'base / agent', 'custom / policy',
    'Binding revision 9', 'lookup', 'hidden']) expect(container.textContent).toContain(text);
  expect(container.textContent).toContain(labels.WITHHELD);
  expect(container.textContent).toContain(labels.UNAVAILABLE);
  expect(container.textContent).not.toContain('forbidden');
  for (const text of ['<img src=x> ***', '[read](https://example.invalid)', '<script>test()</script>', '{"type":"object"}']) {
    expect(screen.getByText(text).tagName).toBe('PRE');
  }
  expect(container.querySelector('a,img,script')).toBeNull();
  const usage = (name: string) => within(screen.getByRole('heading', { name }).parentElement!);
  expect(usage(labels.estimate).getByText('50')).toBeTruthy();
  expect(usage(labels.estimate).getByText('90')).toBeTruthy();
  expect(usage(labels.reported).getByText(labels.missing)).toBeTruthy();
  fireEvent.click(button(labels.next));
  expect(screen.queryByText(labels.UNKNOWN)).toBeNull();
  await screen.findByText(labels.SENT);
  expect(button(labels.next).disabled).toBe(true);
  expect(screen.getByText('Step 1')).toBeTruthy();
  expect(screen.getByText('Mode: BUILD')).toBeTruthy();
  expect(screen.getByText('Retry 1')).toBeTruthy();
  expect(screen.getByText('<a href="/">repeat</a>').tagName).toBe('PRE');
  expect(usage(labels.reported).getByText('42')).toBeTruthy();
  expect(usage(labels.reported).getByText('0')).toBeTruthy();
  expect(usage(labels.estimate).getByText(labels.missing)).toBeTruthy();
  fireEvent.click(button(labels.previous));
  await screen.findByText(labels.NOT_SENT);
  expect(read.mock.calls.map(([, config]) => config?.params)).toEqual([{ step: 0 }, { step: 1 }, { step: 0 }]);
});

it.each([403, 404])('clears the old step before a %i and never shows the server error body', async status => {
  const pending = delayed();
  const read = get().mockResolvedValueOnce(success()).mockReturnValueOnce(pending.promise);
  const { container } = render(<RequestDetails {...target} />);
  await screen.findByText(labels.UNKNOWN);
  fireEvent.click(button(labels.next));
  expect(container.textContent).not.toContain('historical-model');
  const error = { code: status, message: 'private-reason', errorCode: 'CHAT_REQUEST_UNAVAILABLE', data: detail };
  await pending.finish(error);
  await screen.findByText(labels.unavailable);
  read.mockRejectedValueOnce({ response: { status, data: error } });
  fireEvent.click(button('common.retry'));
  await screen.findByText(labels.unavailable);
  expect(container.textContent).not.toMatch(/private-reason|historical-model|Inspect disk|CHAT_REQUEST_UNAVAILABLE/);
  expect(read.mock.calls.map(([, config]) => config?.params)).toEqual([{ step: 0 }, { step: 1 }, { step: 1 }]);
});

it.each([
  { sessionId: target.sessionId.toUpperCase() }, { messageId: 73 }, { step: 0 }, { total: 1 }, { total: 3 },
  { runId: 'run-4' }, { turnId: 'turn-3' }, { attemptNo: 4 }, { iteration: -1 }, { retry: -1 },
  { retry: 1, retryInstruction: null }, { retry: 0, retryInstruction: 'unexpected' },
])('withholds a mismatched or malformed step %o', async invalid => {
  get().mockResolvedValueOnce(success()).mockResolvedValueOnce(success({ step: 1, ...invalid }));
  const { container } = render(<RequestDetails {...target} />);
  await screen.findByText(labels.UNKNOWN);
  fireEvent.click(button(labels.next));
  await screen.findByText(labels.unavailable);
  expect(container.textContent).not.toContain('Inspect disk');
});

it('resets the step on message and session changes, aborting and dropping out-of-order reads', async () => {
  const old = delayed();
  const next = delayed();
  const read = get().mockResolvedValueOnce(success()).mockReturnValueOnce(old.promise)
    .mockReturnValueOnce(next.promise).mockResolvedValueOnce(success({ sessionId: 'new', messageId: 80, model: 'final' }));
  const { container, rerender } = render(<RequestDetails {...target} />);
  await screen.findByText(labels.UNKNOWN);
  fireEvent.click(button(labels.next));
  rerender(<RequestDetails sessionId={target.sessionId} messageId={80} />);
  rerender(<RequestDetails sessionId="new" messageId={80} />);
  await screen.findByText('provider / final');
  await old.finish(success({ step: 1 }));
  await next.finish(success({ messageId: 80 }));
  expect(container.textContent).not.toContain('historical-model');
  expect(read.mock.calls.map(([, config]) => config?.params)).toEqual([{ step: 0 }, { step: 1 }, { step: 0 }, { step: 0 }]);
  expect(read.mock.calls[1][1]?.signal?.aborted).toBe(true);
  expect(read.mock.calls[2][1]?.signal?.aborted).toBe(true);
});

it.each([true, false])('invalidates an open reader on epoch change (pending: %s)', async pending => {
  const old = delayed();
  const read = get().mockReturnValueOnce(old.promise);
  const { container } = render(<RequestDetails {...target} />);
  if (!pending) await old.finish(success());
  act(() => clearSession());
  if (pending) await old.finish(success());
  expect(screen.getByText(labels.unavailable)).toBeTruthy();
  expect(container.textContent).not.toContain('historical-model');
  expect(read).toHaveBeenCalledTimes(1);
  expect(read.mock.calls[0][1]?.signal?.aborted).toBe(true);
});

it('never rounds an unsafe assistant message ID into a different read', async () => {
  const read = get();
  render(<RequestDetails sessionId={target.sessionId} messageId={Number.MAX_SAFE_INTEGER + 1} />);
  await screen.findByText(labels.unavailable);
  expect(read).not.toHaveBeenCalled();
});

it('provides all labels and distinct delivery states in each supported language', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    const locale = translations[code];
    expect(Object.keys(locale).sort()).toEqual(Object.keys(labels).sort());
    expect(Object.values(locale).every(value => value.trim())).toBe(true);
    expect(new Set([locale.SENT, locale.NOT_SENT, locale.UNKNOWN]).size).toBe(3);
  }
});
