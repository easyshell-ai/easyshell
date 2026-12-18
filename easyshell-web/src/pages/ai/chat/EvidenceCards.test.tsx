import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { getEvidenceBlock, scanEvidencePath, type ActionEvidence, type OperationBinding } from '../../../api/chatEvidence';
import request, { clearSession, getSessionEpoch } from '../../../api/request';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import cardReads from '../../../i18n/chatCardReads.json';
import draftCopy from '../../../i18n/businessDrafts.json';
import { evidenceLabels } from '../../../i18n/chatEvidence';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import { siteDomainLabel } from '../../../locales/siteDomains';
import { viewerZone } from '../../../utils/timeZone';
import EvidenceCards from './EvidenceCards';
import EvidenceLayer, { ReviewButton } from './EvidenceLayer';
import IncidentReview from './IncidentReview';

vi.mock('../../../i18n', () => ({ default: { language: 'en-US', t: (key: string) => key } }));
const locale = vi.hoisted(() => ({ language: 'en-US' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({
  i18n: locale, t: (key: string) => key === 'common.unknown' ? 'Unknown' : key,
}) }));
vi.mock('./InvestigationReceipt', () => ({
  default: ({ value }: { value: ActionEvidence }) => <section data-testid="receipt">{JSON.stringify(value)}</section>,
}));
vi.mock('../OpsPlanEditor', () => ({ OpsPlanCardForm: () => <input aria-label="Verified plan" /> }));

const ok = <T,>(data: T) => ({ code: 200, data });
const get = () => vi.spyOn(request, 'get');
const post = () => vi.spyOn(request, 'post');
const record = { ref: 'ops:15', title: 'Database', startedAt: '2026-12-14T00:20:00Z', status: 'RECOVERED' };
const action: ActionEvidence = {
  domain: 'SECURITY_SCAN', status: 'RUNNING', ref: 'security_scan:83', coverage: 'COMPLETE', canStop: true,
};
const binding: OperationBinding = {
  operationTargets: [{ hostId: 'web-A', generation: 3 }], operationTargetCount: 1,
};
const external = {
  blockRef: `external:${'a'.repeat(32)}.2`, title: 'Gateway note', revision: 'b'.repeat(64),
  source: 'external', connectorId: 'kb_ops-v2:17', complete: false,
};
const site = {
  zone: 'Asia/Shanghai', from: '2026-12-13T16:00:00Z', toExclusive: '2026-12-14T16:00:00Z',
  asOf: '2026-12-15T01:00:00Z', domain: 'OPS_INCIDENT', basis: 'STARTED_IN_PERIOD', scope: 'SITE',
  counts: { started: 7, recoveredInPeriodAmongStarted: 7, linkedRepairAttemptsAsOf: 0,
    initialInvestigationFailedAsOf: 5, initialInvestigationInterruptedAsOf: 2 },
  items: [record, { ...record, title: 'API gateway', ref: 'ops:11' }], coverage: 'COMPLETE', hasMore: true,
};
const receipt = (sessionId = 'review/1', runId = 'actual-run') => ok({
  status: 'ASSOCIATED', sessionId, runId, run: { sessionId, runId, status: 'COMPLETED', content: 'Recorded recovery.' },
});

beforeEach(() => {
  locale.language = 'en-US';
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('matchMedia', () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }));
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('shows actual query totals and ordinals in server order and opens only a revalidated record', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'SITE', value: site },
    { kind: 'TRACE', value: { iteration: 2, provided: ['findCapabilities', 'searchKnowledge'], called: ['searchKnowledge'], args: 'private' } },
  ] })).mockResolvedValueOnce(ok({
    ...record, ref: 'ops:11', title: 'API gateway', investigationStatus: 'FAILED', recoveredAt: '2026-12-14T04:00:00Z',
    repairAttempts: [{ id: 12, status: 'NOT_VERIFIED', operatedBy: 'Pat' }],
  }));
  const send = post();
  render(<EvidenceLayer review={{}}>
    <EvidenceCards sessionId="chat/A" messageId={29} latest />
  </EvidenceLayer>);
  fireEvent.click(await screen.findByRole('button', { name: /New incidents: 7/ }));
  expect(read).toHaveBeenCalledWith('/v1/ai/chat/sessions/chat%2FA/evidence', expect.objectContaining({ params: { messageId: 29 } }));
  expect(screen.getByText(/Asia\/Shanghai/)).toBeTruthy();
  expect(screen.getByText(/2026-12-14 00:00:00/)).toBeTruthy();
  expect(screen.getByText(/2026-12-15 00:00:00/)).toBeTruthy();
  expect(screen.getByText('Linked repair attempts').nextElementSibling?.textContent).toBe('0');
  expect(screen.getByText('Initial investigations failed').nextElementSibling?.textContent).toBe('5');
  expect(screen.getByText('Initial investigations interrupted').nextElementSibling?.textContent).toBe('2');
  expect(screen.getByText('Only part of the list is shown.')).toBeTruthy();
  const rows = screen.getAllByRole('listitem');
  expect(rows.map(row => row.querySelector('bdi')?.textContent)).toEqual(['Database', 'API gateway']);
  fireEvent.click(screen.getByText(/Step 2/));
  expect((await screen.findByText('Available to the model')).nextElementSibling?.textContent).toBe('findCapabilities · searchKnowledge');
  expect(screen.getByText('Requested calls').nextElementSibling?.textContent).toContain('searchKnowledge');
  expect(screen.queryByText('Provider inference (ms)')).toBeNull();
  expect(screen.queryByText('Tool schemas (bytes)')).toBeNull();
  expect(screen.queryByText(/private|opaque/)).toBeNull();
  const opener = within(rows[1]).getByRole('button');
  opener.focus();
  fireEvent.click(opener);
  expect(await screen.findByText('aiOps.status.FAILED')).toBeTruthy();
  expect(screen.getByText('aiOps.status.NOT_VERIFIED')).toBeTruthy();
  expect(read).toHaveBeenLastCalledWith('/v1/ai/activity/records/ops%3A11', { signal: expect.any(AbortSignal) });
  expect(send).not.toHaveBeenCalled();
  const drawer = screen.getByRole('dialog');
  expect(within(drawer).getByText(evidenceLabels['en-US'].separateHint)).toBeTruthy();
  expect(within(drawer).queryByRole('checkbox')).toBeNull();
  fireEvent.keyDown(drawer, { key: 'Escape', keyCode: 27, which: 27 });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(document.activeElement).toBe(opener);
});

it('restores the actual incident trigger when Escape interrupts loading before the drawer remembers it', async () => {
  get().mockImplementation(() => new Promise(() => {}));
  render(<EvidenceLayer><ReviewButton source={{ incidentRef: 'ops:15' }} /></EvidenceLayer>);
  const trigger = screen.getByRole('button');
  fireEvent.click(trigger);
  fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(document.activeElement).toBe(trigger);
});

it('keeps provider metrics and localized inclusion reasons inside the expanded step, in provided order', async () => {
  get().mockResolvedValueOnce(ok({ items: [{ kind: 'TRACE', value: {
    iteration: 3, elapsedMs: 0, schemaBytes: 10240, provided: ['searchKnowledge', 'findCapabilities', 'lookup'],
    called: ['lookup', 'lookup'], reasons: {
      findCapabilities: 'core', searchKnowledge: 'question', lookup: 'unrecognized-value', unlisted: 'related',
    },
  } }] }));
  render(<EvidenceCards sessionId="session" messageId={45} />);
  fireEvent.click(screen.getByRole('button', { name: 'Sources and tools' }));
  const summary = await screen.findByText('Step 3 · Requested calls: 2');
  const details = summary.closest('details')!;
  expect(details.open).toBe(false);
  expect(screen.queryByRole('list')).toBeNull();
  fireEvent.click(summary);
  expect(details.open).toBe(true);
  expect((await screen.findByText('Provider inference (ms)')).nextElementSibling?.textContent).toBe('0');
  expect(screen.getByText('Tool schemas (bytes)').nextElementSibling?.textContent).toBe('10,240');
  const tools = within(details).getAllByRole('listitem');
  expect(tools.map(item => item.querySelector('bdi')?.textContent)).toEqual(['searchKnowledge', 'findCapabilities', 'lookup']);
  expect(within(tools[0]).getByText('Matched the question')).toBeTruthy();
  expect(within(tools[1]).getByText('Core tool')).toBeTruthy();
  expect(details.textContent).not.toMatch(/unlisted|unrecognized-value|Related tool/);
  expect(screen.getByText('lookup · lookup')).toBeTruthy();
  expect(screen.getByText('A request does not confirm that the tool ran or finished.')).toBeTruthy();
});

