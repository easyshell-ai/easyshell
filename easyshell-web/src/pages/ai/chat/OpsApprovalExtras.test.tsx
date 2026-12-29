import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import request, { clearSession, getSessionEpoch } from '../../../api/request';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import OpsApprovalExtras from './OpsApprovalExtras';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../components/MarkdownContent', () => ({ default: ({ content }: { content: string }) => <p>{content}</p> }));

const path = '/v1/ai/ops/sessions/a%2Fb/inquiries';
const taskId = 'repair-1';
const ready = { taskId, binding: 'b'.repeat(64), revision: 'a'.repeat(64), state: 'READY', replies: [] };
const reply = { id: 1, question: 'Private question', answer: 'First answer', createdAt: '2026-01-01T00:00:00Z' };
const completed = { ...ready, revision: 'c'.repeat(64), state: 'COMPLETED', replyId: 1, replies: [reply] };
const ok = (data: unknown) => ({ code: 200, data });
const modal = (userId = 7, task = taskId) => <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>
  <OpsApprovalExtras taskId={task} inquirySession="a/b" loading={false} reviewScript={() => null} />
</VerifiedSessionContext.Provider>;
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });
const open = () => fireEvent.click(button('aiOps.askAboutPlan'));
const input = () => screen.getByRole<HTMLTextAreaElement>('textbox');

async function ask() {
  await waitFor(() => expect(input().disabled).toBe(false));
  fireEvent.change(input(), { target: { value: ` ${reply.question} ` } });
  fireEvent.click(button('aiOps.inquirySubmit'));
}

beforeEach(() => {
  vi.stubGlobal('matchMedia', () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }));
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  sessionStorage.clear();
});

it('recovers a lost POST by key, highlights only its matched reply and uses the new revision for the next question', async () => {
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready)).mockResolvedValueOnce(ok({
    ...completed, replies: [reply, { ...reply, id: 2, answer: 'Different answer' }],
  }));
  const post = vi.spyOn(request, 'post').mockRejectedValueOnce(new Error()).mockResolvedValueOnce(ok({
    ...ready, revision: completed.revision, state: 'FAILED', replyId: null,
  }));
  render(modal());
  open();
  await ask();
  const answer = await screen.findByText(reply.answer);
  expect(answer.closest('article')).toBe(document.activeElement);
  expect(screen.getByText('Different answer').closest('details')).toBeTruthy();
  const key = post.mock.calls[0][2]?.headers?.['Idempotency-Key'];
  expect(key).toMatch(/^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/);
  expect(post).toHaveBeenCalledExactlyOnceWith(path, { taskId, revision: ready.revision, question: reply.question },
    expect.objectContaining({ headers: { 'Idempotency-Key': key }, signal: expect.any(AbortSignal), reject4xxEnvelope: true }));
  expect(get).toHaveBeenCalledTimes(2);
  expect(get.mock.calls[0][1]?.headers?.['Idempotency-Key']).toBeUndefined();
  expect(get).toHaveBeenLastCalledWith(path, expect.objectContaining({ params: { taskId }, reject4xxEnvelope: true,
    headers: expect.objectContaining({ 'Idempotency-Key': key, 'Cache-Control': 'no-store' }) }));
  expect(sessionStorage.length).toBe(0);
  await ask();
  await screen.findByText('aiOps.inquiryFailed');
  expect(post.mock.calls[1][1]).toEqual({ taskId, revision: completed.revision, question: reply.question });
  expect(post.mock.calls[1][2]?.headers?.['Idempotency-Key']).not.toBe(key);
  expect(screen.queryByText(reply.answer)).toBeNull();
  expect(screen.queryByText('Different answer')).toBeNull();
  expect(sessionStorage.length).toBe(0);
});

