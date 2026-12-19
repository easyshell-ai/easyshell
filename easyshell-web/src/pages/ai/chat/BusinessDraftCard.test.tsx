import { StrictMode } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { getOpsPlanSubmission } from '../../../api/aiOps';
import { readBusinessDraft, type BusinessDraft, type BusinessFormProps, type DraftFields } from '../../../api/businessDrafts';
import request, { clearSession, getSessionEpoch } from '../../../api/request';
import { getSecurityScan } from '../../../api/security';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import monitoringCopy from '../../../i18n/planMonitoring.json';
import EvidenceCards from './EvidenceCards';
import BusinessReceipt from './BusinessReceipt';
import { SetupDiscovery } from './setupDiscovery';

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
const planPath = '/v1/ai/ops/plans/submission/draft-plan';
const scanPath = '/v1/security/scans/45';
const planReply = '/v1/ai/chat/drafts/draft-plan/reply';
const scanReply = '/v1/ai/chat/drafts/draft-scan/reply';
const noReply = ok({ status: 'UNKNOWN' });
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

it('accepts only optional plan provenance at the draft boundary', () => {
  expect(readBusinessDraft(plan)).not.toHaveProperty('targetSource');
  expect(readBusinessDraft({ ...scan, targetSource: 'MANUAL' })).toBeNull();
  expect(readBusinessDraft({ ...plan, type: 'MANUAL_PLAN', targetSource: 'HINT' })).toBeNull();
  for (const targetSource of [null, 1, [], 'ONLINE', 'online_global', 'UNKNOWN', 'constructor']) {
    expect(readBusinessDraft({ ...plan, targetSource } as BusinessDraft)).toBeNull();
  }
  for (const targetSource of ['SCOPED', 'HINT', 'ONLINE_GLOBAL', 'ONLINE_SCOPED', 'ONLINE_EMPTY', 'ONLINE_LIMIT', 'MANUAL'] as const) {
    expect(readBusinessDraft({ ...plan, targetSource })?.targetSource).toBe(targetSource);
  }
});

