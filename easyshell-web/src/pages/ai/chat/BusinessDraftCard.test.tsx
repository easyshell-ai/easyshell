import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { BusinessDraft, BusinessFormProps, DraftFields } from '../../../api/businessDrafts';
import request, { clearSession, getSessionEpoch } from '../../../api/request';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import EvidenceCards from './EvidenceCards';

vi.mock('react-i18next', () => ({ useTranslation: () => ({
  i18n: { language: 'en-US' }, t: (key: string) => key,
}) }));
vi.mock('../../../i18n', () => ({ default: { language: 'en-US', t: (key: string) => key } }));
vi.mock('../OpsPlanEditor', () => ({ OpsPlanCardForm: TestForm }));
vi.mock('../../security/ScanLaunchDialog', () => ({ ScanCardForm: TestForm }));

const submit = vi.fn();
const copy = translations['en-US'];
const ok = (data: unknown) => ({ code: 200, data });
const plan: BusinessDraft = {
  id: 'draft-plan', type: 'OPS_PLAN', version: 1, fields: { objective: 'Check disk', targetIds: ['host-a'] },
};
const scan: BusinessDraft = { id: 'draft-scan', type: 'SECURITY_SCAN', version: 2, fields: { objective: 'Check host' } };
const form = (value: unknown) => ({ kind: 'FORM', value });
const evidence = (...drafts: unknown[]) => ok({ items: drafts.map(form) });
const field = (kind = 'OPS_PLAN') => screen.getByRole('textbox', { name: kind }) as HTMLInputElement;
const verified = (props: React.ComponentProps<typeof EvidenceCards> = { sessionId: 's', messageId: 1, latest: true }, userId = 7) =>
  <VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId }}>
    <EvidenceCards {...props} />
  </VerifiedSessionContext.Provider>;

// Exercise the form boundary without mocking either the evidence reader or the draft and receipt APIs.
function TestForm({ draft, beforeSubmit, onEdit, onConflict, onAccepted, onCancel }: BusinessFormProps) {
  return <>
    <input aria-label={draft.type} defaultValue={draft.fields.objective} onChange={event => onEdit({
      ...draft.fields, objective: event.target.value, autoApproveLevels: ['HIGH'], autoApprove: { mode: 'BACKEND' },
    } as DraftFields)} />
    <output>{JSON.stringify(draft)}</output>
    <button onClick={() => onEdit({ ...draft.fields, targetIds: ['host-b'], expectedGenerations: { 'host-b': 7 } })}>
      Choose host
    </button>
    <button onClick={() => { void beforeSubmit().then(value => {
      submit(value);
      onAccepted(45);
    }).catch(() => undefined); }}>Submit {draft.type}</button>
    <button onClick={() => { void beforeSubmit().then(() => onConflict?.()).catch(() => undefined); }}>
      Reject changed version
    </button>
    <button onClick={onCancel}>Cancel {draft.type}</button>
  </>;
}

function deferred() {
  let resolve!: (value: unknown) => void;
  const promise = new Promise(done => { resolve = done; });
  return { promise, finish: (value: unknown) => act(async () => { resolve(value); }) };
}

beforeEach(() => { submit.mockReset(); });
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('shows each verified step once outside the disclosure and keeps the form mounted across toggles and new replies', async () => {
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok({ items: [
    form(plan), form(scan), form(plan), { kind: 'TRACE', value: { iteration: 1, provided: [], called: [] } },
  ] })).mockResolvedValueOnce(ok({
    ...plan, version: 3, fields: { objective: 'Updated', networkTargets: ['example.org'], autoApproveLevels: ['HIGH'] },
    href: 'https://invalid.test',
  })).mockResolvedValueOnce(ok(scan));
  const view = render(verified());
  const input = await screen.findByRole('textbox', { name: 'OPS_PLAN' });
  await screen.findByRole('textbox', { name: 'SECURITY_SCAN' });
  expect(field().value).toBe('Updated');
  expect(document.body.textContent).toContain('"targetType":null');
  expect(document.body.textContent).not.toMatch(/HIGH|invalid.test/);
  const toggle = screen.getByRole('button', { name: 'Sources and tools' });
  fireEvent.click(toggle);
  expect(screen.getByText(/Step 1/)).toBeTruthy();
  expect(screen.getAllByRole('textbox')).toHaveLength(2);
  fireEvent.click(toggle);
  view.rerender(verified({ sessionId: 's', messageId: 1 }));
  fireEvent.click(toggle);
  expect(field()).toBe(input);
  expect(read).toHaveBeenCalledTimes(3);
});