it('keeps unavailable ordinals and partial counts distinct from complete empty results', async () => {
  get().mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    ...site, items: [{}, record], coverage: 'PARTIAL', counts: { started: null, affectedInPeriod: null, affectedInPeriodAtLeast: 2 },
  } }] })).mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    ...site, items: [], counts: { started: 0 }, hasMore: false,
  } }] }));
  const { rerender } = render(<EvidenceCards sessionId="s" messageId={5} />);
  fireEvent.click(screen.getByRole('button', { name: 'Sources and tools' }));
  expect(await screen.findByText('Partial coverage')).toBeTruthy();
  expect(screen.getByText('Not recorded')).toBeTruthy();
  expect(screen.getByText('Affected in this period').nextElementSibling?.textContent).toBe('≥ 2');
  expect(screen.getAllByRole('listitem')[0].textContent).toBe('Source unavailable');
  expect(screen.getAllByRole('listitem')[1].textContent).toContain('Database');
  expect(screen.queryByText('aiOps.noIncidents')).toBeNull();
  rerender(<EvidenceCards sessionId="s" messageId={6} />);
  expect(await screen.findByText('aiOps.noIncidents')).toBeTruthy();
  expect(screen.queryByText('Partial coverage')).toBeNull();
});

it('shows a current snapshot with host generation and no implied period or incident fields', async () => {
  const host = { ref: 'host:a_b.77', title: 'api-01', status: 'ONLINE', generation: 12 };
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    scope: 'SITE', domain: 'HOST', basis: 'CURRENT', asOf: site.asOf, zone: site.zone, coverage: 'COMPLETE',
    host: 'api-01', generation: 12, statusFilter: 'ONLINE', counts: { total: 1, started: 78 }, items: [host],
  } }] })).mockResolvedValueOnce(ok({
    ...host, domain: 'HOST', asOf: site.asOf, hostId: 'api-01', status: 'OFFLINE', coverage: 'COMPLETE',
    details: 'hidden output', repairAttempts: [{ id: 99 }], command: 'hidden command', url: 'https://invalid.test',
  }));
  const send = post();
  render(<EvidenceLayer review={{}}><EvidenceCards sessionId="s" messageId={21} latest /></EvidenceLayer>);
  fireEvent.click(await screen.findByRole('button', { name: /Hosts: 1/ }));
  expect(screen.getByText('Hosts · Current snapshot')).toBeTruthy();
  expect(screen.getByText('Host').nextElementSibling?.textContent).toBe('api-01');
  expect(screen.queryByText('Operation targets')).toBeNull();
  expect(screen.getByText('Generation').nextElementSibling?.textContent).toBe('12');
  expect(screen.getByText('Matching records').nextElementSibling?.textContent).toBe('1');
  expect(screen.getByText(/As of/).textContent).toContain('2026-12-15 09:00:00 UTC+08:00 Asia/Shanghai');
  expect(document.querySelectorAll('time')).toHaveLength(1);
  expect(document.body.textContent).not.toMatch(/\[|Not recorded|aiOps|incidents|78/);
  const trigger = screen.getByRole('button', { name: /api-01.*ONLINE.*Generation: 12/ });
  expect(read).toHaveBeenCalledOnce();
  trigger.focus();
  fireEvent.click(trigger);
  const drawer = within(screen.getByRole('dialog'));
  expect(await drawer.findByText('OFFLINE')).toBeTruthy();
  expect(drawer.getByText('Generation').nextElementSibling?.textContent).toBe('12');
  expect(read).toHaveBeenLastCalledWith('/v1/ai/activity/records/host%3Aa_b.77', { signal: expect.any(AbortSignal) });
  expect(drawer.queryByRole('textbox')).toBeNull();
  expect(drawer.queryByRole('link')).toBeNull();
  expect(document.body.textContent).not.toMatch(/hidden|invalid.test|repair|aiOps|incident/i);
  expect(send).not.toHaveBeenCalled();
  fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(document.activeElement).toBe(trigger);
});

it('contrasts the queried host with the original target preview without adding actions or reads', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    ...site, domain: 'HOST', basis: 'CURRENT', host: 'web-B', generation: 11, statusFilter: 'ONLINE',
    operationTargets: [...binding.operationTargets, { hostId: 'web-C', generation: 5 }, { hostId: 'web-D', generation: 7 }],
    operationTargetCount: 8, items: [{ ref: 'host:2', title: 'Result', ...binding }], counts: { total: 1 }, hasMore: false,
  } }] }));
  const send = post();
  render(<EvidenceCards sessionId="s" messageId={151} latest />);
  const toggle = await screen.findByRole('button', { name: /Hosts: 1/ });
  fireEvent.click(toggle);
  expect(screen.getByText('Query scope').nextElementSibling?.textContent).toBe('web-B (Generation 11)');
  expect(screen.getByText('Operation targets').nextElementSibling?.textContent)
    .toBe('web-A (Generation 3), web-C (Generation 5), web-D (Generation 7) +5');
  expect(screen.getByText(evidenceLabels['en-US'].bindingNote)).toBeTruthy();
  expect(screen.getByText('Status').nextElementSibling?.textContent).toBe('ONLINE');
  expect(document.body.textContent).not.toContain('Site');
  expect(screen.getAllByRole('button')).toEqual([toggle, screen.getByRole('button', { name: /Result/ })]);
  expect(screen.queryByRole('link')).toBeNull();
  expect(read).toHaveBeenCalledOnce();
  expect(send).not.toHaveBeenCalled();
});

it('keeps a DETAIL host generation distinct from a historical binding on the same host', async () => {
  locale.language = 'zh-CN';
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'DETAIL', value: {
    ...record, ...binding, hostId: 'web-A', generation: 9, host: 'not-the-detail-host', targetCount: 777,
  } }] }));
  render(<EvidenceCards sessionId="s" messageId={152} />);
  fireEvent.click(screen.getByRole('button'));
  expect((await screen.findByText('查询范围')).nextElementSibling?.textContent).toBe('web-A (代次 9)');
  expect(screen.getByText('操作目标').nextElementSibling?.textContent).toBe('web-A (代次 3)');
  expect(screen.getByText(evidenceLabels['zh-CN'].bindingNote)).toBeTruthy();
  expect(screen.getByRole('button', { name: /Database/ }).getAttribute('aria-haspopup')).toBe('dialog');
  expect(document.body.textContent).not.toMatch(/全站|not-the-detail-host|777/);
  expect(read).toHaveBeenCalledOnce();
});

it('only describes a site-wide query for explicit site scope with known coverage and no host filter', async () => {
  const query = { ...site, ...binding };
  get().mockResolvedValueOnce(ok({ items: [
    ...[{}, { coverage: 'PARTIAL' }, { scope: undefined }, { coverage: undefined }, { coverage: 'OTHER' },
      { missing: { scope: 'UNAVAILABLE' } }, { missing: { host: 'REDACTED' } }, { host: 'bad/host' },
      { generation: 5 }, { host: 'db-1' }].map(fields => ({ kind: 'SITE', value: { ...query, ...fields } })),
    { kind: 'DETAIL', value: { ...record, ...binding, scope: 'SITE', coverage: 'COMPLETE' } },
    { kind: 'SITE', value: { ...query, coverage: 'UNAVAILABLE' } },
    { kind: 'SITE', value: { ...query, coverage: 'PARTIAL', missing: { total: 'HOST_NOT_RESOLVED' } } },
  ] }));
  render(<EvidenceCards sessionId="s" messageId={153} />);
  fireEvent.click(screen.getByRole('button'));
  const scopes = (await screen.findAllByText('Operation targets')).map(label =>
    within(label.closest('dl')!).getByText('Query scope').nextElementSibling?.textContent);
  expect(scopes).toEqual(['Site', 'Site', ...Array(7).fill('Not recorded'), 'db-1', 'Not recorded']);
  expect(document.body.textContent).not.toMatch(/bad\/host|Site ·/);
});