it('uses authoritative provenance after save, withdraws it on conflict and replaces it on explicit reload', async () => {
  const saved = { ...plan, version: 2, targetSource: 'MANUAL', fields: { ...plan.fields, targetIds: ['host-b'] } };
  const newer = { ...plan, version: 3, targetSource: 'SCOPED' };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence({ ...plan, targetSource: 'HINT' }))
    .mockResolvedValueOnce(ok({ ...plan, targetSource: 'ONLINE_GLOBAL' })).mockResolvedValue(ok(newer));
  const put = vi.spyOn(request, 'put').mockResolvedValueOnce(ok(saved)).mockResolvedValueOnce({ code: 409 });
  render(verified());
  await screen.findByText(/"targetSource":"ONLINE_GLOBAL"/);
  fireEvent.click(screen.getByText('Choose host'));
  await screen.findByText(/"targetSource":"MANUAL"/);
  expect(put.mock.calls[0][1]).toEqual({ version: 1, fields: saved.fields, expectedGenerations: { 'host-b': 7 } });
  fireEvent.change(field(), { target: { value: 'Local edit' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  const reload = await screen.findByText(copy.reload);
  expect(screen.queryByText(/"targetSource"/)).toBeNull();
  expect(field().value).toBe('Local edit');
  fireEvent.click(reload);
  await screen.findByText(/"targetSource":"SCOPED"/);
  expect(field().value).toBe('Check disk');
  expect(submit).not.toHaveBeenCalled();
});

it('serializes debounced snapshots, flushes the latest version before submit and replaces the editor with the bound receipt', async () => {
  const first = deferred();
  const last = deferred();
  const final = { ...plan, version: 3, fields: { ...plan.fields, objective: 'Final' } };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(final)).mockResolvedValueOnce(ok({ ...final, businessId: 45, fields: {} }))
    .mockResolvedValueOnce(ok({ id: 45, actorId: 7, enabled: true, version: 4, submittedVersion: 1,
      configuration: { status: 'WAITING', sessionId: 'ops_config_45' } }))
    .mockResolvedValueOnce(ok({ status: 'COMPLETED', content: 'Plan accepted.' }));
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
  expect(screen.getByRole('link', { name: copy.continueInChat }).getAttribute('href')).toBe('/ai/chat?session=ops_config_45');
  expect(screen.queryByRole('button', { name: 'common.refresh' })).toBeNull();
  expect(read.mock.calls.slice(-2).map(([url]) => url)).toEqual([planPath, planReply]);
  expect(screen.getByText('Plan accepted.')).toBeTruthy();
});

it('only links the original setup, including opaque session IDs, and never falls back to a newer plan session', async () => {
  const discover = vi.fn();
  const bound = { ...plan, businessId: 45 };
  const data = { id: 45, enabled: true, actorId: 7, version: 4, submittedVersion: 1, monitoring: { activeRules: 1, sampledRules: 0 },
    configuration: { sessionId: 'initial-45', status: 'UNKNOWN' } };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(bound)).mockResolvedValueOnce(ok(bound))
    .mockResolvedValueOnce(ok(data)).mockResolvedValueOnce(noReply)
    .mockResolvedValueOnce(ok({ ...data, submittedVersion: null, configuration: { sessionId: 'ops_config_later', status: 'WAITING' } }))
    .mockResolvedValueOnce(noReply)
    .mockResolvedValueOnce(ok({ ...data, initializationSessionId: 'ops_config_later' }));
  vi.useFakeTimers();
  await act(async () => { render(<SetupDiscovery.Provider value={discover}>{verified()}</SetupDiscovery.Provider>); });
  expect(screen.getByRole('link', { name: 'aiOps.initializationSession' }).getAttribute('href'))
    .toBe('/ai/chat?session=initial-45');
  expect(screen.getByRole('status').textContent).toContain('aiOps.status.UNKNOWN');
  await advance(5000);
  expect(screen.getByRole('link').getAttribute('href')).toBe('/ai/ops/plans/45');
  await advance(10000);
  expect(screen.getByText(copy.receiptFailed)).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  expect(read.mock.calls.slice(2).map(([url]) => url)).toEqual([planPath, planReply, planPath, planReply, planPath]);
  expect(discover).toHaveBeenCalledExactlyOnceWith('initial-45', getSessionEpoch());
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

it('saves on close and checks a reopened draft before showing any controls', async () => {
  const second = deferred();
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(plan)).mockReturnValueOnce(second.promise).mockResolvedValueOnce(ok({ id: 9, actorId: 7, enabled: false }))
    .mockResolvedValueOnce(noReply);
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

const discarded = { ...plan, version: 2, fields: {}, cancelled: true };
const draftPath = '/v1/ai/chat/drafts/draft-plan';

it('saves on close, discards the verified version exactly once and refreshes only the private reply', async () => {
  const saved = { ...plan, version: 2 };
  const cancelled = { ...discarded, version: 3 };
  const slow = deferred();
  const reply = ok({ status: 'COMPLETED', content: '<a>Discard confirmed</a>', watching: true, updates: [question] });
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(saved)).mockResolvedValueOnce(reply).mockResolvedValueOnce(ok(cancelled))
    .mockResolvedValueOnce(reply).mockResolvedValue(noReply);
  const put = vi.spyOn(request, 'put').mockResolvedValueOnce(ok(saved));
  const post = vi.spyOn(request, 'post').mockReturnValueOnce(slow.promise);
  render(verified());
  fireEvent.change(await screen.findByRole('textbox'), { target: { value: 'Last edit' } });
  expect(screen.queryByText(copy.discard)).toBeNull();
  fireEvent.click(screen.getByText('Cancel OPS_PLAN'));
  const discard = await screen.findByText(copy.discard);
  expect(put).toHaveBeenCalledOnce();
  expect(post).not.toHaveBeenCalled();
  fireEvent.click(discard);
  fireEvent.click(discard);
  await waitFor(() => expect(post).toHaveBeenCalledExactlyOnceWith(`${draftPath}/cancel`, { version: 2 },
    expect.objectContaining({ signal: expect.any(AbortSignal), reject4xxEnvelope: true })));
  await slow.finish(ok(cancelled));
  expect(screen.getByText(copy.discarded)).toBeTruthy();
  expect(screen.getByText('<a>Discard confirmed</a>').childElementCount).toBe(0);
  expect(screen.queryByText(question.content)).toBeNull();
  expect(screen.queryByText(copy.reopen)).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
  fireEvent.click(screen.getByText('common.refresh'));
  await screen.findByText(copy.privateReply);
  vi.useFakeTimers();
  await advance(120000);
  expect(read.mock.calls.slice(1).map(([url]) => url)).toEqual([draftPath, draftPath, planReply, draftPath, planReply]);
  expect(post).toHaveBeenCalledOnce();
  expect(submit).not.toHaveBeenCalled();
});

it.each([undefined, { id: 'different' }, { type: 'SECURITY_SCAN' }, { version: 3 }, { cancelled: false },
  { businessId: 1 }, { fields: { objective: 'leaked' } }])('reconciles an ambiguous discard %j via owner GET only', async mismatch => {
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(plan)).mockRejectedValueOnce(new Error('unknown'))
    .mockResolvedValueOnce(ok(discarded)).mockResolvedValueOnce(noReply).mockResolvedValue(noReply);
  const post = vi.spyOn(request, 'post');
  if (mismatch) post.mockResolvedValueOnce(ok({ ...discarded, ...mismatch }));
  else post.mockRejectedValueOnce(new Error('lost'));
  render(verified());
  fireEvent.click(await screen.findByText('Cancel OPS_PLAN'));
  fireEvent.click(await screen.findByText(copy.discard));
  await screen.findByText(copy.unavailable);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(document.body.textContent).not.toMatch(/leaked|lost|unknown/);
  fireEvent.click(screen.getByText('common.retry'));
  await screen.findByText(copy.discarded);
  // The cancellation renders before the visible receipt's passive effect reads its reply.
  await waitFor(() => expect(read.mock.calls.slice(1).map(([url]) => url))
    .toEqual([draftPath, draftPath, draftPath, draftPath, planReply]));
  expect(post).toHaveBeenCalledOnce();
});

it('does not discard a version changed in another tab and checks cancellation before submission', async () => {
  const newer = { ...plan, version: 2, fields: { objective: 'New version' } };
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(newer)).mockResolvedValueOnce(ok(newer))
    .mockResolvedValueOnce(ok({ ...discarded, version: 3 })).mockResolvedValue(noReply);
  const post = vi.spyOn(request, 'post');
  render(verified());
  fireEvent.click(await screen.findByText('Cancel OPS_PLAN'));
  fireEvent.click(await screen.findByText(copy.discard));
  await screen.findByDisplayValue('New version');
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  await screen.findByText(copy.discarded);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(post).not.toHaveBeenCalled();
  expect(submit).not.toHaveBeenCalled();
});

it('retires stale edits on cancellation, including queued changes and the reload path', async () => {
  const write = deferred();
  const put = vi.spyOn(request, 'put').mockReturnValueOnce(write.promise);
  vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan))
    .mockResolvedValueOnce(ok(discarded)).mockResolvedValueOnce(noReply)
    .mockResolvedValueOnce(evidence(discarded)).mockResolvedValueOnce(ok(discarded))
    .mockResolvedValueOnce(ok({ status: 'COMPLETED', content: 'Private confirmation' }))
    .mockResolvedValue(ok({ ...plan, version: 3 }));
  const view = render(verified());
  const input = await screen.findByRole('textbox');
  fireEvent.change(input, { target: { value: 'Stale' } });
  fireEvent.click(screen.getByText('Submit OPS_PLAN'));
  fireEvent.change(input, { target: { value: 'Later' } });
  await write.finish({ code: 409 });
  await screen.findByText(copy.discarded);
  view.unmount();
  render(verified());
  await screen.findByText('Private confirmation');
  fireEvent.click(screen.getByText('common.refresh'));
  await screen.findByText(copy.receiptFailed);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(put).toHaveBeenCalledOnce();
  expect(submit).not.toHaveBeenCalled();
});

