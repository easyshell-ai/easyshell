import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { EditorView } from '@uiw/react-codemirror';
import { ConfigProvider } from 'antd';
import type { KnowledgeBase, KnowledgeEntry } from '../../api/customKnowledge';
import type { DocumentInput, KnowledgeHit } from '../../api/knowledge';
import { SUPPORTED_LANGUAGES } from '../../i18n/localeResources';
import BlockDialog from './BlockDialog';
import DocumentEditor from './DocumentEditor';
import KnowledgeSearch from './KnowledgeSearch';
import translations from './documentLabels.json';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('../../api/request', async original => ({ ...await original<typeof import('../../api/request')>(), default: api }));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string, options?: { count: number }) => options?.count ? `${key} ${options.count}` : key,
    i18n: { language: 'en-US' } }),
}));

const labels = translations['en-US'];
const base: KnowledgeBase = {
  id: 'kb_1', scope: 'SHARED', ownerUserId: null, name: 'Team', description: null, enabled: true,
  readonly: false, agentKeys: [], entryCount: 1, version: 5, createdAt: null, updatedAt: null,
};
const entry: KnowledgeEntry = {
  id: 'd1', knowledgeBaseId: base.id, title: 'Guide', whenToUse: null, enabled: true, version: 0,
  content: 'One\r\n%%\r\nTwo', sortOrder: 4, createdAt: null, updatedAt: null,
};
const ok = <T,>(data: T) => ({ code: 200, message: '', data });
const preview = (digest: string, title = 'Heading') => ok({
  previewDigest: digest, blockCount: 1, changes: { added: 0, updated: 1, removed: 1, unchanged: 0 },
  blocks: [{ headingPath: ['Guide', title], title, content: 'Line one', lines: [3, 77], ordinal: 1, complete: false }],
});
const local: KnowledgeHit = {
  source: 'LOCAL', blockRef: 'local:d1:7:ab:1', revision: '7', baseId: base.id, documentId: entry.id,
  title: 'Gateway 502', headingPath: ['Guide', 'Gateway 502'], lines: [3, 77], snippet: 'Near the match',
  complete: false, hasNext: true, matched: ['502'],
};
const search = (items: KnowledgeHit[]) => ok({ status: 'HIT', coverage: 'COMPLETE', items });

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('knowledge documents', () => {
  it('uses the persisted split rule, retains CRLF, and compares the draft with a newer revision after conflict', async () => {
    const doc = { entry, mode: 'LINE', headingLevel: 2, delimiter: '%%' };
    api.get.mockResolvedValueOnce(ok(doc)).mockResolvedValueOnce(ok({ ...doc, entry: { ...entry, version: 1, content: 'New body' } }));
    api.post.mockResolvedValueOnce(preview('v0')).mockResolvedValueOnce({ code: 409, errorCode: 'KNOWLEDGE_ENTRY_VERSION_CONFLICT' })
      .mockResolvedValueOnce(preview('v1', 'Updated')).mockResolvedValueOnce(ok(entry));
    const onSaved = vi.fn();
    render(<DocumentEditor target={{ kind: 'edit', base, entryId: entry.id }} bases={[base]} onClose={vi.fn()} onSaved={onSaved} />);
    // Loading the document mounts the editor before the debounced preview starts.
    await screen.findByDisplayValue(entry.title);
    await screen.findByText('Guide / Heading', {}, { timeout: 5000 });
    expect(screen.getByText('Removed: 1')).toBeTruthy();
    expect(screen.getByText(labels.longPreview)).toBeTruthy();
    expect(api.get.mock.calls[0][0]).toBe('/v1/knowledge/bases/kb_1/documents/d1');
    const body = { mode: 'LINE', delimiter: '%%', content: entry.content, entryId: 'd1', expectedVersion: 0 };
    expect(api.post).toHaveBeenCalledWith('/v1/knowledge/bases/kb_1/documents/preview', expect.objectContaining(body), expect.anything());
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await screen.findByText(labels.conflict);
    expect(api.post).toHaveBeenCalledWith('/v1/knowledge/bases/kb_1/documents', expect.objectContaining({ ...body, previewDigest: 'v0' }));
    expect(onSaved).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: labels.latest }));
    await screen.findByText('New body');
    fireEvent.click(screen.getByRole('button', { name: labels.rebase }));
    await screen.findByText('Guide / Updated', {}, { timeout: 5000 });
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(onSaved).toHaveBeenCalledWith(base.id));
    expect(api.post).toHaveBeenLastCalledWith('/v1/knowledge/bases/kb_1/documents',
      expect.objectContaining({ ...body, expectedVersion: 1, previewDigest: 'v1' }));
  });

  it('imports one document with an exact literal, aborts the obsolete preview and only submits the current digest', async () => {
    let resolve!: (result: ReturnType<typeof preview>) => void;
    api.post.mockImplementationOnce(() => new Promise(done => { resolve = done; }))
      .mockResolvedValueOnce(preview('exact')).mockResolvedValueOnce(ok(entry));
    render(<DocumentEditor target={{ kind: 'import', base }} bases={[base]} onClose={vi.fn()} onSaved={vi.fn()} />);
    fireEvent.change(screen.getByLabelText('knowledge.entryTitle'), { target: { value: 'Guide' } });
    const editor = EditorView.findFromDOM(await screen.findByRole('textbox', { name: 'knowledge.importContent' }));
    act(() => editor!.dispatch({ changes: { from: 0, insert: 'A %% B' } }));
    await waitFor(() => expect(api.post).toHaveBeenCalledTimes(1));
    const signal = api.post.mock.calls[0][2].signal;
    fireEvent.mouseDown(screen.getByRole('combobox', { name: labels.rule }));
    fireEvent.click(await screen.findByText(labels.LITERAL));
    fireEvent.change(screen.getByLabelText('knowledge.delimiter'), { target: { value: ' %% ' } });
    expect(signal.aborted).toBe(true);
    expect(screen.getByRole('button', { name: 'knowledge.importMarkdown' }).hasAttribute('disabled')).toBe(true);
    await screen.findByText('Guide / Heading');
    await act(async () => resolve(preview('obsolete', 'Wrong heading')));
    expect(screen.queryByText('Guide / Wrong heading')).toBeNull();
    const request = api.post.mock.calls[1][1] as DocumentInput;
    expect(request).toMatchObject({ delimiter: ' %% ', mode: 'LITERAL', content: 'A %% B' });
    fireEvent.click(screen.getByRole('button', { name: 'knowledge.importMarkdown' }));
    await waitFor(() => expect(api.post).toHaveBeenLastCalledWith('/v1/knowledge/bases/kb_1/documents',
      { ...request, previewDigest: 'exact' }));
  });
});