it('resumes only the original account and task after a remount; an unknown outcome is never resubmitted', async () => {
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready)).mockResolvedValueOnce(ok(ready))
    .mockResolvedValueOnce(ok({ ...ready, taskId: 'other' })).mockResolvedValueOnce(ok({ ...ready, state: 'UNKNOWN' }))
    .mockResolvedValueOnce(ok({ ...ready, state: 'UNKNOWN' })).mockResolvedValueOnce(ok(ready));
  let finish!: (value: unknown) => void;
  const post = vi.spyOn(request, 'post').mockReturnValue(new Promise(resolve => { finish = resolve; }));
  const first = render(modal());
  open();
  await ask();
  await screen.findByText('aiOps.inquiryRunning');
  const key = post.mock.calls[0][2]?.headers?.['Idempotency-Key'];
  expect(JSON.parse(sessionStorage.getItem(sessionStorage.key(0)!)!)).toEqual({ key, binding: ready.binding, revision: ready.revision });
  expect(JSON.stringify(sessionStorage)).not.toContain(reply.question);
  expect(JSON.stringify(localStorage)).not.toContain(String(key));
  first.unmount();
  expect(post.mock.calls[0][2]?.signal?.aborted).toBe(true);
  for (const other of [modal(8), modal(7, 'other')]) {
    const view = render(other);
    open();
    await waitFor(() => expect(input().disabled).toBe(false));
    expect(get.mock.calls.at(-1)?.[1]?.headers?.['Idempotency-Key']).toBeUndefined();
    view.unmount();
  }
  render(modal());
  open();
  await screen.findByText('aiOps.inquiryUnknown');
  await act(async () => finish(ok(completed)));
  expect(screen.queryByText(reply.answer)).toBeNull();
  expect(input().disabled).toBe(true);
  fireEvent.click(button('common.refresh'));
  await waitFor(() => expect(get).toHaveBeenCalledTimes(5));
  expect(get.mock.calls.slice(-2).map(call => call[1]?.headers?.['Idempotency-Key'])).toEqual([key, key]);
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.inquiryNew' }));
  await waitFor(() => expect(input().disabled).toBe(false));
  expect(input().value).toBe('');
  expect(get.mock.calls.at(-1)?.[1]?.headers?.['Idempotency-Key']).toBeUndefined();
  expect(post).toHaveBeenCalledTimes(1);
});

it('polls an active unkeyed request, drops private replies on a new binding and clears the modal on logout', async () => {
  const changed = { ...ready, binding: 'd'.repeat(64), revision: 'e'.repeat(64) };
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok({ ...ready, state: 'RUNNING' }))
    .mockResolvedValueOnce(ok({ ...ready, replies: [reply] })).mockResolvedValueOnce(ok(changed));
  render(modal());
  open();
  await screen.findByText('aiOps.inquiryRunning');
  expect(button('aiOps.inquirySubmit').disabled).toBe(true);
  await screen.findByText(reply.answer, {}, { timeout: 3500 });
  expect(get.mock.calls[1][1]?.headers?.['Idempotency-Key']).toBeUndefined();
  fireEvent.change(input(), { target: { value: 'Unsubmitted private draft' } });
  fireEvent.focus(window);
  await screen.findByText('aiOps.inquiryChanged');
  expect(screen.queryByText(reply.answer)).toBeNull();
  expect(input().value).toBe('');
  expect(input().disabled).toBe(true);
  act(() => clearSession());
  expect(screen.queryByRole('dialog')).toBeNull();
});

it('resumes a running question on reopen and retires the key only after a matched completion', async () => {
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready)).mockResolvedValueOnce(ok(completed));
  const post = vi.spyOn(request, 'post').mockResolvedValueOnce(ok({ ...ready, state: 'RUNNING', replyId: null }));
  const first = render(modal());
  open();
  await ask();
  await screen.findByText('aiOps.inquiryRunning');
  await waitFor(() => expect(input().value).toBe(''));
  expect(input().disabled).toBe(true);
  first.unmount();
  render(modal());
  open();
  await screen.findByText(reply.answer);
  expect(get.mock.calls[1][1]?.headers?.['Idempotency-Key']).toBe(post.mock.calls[0][2]?.headers?.['Idempotency-Key']);
  expect(sessionStorage.length).toBe(0);
  expect(post).toHaveBeenCalledTimes(1);
});

it.each([
  { code: 403, data: ready },
  ok({ ...ready, taskId: 'unrelated' }),
  ok({ ...ready, revision: 'A'.repeat(64) }),
  ok({ ...ready, binding: '' }),
  ok({ ...ready, state: 'RUNNING', replyId: 1 }),
])('fails closed on access loss or a mismatched snapshot %#', async response => {
  vi.spyOn(request, 'get').mockResolvedValueOnce(ok({ ...ready, replies: [reply] })).mockResolvedValueOnce(response);
  render(modal());
  open();
  await screen.findByText(reply.answer);
  fireEvent.focus(window);
  await screen.findByText(response.code === 403 ? 'task.confirmation.unavailable' : 'aiOps.inquiriesUnavailable');
  expect(screen.queryByText(reply.answer)).toBeNull();
  expect(button('aiOps.inquirySubmit').disabled).toBe(true);
});