it('rejects inconsistent, unsafe or incomplete historical target previews as a whole', async () => {
  const target = binding.operationTargets[0];
  const invalid = [
    ...[0, -1, 1.5, '1', 2, 4, Number.MAX_SAFE_INTEGER + 1, undefined].map(operationTargetCount => ({ operationTargetCount })),
    { operationTargets: [target, target], operationTargetCount: 2 },
    { operationTargets: [target, { ...target, hostId: 'second', generation: 0 }], operationTargetCount: 2 },
    { operationTargets: [{ ...target, generation: Number.MAX_SAFE_INTEGER + 1 }] },
    { operationTargets: [{ ...target, hostId: 'https://invalid.test' }] },
    { operationTargets: [{ ...target, href: '/admin' }] },
    { operationTargets: [null] }, { operationTargets: 'web-A' },
  ];
  get().mockResolvedValueOnce(ok({ items: invalid.map(fields => ({
    kind: 'DETAIL', value: { ...record, ...binding, hostId: 'web-B', ...fields },
  })) }));
  render(<EvidenceCards sessionId="s" messageId={154} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findAllByRole('button', { name: /Database/ })).toHaveLength(invalid.length);
  expect(document.body.textContent).not.toMatch(/Operation targets|web-A|invalid.test|\/admin|NaN/);
});

it('lists ambiguous incident hosts in server order for clarification without selecting a target or offering results', async () => {
  locale.language = 'zh-CN';
  const labels = evidenceLabels['zh-CN'];
  const hosts = Array.from({ length: 10 }, (_, i) => ({ id: `主机-${10 - i}`, generation: i + 1 }));
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    ...site, ...binding, host: 'unresolved', generation: 32, coverage: 'PARTIAL',
    missing: { total: 'AMBIGUOUS_HOST' }, hostCandidates: hosts,
  } }] }));
  const send = post();
  render(<EvidenceCards sessionId="s" messageId={158} latest />);
  const toggle = await screen.findByRole('button', { name: new RegExp(labels.partial) });
  expect(toggle.textContent).not.toMatch(/: 7|主机-/);
  fireEvent.click(toggle);
  const list = screen.getByRole('list', { name: labels.hostCandidates });
  const rows = within(list).getAllByRole('listitem');
  expect(rows.map(row => row.querySelector('bdi')?.textContent)).toEqual(hosts.map(host => host.id));
  rows.forEach((row, i) => expect(within(row).getByText(`代次: ${i + 1}`)).toBeTruthy());
  expect(screen.getByText(labels.partial)).toBeTruthy();
  expect(document.body.textContent).not.toMatch(/AMBIGUOUS_HOST|unresolved|web-A|操作目标|全站|Database|API gateway|仅展示部分记录/);
  expect(screen.getAllByRole('button')).toEqual([toggle]);
  expect(screen.queryByRole('link')).toBeNull();
  fireEvent.click(rows[0]);
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(read).toHaveBeenCalledOnce();
  expect(send).not.toHaveBeenCalled();
});

it('rejects malformed or out-of-context host choices as a whole, including incomplete and oversized lists', async () => {
  const first = { id: 'candidate-a', generation: 1 };
  const second = { id: 'candidate-b', generation: 2 };
  const query = { domain: 'OPS_INCIDENT', coverage: 'PARTIAL', missing: { total: 'AMBIGUOUS_HOST' },
    hostCandidates: [first, second], items: [] };
  const invalid = [
    { domain: 'SECURITY_SCAN' }, { coverage: 'COMPLETE' }, { coverage: 'UNAVAILABLE' }, { scope: 'RESOURCE' },
    { status: 'RESTRICTED' }, { missing: { host: 'AMBIGUOUS_HOST' } }, { missing: { total: 'QUERY_TIMEOUT' } },
    { hostCandidates: first }, { hostCandidates: [first] },
    { hostCandidates: Array.from({ length: 11 }, (_, i) => ({ id: `candidate-${i}`, generation: 1 })) },
    ...[null, { ...first, generation: 2 }, { ...second, href: '/admin' }, { hostId: 'candidate-c', generation: 1 },
      ...['', 'bad/host', 'token-host', 'x'.repeat(65), 'fake\u202ehost'].map(id => ({ ...second, id })),
      ...[0, -1, 1.5, '2', Number.MAX_SAFE_INTEGER + 1, null].map(generation => ({ ...second, generation })),
    ].map(host => ({ hostCandidates: [first, host] })),
  ];
  const read = get().mockResolvedValueOnce(ok({ items: invalid.map(fields => ({ kind: 'SITE', value: { ...query, ...fields } })) }));
  render(<EvidenceCards sessionId="s" messageId={159} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findAllByText('Query scope')).toHaveLength(invalid.length);
  expect(screen.queryByRole('list')).toBeNull();
  expect(document.body.textContent).not.toMatch(/candidate-|Multiple hosts|bad\/host|token-host|fake|\/admin/);
  expect(read).toHaveBeenCalledOnce();
});

it('uses dated domain totals, preserves unavailable slots, and distinguishes admission from execution and receipts', async () => {
  const scan = { ref: 'security_scan:83', title: 'Scan #19', domain: 'SECURITY_SCAN', status: 'PENDING', startedAt: record.startedAt };
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'SITE', value: {
    ...site, domain: 'SECURITY_SCAN', coverage: 'PARTIAL', items: [{}, scan], operatorFilter: 'ME',
    counts: { started: 100, total: 8, linkedTasksAsOf: 4 },
  } }] })).mockResolvedValueOnce(ok({
    ...scan, admittedAt: record.startedAt, executionStartedAt: null, coverage: 'PARTIAL', operatedBy: 'Pat',
    targetCount: 3, targets: [{ hostId: 'web-2', generation: 11, state: 'WAITING' }, { hostId: 'web-2', generation: 12 }],
    targetsWithSuccessfulReceipt: null, minimumTargetsWithSuccessfulReceipt: 1, scanId: 29, url: 'https://invalid.test',
    logs: 'hidden logs', performed: true, dispatches: [{ args: 'hidden input' }],
  }));
  render(<EvidenceCards sessionId="s" messageId={22} latest />);
  fireEvent.click(await screen.findByRole('button', { name: /Security scans: 8 · Partial coverage/ }));
  expect(screen.getByText('Site · Security scans · Recorded in this period')).toBeTruthy();
  expect(screen.getByText('Query author')).toBeTruthy();
  expect(screen.getByText(/2026-12-14 00:00:00/)).toBeTruthy();
  expect(screen.getByText(/2026-12-15 00:00:00/)).toBeTruthy();
  expect(screen.getByText('Matching records').nextElementSibling?.textContent).toBe('8');
  expect(screen.getAllByRole('listitem')[0].textContent).toBe('Source unavailable');
  expect(screen.queryByRole('link')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: /Scan #19/ }));
  const drawer = within(screen.getByRole('dialog'));
  const link = await drawer.findByRole('link', { name: 'View record' });
  expect(link.getAttribute('href')).toBe('/security/scans/83?view=evidence');
  expect(read).toHaveBeenLastCalledWith('/v1/ai/activity/records/security_scan%3A83', { signal: expect.any(AbortSignal) });
  expect(drawer.getByText('Admitted').nextElementSibling?.textContent).toContain('08:20:00');
  expect(drawer.getByText('Pat')).toBeTruthy();
  expect(drawer.getByText('Targets').nextElementSibling?.textContent).toBe('3');
  expect(drawer.getByText('Targets with a successful receipt').nextElementSibling?.textContent).toBe('≥ 1');
  expect(drawer.getByText('Partial coverage')).toBeTruthy();
  expect(drawer.getAllByRole('listitem').map(row => row.textContent)).toEqual(['web-2Generation: 11WAITING', 'web-2Generation: 12']);
  expect(document.body.textContent).not.toMatch(/Execution started|Finished|hidden|invalid.test|aiOps|Linked tasks|incidents/);
});