it.each(['actor', 'epoch', 'unmount'])('fences an in-flight discard on %s change', async change => {
  const slow = deferred();
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(plan)).mockResolvedValueOnce(ok(plan));
  if (change === 'actor') read.mockReturnValueOnce(slow.promise);
  else read.mockResolvedValueOnce(ok(plan));
  read.mockResolvedValue(evidence());
  const post = vi.spyOn(request, 'post').mockReturnValueOnce(slow.promise);
  const view = render(verified());
  fireEvent.click(await screen.findByText('Cancel OPS_PLAN'));
  const discard = await screen.findByText(copy.discard);
  await act(async () => { fireEvent.click(discard); });
  const signal = change === 'actor' ? read.mock.calls.at(-1)?.[1]?.signal : post.mock.calls[0][2]?.signal;
  if (change === 'actor') view.rerender(verified(undefined, 8));
  else if (change === 'epoch') act(() => clearSession());
  else view.unmount();
  expect(signal?.aborted).toBe(true);
  await slow.finish(ok(change === 'actor' ? plan : discarded));
  expect(post).toHaveBeenCalledTimes(change === 'actor' ? 0 : 1);
  expect(screen.queryByText(copy.discarded)).toBeNull();
  expect(read.mock.calls.some(([url]) => url === planReply)).toBe(false);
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
      launchState: 'UNKNOWN', aiSessionId: 'chat_scan' })).mockResolvedValueOnce(noReply);
  render(verified());
  await screen.findByText(/security.invest.status.UNKNOWN/);
  expect(screen.getAllByRole('link').map(link => link.getAttribute('href'))).toEqual(['/security/scans/45?view=evidence']);
});

it('checks for acceptance on resume and keeps passive status separate from entering an investigation session', async () => {
  const accepted = { ...scan, businessId: 45 };
  const waiting = { id: 45, scanType: 'MANUAL', status: 'WAITING', version: 3, actorUserId: 7, aiSessionId: 'chat_scan' };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(scan)).mockResolvedValueOnce(ok(scan))
    .mockResolvedValueOnce(ok(accepted)).mockResolvedValueOnce(ok(waiting)).mockResolvedValueOnce(noReply)
    .mockResolvedValueOnce(ok({ ...waiting, version: 2, status: 'RUNNING' }))
    .mockResolvedValueOnce(ok({ ...waiting, version: 4, status: 'COMPLETED' }))
    .mockResolvedValueOnce(ok({ status: 'COMPLETED', content: 'Investigation reply.' }));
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
  await screen.findByText('Investigation reply.');
  expect(read.mock.calls.slice(-5).map(([path]) => path)).toEqual([scanPath, scanReply, scanPath, scanPath, scanReply]);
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
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(bound)).mockResolvedValueOnce(ok(bound))
    .mockResolvedValueOnce(ok({ id: 45, enabled: true, actorId: 8 }))
    .mockResolvedValueOnce(ok({ id: 46, enabled: true, actorId: 7, name: plan.fields.name }));
  render(verified());
  await screen.findByText(copy.receiptFailed);
  fireEvent.click(screen.getByText('common.retry'));
  await screen.findByText(copy.receiptFailed);
  expect(screen.queryByRole('link')).toBeNull();
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(read.mock.calls.slice(2).map(([url]) => url)).toEqual([planPath, planPath]);
});

function acceptedReceipt(draft = plan) {
  const bound = { ...draft, businessId: 45 };
  const receipt = { id: 45, enabled: false, actorId: 7, version: 1, submittedVersion: 1 };
  const scanRecord = { id: 45, scanType: 'MANUAL', actorUserId: 7, status: 'RUNNING', version: 1, aiRunId: 'initial' };
  const reply = vi.fn<() => Promise<unknown>>().mockResolvedValue(noReply);
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(bound)).mockResolvedValueOnce(ok(bound))
    .mockImplementation(async path => {
      if (path === planPath) return ok(receipt);
      if (path === scanPath) return ok(scanRecord);
      if (path === planReply || path === scanReply) return reply();
      return evidence();
    });
  return { read, reply, receipt, scanRecord };
}

const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

async function revisit() {
  const hidden = vi.spyOn(document, 'hidden', 'get');
  for (const away of [true, false]) {
    hidden.mockReturnValue(away);
    fireEvent(document, new Event('visibilitychange'));
    await advance(0);
  }
}

const accepted = { status: 'COMPLETED', content: 'Plan accepted.' };
const question = { id: 2, kind: 'WAITING_QUESTION', status: 'COMPLETED', content: 'First question' };
const approval = { id: 3, kind: 'WAITING_APPROVAL', status: 'PENDING', content: 'Unfinished' };

const setup = { id: 45, enabled: true, actorId: 7, version: 4, submittedVersion: 1,
  initializationSessionId: 'original-45', configuration: { status: 'WAITING', sessionId: 'original-45' },
  monitoring: { activeRules: 2, sampledRules: 1 } };
const investigation = { id: 45, scanType: 'MANUAL', actorUserId: 7, version: 4, status: 'WAITING', aiSessionId: 'scan-45' };
const monitoring = monitoringCopy['en-US'];
const receiptCases = [
  { draft: plan, domain: setup, path: planPath, replyPath: planReply, session: 'original-45' },
  { draft: scan, domain: investigation, path: scanPath, replyPath: scanReply, session: 'scan-45' },
];

function receipt(draft = plan, discover = vi.fn(), userId = 7, id = 45) {
  return <SetupDiscovery.Provider value={discover}>
    <BusinessReceipt id={id} type={draft.type} draftId={draft.id} actor={{ epoch: getSessionEpoch(), userId }} />
  </SetupDiscovery.Provider>;
}

it('keeps ordinary submission and scan 404 envelopes available to existing callers', async () => {
  const missing = { code: 404, data: null };
  const read = vi.spyOn(request, 'get').mockResolvedValue(missing);
  expect(await getOpsPlanSubmission(plan.id)).toBe(missing);
  expect(await getSecurityScan(45)).toBe(missing);
  expect(read.mock.calls).toEqual([[planPath], [scanPath]]);
});