it('allows manual creation only through the fixed plan page and rejects malformed or untrusted forms', async () => {
  const read = vi.spyOn(request, 'get').mockResolvedValue(evidence(
    { ...plan, type: 'MANUAL_PLAN', href: '/bad' }, { ...plan, id: '../bad' }, { ...plan, type: 'SHELL' },
    { ...scan, version: -1 }, { ...scan, businessId: 0 }, { ...scan, fields: { targetIds: [3] } },
  ));
  const post = vi.spyOn(request, 'post');
  const put = vi.spyOn(request, 'put');
  const view = render(verified({ sessionId: 's', runId: 'original', latest: true }));
  expect((await screen.findByRole('link', { name: copy.manual })).getAttribute('href')).toBe('/ai/ops?create=manual');
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(read).toHaveBeenCalledOnce();
  view.rerender(verified({ sessionId: 's', messageId: 2, latest: true, readOnly: true }));
  await act(async () => { await read.mock.results.at(-1)?.value; });
  expect(screen.queryByRole('link')).toBeNull();
  view.rerender(verified({ sessionId: 's', messageId: 3, actionsOnly: true }));
  await act(async () => { await read.mock.results.at(-1)?.value; });
  expect(view.container.childElementCount).toBe(0);
  view.rerender(<EvidenceCards sessionId="s" messageId={4} latest />);
  await act(async () => { await read.mock.results.at(-1)?.value; });
  expect(screen.queryByRole('link')).toBeNull();
  expect(post).not.toHaveBeenCalled();
  expect(put).not.toHaveBeenCalled();
});

it('serializes debounced snapshots, flushes the latest version before submit and replaces the editor with the bound receipt', async () => {
  const first = deferred();
  const last = deferred();
  const final = { ...plan, version: 3, fields: { ...plan.fields, objective: 'Final' } };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(final)).mockResolvedValueOnce(ok({ ...final, businessId: 45, fields: {} }))
    .mockResolvedValueOnce(ok({ id: 45, actorId: 7, enabled: true, version: 4,
      configuration: { status: 'WAITING', sessionId: 'ops_config_45' } }));
  const put = vi.spyOn(request, 'put').mockReturnValueOnce(first.promise).mockReturnValueOnce(last.promise);
  render(verified());
  const input = await screen.findByRole('textbox');
  vi.useFakeTimers();
  fireEvent.change(input, { target: { value: 'F' } });
  fireEvent.change(input, { target: { value: 'Fi' } });
  expect(put).not.toHaveBeenCalled();
  await act(async () => { await vi.advanceTimersByTimeAsync(400); });
  expect(put).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/drafts/draft-plan',
    { version: 1, fields: { objective: 'Fi', targetIds: ['host-a'] } }, expect.objectContaining({ signal: expect.any(AbortSignal) }));
  fireEvent.change(input, { target: { value: 'Final' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  expect(put).toHaveBeenCalledOnce();
  await first.finish(ok({ ...plan, version: 2, fields: { ...plan.fields, objective: 'Fi' } }));
  expect(field()).toBe(input);
  expect(field().value).toBe('Final');
  expect(submit).not.toHaveBeenCalled();
  expect(put.mock.calls[1][1]).toEqual({ version: 2, fields: final.fields });
  await last.finish(ok(final));
  expect(submit).toHaveBeenCalledExactlyOnceWith({ id: plan.id, version: 3 });
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(screen.getByRole('link', { name: 'aiOps.openPlan' }).getAttribute('href')).toBe('/ai/ops/plans/45');
  expect(screen.getByRole('link', { name: 'aiOps.continueSetup' }).getAttribute('href')).toBe('/ai/chat?session=ops_config_45');
  expect(read.mock.calls.at(-1)?.[0]).toBe('/v1/ai/ops/plans/45');
});

it.each([
  ['CHAT_DRAFT_TARGET_LIMIT', 'opsPlanForm.limit'],
  ['CHAT_DRAFT_TARGETS_CHANGED', 'opsPlanForm.staleTargets'],
])('keeps the current editor and version after correctable %s errors', async (errorCode, label) => {
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan));
  const put = vi.spyOn(request, 'put').mockResolvedValueOnce({ code: 400, errorCode })
    .mockResolvedValueOnce(ok({ ...plan, version: 2 }));
  render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'Keep this' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  await screen.findByText(label);
  expect(field()).toBe(input);
  expect(field().value).toBe('Keep this');
  expect(screen.queryByText(copy.reload)).toBeNull();
  fireEvent.click(screen.getByText('Choose host'));
  await screen.findByText(copy.saved);
  expect(put.mock.calls[1][1]).toEqual({
    version: 1, expectedGenerations: { 'host-b': 7 }, fields: { objective: 'Check disk', targetIds: ['host-b'] },
  });
  expect(submit).not.toHaveBeenCalled();
});