it('allows only canonical scan IDs in the passive evidence destination', () => {
  expect(scanEvidencePath(83)).toBe('/security/scans/83?view=evidence');
  for (const id of [0, -1, null, 1.2, '001', '1e3', 'security_scan:83', '83?view=operate', '9007199254740993', '../1']) {
    expect(scanEvidencePath(id)).toBeUndefined();
  }
});

it('summarizes a server ACTION by admitted identity and passes only receipt fields in evidence order', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'TRACE', value: { iteration: 1, provided: ['scan'], called: ['scan'] } },
    { kind: 'ACTION', value: { ...action, scanId: 999, href: 'https://invalid.test', args: 'private' } },
    { kind: 'SITE', value: site },
  ] }));
  const send = post();
  render(<EvidenceCards sessionId="s" runId="admitted-run" latest />);
  const summary = await screen.findByRole('button', { name: /Security scans #83: RUNNING · New incidents: 7/ });
  expect(screen.queryByTestId('receipt')).toBeNull();
  fireEvent.click(summary);
  const receipt = screen.getByTestId('receipt');
  expect(JSON.parse(receipt.textContent!)).toEqual(action);
  expect(receipt.previousElementSibling?.textContent).toContain('Step 1');
  expect(receipt.nextElementSibling?.textContent).toContain('Query scope');
  expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/s/evidence',
    expect.objectContaining({ params: { runId: 'admitted-run' } }));
  expect(send).not.toHaveBeenCalled();
});

it('surfaces an unknown admission without a scan reference on a persisted question with no answer', async () => {
  const unknown: ActionEvidence = { domain: 'SECURITY_SCAN', status: 'UNKNOWN', canStop: false, coverage: 'PARTIAL' };
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'DETAIL', value: { ...action, title: 'Unrelated scan' } },
    { kind: 'ACTION', value: { ...unknown, scanId: 83 } },
  ] }));
  render(<EvidenceCards sessionId="s" messageId={312} actionsOnly />);
  const toggle = await screen.findByRole('button', { name: 'Sources and tools · Security scans: Unknown · Partial coverage' });
  fireEvent.click(toggle);
  expect(JSON.parse(screen.getByTestId('receipt').textContent!)).toEqual(unknown);
  expect(document.body.textContent).not.toMatch(/Unrelated|83/);
  expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/sessions/s/evidence',
    expect.objectContaining({ params: { messageId: 312 } }));
});

it('keeps a missing admission silent only for the user-message fallback', async () => {
  const read = get().mockResolvedValue({ code: 404 });
  const view = render(<EvidenceCards sessionId="s" messageId={51} actionsOnly />);
  await act(async () => { await read.mock.results[0].value; });
  expect(view.container.childElementCount).toBe(0);
  view.rerender(<EvidenceCards sessionId="s" messageId={52} />);
  fireEvent.click(screen.getByRole('button'));
  expect((await screen.findByRole('alert')).textContent).toContain('Source unavailable');
});

it('does not turn malformed identities, other record kinds or requested tools into receipts', async () => {
  const malformed = [
    { domain: 'SECURITY_REPORT' }, { ref: 'security_report:83' }, { ref: 'security_scan:083' },
    { ref: 'security_scan:9007199254740993' }, { ref: 'security_scan:83?view=operate' },
    { ref: undefined }, { status: 'UNKNOWN', ref: undefined, canStop: true },
    { status: 'NOT_ADMITTED' }, { canStop: 'true' }, { coverage: 'INVALID' },
  ];
  const items = [
    ...malformed.map(fields => ({ kind: 'ACTION', value: { ...action, ...fields } })),
    { kind: 'DETAIL', value: { ...action, title: 'Ordinary scan detail' } },
    { kind: 'TRACE', value: { ...action, iteration: 2, called: ['launchSecurityScan'] } },
  ];
  const read = get().mockResolvedValue(ok({ items }));
  const view = render(<EvidenceCards sessionId="s" messageId={39} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByRole('button', { name: /Ordinary scan detail/ })).toBeTruthy();
  expect(screen.getAllByText('Source unavailable')).toHaveLength(malformed.length);
  expect(screen.queryByTestId('receipt')).toBeNull();
  expect(screen.queryByText(/Security scans #/)).toBeNull();
  await act(async () => view.rerender(<EvidenceCards sessionId="s" messageId={40} actionsOnly />));
  expect(read).toHaveBeenCalledTimes(2);
  expect(view.container.childElementCount).toBe(0);
});

it('localizes new reader domains through the shared catalog in summaries and detail cards', async () => {
  locale.language = 'zh-Hant';
  const domains = ['OPS_RULE', 'OPS_NOTICE', 'CLUSTER_CHANGE', 'SOFTWARE_CHANGE', 'MONITOR_METRIC', 'MONITOR_TRIGGER'];
  const read = get().mockResolvedValueOnce(ok({ items: domains.flatMap((domain, index) => {
    const row = { ref: `${domain.toLowerCase()}:abc-${index}`, title: `Record #${index}` };
    return [
      { kind: 'SITE', value: { ...site, domain, items: [row], counts: { total: 1 } } },
      { kind: 'DETAIL', value: row },
    ];
  }) }));
  render(<EvidenceCards sessionId="s" messageId={48} latest />);
  const names = domains.map(domain => siteDomainLabel(domain, 'zh-TW'));
  expect(new Set(names).size).toBe(domains.length);
  const toggle = await screen.findByRole('button', { name: new RegExp(`${names[0]}: 1`) });
  fireEvent.click(toggle);
  for (const name of names) {
    expect(toggle.textContent).toContain(`${name}: 1`);
    expect(screen.getByText(`${evidenceLabels['zh-TW'].read} · ${name}`)).toBeTruthy();
  }
  expect(screen.getAllByRole('listitem')).toHaveLength(domains.length);
  expect(read).toHaveBeenCalledOnce();
});

it('keeps an unknown total separate from a complete zero and a server lower bound', async () => {
  const query = { ...site, domain: 'TASK', items: [], hasMore: false };
  get().mockResolvedValueOnce(ok({ items: [
    { kind: 'SITE', value: { ...query, counts: undefined, coverage: 'PARTIAL' } },
    { kind: 'SITE', value: { ...query, counts: { total: null, totalAtLeast: 4 }, coverage: 'PARTIAL' } },
    { kind: 'SITE', value: { ...query, counts: { total: 0 } } },
  ] }));
  render(<EvidenceCards sessionId="s" messageId={23} latest />);
  fireEvent.click(await screen.findByRole('button', { name: /Tasks · Partial coverage · Tasks: ≥ 4 · Partial coverage · Tasks: 0/ }));
  expect(screen.getAllByText('Partial coverage')).toHaveLength(2);
  expect(screen.getByText('≥ 4')).toBeTruthy();
  expect(screen.getByText('No matching records.')).toBeTruthy();
  expect(screen.queryByText(/incidents/i)).toBeNull();
});

it('rejects mixed references and retries only the verified DETAIL identity without inventing a scan link', async () => {
  const report = { ref: 'security_report:41', title: 'Monthly report', domain: 'SECURITY_REPORT' };
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'DETAIL', value: { ref: 'security_scan:12/../../1', title: 'unsafe' } },
    { kind: 'DETAIL', value: { ...report, ref: 'ops:9', title: 'wrong type' } },
    { kind: 'DETAIL', value: report },
  ] })).mockResolvedValueOnce(ok({ ...report, domain: 'SECURITY_SCAN', title: 'replaced' }))
    .mockResolvedValueOnce(ok({ ...report, operatedBy: 6, status: 'READY', scanId: 41, url: '/security/scans/41' }));
  render(<EvidenceCards sessionId="s" messageId={24} />);
  fireEvent.click(screen.getByRole('button'));
  fireEvent.click(await screen.findByRole('button', { name: /Monthly report/ }));
  expect(screen.getByText('Read this turn · Security reports')).toBeTruthy();
  expect(await screen.findByRole('alert')).toBeTruthy();
  expect(document.body.textContent).not.toMatch(/unsafe|wrong type|replaced/);
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  expect(await screen.findByText('#6')).toBeTruthy();
  expect(screen.queryByRole('link')).toBeNull();
  expect(read.mock.calls.slice(1).map(([path]) => path)).toEqual(Array(2).fill('/v1/ai/activity/records/security_report%3A41'));
});