it.each(receiptCases)('keeps only previously verified links and time through transient loss on $path',
  async ({ draft, domain, path, replyPath, session }) => {
    vi.useFakeTimers();
    const now = new Date('2026-04-03T02:01:00Z');
    vi.setSystemTime(now);
    const discover = vi.fn();
    const slow = deferred();
    const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(ok(accepted))
      .mockRejectedValueOnce({ isAxiosError: true, code: 'ERR_NETWORK' }).mockResolvedValueOnce({ code: 503 })
      .mockReturnValueOnce(slow.promise).mockResolvedValueOnce(ok({ ...accepted, content: 'Recovered' }));
    const post = vi.spyOn(request, 'post');
    const put = vi.spyOn(request, 'put');
    await act(async () => { render(receipt(draft, discover)); });
    const links = () => screen.getAllByRole('link').map(link => link.getAttribute('href'));
    const initial = links();
    expect(initial).toHaveLength(2);
    expect(initial[draft.type === 'OPS_PLAN' ? 0 : 1]).toBe(`/ai/chat?session=${session}`);
    expect(screen.getByText(accepted.content)).toBeTruthy();
    expect(read.mock.calls[0]).toEqual([path, expect.objectContaining({ reject4xxEnvelope: true, signal: expect.any(AbortSignal) })]);
    await advance(5000);
    expect(screen.getByText(copy.receiptTemporary)).toBeTruthy();
    expect(screen.getByText(copy.lastVerified)).toBeTruthy();
    expect(document.querySelector('time')?.dateTime).toBe(now.toISOString());
    expect(links()).toEqual(initial);
    expect(document.body.textContent).not.toContain('WAITING');
    expect(screen.queryByText(copy.sessionHint)).toBeNull();
    expect(screen.queryByText(copy.privateReply)).toBeNull();
    expect(screen.queryByText(monitoring.current)).toBeNull();
    await advance(1999);
    expect(read).toHaveBeenCalledTimes(3);
    await advance(4000);
    expect(read).toHaveBeenCalledTimes(4);
    expect(document.querySelector('time')?.dateTime).toBe(now.toISOString());
    await advance(1);
    const busy = screen.getByRole('button');
    expect(busy.getAttribute('aria-busy')).toBe('true');
    fireEvent.click(busy);
    await advance(120000);
    expect(read).toHaveBeenCalledTimes(5);
    expect(links()).toEqual(initial);
    await slow.finish(ok(domain));
    expect(screen.queryByText(copy.receiptTemporary)).toBeNull();
    expect(document.querySelector('time')).toBeNull();
    expect(screen.getByText('Recovered')).toBeTruthy();
    expect(read.mock.calls.map(([url]) => url)).toEqual([path, replyPath, path, path, path, replyPath]);
    if (draft.type === 'OPS_PLAN') expect(discover).toHaveBeenCalledExactlyOnceWith(session, getSessionEpoch());
    else expect(discover).not.toHaveBeenCalled();
    expect(post).not.toHaveBeenCalled();
    expect(put).not.toHaveBeenCalled();
  });

it.each(receiptCases)('bounds cold retries on $path and manually recovers without resubmitting', async ({ draft, domain, path }) => {
  const read = vi.spyOn(request, 'get').mockResolvedValue({ code: 503 });
  const post = vi.spyOn(request, 'post');
  vi.useFakeTimers();
  await act(async () => { render(receipt(draft)); });
  await advance(120000);
  expect(read.mock.calls.map(([url]) => url)).toEqual(Array(6).fill(path));
  expect(screen.getByText(copy.receiptTemporary)).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  expect(document.querySelector('time')).toBeNull();
  read.mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(noReply);
  fireEvent.click(screen.getByText(draft.type === 'OPS_PLAN' ? 'common.retry' : 'common.refresh'));
  await advance(0);
  expect(screen.getAllByRole('link')).toHaveLength(2);
  expect(post).not.toHaveBeenCalled();
});

it('pauses transient reads out of view, aborts in-flight checks and does not reset the retry budget on resume', async () => {
  const visibility = vi.spyOn(document, 'visibilityState', 'get');
  const slow = deferred();
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(setup)).mockResolvedValueOnce(ok(accepted))
    .mockReturnValueOnce(slow.promise).mockResolvedValue({ code: 503 });
  vi.useFakeTimers();
  await act(async () => { render(receipt()); });
  const show = async (value: DocumentVisibilityState) => {
    visibility.mockReturnValue(value);
    fireEvent(document, new Event('visibilitychange'));
    await advance(0);
  };
  await advance(5000);
  await show('hidden');
  expect(read.mock.calls[2][1]?.signal?.aborted).toBe(true);
  await show('visible');
  await slow.finish(ok(setup));
  expect(screen.getByText(copy.receiptTemporary)).toBeTruthy();
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  await show('hidden');
  await advance(120000);
  expect(read).toHaveBeenCalledTimes(4);
  await show('visible');
  await advance(120000);
  await show('hidden');
  await show('visible');
  expect(read).toHaveBeenCalledTimes(9);
  expect(screen.getAllByRole('link')).toHaveLength(2);
});

it.each(receiptCases)('clears links on denial or deletion and retains the version floor on $path', async ({ draft, domain }) => {
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(ok(accepted))
    .mockResolvedValueOnce({ code: 503 }).mockRejectedValueOnce({ response: { status: 403, data: { code: 503 } } })
    .mockResolvedValueOnce({ code: 503 }).mockResolvedValueOnce(ok({ ...domain, version: 3 }))
    .mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(ok(accepted))
    .mockRejectedValueOnce({ response: { status: 503, data: { code: 410 } } });
  vi.useFakeTimers();
  await act(async () => { render(receipt(draft)); });
  await advance(5000);
  expect(screen.getAllByRole('link')).toHaveLength(2);
  await advance(120000);
  expect(screen.getByText(copy.receiptDenied)).toBeTruthy();
  expect(read).toHaveBeenCalledTimes(4);
  expect(screen.queryByRole('link')).toBeNull();
  const retry = draft.type === 'OPS_PLAN' ? 'common.retry' : 'common.refresh';
  fireEvent.click(screen.getByText(retry));
  await advance(0);
  expect(screen.getByText(copy.receiptTemporary)).toBeTruthy();
  expect(document.querySelector('time')).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
  await advance(120000);
  expect(screen.getByText(copy.receiptFailed)).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  fireEvent.click(screen.getByText(retry));
  await advance(0);
  expect(screen.getByText(accepted.content)).toBeTruthy();
  await advance(120000);
  expect(screen.getByText(copy.receiptMissing)).toBeTruthy();
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
  expect(read).toHaveBeenCalledTimes(9);
});

