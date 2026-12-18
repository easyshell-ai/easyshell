import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router-dom';
import { loadLocale, SUPPORTED_LANGUAGES, type SupportedLanguage } from '../../i18n/localeResources';
import labels from '../../i18n/capabilityPreview.json';
import { queryLabels, siteBasisLabel, siteDomainLabel } from '../../locales/siteDomains';
import AiCapabilities from './capabilities';

const { get } = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('../../api/request', () => ({
  default: { get }, getSessionEpoch: () => 1, subscribeSessionEpoch: () => () => {},
}));

const preview = '/v1/ai/capabilities';
const domains = '/v1/ai/activity/domains';
const sessionList = '/v1/ai/chat/sessions';
const ok = (data: unknown) => ({ code: 200, data });
const sessions = ok([{ id: 's1', title: 'First' }, { id: 's2', title: 'Second' }]);
const groups = [
  { key: 'HOSTS', state: 'EXPECTED', effect: 'READ' },
  { key: 'KNOWLEDGE', state: 'EXPECTED', effect: 'READ' },
  { key: 'MCP', state: 'CONDITIONAL', effect: 'OUTBOUND', reason: 'EXTENSION' },
];
const attempt = { number: 1, runId: 'r1', status: 'COMPLETED' };
const overview = { scope: 'NEW', groups, attempts: [], embeddingConfigured: false };
const first = { ...overview, sessionId: 's1', scope: 'GLOBAL', mode: 'PLAN', toolsEnabled: true, attempts: [attempt] };
const english = labels['en-US'];
const coverage = queryLabels['en-US'];
const host = { domain: 'HOST', prefix: 'host', bases: ['CURRENT'], filters: ['host', 'status'], statuses: ['ONLINE', 'OFFLINE'] };
const incidents = {
  domain: 'OPS_INCIDENT', prefix: 'ops', bases: ['STARTED_IN_PERIOD', 'ACTIVITY_IN_PERIOD', 'AFFECTED_IN_PERIOD'],
  filters: ['generation', 'host', 'operatorId', 'planId', 'probeId', 'status'], statuses: ['FIRING', 'RECOVERED', 'RETIRED'],
};

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});

afterEach(() => {
  cleanup();
  get.mockReset();
  vi.unstubAllGlobals();
});

async function open(url = '/ai-capabilities', language: SupportedLanguage = 'en-US') {
  const i18n = createInstance();
  await i18n.init({
    lng: language,
    resources: { [language]: { translation: await loadLocale(language) } },
    interpolation: { escapeValue: false },
  });
  render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={[url]}><AiCapabilities /></MemoryRouter></I18nextProvider>);
}

it('uses registered groups only, identifies conditions, and does not start a conversation or fetch evidence for a preview', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : ok(overview));
  await open('/ai-capabilities?actor=2&tools=true&mode=BUILD&agentId=other');
  expect(await screen.findByText(english.keyword)).toBeTruthy();
  expect(screen.getAllByText(english.expected)).toHaveLength(2);
  expect(screen.getByText(english.conditional)).toBeTruthy();
  expect(screen.getByRole('link', { name: 'MCP' }).getAttribute('href')).toBe('/knowledge?section=mcp');
  expect(screen.getByRole('link', { name: english.addHost }).getAttribute('href')).toBe('/ai/chat?example=ADD_HOST');
  for (const key of ['HOSTS', 'KNOWLEDGE', 'MCP'] as const) {
    expect(screen.getByRole('link', { name: english.examples[key] }).getAttribute('href')).toBe(`/ai/chat?example=${key}`);
  }
  expect(screen.queryByText(english.examples.SHELL)).toBeNull();
  expect(screen.queryByText(english.examples.SITE)).toBeNull();
  expect(screen.queryByText(english.examples.INVESTIGATION)).toBeNull();
  expect(screen.queryByText(english.examples.EXTERNAL)).toBeNull();
  expect(get.mock.calls.map(([path]) => path).sort()).toEqual([preview, sessionList].sort());
  expect(get).toHaveBeenCalledWith(preview, expect.objectContaining({ params: {} }));
});