it.each([{ ...completed, binding: 'e'.repeat(64) }, { ...completed, replyId: 99 }])(
  'keeps the key for recovery when the binding changed or the matched reply is missing %#', async data => {
    const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready)).mockResolvedValueOnce(ok(completed));
    const post = vi.spyOn(request, 'post').mockResolvedValueOnce(ok(data));
    render(modal());
    open();
    await ask();
    await screen.findByText('aiOps.inquiryChanged');
    expect(screen.queryByText(reply.answer)).toBeNull();
    expect(input().value).toBe('');
    expect(sessionStorage.length).toBe(1);
    fireEvent.click(button('common.refresh'));
    await screen.findByText(reply.answer);
    expect(get.mock.calls[1][1]?.headers?.['Idempotency-Key']).toBe(post.mock.calls[0][2]?.headers?.['Idempotency-Key']);
    expect(post).toHaveBeenCalledTimes(1);
    expect(sessionStorage.length).toBe(0);
  });

it.each([
  { event: 'focus', denial: 403 },
  { event: 'online', denial: 401 },
  { event: 'focus', denial: null },
])('a newer $event check invalidates a delayed POST after denial ($denial) or a binding change', async ({ event, denial }) => {
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready));
  if (denial) get.mockRejectedValueOnce({ response: { status: denial } });
  else get.mockResolvedValueOnce(ok({ ...ready, state: 'RUNNING', binding: 'f'.repeat(64), replies: [reply] }));
  get.mockResolvedValueOnce(ok(completed));
  let finish!: (value: unknown) => void;
  const post = vi.spyOn(request, 'post').mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  render(modal());
  open();
  await ask();
  await screen.findByText('aiOps.inquiryRunning');
  const key = post.mock.calls[0][2]?.headers?.['Idempotency-Key'];
  fireEvent(window, new Event(event));
  const message = denial ? 'task.confirmation.unavailable' : 'aiOps.inquiryChanged';
  await screen.findByText(message);
  expect(get.mock.calls[1][1]?.headers?.['Idempotency-Key']).toBe(key);
  await act(async () => finish(ok(completed)));
  expect(screen.queryByText(reply.answer)).toBeNull();
  expect(screen.getByText(message)).toBeTruthy();
  expect(input().disabled).toBe(true);
  expect(input().value).toBe('');
  expect(sessionStorage.length).toBe(1);
  fireEvent.click(button('common.refresh'));
  await screen.findByText(reply.answer);
  expect(get.mock.calls[2][1]?.headers?.['Idempotency-Key']).toBe(key);
  expect(sessionStorage.length).toBe(0);
  expect(post).toHaveBeenCalledTimes(1);
});

it('polls the reserved key during a slow POST and never replaces a newer completion', async () => {
  const get = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(ready)).mockResolvedValueOnce(ok(completed));
  let finish!: (value: unknown) => void;
  const post = vi.spyOn(request, 'post').mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  render(modal());
  open();
  await ask();
  await screen.findByText(reply.answer, {}, { timeout: 3500 });
  expect(get.mock.calls[1][1]?.headers?.['Idempotency-Key']).toBe(post.mock.calls[0][2]?.headers?.['Idempotency-Key']);
  await act(async () => finish(ok({ ...ready, state: 'FAILED' })));
  expect(screen.getByText(reply.answer)).toBeTruthy();
  expect(sessionStorage.length).toBe(0);
  expect(post).toHaveBeenCalledTimes(1);
});

it('does not send an untrackable request when storage is full', async () => {
  vi.spyOn(request, 'get').mockResolvedValue(ok(ready));
  const post = vi.spyOn(request, 'post').mockResolvedValue(ok(completed));
  render(modal());
  open();
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error(); });
  await ask();
  await screen.findByText('aiOps.inquiryStorage');
  expect(post).not.toHaveBeenCalled();
});