it.each([
  { monitoring: { activeRules: -1, sampledRules: 0 } }, { monitoring: { activeRules: 1, sampledRules: 2 } },
  { monitoring: { activeRules: 2, sampledRules: 0.1 } }, { monitoring: { activeRules: 2 ** 53, sampledRules: 1 } },
  { monitoring: {} }, { version: null }, { submittedVersion: 2 }, { deleted: true },
  { initializationSessionId: 'later', configuration: { sessionId: 'later', status: 'RUNNING' } },
  { initializationSessionId: '../other', configuration: { sessionId: '../other', status: 'WAITING' } },
])('withdraws a plan on an inconsistent snapshot: %j', async change => {
  const discover = vi.fn();
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(setup)).mockResolvedValueOnce(ok(accepted))
    .mockResolvedValue(ok({ ...setup, ...change }));
  vi.useFakeTimers();
  await act(async () => { render(receipt(plan, discover)); });
  await advance(120000);
  expect(screen.getByText(copy.receiptFailed)).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(read).toHaveBeenCalledTimes(3);
  expect(discover).toHaveBeenCalledExactlyOnceWith('original-45', getSessionEpoch());
});

it.each([{ actorUserId: 8 }, { scanType: 'SCHEDULED' }, { status: 'INVALID' }, { aiSessionId: 'bad/id' }])(
  'withdraws manual investigation links and aborts a pending private reply on %j', async change => {
    const slow = deferred();
    const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(investigation)).mockReturnValueOnce(slow.promise)
      .mockResolvedValue(ok({ ...investigation, ...change }));
    vi.useFakeTimers();
    await act(async () => { render(receipt(scan)); });
    await advance(5000);
    expect(read.mock.calls[1][1]?.signal?.aborted).toBe(true);
    await slow.finish(ok(accepted));
    expect(screen.queryByText(copy.privateReply)).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
    expect(screen.getByText(copy.receiptFailed)).toBeTruthy();
  });

it('discovers a delayed setup only after validation and independently follows partial sampling to completion', async () => {
  const discover = vi.fn();
  const initial = { ...setup, initializationSessionId: null, configuration: null, monitoring: null };
  const completed = { ...setup, configuration: { ...setup.configuration, status: 'COMPLETED' } };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(initial)).mockResolvedValueOnce(noReply)
    .mockResolvedValueOnce(ok(completed)).mockResolvedValueOnce(ok(accepted))
    .mockResolvedValue(ok({ ...completed, monitoring: { activeRules: 2, sampledRules: 2 } }));
  vi.useFakeTimers();
  await act(async () => { render(receipt(plan, discover)); });
  expect(screen.getByText(monitoring.unknown)).toBeTruthy();
  expect(discover).not.toHaveBeenCalled();
  expect(screen.getByText(copy.noSetup)).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
  await advance(2000);
  expect(screen.getByText(monitoring.partial)).toBeTruthy();
  expect(screen.getByRole('status').textContent).toContain(copy.planCreated);
  expect(screen.getByRole('link', { name: copy.continueInChat }).getAttribute('href')).toBe('/ai/chat?session=original-45');
  expect(screen.queryByText(copy.noSetup)).toBeNull();
  expect(screen.queryByRole('button')).toBeNull();
  await advance(120000);
  expect(screen.getByText(monitoring.received)).toBeTruthy();
  expect(screen.getByText(accepted.content)).toBeTruthy();
  expect(discover).toHaveBeenCalledExactlyOnceWith('original-45', getSessionEpoch());
  expect(read.mock.calls.map(([url]) => url)).toEqual([planPath, planReply, planPath, planReply, planPath]);
});

it.each(['RUNNING', 'WAITING', 'COMPLETED'])('hands off a %s setup without claiming monitoring or repeating private updates', async status => {
  const domain = { ...setup, configuration: { ...setup.configuration, status }, monitoring: { activeRules: 0, sampledRules: 0 } };
  const read = vi.spyOn(request, 'get').mockImplementation(async path => path === planPath ? ok(domain)
    : ok({ ...accepted, watching: true, updates: [question, approval, { ...question, id: 4, kind: 'COMPLETED' }] }));
  vi.useFakeTimers();
  await act(async () => { render(receipt()); });
  await advance(10000);
  expect(screen.getByRole('status').textContent).toBe(`#45 · ${copy.planCreated}`);
  expect(screen.getByText(accepted.content)).toBeTruthy();
  expect(screen.getAllByText(copy.privateReply)).toHaveLength(1);
  expect(screen.queryByText(question.content)).toBeNull();
  expect(screen.queryByText(copy.sessionHint)).toBeNull();
  expect(screen.getByText(monitoring.none)).toBeTruthy();
  expect(document.body.textContent).toContain('Rule instances: 0 · With periodic samples: 0');
  expect(screen.getByRole('link', { name: copy.continueInChat })).toBe(screen.getAllByRole('link')[0]);
  expect(screen.queryByRole('button')).toBeNull();
  expect(read.mock.calls.filter(([url]) => url === planReply)).toHaveLength(1);
});

it('fences a slow acceptance when the original setup changes state and honors a subsequent withdrawal', async () => {
  const slow = deferred();
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(setup)).mockReturnValueOnce(slow.promise)
    .mockResolvedValueOnce(ok({ ...setup, configuration: { ...setup.configuration, status: 'RUNNING' } }))
    .mockResolvedValueOnce(ok({ ...accepted, updates: [question] }))
    .mockResolvedValueOnce(ok({ ...setup, configuration: { ...setup.configuration, status: 'COMPLETED' } }))
    .mockResolvedValueOnce(ok({ status: 'WITHDRAWN' }));
  vi.useFakeTimers();
  await act(async () => { render(receipt()); });
  await advance(5000);
  expect(read.mock.calls[1][1]?.signal?.aborted).toBe(true);
  await slow.finish(ok({ ...accepted, content: 'Superseded reply' }));
  expect(screen.getByText(accepted.content)).toBeTruthy();
  expect(screen.queryByText('Superseded reply')).toBeNull();
  expect(screen.queryByText(question.content)).toBeNull();
  await advance(5000);
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(screen.getByRole('link', { name: copy.continueInChat })).toBeTruthy();
});

