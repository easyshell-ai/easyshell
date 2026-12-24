import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import type { Connector } from '../../../api/connectorManagement';
import { clearSession } from '../../../api/request';
import { SUPPORTED_LANGUAGES } from '../../../i18n/localeResources';
import KnowledgePage from '..';
import ConnectorManager from './ConnectorManager';
import translations from './connectorLabels.json';
import { canRetain, initialDraft, mappingOf, validate } from './connectorFields';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));
vi.mock('../../../api/request', async original => ({
  ...await original<typeof import('../../../api/request')>(), default: api,
}));
vi.mock('../../../api/customKnowledge', () => ({ getKnowledgeBases: async () => ({ code: 200, data: [] }) }));
vi.mock('react-i18next', () => {
  const t = (key: string) => key;
  return { useTranslation: () => ({ t, i18n: { language: 'en-US' } }) };
});

const l = translations['en-US'];
const root = '/v1/knowledge/connectors';
const source: Connector = {
  id: 'a'.repeat(32), name: 'Gateway manual', description: 'Service errors', version: 2, type: 'HTTP_JSON',
  endpoint: 'https://docs.example.com/query', auth: 'BEARER', secretConfigured: true, enabled: false,
  automatic: false, terms: [], trialPassed: false,
};
const item = `${root}/${source.id}`;
const ok = <T,>(data: T) => ({ code: 200, data });
const button = (name: string | RegExp) => screen.getByRole('button', { name }) as HTMLButtonElement;
const change = (name: string, value: string) => fireEvent.change(screen.getByLabelText(name), { target: { value } });
const click = (name: string | RegExp) => fireEvent.click(button(name));
function attest() {
  fireEvent.click(screen.getByLabelText(l.shared));
  fireEvent.click(screen.getByLabelText(l.model));
}
async function open(existing = true, row = source) {
  api.get.mockResolvedValueOnce(ok(existing ? [row] : [])).mockResolvedValue(ok([]));
  render(<ConfigProvider theme={{ token: { motion: false } }}><ConnectorManager /></ConfigProvider>);
  const opener = button(l.title);
  opener.focus();
  expect(api.get).not.toHaveBeenCalled();
  fireEvent.click(opener);
  await screen.findByText(existing ? source.name : l.empty);
  expect(api.get).toHaveBeenCalledWith(root, { signal: expect.any(AbortSignal) });
  click(existing ? /Gateway manual/ : l.add);
  return opener;
}

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('external knowledge connections', () => {
  it('protects edits and credentials on back and drawer close', async () => {
    await open();
    click(l.rotate);
    change(l.secret, 'fixture-secret');
    click('common.back');
    const prompt = await screen.findByText('script.unsavedBody');
    fireEvent.click(within(prompt.closest<HTMLElement>('[role=dialog]')!).getByRole('button', { name: 'common.cancel' }));
    await waitFor(() => expect(screen.queryByText('script.unsavedBody')).toBeNull());
    expect((screen.getByLabelText(l.secret) as HTMLInputElement).value).toBe('fixture-secret');
    change('knowledge.name', 'Edited');
    click('common.close');
    fireEvent.click(await screen.findByRole('button', { name: 'script.discard' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(api.put).not.toHaveBeenCalled();
  });

  it('returns focus when Escape interrupts the drawer opening before the list loads', async () => {
    api.get.mockReturnValue(new Promise(() => {}));
    render(<ConnectorManager />);
    const opener = button(l.title);
    opener.focus();
    fireEvent.click(opener);
    const close = button('common.close');
    close.focus();
    fireEvent.keyDown(close, { key: 'Escape', keyCode: 27, which: 27 });
    await waitFor(() => expect(document.activeElement).toBe(opener));
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('wraps both Tab boundaries before leaving the drawer and keeps ordinary Tab navigation native', async () => {
    api.get.mockResolvedValueOnce(ok([source, { ...source, id: 'second', name: 'Final source' }]));
    render(<ConfigProvider theme={{ token: { motion: false } }}><ConnectorManager /></ConfigProvider>);
    click(l.title);
    const last = await screen.findByRole('button', { name: /Final source/ });
    const close = button('common.close');
    close.focus();
    expect(fireEvent.keyDown(close, { key: 'Tab', shiftKey: true })).toBe(false);
    expect(document.activeElement).toBe(last);
    expect(fireEvent.keyDown(last, { key: 'Tab' })).toBe(false);
    expect(document.activeElement).toBe(close);
    expect(fireEvent.keyDown(close, { key: 'Tab' })).toBe(true);
    fireEvent.click(last);
    close.focus();
    fireEvent.keyDown(close, { key: 'Tab', shiftKey: true });
    expect(document.activeElement).toBe(screen.getByLabelText(l.query));
  });

  it('opens from Library on demand and abandons the old owner list when the drawer closes', async () => {
    let finish!: (value: unknown) => void;
    api.get.mockReturnValueOnce(new Promise(resolve => { finish = resolve; })).mockResolvedValueOnce(ok([]));
    render(<ConfigProvider theme={{ token: { motion: false } }}><MemoryRouter initialEntries={['/knowledge']}>
      <KnowledgePage />
    </MemoryRouter></ConfigProvider>);
    expect(screen.getByRole('tab', { name: 'knowledge.sectionLibrary' }).getAttribute('aria-selected')).toBe('true');
    click(l.title);
    await screen.findByRole('dialog', { name: l.title });
    await waitFor(() => expect(api.get).toHaveBeenCalledTimes(1));
    click('common.close');
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(api.get.mock.calls[0][1].signal.aborted).toBe(true);
    click(l.title);
    await screen.findByText(l.empty);
    await act(async () => finish(ok([source])));
    expect(screen.queryByText(source.name)).toBeNull();
  });

  it('requires explicit consent and submits only non-default HTTP fields and public constants', async () => {
    api.post.mockResolvedValue(ok({ ...source, auth: 'API_KEY' }));
    await open(false);
    click('common.save');
    const summary = await screen.findByRole('alert');
    await waitFor(() => expect(document.activeElement).toBe(summary));
    fireEvent.click(within(summary).getByText(l.endpoint));
    expect(document.activeElement).toBe(screen.getByLabelText(l.endpoint));
    change('knowledge.name', source.name);
    change(l.endpoint, source.endpoint);
    fireEvent.click(screen.getByText(l.mapping));
    change('query', 'search.text');
    change('items', 'data.rows');
    change('content', 'segments[0].text');
    click(l.addConstant);
    change(`${l.path} 1`, 'filters.collection');
    change(`${l.value} 1`, 'ops-handbook');
    fireEvent.click(screen.getByLabelText('X-API-Key'));
    const secret = screen.getByLabelText(l.secret) as HTMLInputElement;
    expect(secret.type).toBe('password');
    change(l.secret, 'test-only-credential');
    fireEvent.click(screen.getByLabelText(l.shared));
    click('common.save');
    expect(api.post).not.toHaveBeenCalled();
    fireEvent.click(screen.getByLabelText(l.model));
    click('common.save');
    await screen.findByText(l.saved);
    expect(api.post).toHaveBeenCalledExactlyOnceWith(root, {
      type: 'HTTP_JSON', name: source.name, description: '', endpoint: source.endpoint, auth: 'API_KEY',
      secret: 'test-only-credential', sharedDataset: true, modelUse: true,
      mapping: { query: 'search.text', items: 'data.rows', content: 'segments[0].text', constants: { 'filters.collection': 'ops-handbook' } },
    }, { signal: expect.any(AbortSignal) });
    expect(document.body.innerHTML).not.toContain('test-only-credential');
    expect(button('knowledge.enable').disabled).toBe(true);
  });

  it('uses the Dify adapter, forces Bearer and never sends the previous credential or mapping', async () => {
    await open();
    click(l.rotate);
    expect((screen.getByLabelText(l.secret) as HTMLInputElement).value).toBe('');
    change(l.secret, 'old-credential');
    fireEvent.click(screen.getByLabelText('Dify Classic'));
    expect(screen.queryByText(l.mapping)).toBeNull();
    change(l.difyBase, 'https://dify.example.com/api/v1');
    change(l.dataset, 'new-dataset');
    attest();
    click('common.save');
    expect(api.put).not.toHaveBeenCalled();
    api.put.mockResolvedValueOnce(ok({ ...source, version: 3, type: 'DIFY' }));
    change(l.secret, 'replacement');
    click('common.save');
    await screen.findByText(l.saved);
    expect(api.put).toHaveBeenCalledExactlyOnceWith(item, {
      type: 'DIFY', name: source.name, description: source.description, endpoint: 'https://dify.example.com/api/v1',
      datasetId: 'new-dataset', auth: 'BEARER', secret: 'replacement', sharedDataset: true, modelUse: true, version: 2,
    }, { signal: expect.any(AbortSignal) });
  });

  it('distinguishes a probe from an admin trial and enables only manual chat access until revocation', async () => {
    const passed = { ...source, trialPassed: true, lastTrialAt: new Date().toISOString(), latencyMs: 40 };
    const enabled = { ...passed, enabled: true, version: 3 };
    api.post.mockResolvedValueOnce(ok({ connector: source, items: [], truncated: false }))
      .mockResolvedValueOnce(ok({ connector: passed, items: [{ title: 'Entry', snippet: '<img src="not-loaded">', complete: false }], truncated: true }))
      .mockResolvedValueOnce(ok(enabled)).mockResolvedValueOnce(ok({ ...source, version: 4 }));
    await open();
    api.get.mockResolvedValueOnce(ok([{ selection: `${source.id}:3`, name: source.name, queryIds: ['dns'] }]));
    click(l.test);
    await screen.findByText(l.testPassed);
    expect(button('knowledge.enable').disabled).toBe(true);
    expect(api.post).toHaveBeenCalledWith(`${item}/test`, { version: 2 }, expect.anything());
    change(l.query, 'gateway 502');
    click(l.try);
    await screen.findByText('<img src="not-loaded">');
    expect(document.querySelector('img[src="not-loaded"]')).toBeNull();
    expect(screen.getByText(l.truncated)).toBeTruthy();
    expect(api.post).toHaveBeenCalledWith(`${item}/try`, { version: 2, query: 'gateway 502' }, expect.anything());
    expect(screen.getByText(l.chatChoice)).toBeTruthy();
    click('knowledge.enable');
    await screen.findByText(l.manual);
    expect(screen.queryByText('Entry')).toBeNull();
    expect(api.post).toHaveBeenCalledWith(`${item}/enable`, { version: 2 }, expect.anything());
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(screen.queryByText(l.clearLegacy)).toBeNull();
    const disable = await screen.findByRole('button', { name: 'knowledge.disable' });
    expect(disable).toHaveProperty('disabled', false);
    fireEvent.click(disable);
    await screen.findByText(l.trialRequired);
    expect(api.post).toHaveBeenLastCalledWith(`${item}/disable`, { version: 3 }, expect.anything());
    expect(api.post).toHaveBeenCalledTimes(4);
    expect(api.get).toHaveBeenCalledWith(`${root}/available`, { signal: expect.any(AbortSignal) });
  });

  it('treats saved rules as inactive and clears them once without echoing their terms or changing manual access', async () => {
    const legacy = { ...source, enabled: true, automatic: true, terms: ['obsolete-private-term'], version: 7 };
    await open(true, legacy);
    expect(screen.getByText(l.manual)).toBeTruthy();
    expect(screen.getByText(l.legacyHint)).toBeTruthy();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(document.body.innerHTML).not.toContain('obsolete-private-term');
    expect(api.post).not.toHaveBeenCalled();
    api.get.mockResolvedValueOnce(ok([{ selection: `${source.id}:8`, name: source.name, queryIds: ['dns'] }]));
    api.post.mockResolvedValueOnce(ok({ ...source, enabled: true, version: 8 }));
    click(l.clearLegacy);
    await waitFor(() => expect(screen.queryByText(l.legacyHint)).toBeNull());
    expect(api.post).toHaveBeenCalledExactlyOnceWith(`${item}/automatic`, { version: 7, automatic: false, terms: [] },
      { signal: expect.any(AbortSignal) });
    expect(screen.queryByText(l.clearLegacy)).toBeNull();
    expect(screen.getByText(l.manual)).toBeTruthy();
    expect(button('knowledge.disable').disabled).toBe(false);
    api.post.mockResolvedValueOnce(ok({ ...source, version: 9 }));
    click('knowledge.disable');
    await screen.findByText(l.trialRequired);
    expect(api.post).toHaveBeenLastCalledWith(`${item}/disable`, { version: 8 }, expect.anything());
  });

  it('flags an enabled version without any selectable chat query even if it has old terms', async () => {
    const passed = { ...source, trialPassed: true, lastTrialAt: new Date().toISOString() };
    await open(true, passed);
    api.get.mockResolvedValueOnce(ok([{ selection: `${source.id}:3`, name: source.name, terms: ['dns'] }]));
    api.post.mockResolvedValueOnce(ok({ ...passed, enabled: true, version: 3 }));
    click('knowledge.enable');
    await screen.findByRole('button', { name: 'common.refresh' });
    expect(screen.getByRole('status').textContent).toContain(l.unavailable);
    expect(api.post).toHaveBeenCalledOnce();
  });

  it('refreshes conflicts without silently applying an edit to a new revision', async () => {
    await open();
    api.put.mockResolvedValue({ code: 409, errorCode: 'EXTERNAL_VERSION_CONFLICT', message: 'do not print' });
    api.get.mockResolvedValueOnce(ok([{ ...source, version: 7, name: 'Latest manual' }]));
    click(l.rotate);
    change('knowledge.name', 'My draft');
    attest();
    click('common.save');
    await screen.findByText(l.conflict);
    expect(api.put.mock.calls[0][1]).not.toHaveProperty('secret');
    expect(screen.getByDisplayValue('My draft')).toBeTruthy();
    expect(button('common.save').disabled).toBe(true);
    expect(screen.queryByText('do not print')).toBeNull();
    click(l.discard);
    expect(screen.getByText('Latest manual')).toBeTruthy();
    expect(api.put).toHaveBeenCalledTimes(1);
  });

  it('clears failed rotations and requires a replacement before retrying the draft', async () => {
    await open();
    api.get.mockResolvedValueOnce(ok([source]));
    api.put.mockResolvedValueOnce({ code: 400, errorCode: 'EXTERNAL_INVALID_SECRET', message: 'echo-not-allowed' })
      .mockResolvedValueOnce(ok({ ...source, version: 3 }));
    click(l.rotate);
    change('knowledge.name', 'Updated manual');
    change(l.secret, 'echo-not-allowed');
    attest();
    click('common.save');
    await screen.findByText(l.invalidSecret);
    expect(document.body.innerHTML).not.toContain('echo-not-allowed');
    expect((screen.getByLabelText(l.secret) as HTMLInputElement).value).toBe('');
    fireEvent.click(await screen.findByRole('button', { name: 'common.save' }));
    await screen.findByRole('alert');
    expect(api.put).toHaveBeenCalledTimes(1);
    change(l.secret, 'new-service-key');
    click('common.save');
    await screen.findByText(l.saved);
    expect(api.put).toHaveBeenLastCalledWith(item, expect.objectContaining({
      name: 'Updated manual', secret: 'new-service-key', version: 2,
    }), expect.anything());
  });

  it('drops the owner draft and cancels a pending save when the session changes', async () => {
    await open();
    api.put.mockReturnValueOnce(new Promise(() => {}));
    click(l.rotate);
    attest();
    click('common.save');
    const signal = api.put.mock.calls[0][2].signal;
    click('common.close');
    expect(signal.aborted).toBe(false);
    expect(screen.getByLabelText('knowledge.name')).toBeTruthy();
    act(() => clearSession());
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(signal.aborted).toBe(true);
    expect(api.get).toHaveBeenCalledTimes(1);
  });

  it('expires old trials, shows successful zero hits separately and clears the preview on query changes', async () => {
    const expired = { ...source, trialPassed: true, lastTrialAt: new Date(Date.now() - 31 * 60_000).toISOString() };
    api.post.mockResolvedValueOnce(ok({ connector: { ...expired, lastTrialAt: new Date().toISOString() }, items: [], truncated: false }));
    await open(true, expired);
    expect(button('knowledge.enable').disabled).toBe(true);
    change(l.query, 'gateway');
    click(l.try);
    await screen.findByText(l.emptyTrial);
    expect(button('knowledge.enable').disabled).toBe(false);
    change(l.query, '502');
    expect(screen.queryByText(l.emptyTrial)).toBeNull();
    expect(api.post).toHaveBeenCalledTimes(1);
  });

  it('ignores cancelled results, reconciles failed trials, and returns focus on Escape', async () => {
    const opener = await open();
    let finish!: (value: unknown) => void;
    api.post.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockRejectedValueOnce({ response: { data: { code: 502, errorCode: 'EXTERNAL_AUTH_FAILED', message: 'private response' } } });
    api.get.mockResolvedValue(ok([source]));
    change(l.query, 'test');
    click(l.try);
    click('common.cancel');
    await screen.findByText(l.cancelled);
    expect(api.post.mock.calls[0][2].signal.aborted).toBe(true);
    await act(async () => finish(ok({ connector: source, items: [{ title: 'Late match' }] })));
    expect(screen.queryByText('Late match')).toBeNull();
    click(l.try);
    await screen.findByText(l.authFailed);
    expect(api.get).toHaveBeenCalledTimes(3);
    expect(screen.queryByText('private response')).toBeNull();
    fireEvent.keyDown(screen.getByLabelText(l.query), { key: 'Escape', keyCode: 27, which: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    await waitFor(() => expect(document.activeElement).toBe(opener));
  });

  it('checks paths, defaults, credential audience and endpoint', () => {
    const draft = { ...initialDraft(source), sharedDataset: true, modelUse: true };
    expect(mappingOf(draft)).toBeUndefined();
    expect(canRetain(draft, source)).toBe(true);
    expect(canRetain({ ...draft, endpoint: `${source.endpoint}/other` }, source)).toBe(false);
    const unsafe = { ...draft, paths: { query: 'topK.query', id: '__proto__.field' },
      constants: [{ id: 1, path: 'filters.key', value: 'credential' }], endpoint: 'https://example.com/?private=1' };
    expect(canRetain(unsafe, source)).toBe(false);
    expect(validate(unsafe, '', false)).toMatchObject({ endpoint: 'endpointHint', secret: 'invalidSecret',
      topK: 'invalidMapping', id: 'invalidMapping', 'path-1': 'invalidMapping', 'value-1': 'constantHint' });
  });

  it('ships all connector strings for each supported language', () => {
    for (const { code } of SUPPORTED_LANGUAGES) {
      expect(Object.keys(translations[code]).sort()).toEqual(Object.keys(l).sort());
      expect(Object.values(translations[code]).every(value => value.trim())).toBe(true);
    }
  });
});