it('preserves failed edits and stops on conflict until the operator chooses to reload the current targets', async () => {
  const newer = { ...plan, version: 3, fields: { objective: 'Other tab', targetIds: [] }, staleTargets: true };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValue(ok(newer));
  const put = vi.spyOn(request, 'put').mockRejectedValueOnce(new Error('private')).mockResolvedValueOnce({ code: 409 });
  render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'Keep this' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  const retry = await screen.findByText('common.retry');
  expect(field()).toBe(input);
  expect(field().value).toBe('Keep this');
  expect(document.body.textContent).not.toContain('private');
  fireEvent.click(retry);
  await screen.findByText(copy.reload);
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  expect(field().value).toBe('Keep this');
  expect(put).toHaveBeenCalledTimes(2);
  expect(submit).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText(copy.reload));
  await waitFor(() => expect(field().value).toBe('Other tab'));
  expect(document.body.textContent).toContain('"staleTargets":true');
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  await screen.findByText(copy.reload);
  expect(submit).not.toHaveBeenCalled();
});

it('recovers a newer edit saved between the last check and domain admission without overwriting it', async () => {
  const updated = { ...scan, version: 3, fields: { objective: 'Other tab' } };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(scan)).mockResolvedValueOnce(ok(scan))
    .mockResolvedValueOnce(ok(scan)).mockResolvedValue(ok(updated));
  const put = vi.spyOn(request, 'put');
  render(verified());
  fireEvent.click(await screen.findByText('Reject changed version'));
  await screen.findByText(copy.reload);
  expect(field(scan.type).value).toBe('Check host');
  fireEvent.click(screen.getByText('Submit SECURITY_SCAN'));
  expect(submit).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText(copy.reload));
  await screen.findByDisplayValue('Other tab');
  expect(put).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('Submit SECURITY_SCAN'));
  await waitFor(() => expect(submit).toHaveBeenCalledExactlyOnceWith({ id: scan.id, version: 3 }));
});

it('saves on cancel and checks a reopened draft before showing any controls', async () => {
  const second = deferred();
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(plan)).mockReturnValueOnce(second.promise).mockResolvedValueOnce(ok({ id: 9, actorId: 7, enabled: false }));
  const save = vi.spyOn(request, 'put').mockResolvedValueOnce(ok({ ...plan, version: 2 }));
  render(verified());
  fireEvent.change(await screen.findByRole('textbox'), { target: { value: 'Keep' } });
  fireEvent.click(screen.getByText('Cancel OPS_PLAN'));
  fireEvent.click(await screen.findByText(copy.reopen));
  await screen.findByText(copy.unavailable);
  fireEvent.click(screen.getByText('common.retry'));
  expect(save).toHaveBeenCalledOnce();
  expect(screen.queryByRole('textbox')).toBeNull();
  await second.finish(ok({ ...plan, version: 2, businessId: 9 }));
  expect(screen.getByText(/aiOps.paused/)).toBeTruthy();
  expect(screen.getAllByRole('link')).toHaveLength(1);
  expect(submit).not.toHaveBeenCalled();
});