it.each([null, { status: 'QUEUED' }])('bounds automatic lookup without a setup session (%j) and rechecks on re-entry', async configuration => {
  let available = false;
  const pending = { ...setup, initializationSessionId: null, configuration, monitoring: { activeRules: 0, sampledRules: 0 } };
  const read = vi.spyOn(request, 'get').mockImplementation(async path => path === planPath ? ok(available ? setup : pending) : noReply);
  let intersect!: (entries: { isIntersecting: boolean }[]) => void;
  vi.stubGlobal('IntersectionObserver', class {
    constructor(callback: typeof intersect) { intersect = callback; }
    observe() {}
    disconnect() {}
  });
  const show = (...states: boolean[]) => act(async () => { intersect(states.map(isIntersecting => ({ isIntersecting }))); });
  vi.useFakeTimers();
  const discover = vi.fn();
  render(receipt(plan, discover));
  await advance(120000);
  expect(read).not.toHaveBeenCalled();
  await show(false, true);
  await advance(120000);
  expect(read.mock.calls.filter(([url]) => url === planPath)).toHaveLength(6);
  expect(screen.getByRole('link').getAttribute('href')).toBe('/ai/ops/plans/45');
  expect(screen.getByText(copy.noSetup)).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
  await show(false);
  available = true;
  await advance(120000);
  expect(discover).not.toHaveBeenCalled();
  await show(true);
  expect(screen.getByRole('link', { name: copy.continueInChat }).getAttribute('href')).toBe('/ai/chat?session=original-45');
  expect(discover).toHaveBeenCalledExactlyOnceWith('original-45', getSessionEpoch());
});

it.each([true, false])('keeps a paused plan distinct from a resumable setup (session: %s)', async linked => {
  const paused = { ...setup, enabled: false, ...(linked ? {} : { initializationSessionId: null, configuration: null }) };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok(paused)).mockResolvedValue(noReply);
  vi.useFakeTimers();
  await act(async () => { render(receipt()); });
  await advance(120000);
  expect(screen.getByRole('status').textContent).toContain('aiOps.paused');
  expect(screen.queryByText(copy.noSetup)).toBeNull();
  expect(screen.queryByText(copy.continueInChat)).toBeNull();
  expect(screen.queryByRole('button')).toBeNull();
  expect(screen.getAllByRole('link')).toHaveLength(linked ? 2 : 1);
  if (linked) expect(screen.getByRole('link', { name: 'aiOps.initializationSession' }).getAttribute('href')).toBe('/ai/chat?session=original-45');
  expect(read.mock.calls.map(([url]) => url)).toEqual([planPath, planReply]);
});

it('bounds monitoring checks after setup even with an unresolved private reply', async () => {
  const slow = deferred();
  const completed = { ...setup, configuration: { ...setup.configuration, status: 'COMPLETED' } };
  const read = vi.spyOn(request, 'get').mockImplementation(async path => path === planPath ? ok(completed) : slow.promise);
  vi.useFakeTimers();
  await act(async () => { render(receipt()); });
  await advance(240000);
  expect(read.mock.calls.filter(([url]) => url === planPath)).toHaveLength(6);
  expect(read.mock.calls.filter(([url]) => url === planReply)).toHaveLength(1);
  await slow.finish(ok(accepted));
  expect(screen.getByText(accepted.content)).toBeTruthy();
  read.mockResolvedValueOnce({ code: 403 });
  await revisit();
  expect(screen.getByText(copy.receiptDenied)).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  expect(screen.queryByText(accepted.content)).toBeNull();
});

it.each(['account', 'epoch', 'draft', 'type', 'id', 'unmount'])('aborts and fences a late receipt on %s change', async change => {
  const discover = vi.fn();
  const slow = deferred();
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(ok({ ...setup, configuration: { status: 'RUNNING' },
    initializationSessionId: null })).mockResolvedValueOnce(ok(accepted)).mockReturnValueOnce(slow.promise)
    .mockRejectedValue(new Error('Invalid read'));
  vi.useFakeTimers();
  const view = render(receipt(plan, discover));
  await advance(0);
  await advance(5000);
  expect(screen.getByText(accepted.content)).toBeTruthy();
  if (change === 'epoch') act(() => clearSession());
  else if (change === 'unmount') view.unmount();
  else view.rerender(receipt({ ...plan, type: change === 'type' ? scan.type : plan.type,
    id: change === 'draft' ? 'other' : plan.id }, discover, change === 'account' ? 8 : 7, change === 'id' ? 46 : 45));
  expect(read.mock.calls[2][1]?.signal?.aborted).toBe(true);
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(screen.queryByRole('link')).toBeNull();
  await slow.finish(ok(setup));
  await advance(120000);
  expect(discover).not.toHaveBeenCalled();
  expect(screen.queryByRole('link')).toBeNull();
  expect(read.mock.calls.length).toBe(change === 'epoch' || change === 'unmount' ? 3 : 4);
});

it('restores the latest private window after effect replay and clears all rows when the receipt is withdrawn', async () => {
  const updates = Array.from({ length: 21 }, (_, i) => ({ ...question, id: i + 1, content: `Update ${i + 1}` }));
  let withdrawn = false;
  vi.spyOn(request, 'get').mockImplementation(async path => path === scanPath
    ? ok(investigation)
    : ok({ ...accepted, status: withdrawn ? 'WITHDRAWN' : 'COMPLETED', updates }));
  render(<StrictMode><BusinessReceipt id={45} type="SECURITY_SCAN" draftId={scan.id}
    actor={{ userId: 7, epoch: getSessionEpoch() }} /></StrictMode>);
  await screen.findByText(accepted.content);
  expect(screen.getAllByText(copy.privateReply).map(node => node.nextElementSibling?.textContent))
    .toEqual([accepted.content, ...updates.slice(1).map(row => row.content)]);
  withdrawn = true;
  await act(async () => { fireEvent.click(screen.getByText('common.refresh')); });
  expect(screen.queryByText(copy.privateReply)).toBeNull();
});