const investigation = { key: 'INVESTIGATION', state: 'CONDITIONAL', effect: 'PREPARE', reason: 'BUILD_FORM' };
const external = { key: 'EXTERNAL', state: 'CONDITIONAL', effect: 'OUTBOUND', reason: 'EXTENSION' };

it('describes security investigations and external lookups without dispatching or connecting', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : ok({ ...overview, groups: [investigation, external] }));
  await open();
  expect((await screen.findByRole('link', { name: english.investigation })).getAttribute('href')).toBe('/security?tab=scans');
  expect(screen.getByRole('link', { name: english.external }).getAttribute('href')).toBe('/knowledge');
  expect(screen.getAllByText(english.conditional)).toHaveLength(2);
  expect(screen.getByText(english.examples.INVESTIGATION)).toBeTruthy();
  expect(screen.getByText(english.examples.EXTERNAL)).toBeTruthy();
  expect(screen.getByText(english.externalRequirement)).toBeTruthy();
  expect(screen.getByText(english.investigationRequirement)).toBeTruthy();
  expect(screen.queryByText(english.build)).toBeNull();
  expect(screen.queryByText(/MCP/)).toBeNull();
  expect(get.mock.calls.map(([path]) => path).sort()).toEqual([preview, sessionList].sort());
});

it.each([
  { group: investigation, sibling: 'OPS_PLAN', hint: english.investigationRequirement, other: english.planRequirement },
  { group: external, sibling: 'MCP', hint: english.externalRequirement, other: /MCP in chat requires/ },
])('keeps $sibling guidance separate when reason codes coincide', async ({ group, sibling, hint, other }) => {
  get.mockImplementation(async path => path === sessionList ? sessions : ok({
    ...overview, groups: [{ ...group, key: sibling }, group],
  }));
  await open();
  expect(await screen.findByText(hint)).toBeTruthy();
  expect(screen.getByText(other)).toBeTruthy();
});

it('prioritizes the actual session gate over action-specific requirements', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : ok({
    ...overview, sessionId: 's1', scope: 'GLOBAL', toolsEnabled: false,
    groups: [investigation, external].map(group => ({ ...group, reason: 'TOOLS' })),
  }));
  await open('/ai-capabilities?session=s1');
  expect(await screen.findByText(english.tools)).toBeTruthy();
  expect(screen.queryByText(english.externalRequirement)).toBeNull();
  expect(screen.queryByText(english.investigationRequirement)).toBeNull();
});