it('drops superseded edits and confirmation continuations on a different actor, locator or session epoch', async () => {
  const write = deferred();
  const later = deferred();
  const put = vi.spyOn(request, 'put').mockReturnValueOnce(write.promise);
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockReturnValueOnce(later.promise).mockResolvedValueOnce(evidence(scan)).mockResolvedValueOnce(ok(scan))
    .mockResolvedValue(ok({ items: [] }));
  const view = render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'Owner 1' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  fireEvent.change(input, { target: { value: 'Owner 1 again' } });
  await act(async () => view.rerender(verified(undefined, 8)));
  expect(put.mock.calls[0][2]?.signal?.aborted).toBe(true);
  expect(screen.queryByRole('textbox')).toBeNull();
  await write.finish(ok({ ...plan, version: 2 }));
  expect(submit).not.toHaveBeenCalled();
  view.rerender(verified({ sessionId: 'other', messageId: 2, latest: true }, 8));
  const next = await screen.findByRole('textbox', { name: 'SECURITY_SCAN' });
  await later.finish(evidence(plan));
  expect(field('SECURITY_SCAN')).toBe(next);
  vi.useFakeTimers();
  fireEvent.change(next, { target: { value: 'Owner 2' } });
  act(() => clearSession());
  await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
  expect(put).toHaveBeenCalledOnce();
  expect(screen.queryByRole('textbox')).toBeNull();
});

it('keeps an unbound investigation passive even when a stale status says it is running', async () => {
  const accepted = { ...scan, businessId: 45 };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(accepted)).mockResolvedValueOnce(ok(accepted))
    .mockResolvedValueOnce(ok({ id: 45, scanType: 'MANUAL', status: 'RUNNING', actorUserId: 7,
      launchState: 'UNKNOWN', aiSessionId: 'chat_scan' }));
  render(verified());
  await screen.findByText(/security.invest.status.UNKNOWN/);
  expect(screen.getAllByRole('link').map(link => link.getAttribute('href'))).toEqual(['/security/scans/45?view=evidence']);
});

it('checks for acceptance on resume and keeps passive status separate from entering an investigation session', async () => {
  const accepted = { ...scan, businessId: 45 };
  const waiting = { id: 45, scanType: 'MANUAL', status: 'WAITING', version: 3, actorUserId: 7, aiSessionId: 'chat_scan' };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(scan)).mockResolvedValueOnce(ok(scan))
    .mockResolvedValueOnce(ok(accepted)).mockResolvedValueOnce(ok(waiting))
    .mockResolvedValueOnce(ok({ ...waiting, version: 2, status: 'RUNNING' }))
    .mockResolvedValueOnce(ok({ ...waiting, version: 4, status: 'COMPLETED' }));
  const post = vi.spyOn(request, 'post');
  render(verified());
  await screen.findByRole('textbox');
  fireEvent(document, new Event('visibilitychange'));
  const passive = await screen.findByRole('link', { name: 'View investigation (read-only)' });
  expect(passive.getAttribute('href')).toBe('/security/scans/45?view=evidence');
  expect(screen.getByRole('link', { name: 'security.invest.detail.handleWaitingCta' }).getAttribute('href'))
    .toBe('/ai/chat?session=chat_scan');
  expect(screen.queryByRole('textbox')).toBeNull();
  fireEvent.click(screen.getByText('common.refresh'));
  await screen.findByText(copy.receiptFailed);
  expect(screen.queryByRole('link')).toBeNull();
  fireEvent.click(screen.getByText('common.refresh'));
  await screen.findByText(/security.invest.status.COMPLETED/);
  expect(read.mock.calls.slice(-3).map(([path]) => path)).toEqual(Array(3).fill('/v1/security/scans/45'));
  expect(post).not.toHaveBeenCalled();
});

it('keeps a pending evidence read and the mounted editor when the next chat message arrives', async () => {
  const original = deferred();
  const read = vi.spyOn(request, 'get').mockReturnValueOnce(original.promise).mockResolvedValueOnce(ok(plan));
  const save = vi.spyOn(request, 'put').mockResolvedValueOnce(ok({ ...plan, version: 2 }));
  const view = render(verified());
  view.rerender(verified({ sessionId: 's', messageId: 1, latest: false }));
  expect(read.mock.calls[0][1]?.signal?.aborted).toBe(false);
  await original.finish(evidence(plan));
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'Next message' } });
  view.rerender(verified());
  expect(field()).toBe(input);
  expect(field().value).toBe('Next message');
  expect(read).toHaveBeenCalledTimes(2);
  fireEvent(window, new Event('pagehide'));
  expect(save).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/drafts/draft-plan', {
    fields: { objective: 'Next message', targetIds: ['host-a'] }, version: 1,
  }, expect.objectContaining({ fetchOptions: { keepalive: true } }));
  await screen.findByText(copy.saved);
});