it('displays completed updates in server order while keeping acceptance visible through pending reads', async () => {
  const { reply, scanRecord } = acceptedReceipt(scan);
  scanRecord.status = 'COMPLETED';
  const post = vi.spyOn(request, 'post');
  const put = vi.spyOn(request, 'put');
  const slow = deferred();
  const content = '<img src="https://invalid.test"> [review](https://invalid.test)';
  reply.mockResolvedValueOnce(ok({ ...accepted, updates: [question, approval] }))
    .mockReturnValueOnce(slow.promise);
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  const original = screen.getByText(accepted.content);
  await advance(2000);
  expect(screen.getByText(accepted.content)).toBe(original);
  expect(screen.getByText(question.content)).toBeTruthy();
  expect(screen.queryByText(approval.content)).toBeNull();
  await slow.finish(ok({ ...accepted, updates: [question, { ...approval, status: 'COMPLETED', content },
    { id: 5, kind: 'FAILED', status: 'COMPLETED', content: 'Setup failed.' }] }));
  await advance(120000);
  expect(screen.getByText(accepted.content)).toBe(original);
  expect(screen.getAllByText(copy.privateReply).map(node => node.nextElementSibling?.textContent))
    .toEqual([accepted.content, question.content, content, 'Setup failed.']);
  expect(screen.getByText(content).childElementCount).toBe(0);
  expect(screen.getAllByRole('link')).toHaveLength(1);
  expect(reply).toHaveBeenCalledTimes(2);
  expect(post).not.toHaveBeenCalled();
  expect(put).not.toHaveBeenCalled();
});

it('ignores malformed, duplicate, withdrawn and non-completed updates independently from the original reply', async () => {
  const { reply, scanRecord } = acceptedReceipt(scan);
  scanRecord.status = 'COMPLETED';
  reply.mockResolvedValueOnce(ok({ ...accepted, watching: 'true', updates: [null, question,
    { ...question, content: 'duplicate' }, { ...question, id: 0 }, { ...question, id: 3, kind: 'UNRECOGNIZED' },
    { ...question, id: 4, status: 'WITHDRAWN' }, { ...question, id: 5, status: 'FAILED' },
    { ...question, id: 6, status: 'UNKNOWN' }, { ...question, id: 7, content: {} },
    { ...question, id: 8, status: 'INVALID' }, { ...question, id: 9, content: ' ' },
  ] }));
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  await advance(120000);
  expect(screen.getAllByText(copy.privateReply).map(node => node.nextElementSibling?.textContent))
    .toEqual([accepted.content, question.content]);
  expect(reply).toHaveBeenCalledOnce();
});

it('rechecks new waits and a terminal transition even after a settled reply, then bounds unfinished updates', async () => {
  const { reply, scanRecord } = acceptedReceipt(scan);
  const stale = deferred();
  reply.mockResolvedValueOnce(ok(accepted)).mockReturnValueOnce(stale.promise)
    .mockResolvedValueOnce(ok({ ...accepted, updates: [question] }))
    .mockResolvedValue(ok({ ...accepted, updates: [question, { ...approval, kind: 'COMPLETED', status: 'RUNNING' }] }));
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  await advance(15000);
  expect(reply).toHaveBeenCalledOnce();
  scanRecord.status = 'WAITING';
  scanRecord.aiRunId = 'first';
  await advance(5000);
  expect(reply).toHaveBeenCalledTimes(2);
  expect(screen.getByText(accepted.content)).toBeTruthy();
  scanRecord.aiRunId = 'second';
  await advance(5000);
  await stale.finish(ok({ status: 'WITHDRAWN' }));
  expect(screen.getByText(question.content)).toBeTruthy();
  scanRecord.status = 'COMPLETED';
  await advance(5000);
  expect(reply).toHaveBeenCalledTimes(4);
  await advance(120000);
  expect(reply).toHaveBeenCalledTimes(9);
  expect(screen.getByText(accepted.content)).toBeTruthy();
  expect(screen.queryByText(approval.content)).toBeNull();
});

it('uses visible domain checks to watch an investigation and catches the final reply after the scan stops', async () => {
  const bound = { ...scan, businessId: 45 };
  const domain = { id: 45, scanType: 'MANUAL', actorUserId: 7, status: 'RUNNING', version: 1 };
  const watch = { ...accepted, watching: true };
  const read = vi.spyOn(request, 'get').mockResolvedValueOnce(evidence(bound)).mockResolvedValueOnce(ok(bound))
    .mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(ok(watch))
    .mockResolvedValueOnce(ok(domain)).mockResolvedValueOnce(ok({ ...watch, updates: [approval] }))
    .mockResolvedValueOnce(ok({ ...domain, status: 'PARTIAL', version: 2 })).mockResolvedValueOnce(ok(watch))
    .mockResolvedValueOnce(ok({ ...accepted, updates: [{ ...question, kind: 'PARTIAL', content: 'Partial result.' }] }))
    .mockResolvedValue(noReply);
  const visibility = vi.spyOn(document, 'visibilityState', 'get');
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  await advance(5000);
  await advance(4000);
  expect(read.mock.calls.slice(2).map(([url]) => url)).toEqual(['/v1/security/scans/45', scanReply, '/v1/security/scans/45', scanReply]);
  visibility.mockReturnValue('hidden');
  fireEvent(document, new Event('visibilitychange'));
  await advance(120000);
  expect(read).toHaveBeenCalledTimes(6);
  visibility.mockReturnValue('visible');
  fireEvent(document, new Event('visibilitychange'));
  await advance(0);
  expect(screen.getByRole('status').textContent).toContain('security.invest.status.PARTIAL');
  await advance(120000);
  expect(screen.getByText('Partial result.')).toBeTruthy();
  expect(read.mock.calls.slice(6).map(([url]) => url)).toEqual(['/v1/security/scans/45', scanReply, scanReply]);
});