it('discloses only registered datasets and time criteria, separately from session eligibility and evidence', async () => {
  const disabled = { ...first, toolsEnabled: false, attempts: [], groups: [
    { key: 'SITE', effect: 'READ', state: 'CONDITIONAL', reason: 'TOOLS' },
  ] };
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(disabled) : ok([
    host, incidents, { domain: 'SCRIPT', prefix: 'script', bases: ['CURRENT'], filters: [], statuses: [] },
  ]));
  await open('/ai-capabilities?session=s1&actor=7&domain=TASK');
  const trigger = await screen.findByRole('button', { name: coverage.title });
  expect(trigger.getAttribute('aria-expanded')).toBe('false');
  expect(get).toHaveBeenCalledTimes(2);
  fireEvent.click(trigger);
  const list = await screen.findByRole('list', { name: coverage.datasets });
  expect(trigger.getAttribute('aria-expanded')).toBe('true');
  expect(document.getElementById(trigger.getAttribute('aria-controls')!)?.contains(list)).toBe(true);
  expect(get).toHaveBeenCalledWith(domains, { signal: expect.any(AbortSignal) });
  expect(get).toHaveBeenCalledTimes(3);
  expect(screen.getByText(english.tools)).toBeTruthy();
  expect(screen.queryByText(english.expected)).toBeNull();
  expect(screen.getByText(english.empty)).toBeTruthy();
  expect(within(list).queryByText(coverage.domains.TASK)).toBeNull();
  const rows = within(list).getAllByRole('listitem');
  expect(rows).toHaveLength(3);
  expect(rows[0].querySelector('summary')?.textContent).toContain(coverage.domains.HOST);
  expect(rows[0].textContent).toContain(coverage.bases.CURRENT);
  expect(rows[0].textContent).not.toContain(coverage.bases.STARTED_IN_PERIOD);
  const summary = rows[1].querySelector('summary')!;
  expect(summary.textContent).toContain(coverage.domains.OPS_INCIDENT);
  for (const basis of [coverage.bases.STARTED_IN_PERIOD, coverage.bases.ACTIVITY_IN_PERIOD, coverage.bases.AFFECTED_IN_PERIOD]) {
    expect(summary.textContent).toContain(basis);
  }
  expect(summary.closest('details')?.open).toBe(false);
  summary.focus();
  fireEvent.click(summary);
  expect(summary.closest('details')?.open).toBe(true);
  const filters = within(rows[1]).getByText(coverage.filters).nextElementSibling;
  for (const filter of Object.values(coverage.filter)) expect(filters?.textContent).toContain(filter);
  const statuses = within(rows[1]).getByText(coverage.statuses).nextElementSibling;
  expect(statuses?.textContent).toContain('Recovered');
  expect(statuses?.textContent).not.toContain('Offline');
  expect(within(rows[2]).getAllByText(coverage.none)).toHaveLength(2);
  fireEvent.keyDown(summary, { key: 'Escape' });
  expect(summary.closest('details')?.open).toBe(false);
  expect(document.activeElement).toBe(summary);
  fireEvent.keyDown(summary, { key: 'Escape' });
  expect(trigger.getAttribute('aria-expanded')).toBe('false');
  expect(document.activeElement).toBe(trigger);
});

it('aborts the domain read on cancel and ignores its response after reopening', async () => {
  let finish!: (value: unknown) => void;
  const pending = new Promise(resolve => { finish = resolve; });
  let reads = 0;
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(overview)
    : ++reads === 1 ? pending : ok([host]));
  await open();
  const trigger = await screen.findByRole('button', { name: coverage.title });
  fireEvent.click(trigger);
  expect(screen.getByRole('status').textContent).toContain('Loading');
  const signal = get.mock.calls.find(([path]) => path === domains)?.[1].signal;
  expect(signal.aborted).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
  expect(signal.aborted).toBe(true);
  expect(document.activeElement).toBe(trigger);
  fireEvent.click(trigger);
  const list = await screen.findByRole('list', { name: coverage.datasets });
  await act(async () => finish(ok([incidents])));
  expect(within(list).getByText(coverage.domains.HOST)).toBeTruthy();
  expect(within(list).queryByText(coverage.domains.OPS_INCIDENT)).toBeNull();
  expect(screen.queryByText(coverage.failed)).toBeNull();
});

it.each([
  { code: 403, message: 'private diagnostic' },
  ok([{ ...host, filters: ['host', 'private diagnostic'] }]),
  ok([{ ...host, statuses: null }]),
])('keeps a failed registry distinct from an empty one and retries only that read (case %#)', async failure => {
  let response = failure;
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(overview) : response);
  await open();
  const trigger = await screen.findByRole('button', { name: coverage.title });
  fireEvent.click(trigger);
  expect(await screen.findByText(coverage.failed)).toBeTruthy();
  expect(screen.queryByText(/private diagnostic/)).toBeNull();
  expect(screen.queryByText(coverage.empty)).toBeNull();
  expect(screen.getByText(english.examples.HOSTS)).toBeTruthy();
  response = ok([]);
  fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
  expect(await screen.findByText(coverage.empty)).toBeTruthy();
  expect(document.activeElement).toBe(trigger);
  expect(get.mock.calls.map(([path]) => path)).toEqual([sessionList, preview, domains, domains]);
});