it('distinguishes a missing metric value from a denied or invalid record, including on revalidation', async () => {
  const metric = { ref: 'monitor_metric:121', domain: 'MONITOR_METRIC', title: 'CPU sample', status: 'UNAVAILABLE', coverage: 'PARTIAL' };
  const rejected = [
    { coverage: 'UNAVAILABLE' }, { coverage: 'COMPLETE' }, { status: 'RESTRICTED' }, { domain: 'MONITOR_RUN' },
    { ref: undefined }, { ref: 'monitor_metric:0' }, { ref: 'monitor_metric:broken' }, { ref: 'task:7', domain: 'TASK' },
  ];
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'DETAIL', value: metric },
    ...rejected.map(fields => ({ kind: 'DETAIL', value: { ...metric, title: 'Hidden sample', ...fields } })),
  ] })).mockResolvedValueOnce(ok({ ...metric, coverage: 'UNAVAILABLE', title: 'Hidden sample' }))
    .mockResolvedValueOnce(ok({ ...metric, probeId: 11 }));
  render(<EvidenceCards sessionId="s" messageId={160} />);
  fireEvent.click(screen.getByRole('button'));
  const link = await screen.findByRole('button', { name: /CPU sample.*Metric value unavailable · Partial coverage/ });
  expect(screen.getAllByText('Source unavailable')).toHaveLength(rejected.length);
  fireEvent.click(link);
  const drawer = within(screen.getByRole('dialog'));
  expect((await drawer.findByRole('alert')).textContent).toContain('Source unavailable');
  expect(document.body.textContent).not.toMatch(/Hidden sample|UNAVAILABLE/);
  fireEvent.click(drawer.getByRole('button', { name: 'common.retry' }));
  expect(await drawer.findByText('Metric value unavailable')).toBeTruthy();
  expect(drawer.getByText('Partial coverage')).toBeTruthy();
  expect(drawer.getByText('Probe').nextElementSibling?.textContent).toBe('#11');
  expect(drawer.queryByRole('alert')).toBeNull();
  expect(read.mock.calls.slice(1).map(([path]) => path)).toEqual(Array(2).fill('/v1/ai/activity/records/monitor_metric%3A121'));
});

it.each([
  ['software:abc', '1.2.3', '1.2.3'], ['software:abc', 'v2.10', 'v2.10'], ['task:52', 5, '5'],
  ['software:abc', '1.2.3\nprivate', undefined], ['software:abc', '1234567.89', undefined],
  ['software:abc', { value: 'private' }, undefined], ['task:52', '1.2.3', undefined],
] as const)('shows only valid domain-specific versions for %s (%j)', async (ref, version, expected) => {
  get().mockResolvedValueOnce(ok({ items: [{ kind: 'DETAIL', value: { ref, title: 'Record' } }] }))
    .mockResolvedValueOnce(ok({ ref, version, title: 'Verified record' }));
  render(<EvidenceCards sessionId="s" messageId={161} />);
  fireEvent.click(screen.getByRole('button'));
  fireEvent.click(await screen.findByRole('button', { name: /Record/ }));
  const drawer = within(screen.getByRole('dialog'));
  expect(await drawer.findByText('Verified record')).toBeTruthy();
  expect(drawer.queryByText('Version')?.nextElementSibling?.textContent).toBe(expected);
  expect(screen.queryByText(/private/)).toBeNull();
});

const copy = cardReads['en-US'];
const plan = { id: 'draft-1', type: 'OPS_PLAN', fields: { objective: 'private suggestion' }, version: 1 };
const withForm = ok({ items: [{ kind: 'FORM', value: plan }] });
const asOwner = (readOnly = false) => <VerifiedSessionContext.Provider value={{ userId: 7, epoch: getSessionEpoch() }}>
  <EvidenceCards sessionId="s" messageId={91} latest readOnly={readOnly} />
</VerifiedSessionContext.Provider>;

it('distinguishes card loading, errors, loss of access and empty evidence in every locale', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    const values = cardReads[code];
    expect(Object.keys(values).sort()).toEqual(Object.keys(copy).sort());
    expect(Object.values(values).every(value => value.trim())).toBe(true);
    expect(new Set(Object.values(values)).size).toBe(Object.keys(copy).length);
  }
});