it('keeps live receipt checks independent from a slow reply and fences a superseded request on refresh', async () => {
  const { read, reply } = acceptedReceipt(scan);
  const slow = deferred();
  reply.mockReturnValueOnce(slow.promise).mockResolvedValue(ok({ status: 'PENDING' }));
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  const signal = read.mock.calls.at(-1)?.[1]?.signal;
  await advance(10000);
  expect(read.mock.calls.slice(2).map(([url]) => url)).toEqual([scanPath, scanReply, scanPath, scanPath]);
  expect(screen.getByRole('status').textContent).toContain('security.invest.status.RUNNING');
  fireEvent.click(screen.getByText('common.refresh'));
  expect(signal?.aborted).toBe(true);
  await slow.finish(ok({ status: 'COMPLETED', content: 'Superseded reply' }));
  await advance(120000);
  expect(screen.queryByText('Superseded reply')).toBeNull();
  expect(reply).toHaveBeenCalledTimes(7);
  expect(read.mock.calls.at(-1)?.[0]).toBe(scanPath);
});

it('keeps the domain result usable while waiting, renders only final text and removes it on withdrawal', async () => {
  const { reply, receipt } = acceptedReceipt();
  const content = '<a href="https://invalid.test">text</a>\n[details](https://invalid.test) **bold**';
  reply.mockResolvedValueOnce(ok({ status: 'PENDING', content: 'early' }))
    .mockResolvedValueOnce(ok({ status: 'RUNNING', content: 'early' }))
    .mockResolvedValueOnce(ok({ status: 'COMPLETED', content }))
    .mockResolvedValueOnce(ok({ status: 'WITHDRAWN', content }));
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  const domain = screen.getByRole('link', { name: 'aiOps.openPlan' });
  await advance(2000);
  expect(reply).toHaveBeenCalledTimes(2);
  expect(screen.queryByText('early')).toBeNull();
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  await advance(120000);
  expect(reply).toHaveBeenCalledTimes(3);
  const heading = screen.getByText(copy.privateReply);
  expect(heading.closest('.business-receipt')).toBe(domain.closest('.business-receipt'));
  expect(heading.nextElementSibling?.textContent).toBe(content);
  expect(heading.nextElementSibling?.childElementCount).toBe(0);
  expect(screen.getAllByRole('link')).toEqual([domain]);
  receipt.version++;
  await revisit();
  await advance(120000);
  expect(reply).toHaveBeenCalledTimes(4);
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(document.body.textContent).not.toContain('invalid.test');
  expect(screen.getByRole('link')).toBe(domain);
});

it.each([
  ok({ status: 'FAILED', content: 'private' }), ok({ status: 'UNKNOWN', content: 'private' }),
  ok({ status: 'COMPLETED', content: { text: 'private' } }), ok({ status: 'COMPLETED', content: '   ' }),
  ok({ status: 'OTHER', content: 'private' }), { code: 403, data: { status: 'COMPLETED', content: 'private' } },
  new Error('private'),
])('does not retry or affect the receipt for an unavailable reply %j', async result => {
  const { reply } = acceptedReceipt();
  if (result instanceof Error) reply.mockRejectedValueOnce(result);
  else reply.mockResolvedValueOnce(result);
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  await advance(120000);
  expect(reply).toHaveBeenCalledOnce();
  expect(screen.queryByText(copy.privateReply)).toBeNull();
  expect(document.body.textContent).not.toContain('private');
  expect(screen.getByRole('status').textContent).toContain('aiOps.paused');
});

it('bounds checks across hidden tabs and allows a fresh check on a new plan version', async () => {
  const { reply, read, receipt } = acceptedReceipt();
  const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden');
  const slow = deferred();
  reply.mockReturnValueOnce(slow.promise).mockResolvedValue(ok({ status: 'RUNNING' }));
  vi.useFakeTimers();
  await act(async () => { render(verified()); });
  expect(reply).not.toHaveBeenCalled();
  const show = async (value: DocumentVisibilityState) => {
    visibility.mockReturnValue(value);
    fireEvent(document, new Event('visibilitychange'));
    await advance(0);
  };
  await show('visible');
  const signal = read.mock.calls.at(-1)?.[1]?.signal;
  expect(reply).toHaveBeenCalledOnce();
  await show('hidden');
  expect(signal?.aborted).toBe(true);
  await slow.finish(ok({ status: 'COMPLETED', content: 'late' }));
  await advance(120000);
  expect(reply).toHaveBeenCalledOnce();
  await show('visible');
  expect(screen.queryByText('late')).toBeNull();
  await advance(120000);
  expect(reply).toHaveBeenCalledTimes(6);
  await show('hidden');
  await show('visible');
  expect(reply).toHaveBeenCalledTimes(6);
  reply.mockResolvedValueOnce(ok({ status: 'COMPLETED', content: 'New reply' }));
  receipt.version++;
  await show('hidden');
  await show('visible');
  expect(screen.getByText('New reply')).toBeTruthy();
});

it.each(['account', 'epoch', 'unmount'])('discards a late private reply on %s change', async change => {
  const { reply, read } = acceptedReceipt();
  const slow = deferred();
  reply.mockReturnValueOnce(slow.promise);
  const view = render(verified());
  await waitFor(() => expect(reply).toHaveBeenCalledOnce());
  const signal = read.mock.calls.at(-1)?.[1]?.signal;
  if (change === 'account') view.rerender(verified(undefined, 8));
  else if (change === 'epoch') act(() => clearSession());
  else view.unmount();
  expect(signal?.aborted).toBe(true);
  await slow.finish(ok({ status: 'COMPLETED', content: 'Previous account' }));
  expect(screen.queryByText('Previous account')).toBeNull();
  expect(reply).toHaveBeenCalledOnce();
});

it('provides the complete draft and recovery copy for every supported locale', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    expect(Object.keys(translations[code]).sort()).toEqual(Object.keys(copy).sort());
    expect(Object.values(translations[code]).every(value => value.trim())).toBe(true);
  }
});