it('cancels query coverage when the conversation changes and leaves focus on the chooser', async () => {
  get.mockImplementation(async (path, config) => {
    if (path === sessionList) return sessions;
    if (path === preview) return ok({ ...overview, sessionId: config.params.sessionId });
    return new Promise(() => {});
  });
  await open();
  fireEvent.click(await screen.findByRole('button', { name: coverage.title }));
  const signal = get.mock.calls.find(([path]) => path === domains)?.[1].signal;
  const chooser = screen.getByRole('combobox', { name: 'Conversation' });
  chooser.focus();
  fireEvent.change(chooser, { target: { value: 's1' } });
  expect((await screen.findByRole('button', { name: coverage.title })).getAttribute('aria-expanded')).toBe('false');
  expect(signal.aborted).toBe(true);
  expect(document.activeElement).toBe(chooser);
});

it('handles a newly registered dataset without guessing dates, rendering instructions, or linking its prefix', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(overview) : ok([{
    ...host, domain: 'ADDED_LATER', prefix: 'new_prefix', bases: ['LATER'], statuses: ['FUTURE_STATE'],
    title: 'private diagnostic', link: 'https://invalid.example',
  }]));
  await open();
  fireEvent.click(await screen.findByRole('button', { name: coverage.title }));
  const list = await screen.findByRole('list', { name: coverage.datasets });
  expect(list.textContent).toContain('ADDED_LATER');
  expect(list.textContent).toContain(coverage.otherBasis);
  expect(list.textContent).toContain('FUTURE_STATE');
  expect(list.textContent).not.toMatch(/private diagnostic|new_prefix|Current snapshot|Started in period/);
  expect(list.querySelector('a')).toBeNull();
});

it('localizes the shared record labels and time criteria across the ten supported languages', () => {
  const readers = [
    'OPS_INCIDENT', 'OPS_PLAN', 'OPS_RULE', 'OPS_NOTICE', 'SECURITY_SCAN', 'SECURITY_FINDING', 'SECURITY_REPORT',
    'MONITOR_PROBE', 'MONITOR_RUN', 'MONITOR_DELIVERY', 'MONITOR_METRIC', 'MONITOR_TRIGGER',
    'TASK', 'JOB', 'APPROVAL', 'WORKFLOW_RUN', 'SCHEDULE', 'SCHEDULE_OCCURRENCE', 'INSPECT_REPORT',
    'HOST', 'SOFTWARE', 'SOFTWARE_CHANGE', 'CLUSTER', 'CLUSTER_CHANGE', 'SCRIPT',
    'CHAT_TURN', 'AUDIT', 'MODEL_USAGE', 'MODEL', 'EXTENSION',
  ];
  expect(Object.keys(coverage.domains).sort()).toEqual(readers.sort());
  expect(Object.keys(queryLabels).sort()).toEqual(SUPPORTED_LANGUAGES.map(({ code }) => code).sort());
  for (const { code } of SUPPORTED_LANGUAGES) {
    const locale = queryLabels[code];
    expect(Object.keys(locale).sort()).toEqual(Object.keys(coverage).sort());
    for (const key of ['domains', 'bases', 'filter', 'states'] as const) {
      expect(Object.keys(locale[key]).sort()).toEqual(Object.keys(coverage[key]).sort());
      expect(Object.values(locale[key]).every(value => value.trim())).toBe(true);
    }
    for (const domain of readers) expect(siteDomainLabel(domain, code)).not.toBe(locale.otherDomain);
    expect(siteBasisLabel('CURRENT', code)).toBe(locale.bases.CURRENT);
    expect(siteDomainLabel('constructor', code)).toBe(locale.otherDomain);
    expect(siteBasisLabel(null, code)).toBe(locale.otherBasis);
  }
  expect(siteDomainLabel('OPS_INCIDENT', 'zh-Hant')).toBe(queryLabels['zh-TW'].domains.OPS_INCIDENT);
  expect(siteBasisLabel('CURRENT', 'en')).toBe(coverage.bases.CURRENT);
});