describe('knowledge test search and reading', () => {
  it('returns keyboard focus to the opener on Escape and cancels pending input', async () => {
    render(<ConfigProvider theme={{ token: { motion: false } }}>
      <KnowledgeSearch bases={[base]} initialBase={base.id} />
    </ConfigProvider>);
    const opener = screen.getByRole('button', { name: labels.search });
    opener.focus();
    fireEvent.click(opener);
    const input = await screen.findByRole('textbox', { name: labels.query });
    await waitFor(() => expect(document.activeElement).toBe(input));
    fireEvent.change(input, { target: { value: 'cancel' } });
    fireEvent.keyDown(input, { key: 'Escape', keyCode: 27, which: 27 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    await waitFor(() => expect(document.activeElement).toBe(opener));
    expect(api.post).not.toHaveBeenCalled();
  });

  it('keeps the selected scope, reads from the beginning, appends windows and navigates without forwarding the cursor', async () => {
    const next = { ...local, title: 'Next', headingPath: ['Guide', 'Next'], content: 'Second block', complete: true,
      blockRef: 'local:d1:7:ab:2', hasPrevious: true, hasNext: false };
    api.post.mockResolvedValue(search([local]));
    api.get.mockResolvedValueOnce(ok({ ...local, content: 'Part one', nextCursor: 'opaque' }))
      .mockResolvedValueOnce(ok({ ...local, content: '\nPart two', complete: true, offset: 8 }))
      .mockResolvedValueOnce(ok(next))
      .mockResolvedValueOnce(ok({ ...local, content: 'Other revision', revision: 8 }));
    render(<KnowledgeSearch bases={[base]} initialBase={base.id} />);
    fireEvent.click(screen.getByRole('button', { name: labels.search }));
    const input = await screen.findByRole('textbox', { name: labels.query });
    fireEvent.change(input, { target: { value: '502' } });
    fireEvent.click(await screen.findByRole('button', { name: 'Read block: Gateway 502' }));
    expect(api.post).toHaveBeenCalledWith('/v1/knowledge/retrieve', { query: '502', baseId: base.id, limit: 10 }, expect.anything());
    const dialog = within((await screen.findByText(labels.read, { selector: '.ant-modal-title' })).closest<HTMLElement>('[role=dialog]')!);
    fireEvent.click(await dialog.findByRole('button', { name: labels.more }));
    expect((await dialog.findByText('Part one Part two')).textContent).toBe('Part one\nPart two');
    expect(api.get).toHaveBeenLastCalledWith('/v1/knowledge/blocks/local%3Ad1%3A7%3Aab%3A1',
      expect.objectContaining({ params: { direction: 'CURRENT', cursor: 'opaque', baseId: base.id } }));
    fireEvent.click(dialog.getByRole('button', { name: labels.next }));
    await dialog.findByText('Second block');
    expect(api.get.mock.calls[2][1].params).toEqual({ direction: 'NEXT', baseId: base.id, cursor: undefined });
    fireEvent.click(dialog.getByRole('button', { name: labels.previous }));
    await dialog.findByText(labels.stale);
    expect(api.get.mock.calls[3][1].params.direction).toBe('PREVIOUS');
    expect(screen.queryByText('Other revision')).toBeNull();
    expect((input as HTMLInputElement).value).toBe('502');
  });

  it('cancels fast searches and distinguishes unavailable, empty and partial coverage with grouped experience details', async () => {
    const repair = { ...local, source: 'experience', blockRef: 'experience:repair:22:v', title: 'Restore',
      baseId: undefined, documentId: undefined, eventRef: 'ops:22', experienceKind: 'repair',
      status: 'HIT', repairStatus: 'VERIFIED', verification: 'ORIGINAL_HOST_ONLY', verifiedHostIds: ['web-3'], operatedBy: 44,
      verifiedAt: '2026-11-29T10:00:00Z', generation: 6, sampleRunIds: [12, 13], hasNext: false, headingPath: undefined };
    const chat = { ...repair, title: 'Observation', blockRef: 'experience:chat:22:v', experienceKind: 'chat', verification: 'UNVERIFIED' };
    let resolve!: (value: unknown) => void;
    api.post.mockImplementationOnce(() => new Promise(done => { resolve = done; }))
      .mockResolvedValueOnce(ok({ status: 'UNAVAILABLE', coverage: 'UNAVAILABLE', items: [] }))
      .mockResolvedValueOnce(ok({ status: 'NO_MATCH', coverage: 'COMPLETE', items: [] }))
      .mockResolvedValueOnce(ok({ status: 'HIT', coverage: 'PARTIAL', items: [repair, chat],
        sources: [{ source: 'local', coverage: 'UNAVAILABLE' }] }));
    api.get.mockResolvedValue(ok({ ...repair, content: 'Retest data', complete: true }));
    render(<MemoryRouter><KnowledgeSearch bases={[base]} /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: labels.search }));
    const input = await screen.findByRole('textbox', { name: labels.query });
    const change = (value: string) => fireEvent.change(input, { target: { value } });
    change('old');
    await waitFor(() => expect(api.post).toHaveBeenCalledTimes(1));
    change('disabled');
    expect(api.post.mock.calls[0][2].signal.aborted).toBe(true);
    await screen.findByText(labels.unavailable, { selector: '.ant-alert-title' });
    await act(async () => resolve(search([local])));
    expect(screen.queryByText('Near the match')).toBeNull();
    expect(screen.queryByText(labels.empty)).toBeNull();
    change('nothing');
    await screen.findByText(labels.empty, { selector: '.ant-typography' });
    change('repair');
    await screen.findByText(labels.partial, { selector: '.ant-alert-title' });
    expect(api.post.mock.calls.at(-1)?.[1].baseId).toBeUndefined();
    expect(screen.getAllByRole('article')).toHaveLength(1);
    expect(screen.getByText(labels.verified)).toBeTruthy();
    expect(screen.getByText(labels.unverified)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Read block: Restore' }));
    expect(await screen.findByText('web-3 · Host generation 6')).toBeTruthy();
    expect(screen.getByText('#44')).toBeTruthy();
    expect(screen.getByText('#12, #13')).toBeTruthy();
    expect(screen.getByRole('link').getAttribute('href')).toContain('incident=22');
  });

  it('requires explicit navigation to the latest document when a referenced revision expired', async () => {
    api.get.mockResolvedValueOnce(ok({ status: 'UNAVAILABLE', reason: 'VERSION_UNAVAILABLE', documentId: 'd1',
      baseId: base.id, latestRevision: '8' })).mockResolvedValueOnce(ok({ ...entry, version: 8, content: 'Current edition' }));
    render(<BlockDialog target={local} onClose={vi.fn()} />);
    await screen.findByText(labels.stale);
    expect(api.get).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: labels.latest }));
    await screen.findByText('Current edition');
    expect(api.get.mock.calls[1][0]).toBe('/v1/knowledge/bases/kb_1/entries/d1');
  });

  it('ships the same document labels for all supported languages', () => {
    for (const { code } of SUPPORTED_LANGUAGES) {
      expect(Object.keys(translations[code]).sort()).toEqual(Object.keys(labels).sort());
      expect(Object.values(translations[code]).every(value => value.trim())).toBe(true);
    }
    expect(new Set(Object.values(translations).map(item => item.search)).size).toBeGreaterThanOrEqual(9);
  });
});