it('recovers the latest form without opening sources, retrying only the failed layer by GET', async () => {
  let release!: (response: unknown) => void;
  const read = get().mockRejectedValueOnce({ code: 'ERR_NETWORK' })
    .mockImplementationOnce(() => new Promise(resolve => { release = resolve; }))
    .mockResolvedValueOnce({ code: 503, data: plan }).mockResolvedValueOnce(ok(plan));
  const write = vi.spyOn(request, 'put');
  const send = post();
  render(asOwner());
  const toggle = screen.getByRole('button', { name: 'Sources and tools', expanded: false });
  expect((await screen.findByRole('alert')).textContent).toContain(copy.evidenceFailed);
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  expect(screen.getByRole('status').textContent).toBe(copy.evidenceLoading);
  expect(screen.queryByText('common.retry')).toBeNull();
  await act(async () => release(withForm));
  expect(toggle.isConnected).toBe(false);
  expect(screen.getByText(draftCopy['en-US'].unavailable)).toBeTruthy();
  expect(screen.queryByRole('textbox')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  await screen.findByRole('textbox', { name: 'Verified plan' });
  expect(read.mock.calls.map(([url, config]) => [url, config?.params])).toEqual([
    ['/v1/ai/chat/sessions/s/evidence', { messageId: 91 }], ['/v1/ai/chat/sessions/s/evidence', { messageId: 91 }],
    ['/v1/ai/chat/drafts/draft-1', undefined], ['/v1/ai/chat/drafts/draft-1', undefined],
  ]);
  expect(write).not.toHaveBeenCalled();
  expect(send).not.toHaveBeenCalled();
});

it.each(['evidence', 'draft'] as const)('withdraws %s access on denial even when the response contains a form', async layer => {
  const read = get();
  if (layer === 'draft') read.mockResolvedValueOnce(withForm).mockResolvedValueOnce({ code: 200, errorCode: 'FORBIDDEN', data: plan });
  else read.mockRejectedValueOnce({ response: { status: 503, data: { code: 403, data: withForm.data } } });
  render(asOwner());
  await screen.findByText(layer === 'draft' ? copy.draftDenied : copy.evidenceDenied);
  expect(screen.queryByText('common.retry')).toBeNull();
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(document.body.textContent).not.toContain('private suggestion');
  expect(read).toHaveBeenCalledTimes(layer === 'draft' ? 2 : 1);
});

it('does not recover editing or scan controls through a read-only review retry', async () => {
  const read = get().mockResolvedValueOnce({ code: 503 }).mockResolvedValueOnce(ok({ items: [
    ...withForm.data.items, { kind: 'ACTION', value: action },
  ] }));
  render(asOwner(true));
  fireEvent.click(await screen.findByText('common.retry'));
  fireEvent.click(await screen.findByRole('button', { name: /Security scans #83/ }));
  expect(JSON.parse(screen.getByTestId('receipt').textContent!)).toEqual({ ...action, canStop: false });
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(read).toHaveBeenCalledTimes(2);
});

it.each(['view', 'epoch'] as const)('drops a collapsed evidence retry after loss of the editable %s', async change => {
  let release!: (response: unknown) => void;
  const read = get().mockResolvedValueOnce({ code: 502 })
    .mockImplementationOnce(() => new Promise(resolve => { release = resolve; })).mockResolvedValue(withForm);
  const view = render(asOwner());
  fireEvent.click(await screen.findByText('common.retry'));
  const signal = read.mock.calls[1][1]?.signal;
  if (change === 'view') view.rerender(asOwner(true));
  else act(() => clearSession());
  expect(signal?.aborted).toBe(true);
  await act(async () => release(withForm));
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(read.mock.calls.every(([url]) => url.endsWith('/evidence'))).toBe(true);
  if (change === 'epoch') expect(read).toHaveBeenCalledTimes(2);
});

it('keeps a transport 404 silent only for actionsOnly, and distinguishes an empty successful read', async () => {
  const read = get().mockRejectedValueOnce({ response: { status: 404, data: { code: 404 } } })
    .mockRejectedValueOnce({ response: { status: 404, data: { code: 403 } } }).mockResolvedValueOnce(ok({ items: [] }));
  const view = render(<EvidenceCards sessionId="s" messageId={1} actionsOnly />);
  await act(async () => {});
  expect(view.container.childElementCount).toBe(0);
  view.rerender(<EvidenceCards sessionId="s" messageId={2} actionsOnly />);
  await screen.findByText(copy.evidenceDenied);
  view.rerender(<EvidenceCards sessionId="s" messageId={3} latest />);
  await screen.findByText(copy.empty);
  expect(read).toHaveBeenCalledTimes(3);
  expect(screen.queryByRole('alert')).toBeNull();
});

it('detaches obsolete reads, retries errors by GET, and never attributes old evidence to a new run', async () => {
  let resolve!: (value: unknown) => void;
  const read = get().mockImplementationOnce(() => new Promise(done => { resolve = done; }))
    .mockResolvedValueOnce({ code: 503 }).mockResolvedValueOnce(ok({ items: [] }));
  const { rerender } = render(<EvidenceCards sessionId="s" messageId={20} />);
  fireEvent.click(screen.getByRole('button'));
  expect(screen.getByRole('status').textContent).toBe(copy.evidenceLoading);
  rerender(<EvidenceCards sessionId="s" runId="new" />);
  expect(await screen.findByRole('alert')).toBeTruthy();
  expect(read.mock.calls[0][1]?.signal?.aborted).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  expect(await screen.findByText('No sources were recorded for this reply.')).toBeTruthy();
  expect(read).toHaveBeenLastCalledWith('/v1/ai/chat/sessions/s/evidence', expect.objectContaining({ params: { runId: 'new' } }));
  await act(async () => resolve(ok({ items: [{ kind: 'SITE', value: site }] })));
  expect(screen.queryByText('Database')).toBeNull();
});

it('distinguishes hits from reads and does not substitute a newer revision or render raw block data', async () => {
  const block = { blockRef: 'local:manual:v3', title: 'Runbook', source: 'LOCAL', revision: 3, baseId: 'kb_a' };
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { items: [block] } },
    { kind: 'BLOCK', value: { ...block, content: 'unverified body' } },
  ] })).mockResolvedValueOnce(ok({ ...block, revision: 4, content: 'wrong version' }))
    .mockResolvedValueOnce(ok({ ...block, complete: true, content: 'Right text password=secret' }));
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={4} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByText('Knowledge search results')).toBeTruthy();
  expect(screen.getByText('Read this turn')).toBeTruthy();
  expect(read).toHaveBeenCalledOnce();
  fireEvent.click(screen.getAllByRole('button', { name: /Runbook/ })[1]);
  expect((await screen.findByRole('alert')).textContent).toContain('This version is no longer available.');
  expect(read).toHaveBeenLastCalledWith('/v1/knowledge/blocks/local%3Amanual%3Av3',
    expect.objectContaining({ params: expect.objectContaining({ direction: 'CURRENT', baseId: 'kb_a' }) }));
  fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  expect(await screen.findByText(/Right text password=\*\*\*/)).toBeTruthy();
  expect(screen.queryByText(/secret|wrong version|unverified body/)).toBeNull();
});

it('opens a project note only through the session that authorized the reference', async () => {
  const block = { title: 'Release note', sessionId: 'chat_test', blockRef: 'project:note:2', revision: '2' };
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'BLOCK', value: block }] }))
    .mockResolvedValueOnce(ok({ ...block, content: 'Review final status', complete: true }));
  render(<EvidenceLayer><EvidenceCards sessionId="chat_test" messageId={4} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  fireEvent.click(await screen.findByRole('button', { name: /Release note/ }));
  expect(await screen.findByText('Review final status')).toBeTruthy();
  expect(read).toHaveBeenLastCalledWith('/v1/ai/chat/sessions/chat_test/materials/project%3Anote%3A2',
    expect.objectContaining({ signal: expect.any(AbortSignal) }));
});

it('shows verified connector names for search hits and reads without looking up or exposing the selection', async () => {
  const hit = { ...external, title: undefined, connectorName: 'Operations manuals' };
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { items: [hit] } },
    { kind: 'BLOCK', value: { ...external, connectorName: 'Operations manuals' } },
  ] })).mockResolvedValueOnce(ok({ ...external, content: 'Saved excerpt' }));
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={155} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  const hitButton = await screen.findByRole('button', { name: /^Operations manuals.*External source · Saved copy/ });
  expect(screen.getByRole('button', { name: /Gateway note.*External source · Saved copy.*Operations manuals/ })).toBeTruthy();
  expect(read).toHaveBeenCalledOnce();
  fireEvent.click(hitButton);
  expect(await screen.findByText('Saved excerpt')).toBeTruthy();
  expect(read).toHaveBeenCalledTimes(2);
  expect(read).toHaveBeenLastCalledWith(`/v1/knowledge/blocks/${encodeURIComponent(external.blockRef)}`, {
    params: { connectorId: external.connectorId, direction: 'CURRENT' }, signal: expect.any(AbortSignal),
  });
  expect(document.body.textContent).not.toContain('kb_ops-v2');
});

it('falls back to the cached label for unsafe names and ignores connector names on unrelated or invalid blocks', async () => {
  const unsafe = [external.connectorId, 'kb_ops-v2', 'long'.repeat(21), 'internal\nname', 'fake\u202ename',
    'password=private', 'https://internal.test', '<img src=x>', { name: 'private' }];
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { items: unsafe.map(connectorName => ({ ...external, title: undefined, connectorName })) } },
    { kind: 'BLOCK', value: { ...external, connectorId: 'invalid', connectorName: 'Invalid selection' } },
    { kind: 'BLOCK', value: { blockRef: 'local:doc', revision: 3, title: 'Local note', connectorName: 'Wrong source' } },
  ] }));
  render(<EvidenceCards sessionId="s" messageId={156} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findAllByRole('button', { name: /^External source · Saved copy/ })).toHaveLength(unsafe.length);
  expect(screen.getByText('Source unavailable')).toBeTruthy();
  expect(screen.getByText('Local note')).toBeTruthy();
  expect(document.body.textContent).not.toMatch(/kb_ops|long|internal|fake|private|password|<img|Invalid selection|Wrong source/);
  expect(read).toHaveBeenCalledOnce();
});

