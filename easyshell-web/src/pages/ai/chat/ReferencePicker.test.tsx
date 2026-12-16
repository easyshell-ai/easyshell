import { useRef, useState } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { ConfigProvider, theme } from 'antd';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import request, { clearSession } from '../../../api/request';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import * as time from '../../../utils/timeZone';
import ReferencePicker, { referencePickerLabels } from './ReferencePicker';
import translations from './referencePicker.json';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ i18n: { language: 'en-US' }, t: (key: string) => translateForTest('en-US', key) }) };
});

const labels = translations['en-US'];
const activity = '/v1/ai/activity/search';
const zone = 'America/New_York';
const incident = { ref: 'ops:16', title: 'Billing', startedAt: '2026-03-09T01:15:00Z' };
const page = (items: unknown[], nextCursor?: string) => ({ code: 200, data: { items, nextCursor, coverage: 'COMPLETE' } });
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });
const change = (name: string, value: string) => fireEvent.change(screen.getByLabelText(name), { target: { value } });
const post = () => vi.spyOn(request, 'post').mockRejectedValue(new Error('Unexpected request'));

function pending() {
  let resolve!: (response: unknown) => void;
  const promise = new Promise(done => { resolve = done; });
  return { promise, finish: (response: unknown) => act(async () => { resolve(response); }) };
}

function setup(mobile = false) {
  const selected = vi.fn();
  const closed = vi.fn();
  const afterClose = vi.fn();
  function Composer() {
    const [open, setOpen] = useState(false);
    const trigger = useRef<HTMLButtonElement>(null);
    const composer = useRef<HTMLInputElement>(null);
    const confirmed = useRef(false);
    return <>
      <button ref={trigger} onClick={() => { confirmed.current = false; setOpen(true); }}>Open</button>
      <input aria-label="Message" ref={composer} />
      <ReferencePicker open={open} mobile={mobile}
        onSelect={choice => { selected(choice); confirmed.current = true; setOpen(false); }}
        onClose={() => { closed(); setOpen(false); }}
        afterClose={() => {
          afterClose();
          (confirmed.current ? composer : trigger).current?.focus();
        }} />
    </>;
  }
  render(<ConfigProvider theme={{ algorithm: mobile ? theme.darkAlgorithm : theme.defaultAlgorithm, token: { motion: false } }}>
    <Composer />
  </ConfigProvider>);
  const open = () => {
    button('Open').focus();
    fireEvent.click(button('Open'));
  };
  return { open, selected, closed, afterClose };
}

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.spyOn(time, 'viewerZone').mockReturnValue(zone);
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('filters loaded incidents locally and confirms only an explicit, safe selection', async () => {
  const value = 'ops:9007199254740993';
  const send = post().mockResolvedValueOnce(page([
    incident, { ref: value, title: 'Gateway token=private-name #9007199254740993', content: 'private-content' },
    ...['ops:0', 'ops:01', 'ops:-4', 'ops:2~more', 'ops:3.5', 'ops_plan:4', 'security_scan:5']
      .map(ref => ({ ref, title: 'Invalid' })),
    { ref: 'ops:12', domain: 'OPS_PLAN', title: 'Mismatched' },
  ]));
  const { open, selected, closed, afterClose } = setup();
  expect(send).not.toHaveBeenCalled();
  open();
  expect(await screen.findByRole('dialog', { name: labels.add })).toBeTruthy();
  await waitFor(() => expect(document.activeElement).toBe(screen.getByLabelText(labels.type)));
  expect(send).toHaveBeenCalledExactlyOnceWith(activity, {
    domain: 'OPS_INCIDENT', basis: 'STARTED_IN_PERIOD', period: { kind: 'TODAY' }, zone, limit: 10,
  }, { signal: expect.any(AbortSignal) });
  expect(screen.getByText(labels.readOnly)).toBeTruthy();
  expect(screen.getAllByRole('radio')).toHaveLength(2);
  expect(screen.getByText(/2026-03-08 21:15:00 UTC-04:00/)).toBeTruthy();
  expect(document.body.innerHTML).not.toMatch(/private-|9007199254740993|ops:16|Invalid|Mismatched/);
  expect(button('Confirm').disabled).toBe(true);
  fireEvent.click(screen.getByRole('radio', { name: /Billing/ }));
  change(labels.filter, ' GATE ');
  expect(button('Confirm').disabled).toBe(true);
  expect(screen.getAllByRole('radio')).toHaveLength(1);
  fireEvent.click(screen.getByRole('radio', { name: /Gateway/ }));
  expect(selected).not.toHaveBeenCalled();
  fireEvent.click(button('Confirm'));
  expect(selected).toHaveBeenCalledExactlyOnceWith({ kind: 'record', value, label: 'Gateway token=***' });
  expect(closed).not.toHaveBeenCalled();
  await waitFor(() => expect(afterClose).toHaveBeenCalledOnce());
  expect(document.activeElement).toBe(screen.getByLabelText('Message'));
  expect(send).toHaveBeenCalledOnce();
});