it('renders current snapshots and historical schedule outcomes in the active language', async () => {
  const text = queryLabels['zh-CN'];
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(overview) : ok([
    host, { domain: 'SCHEDULE_OCCURRENCE', prefix: 'schedule_occurrence', bases: ['STARTED_IN_PERIOD'],
      filters: ['planId', 'status'], statuses: ['COMPLETED', 'MISSED_SLOT'] },
  ]));
  await open('/ai-capabilities', 'zh-CN');
  fireEvent.click(await screen.findByRole('button', { name: text.title }));
  const list = await screen.findByRole('list', { name: text.datasets });
  expect(list.textContent).toContain(text.bases.CURRENT);
  expect(list.textContent).toContain(text.bases.STARTED_IN_PERIOD);
  expect(list.textContent).toContain(text.domains.SCHEDULE_OCCURRENCE);
  expect(list.textContent).toContain('计划和状态');
  expect(list.textContent).toContain(text.states.MISSED_SLOT);
  expect(list.textContent).not.toMatch(/COMPLETED|ONLINE|MISSED_SLOT|planId/);
});

it('reads the stored attempt, separates provided/called/matches/read from citations, and hides raw arguments', async () => {
  const items = [
    { kind: 'TRACE', value: { iteration: 1, provided: ['readA', 'readB'], called: ['readB'], arguments: 'private' } },
    { kind: 'TRACE', value: { iteration: 2, provided: ['readC'], called: [] } },
    { kind: 'SITE', value: { coverage: 'COMPLETE', items: [] } },
    { kind: 'KNOWLEDGE', value: { items: [{ blockRef: 'a' }, { blockRef: 'b' }], coverage: 'COMPLETE' } },
    { kind: 'BLOCK', value: { blockRef: 'b', content: 'private' } },
  ];
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(first) : ok({ items }));
  await open('/ai-capabilities?session=s1');
  const step = await screen.findByText(/Step 1 · Provided to model: 2 · Calls requested: 1/);
  expect(get).toHaveBeenCalledWith(`${sessionList}/s1/evidence`, expect.objectContaining({ params: { runId: 'r1' } }));
  expect(screen.getByText(/Step 2 · Provided to model: 1 · Calls requested: 0/)).toBeTruthy();
  expect(screen.getByText(english.records).nextElementSibling?.textContent).toBe('0');
  expect(screen.getByText(english.matches).nextElementSibling?.textContent).toBe('2');
  expect(screen.getByText(english.read).nextElementSibling?.textContent).toBe('1');
  expect(screen.getByText(english.cited).nextElementSibling?.textContent).toBe(english.unknown);
  expect(step.closest('details')?.open).toBe(false);
  fireEvent.click(step);
  expect(within(step.closest('details')!).getByText('readA · readB')).toBeTruthy();
  expect(within(step.closest('details')!).getByText('readB')).toBeTruthy();
  step.focus();
  fireEvent.keyDown(step, { key: 'Escape' });
  expect(step.closest('details')?.open).toBe(false);
  expect(document.activeElement).toBe(step);
  expect(screen.queryByText(/private/)).toBeNull();
});

it('loads a linked answer by message ID and distinguishes revoked evidence from verified zero', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : path === preview ? ok(first)
    : ok({ items: [{ kind: 'SITE', value: { coverage: 'PARTIAL', items: [{}] } }, { kind: 'BLOCK', value: {} }] }));
  await open('/ai-capabilities?session=s1&messageId=123');
  expect(await screen.findByText(english.partial)).toBeTruthy();
  expect(get).toHaveBeenCalledWith(`${sessionList}/s1/evidence`, expect.objectContaining({ params: { messageId: '123' } }));
  expect(screen.getByText(english.read).nextElementSibling?.textContent).toBe(english.unknown);
  expect(screen.getByText(english.records).nextElementSibling?.textContent).toBe(english.unknown);
});