it('reads a pinned external excerpt only from the local current-block endpoint and never follows adjacent content', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { items: [{ ...external, snippet: 'unverified snippet' }] } },
    { kind: 'BLOCK', value: { ...external, content: 'unverified body' } },
  ] })).mockResolvedValueOnce(ok({
    ...external, content: 'Saved text <img src="https://invalid.test"> [go](https://invalid.test) password=secret',
    coverage: 'PARTIAL', nextCursor: 'not-allowed', url: 'https://invalid.test', nextRef: 'external:other',
  }));
  const send = post();
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={24} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  const links = await screen.findAllByRole('button', { name: /Gateway note.*External source · Saved copy.*Excerpt/ });
  expect(links).toHaveLength(2);
  expect(read).toHaveBeenCalledOnce();
  fireEvent.click(links[1]);
  const dialog = screen.getByRole('dialog');
  expect(await within(dialog).findByText(/Saved text .*password=\*\*\*/)).toBeTruthy();
  expect(read).toHaveBeenLastCalledWith(`/v1/knowledge/blocks/${encodeURIComponent(external.blockRef)}`, {
    params: { connectorId: 'kb_ops-v2:17', direction: 'CURRENT' }, signal: expect.any(AbortSignal),
  });
  expect(within(dialog).getByText('Excerpt')).toBeTruthy();
  expect(dialog.querySelector('a, img, iframe, script')).toBeNull();
  expect(document.body.textContent).not.toMatch(/Read more|unverified|secret|not-allowed|kb_ops/);
  await expect(getEvidenceBlock(external, 'forged', new AbortController().signal)).rejects.toThrow();
  expect(read).toHaveBeenCalledTimes(2);
  expect(send).not.toHaveBeenCalled();
});

it('treats an expired, replaced or denied external copy as unavailable, with GET-only retry', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [{ kind: 'BLOCK', value: { ...external, title: undefined } }] }))
    .mockResolvedValueOnce(ok({ status: 'UNAVAILABLE', reason: 'EXTERNAL_REFERENCE_UNAVAILABLE' }))
    .mockResolvedValueOnce(ok({ ...external, connectorId: 'kb_ops-v2:18', content: 'replaced copy' }))
    .mockRejectedValueOnce(new Error('private error'))
    .mockResolvedValueOnce(ok({ ...external, complete: true, content: 'Verified excerpt' }));
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={25} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  fireEvent.click(await screen.findByRole('button', { name: /External source · Saved copy/ }));
  for (const message of ['This version is no longer available.', 'This version is no longer available.', 'Source unavailable']) {
    expect((await screen.findByRole('alert')).textContent).toContain(message);
    expect(document.body.textContent).not.toMatch(/replaced copy|private error/);
    fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
  }
  expect(await screen.findByText('Verified excerpt')).toBeTruthy();
  expect(read.mock.calls.slice(1).map(([, config]) => config?.params)).toEqual(
    Array(4).fill({ connectorId: 'kb_ops-v2:17', direction: 'CURRENT' }));
});

it('distinguishes failed and expired external searches from empty results without retrying the connector', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { status: 'UNAVAILABLE', items: [], reason: 'EXTERNAL_REFERENCE_UNAVAILABLE' } },
    { kind: 'KNOWLEDGE', value: { coverage: 'UNAVAILABLE', items: [], reason: 'EXTERNAL_TIMEOUT' } },
  ] }));
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={28} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByText('External search results unavailable.')).toBeTruthy();
  expect(screen.getByText('The source timed out. Try again later.')).toBeTruthy();
  expect(screen.getByText('This version is no longer available.')).toBeTruthy();
  expect(screen.queryByText(/No matching sources|EXTERNAL_/)).toBeNull();
  expect(screen.getAllByRole('button')).toHaveLength(1);
  expect(read).toHaveBeenCalledOnce();
});

it('localizes safe search and block failures without disclosing provider details or suggesting connector setup', async () => {
  locale.language = 'zh-CN';
  const failure = (reason: string) => ({ status: 'UNAVAILABLE', reason, detail: 'private', url: 'https://internal.test' });
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { items: [], sources: [{ source: 'external', ...failure('EXTERNAL_RATE_LIMITED') }] } },
    { kind: 'BLOCK', value: failure('EXTERNAL_AUTH_FAILED') },
    { kind: 'KNOWLEDGE', value: failure('EXTERNAL_FORBIDDEN') },
    { kind: 'BLOCK', value: failure('EXTERNAL_INVALID_RESPONSE') },
    { kind: 'KNOWLEDGE', value: failure('EXTERNAL_UNSUPPORTED_ENCODING') },
    { kind: 'BLOCK', value: failure('EXTERNAL_RESPONSE_TOO_LARGE') },
    { kind: 'KNOWLEDGE', value: failure('EXTERNAL_INVALID_SECRET') },
    { kind: 'BLOCK', value: failure('EXTERNAL_TIMEOUT: private') },
  ] }));
  render(<EvidenceCards sessionId="s" messageId={157} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByText('请求受限，请至少等待一分钟后重试。')).toBeTruthy();
  expect(screen.getAllByText('外部库拒绝访问。请检查密钥和知识库权限。')).toHaveLength(2);
  expect(screen.getAllByText('响应不兼容。请检查 JSON 格式和字段映射。')).toHaveLength(2);
  expect(screen.getByText('响应超过 512 KiB。')).toBeTruthy();
  expect(screen.getAllByText(evidenceLabels['zh-CN'].externalUnavailable)).toHaveLength(8);
  expect(document.body.textContent).not.toMatch(/private|internal\.test|EXTERNAL_|服务密钥|响应超时/);
  expect(screen.getAllByRole('button')).toHaveLength(1);
  expect(read).toHaveBeenCalledOnce();
});

it('keeps missing knowledge slots and blocks malformed or mixed external references', async () => {
  const read = get().mockResolvedValueOnce(ok({ items: [
    { kind: 'KNOWLEDGE', value: { coverage: 'PARTIAL', items: [
      {}, { ...external, connectorId: 'external' }, { ...external, connectorId: undefined },
      { ...external, blockRef: 'local:123' }, { ...external, baseId: 'mixed' },
      { ...external, blockRef: 'external:https://invalid.test' }, { ...external, status: 'UNAVAILABLE' },
      { ...external, status: 'EXPIRED' },
    ] } },
    { kind: 'BLOCK', value: {} },
  ] }));
  render(<EvidenceLayer><EvidenceCards sessionId="s" messageId={4} /></EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByText('Partial coverage')).toBeTruthy();
  expect(screen.getAllByText('Source unavailable')).toHaveLength(8);
  expect(screen.getByText('This version is no longer available.')).toBeTruthy();
  expect(screen.queryByText('Gateway note')).toBeNull();
  expect(screen.getAllByRole('button')).toHaveLength(1);
  expect(read).toHaveBeenCalledOnce();
});

it.each(['ops:15', null, undefined])('follows only the admitted review with receipt incidentRef %s', async incidentRef => {
  const read = get().mockResolvedValueOnce(ok({ items: [{ id: 15, sessionId: 'ops_incident_original' }] }))
    .mockResolvedValueOnce(ok({ ...record, repairAttempts: [] })).mockResolvedValue(ok({ items: [] }));
  const first = receipt();
  const send = post().mockResolvedValueOnce(ok({ ...first.data, reviewFork: {
    fromSessionId: 'ops_incident_original', sessionId: first.data.sessionId, runId: first.data.runId, incidentRef,
  } })).mockResolvedValueOnce(receipt('review/1', 'next'));
  const settled = vi.fn();
  render(<EvidenceLayer review={{ onSettled: settled }}>
    <input aria-label="Main draft" defaultValue="untouched" />
    <ReviewButton source={{ originalSession: 'ops_incident_original' }} />
  </EvidenceLayer>);
  fireEvent.click(screen.getByRole('button', { name: 'Ask AI about this incident' }));
  const input = await screen.findByLabelText('aiOps.inquiryQuestion');
  fireEvent.change(input, { target: { value: 'What happened?' } });
  const ask = screen.getByRole('button', { name: 'aiOps.inquirySubmit' });
  fireEvent.click(ask);
  fireEvent.click(ask);
  expect(await screen.findByText('Recorded recovery.')).toBeTruthy();
  expect(send).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/runs', expect.objectContaining({
    message: 'What happened?', executionMode: 'PLAN', incidentRef: 'ops:15', viewerZone: viewerZone(),
    sessionId: 'ops_incident_original',
  }), expect.objectContaining({ headers: { 'Idempotency-Key': expect.any(String) } }));
  await waitFor(() => expect(settled).toHaveBeenCalledWith('review/1'));
  expect(screen.getByRole('link').getAttribute('href')).toBe('/ai/chat?session=review%2F1');
  expect(screen.getByDisplayValue('untouched')).toBeTruthy();
  expect(read).toHaveBeenLastCalledWith('/v1/ai/chat/sessions/review%2F1/evidence',
    expect.objectContaining({ params: { runId: 'actual-run' } }));
  fireEvent.change(input, { target: { value: 'And then?' } });
  fireEvent.click(ask);
  await waitFor(() => expect(settled).toHaveBeenCalledTimes(2));
  expect(send).toHaveBeenLastCalledWith('/v1/ai/chat/runs',
    expect.objectContaining({ sessionId: 'review/1', message: 'And then?', incidentRef: 'ops:15' }), expect.anything());
});