it('anchors the last seven calendar days in the viewer zone and bounds cursor paging across midnight', async () => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date('2026-03-09T03:30:00Z'));
  const send = post().mockResolvedValueOnce(page([]));
  for (let i = 1; i <= 5; i++) {
    send.mockResolvedValueOnce(page([{ ref: `ops:${i}`, title: `Incident ${i}` }], `cursor-${i}`));
  }
  setup().open();
  await screen.findByText('No matching records.');
  change(labels.period, 'RANGE');
  const criteria = { domain: 'OPS_INCIDENT', basis: 'STARTED_IN_PERIOD', zone, limit: 10,
    period: { kind: 'RANGE', from: '2026-03-02', toExclusive: '2026-03-09' } };
  await screen.findByText('Incident 1');
  expect(send.mock.calls[1][1]).toEqual(criteria);
  vi.setSystemTime(new Date('2026-03-09T04:30:00Z'));
  change(labels.filter, 'Incident 5');
  for (let i = 1; i <= 4; i++) {
    fireEvent.click(await screen.findByRole('button', { name: 'Load more' }));
    expect(send.mock.calls[i + 1][1]).toEqual({ ...criteria, cursor: `cursor-${i}` });
  }
  await screen.findByText('Incident 5');
  expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
  expect(screen.getAllByRole('radio')).toHaveLength(1);
  change(labels.filter, '');
  expect(screen.getAllByRole('radio')).toHaveLength(5);
  expect(document.body.innerHTML).not.toContain('cursor-');
  expect(send).toHaveBeenCalledTimes(6);
});

it('cancels obsolete ranges and only offers current plans without date criteria', async () => {
  const old = pending();
  const send = post().mockResolvedValueOnce(page([incident])).mockReturnValueOnce(old.promise)
    .mockResolvedValueOnce(page([
      { ref: 'ops_plan:7', title: 'Nightly checks', updatedAt: incident.startedAt },
      { ref: 'ops_plan:8', title: 'Deleted plan', status: 'DELETED' },
      { ref: 'ops_plan:0', title: 'Invalid plan' }, incident,
    ]));
  const { open, selected } = setup();
  open();
  fireEvent.click(await screen.findByRole('radio', { name: /Billing/ }));
  change(labels.period, 'YESTERDAY');
  expect(button('Confirm').disabled).toBe(true);
  expect(send.mock.calls[1][1]).toMatchObject({ period: { kind: 'YESTERDAY' }, zone });
  change(labels.type, 'OPS_PLAN');
  expect(send.mock.calls[1][2]?.signal?.aborted).toBe(true);
  expect(send.mock.calls[2][1]).toEqual({ domain: 'OPS_PLAN', basis: 'CURRENT', zone, limit: 10 });
  await old.finish(page([incident]));
  expect(screen.queryByLabelText(labels.period)).toBeNull();
  expect(screen.getAllByRole('radio')).toHaveLength(1);
  fireEvent.click(screen.getByRole('radio', { name: /Nightly checks.*21:15/ }));
  fireEvent.click(button('Confirm'));
  expect(selected).toHaveBeenCalledExactlyOnceWith({ kind: 'record', value: 'ops_plan:7', label: 'Nightly checks' });
});

it('recovers from a failed search without showing the API error and selects a formal investigation by admission time', async () => {
  const send = post().mockResolvedValueOnce(page([]))
    .mockResolvedValueOnce({ code: 403, message: 'private-error' })
    .mockResolvedValueOnce(page([
      { ref: 'security_scan:42', title: 'Audit', admittedAt: incident.startedAt, startedAt: '2026-03-08T02:00:00Z' },
      { ref: 'security_scan:42/stop', title: 'Invalid' }, { ref: 'security_report:2', title: 'Report' },
    ]));
  const { open, selected } = setup();
  open();
  await screen.findByText('No matching records.');
  change(labels.type, 'SECURITY_SCAN');
  await screen.findByRole('alert');
  expect(document.body.innerHTML).not.toContain('private-error');
  fireEvent.click(button('Retry'));
  expect(send.mock.calls[2][1]).toEqual({
    domain: 'SECURITY_SCAN', basis: 'STARTED_IN_PERIOD', period: { kind: 'TODAY' }, zone, limit: 10,
  });
  fireEvent.click(await screen.findByRole('radio', { name: /Audit.*21:15/ }));
  expect(screen.getAllByRole('radio')).toHaveLength(1);
  fireEvent.click(button('Confirm'));
  expect(selected).toHaveBeenCalledExactlyOnceWith({ kind: 'record', value: 'security_scan:42', label: 'Audit' });
  expect(send).toHaveBeenCalledTimes(3);
});