it('drains an immediate navigation and delays the next editor until its own version is readable', async () => {
  const write = deferred();
  const saved = { ...plan, version: 2, fields: { objective: 'On the way out' } };
  const put = vi.spyOn(request, 'put').mockReturnValueOnce(write.promise);
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(saved));
  const view = render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'On the way out' } });
  expect(put).not.toHaveBeenCalled();
  view.unmount();
  await act(async () => { render(verified()); });
  expect(put).toHaveBeenCalledOnce();
  expect(put.mock.calls[0][2]?.signal?.aborted).toBe(false);
  expect(read).toHaveBeenCalledTimes(3);
  expect(screen.queryByRole('textbox')).toBeNull();
  await write.finish(ok(saved));
  expect(field().value).toBe('On the way out');
  expect(read).toHaveBeenCalledTimes(4);
  expect(submit).not.toHaveBeenCalled();
});

it.each([false, true])('serializes a final edit behind a detached write and fences an epoch change (logout: %s)', async logout => {
  const first = deferred();
  const last = deferred();
  const save = vi.spyOn(request, 'put').mockReturnValueOnce(first.promise).mockReturnValueOnce(last.promise);
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(evidence(scan)).mockResolvedValueOnce(ok(scan));
  const view = render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'One' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  fireEvent.change(input, { target: { value: 'Two' } });
  view.rerender(verified({ sessionId: 'other', messageId: 2, latest: true }));
  await screen.findByRole('textbox', { name: 'SECURITY_SCAN' });
  expect(save).toHaveBeenCalledOnce();
  if (logout) act(() => clearSession());
  expect(save.mock.calls[0][2]?.signal?.aborted).toBe(logout);
  await first.finish(ok({ ...plan, version: 2 }));
  if (logout) {
    expect(save).toHaveBeenCalledOnce();
  } else {
    expect(save).toHaveBeenCalledTimes(2);
    expect(save.mock.calls[1][1]).toEqual({ version: 2, fields: { objective: 'Two', targetIds: ['host-a'] } });
    await last.finish(ok({ ...plan, version: 3 }));
    expect(field('SECURITY_SCAN').value).toBe('Check host');
    expect(read).toHaveBeenCalledTimes(4);
    expect(screen.queryByText(copy.saved)).toBeNull();
  }
  expect(submit).not.toHaveBeenCalled();
});

it.each([
  { businessId: null }, { businessId: 44 }, { businessId: 45, id: 'another-draft' },
  { businessId: 45, version: 1 }, { businessId: 45, type: 'OPS_PLAN' },
])('never reopens an accepted form or follows an inconsistent binding %j', async change => {
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence({ ...scan, businessId: 45 }))
    .mockResolvedValueOnce(ok({ ...scan, ...change }));
  render(verified());
  await screen.findByText(copy.receiptFailed);
  expect(read).toHaveBeenCalledTimes(2);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
});

it('does not attach another actor’s record or a similarly named plan to a receipt', async () => {
  const bound = { ...plan, businessId: 45 };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(bound)).mockResolvedValueOnce(ok(bound))
    .mockResolvedValueOnce(ok({ id: 45, enabled: true, actorId: 8 }))
    .mockResolvedValueOnce(ok({ id: 46, enabled: true, actorId: 7, name: plan.fields.name }));
  render(verified());
  await screen.findByText(copy.receiptFailed);
  fireEvent.click(screen.getByText('common.refresh'));
  await screen.findByText(copy.receiptFailed);
  expect(screen.queryByRole('link')).toBeNull();
  expect(screen.queryByRole('textbox')).toBeNull();
});

it('provides the complete draft and recovery copy for every supported locale', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    expect(Object.keys(translations[code]).sort()).toEqual(Object.keys(copy).sort());
    expect(Object.values(translations[code]).every(value => value.trim())).toBe(true);
  }
});