it('keeps the original key and target until a matching incident fork is recovered', async () => {
  const first = receipt();
  const fork = (incidentRef: string) => ok({ ...first.data, reviewFork: {
    fromSessionId: 'original', sessionId: first.data.sessionId, runId: first.data.runId, incidentRef,
  } });
  const read = get().mockResolvedValueOnce(fork('ops:16')).mockResolvedValueOnce(first)
    .mockResolvedValueOnce(fork('ops:15')).mockResolvedValue(ok({ items: [] }));
  const send = post().mockResolvedValueOnce(fork('ops:150')).mockResolvedValueOnce(receipt('review/1', 'next'));
  const settled = vi.fn();
  const view = render(<IncidentReview sessionId="original" incidentRef="ops:15" onSettled={settled} />);
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Details?' } });
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.inquirySubmit' }));
  const check = await screen.findByRole('button', { name: 'workspace.submission.check' });
  view.rerender(<IncidentReview sessionId="changed" incidentRef="ops:15" onSettled={settled} />);
  for (let attempt = 1; attempt <= 3; attempt++) {
    expect(screen.queryByText('Recorded recovery.')).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
    expect(settled).not.toHaveBeenCalled();
    await act(async () => fireEvent.click(check));
    expect(read).toHaveBeenNthCalledWith(attempt, '/v1/ai/chat/runs/submission',
      expect.objectContaining({ headers: send.mock.calls[0][2]?.headers }));
  }
  expect(await screen.findByText('Recorded recovery.')).toBeTruthy();
  expect(send).toHaveBeenCalledOnce();
  expect(settled).toHaveBeenCalledExactlyOnceWith('review/1');
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Continue?' } });
  await act(async () => fireEvent.click(screen.getByRole('button', { name: 'aiOps.inquirySubmit' })));
  expect(send).toHaveBeenLastCalledWith('/v1/ai/chat/runs',
    expect.objectContaining({ sessionId: 'review/1', incidentRef: 'ops:15' }), expect.anything());
});

it('honors an explicit separate conversation and keeps its admitted session for the second question', async () => {
  get().mockResolvedValue(ok({ items: [] }));
  const send = post().mockResolvedValueOnce(receipt()).mockResolvedValueOnce(receipt('review/1', 'next'));
  render(<IncidentReview sessionId="original" incidentRef="ops:15" />);
  fireEvent.click(screen.getByRole('checkbox'));
  const input = screen.getByRole('textbox');
  const ask = screen.getByRole('button', { name: 'aiOps.inquirySubmit' });
  fireEvent.change(input, { target: { value: 'Explain' } });
  fireEvent.click(ask);
  expect(await screen.findByText('Recorded recovery.')).toBeTruthy();
  expect(send.mock.calls[0][1]).toMatchObject({ incidentRef: 'ops:15', sessionId: undefined });
  fireEvent.change(input, { target: { value: 'More?' } });
  await act(async () => fireEvent.click(ask));
  expect(send.mock.calls[1][1]).toMatchObject({ incidentRef: 'ops:15', sessionId: 'review/1' });
});

it('can review an incident without an existing chat and recover an uncertain receipt without another POST', async () => {
  const read = get().mockResolvedValueOnce(receipt()).mockResolvedValue(ok({ items: [] }));
  const send = post().mockRejectedValueOnce(new Error('offline'));
  render(<IncidentReview incidentRef="ops:15" />);
  fireEvent.change(screen.getByLabelText('aiOps.inquiryQuestion'), { target: { value: 'Was it resolved?' } });
  fireEvent.click(screen.getByRole('button', { name: 'aiOps.inquirySubmit' }));
  fireEvent.click(await screen.findByRole('button', { name: 'workspace.submission.check' }));
  expect(await screen.findByText('Recorded recovery.')).toBeTruthy();
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0][1]).toMatchObject({ incidentRef: 'ops:15', sessionId: undefined });
  expect(read).toHaveBeenCalledWith('/v1/ai/chat/runs/submission', expect.objectContaining({
    headers: send.mock.calls[0][2]?.headers,
  }));
});

it('uses the exact original session binding even when it is outside the first incident page', async () => {
  const read = get().mockResolvedValueOnce(ok({
    page: 1, counts: { RECOVERED: 101 }, items: [{ id: 99, previousSessionId: 'ops_incident_old' }],
  })).mockResolvedValueOnce(ok({ page: 2, items: [{ id: 15, sessionId: 'ops_incident_old' }] }))
    .mockResolvedValueOnce(ok({ ...record, ref: 'ops:14' }));
  render(<EvidenceLayer review={{}}>
    <ReviewButton source={{ originalSession: 'ops_incident_old' }} />
  </EvidenceLayer>);
  fireEvent.click(screen.getByRole('button'));
  fireEvent.click(await screen.findByRole('button', { name: 'Search older incidents' }));
  expect(await screen.findByRole('alert')).toBeTruthy();
  expect(read).toHaveBeenNthCalledWith(2, '/v1/ai/ops/incidents/page', expect.objectContaining({ params: { page: 2, size: 100 } }));
  expect(read).toHaveBeenLastCalledWith('/v1/ai/activity/records/ops%3A15', expect.anything());
  expect(screen.queryByText('Database')).toBeNull();
  expect(screen.queryByRole('textbox')).toBeNull();
});

it('polls only the admitted run and detaches without stopping or queuing when the review closes', async () => {
  const result = receipt('ops_incident_original');
  const running = { ...result.data.run, status: 'RUNNING', content: '' };
  const send = post().mockResolvedValueOnce(ok({ ...result.data, run: running }));
  const read = get().mockImplementation(() => new Promise(() => {}));
  const settled = vi.fn();
  const view = render(<IncidentReview sessionId="ops_incident_original" incidentRef="ops:15" onSettled={settled} />);
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Explain' } });
  vi.useFakeTimers();
  try {
    await act(async () => fireEvent.click(screen.getByRole('button', { name: 'aiOps.inquirySubmit' })));
    await act(async () => vi.advanceTimersByTimeAsync(1500));
    expect(read).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/runs/actual-run', {
      signal: expect.any(AbortSignal), reject4xxEnvelope: true,
    });
    view.unmount();
    expect(read.mock.calls[0][1]?.signal?.aborted).toBe(true);
    expect(send).toHaveBeenCalledOnce();
    expect(settled).not.toHaveBeenCalled();
  } finally {
    vi.useRealTimers();
  }
});

it('covers the supported languages without missing evidence labels', () => {
  for (const { code } of SUPPORTED_LANGUAGES) {
    expect(Object.keys(evidenceLabels[code]).sort()).toEqual(Object.keys(evidenceLabels['en-US']).sort());
    const { reasons, ...labels } = evidenceLabels[code];
    expect(Object.keys(reasons).sort()).toEqual([
      'all', 'core', 'discovered', 'question', 'rebound', 'registered', 'related', 'selected', 'static', 'suggested',
    ]);
    expect([...Object.values(labels), ...Object.values(reasons)].every(label => label.trim().length > 0)).toBe(true);
  }
});