it('searches local knowledge only on submission, drops stale work and keeps opaque block references out of the mobile sheet', async () => {
  vi.stubGlobal('innerWidth', 320);
  const stale = pending();
  const hash = 'af'.repeat(32);
  const blockRef = `local:Guide_a-1:00045:${hash}:31`;
  const hit = { source: 'LOCAL', blockRef, title: 'Runbook', headingPath: ['Guide', 'Recovery'], snippet: 'private-snippet' };
  const send = post().mockResolvedValueOnce(page([])).mockReturnValueOnce(stale.promise)
    .mockResolvedValueOnce(page([
      hit, { ...hit, source: 'SYSTEM', blockRef: `local:Guide:1:${hash}:2`, title: 'Manual', headingPath: [] },
      ...['external:ref', 'project:ref', 'experience:ref', `local:d:7:${hash}:0`, `local:d:7:${hash.toUpperCase()}:1`,
        `local:d:7:${hash}:100000`].map(ref => ({ ...hit, blockRef: ref, title: 'Invalid' })),
      { ...hit, source: 'external', blockRef: `local:d:1:${hash}:3` },
      { ...hit, connectorId: 'private-connector', blockRef: `local:d:1:${hash}:4` },
    ]));
  const { open, selected, afterClose } = setup(true);
  open();
  await screen.findByText('No matching records.');
  change(labels.type, 'local');
  expect(screen.getByText(labels.hint)).toBeTruthy();
  expect(button(labels.search).disabled).toBe(true);
  change(labels.query, 'first');
  expect(send).toHaveBeenCalledOnce();
  fireEvent.click(button(labels.search));
  change(labels.query, ' recover ');
  expect(send.mock.calls[1][2]?.signal?.aborted).toBe(true);
  fireEvent.keyDown(screen.getByLabelText(labels.query), { key: 'Enter', keyCode: 13 });
  expect(send).toHaveBeenLastCalledWith('/v1/knowledge/retrieve',
    { query: 'recover', baseId: undefined, limit: 10 }, { signal: expect.any(AbortSignal) });
  await stale.finish(page([{ ...hit, headingPath: ['Stale'] }]));
  expect(screen.getAllByRole('radio')).toHaveLength(2);
  expect(document.body.innerHTML).not.toMatch(/private-|local:Guide|afafafaf|Stale|Invalid/);
  change(labels.filter, 'Runbook');
  fireEvent.click(screen.getByRole('radio', { name: /Recovery.*Section 31/ }));
  fireEvent.click(button('Confirm'));
  expect(selected).toHaveBeenCalledExactlyOnceWith({ kind: 'block', value: blockRef, label: 'Recovery' });
  await waitFor(() => expect(afterClose).toHaveBeenCalledOnce());
  expect(document.activeElement).toBe(screen.getByLabelText('Message'));
  expect(send).toHaveBeenCalledTimes(3);
});

it.each([false, true])('aborts on Escape, restores focus and reopens with fresh data (mobile: %s)', async mobile => {
  const old = pending();
  const send = post().mockReturnValueOnce(old.promise).mockResolvedValueOnce(page([]));
  const { open, selected, closed, afterClose } = setup(mobile);
  open();
  const dialog = await screen.findByRole('dialog');
  fireEvent.keyDown(dialog, { key: 'Escape', keyCode: 27, which: 27 });
  await waitFor(() => expect(afterClose).toHaveBeenCalledOnce());
  expect(send.mock.calls[0][2]?.signal?.aborted).toBe(true);
  expect(closed).toHaveBeenCalledOnce();
  expect(document.activeElement).toBe(button('Open'));
  open();
  await screen.findByText('No matching records.');
  await old.finish(page([incident]));
  expect(screen.queryByRole('radio')).toBeNull();
  expect(button('Confirm').disabled).toBe(true);
  expect(selected).not.toHaveBeenCalled();
});

it('discards accumulated pages and the current choice on an account change', async () => {
  post().mockResolvedValueOnce(page([incident], 'next')).mockResolvedValueOnce(page([{ ref: 'ops:17', title: 'Network' }]))
    .mockResolvedValueOnce(page([]));
  setup().open();
  fireEvent.click(await screen.findByRole('button', { name: 'Load more' }));
  await screen.findByText('Network');
  fireEvent.click(screen.getByRole('radio', { name: /Billing/ }));
  act(() => clearSession());
  expect(button('Confirm').disabled).toBe(true);
  expect(screen.queryByRole('radio')).toBeNull();
  await screen.findByText('No matching records.');
});

it('provides the composer labels and picker controls in all supported languages', () => {
  const messages = SUPPORTED_LANGUAGES.map(({ code }) => {
    const localized = translations[code];
    expect(Object.keys(localized).sort()).toEqual(Object.keys(labels).sort());
    expect(Object.values(localized).every(text => text.trim())).toBe(true);
    const { add, record, block, readOnly } = localized;
    expect(referencePickerLabels(code)).toEqual({ add, record, block, readOnly });
    return localized;
  });
  expect(new Set(messages.map(message => message.add)).size).toBe(10);
  expect(new Set(messages.map(message => message.readOnly)).size).toBe(10);
  expect(referencePickerLabels('zh-Hant')).toEqual(referencePickerLabels('zh-TW'));
  expect(referencePickerLabels('en').add).toBe('Reference a record or section');
});