it('drops late evidence after switching conversations and never replaces a disabled preview with old tools', async () => {
  let release!: (response: unknown) => void;
  const pending = new Promise(resolve => { release = resolve; });
  get.mockImplementation(async (path, config) => {
    if (path === sessionList) return sessions;
    if (path === preview) return ok(config.params.sessionId === 's1' ? first : {
      ...overview, sessionId: 's2', scope: 'CLUSTER', toolsEnabled: false,
      groups: [{ key: 'CLUSTERS', state: 'CONDITIONAL', reason: 'TOOLS' }],
    });
    return pending;
  });
  await open('/ai-capabilities?session=s1');
  await waitFor(() => expect(get).toHaveBeenCalledTimes(3));
  const signal = get.mock.calls.find(([path]) => path.endsWith('/evidence'))?.[1].signal;
  const chooser = screen.getByRole('combobox', { name: 'Conversation' });
  chooser.focus();
  fireEvent.change(chooser, { target: { value: 's2' } });
  expect(await screen.findByText(english.tools)).toBeTruthy();
  expect(document.activeElement).toBe(chooser);
  expect(signal.aborted).toBe(true);
  await act(async () => release(ok({ items: [{ kind: 'TRACE', value: { iteration: 9, provided: [], called: [] } }] })));
  expect(screen.queryByText(/Step 9/)).toBeNull();
  expect(screen.queryByText(english.expected)).toBeNull();
  expect(screen.queryByText(english.examples.HOSTS)).toBeNull();
});

it('does not use unrelated run IDs or fall back to another session on an error', async () => {
  get.mockImplementation(async path => path === sessionList ? sessions : ok(first));
  await open('/ai-capabilities?session=s1&runId=foreign');
  expect(await screen.findByRole('option', { name: english.unavailable })).toBeTruthy();
  expect(get).toHaveBeenCalledTimes(2);
  fireEvent.change(screen.getByRole('combobox', { name: 'Conversation' }), { target: { value: 's2' } });
  expect(await screen.findByText(/request could not be completed/)).toBeTruthy();
  expect(get).toHaveBeenCalledTimes(3);
  expect(screen.queryByText(english.preview)).toBeNull();
});

it('keeps the preview usable when evidence fails and refreshes without treating an error as zero', async () => {
  let fails = true;
  get.mockImplementation(async path => {
    if (path === sessionList) return sessions;
    if (path === preview) return ok(first);
    return fails ? { code: 403, message: 'private diagnostic' } : ok({ items: [] });
  });
  await open('/ai-capabilities?session=s1');
  expect(await screen.findByText(/request could not be completed/)).toBeTruthy();
  expect(screen.queryByText(english.empty)).toBeNull();
  expect(screen.queryByText(/private diagnostic/)).toBeNull();
  expect(screen.getByText(english.examples.HOSTS)).toBeTruthy();
  fails = false;
  fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
  expect(await screen.findByText(english.empty)).toBeTruthy();
  expect(screen.queryByText(english.called)).toBeNull();
});

it('keeps translated messages and business examples complete in every supported language', () => {
  expect(Object.keys(labels).sort()).toEqual(SUPPORTED_LANGUAGES.map(({ code }) => code).sort());
  for (const locale of Object.values(labels)) {
    expect(Object.keys(locale).sort()).toEqual(Object.keys(english).sort());
    expect(Object.keys(locale.examples).sort()).toEqual(Object.keys(english.examples).sort());
    for (const value of [...Object.values(locale), ...Object.values(locale.examples)]) {
      if (typeof value === 'string') expect(value.trim()).not.toBe('');
    }
  }
});
