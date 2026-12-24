import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render as renderPage, screen, waitFor, within } from '@testing-library/react';
import { BrowserRouter } from 'react-router-dom';
import { ConfigProvider, Modal } from 'antd';
import { EditorView } from '@uiw/react-codemirror';
import type { ReactElement } from 'react';
import KnowledgePage from '.';
import {
  getKnowledgeBases,
  getKnowledgeEntries,
  getKnowledgeEntry,
  importKnowledgeEntries,
  previewKnowledgeImport,
  type KnowledgeBase,
  type KnowledgeEntry,
} from '../../api/customKnowledge';
import { previewKnowledgeDocument, saveKnowledgeDocument } from '../../api/knowledge';
import { getAgentDefaults } from '../../api/agent';
import { listOpsExperiences } from '../../api/aiOps';
import * as extensions from '../../api/extensions';
import { confirmSkillUpdate, getSkillHistory, getSkillSnapshot, previewSkillUpdate, setSkillPublication, updateSkill } from '../../api/skillLifecycle';
import skillLabels from './skillLabels.json';
import { SUPPORTED_LANGUAGES } from '../../i18n/localeResources';
import { getExperienceGeneration, getMemoryList, rebuildMemoryIndex, setExperiencePinned, startExperienceGeneration } from '../../api/memory';
import { getSopList } from '../../api/sop';
import type { AiSessionSummary, AiSopTemplate } from '../../types';

vi.mock('react-i18next', () => {
  const t = (key: string) => key;
  return { useTranslation: () => ({ t, i18n: { language: 'en-US' } }) };
});
vi.mock('../../api/customKnowledge', () => ({
  getKnowledgeBases: vi.fn(),
  getKnowledgeEntries: vi.fn(),
  getKnowledgeEntry: vi.fn(),
  createKnowledgeBase: vi.fn(),
  updateKnowledgeBase: vi.fn(),
  deleteKnowledgeBase: vi.fn(),
  createKnowledgeEntry: vi.fn(),
  updateKnowledgeEntry: vi.fn(),
  deleteKnowledgeEntry: vi.fn(),
  importKnowledgeEntries: vi.fn(),
  previewKnowledgeImport: vi.fn(),
}));
vi.mock('../../api/knowledge', () => ({
  getKnowledgeDocument: vi.fn(), previewKnowledgeDocument: vi.fn(), saveKnowledgeDocument: vi.fn(),
  retrieveKnowledge: vi.fn(), readKnowledgeBlock: vi.fn(),
}));
vi.mock('../../api/agent', () => ({ getAgentDefaults: vi.fn() }));
vi.mock('../../api/aiOps', () => ({ listOpsExperiences: vi.fn() }));
vi.mock('../../api/extensions', () => ({
  getExtensions: vi.fn(), installSkill: vi.fn(),
  prepareSkillDraft: vi.fn(), previewSkillImport: vi.fn(), importSkill: vi.fn(), publishSkill: vi.fn(),
  getMcpTools: vi.fn(), getMcpActivity: vi.fn(), recoverMcpLookup: vi.fn(), runMcpLookup: vi.fn(), installMcp: vi.fn(),
  discoverMcpTools: vi.fn(), setMcpToolEnabled: vi.fn(), setExtensionEnabled: vi.fn(),
}));
vi.mock('../../api/skillLifecycle', () => ({
  updateSkill: vi.fn(), setSkillPublication: vi.fn(), getSkillHistory: vi.fn(), getSkillSnapshot: vi.fn(),
  previewSkillUpdate: vi.fn(), confirmSkillUpdate: vi.fn(),
}));
vi.mock('../../api/memory', () => ({
  getExperienceGeneration: vi.fn(), getMemoryList: vi.fn(), deleteMemory: vi.fn(), startExperienceGeneration: vi.fn(),
  rebuildMemoryIndex: vi.fn(), setExperiencePinned: vi.fn(), isGeneratingExperience: (state: string) => ['QUEUED', 'RUNNING'].includes(state),
}));
vi.mock('../../api/sop', () => ({ getSopList: vi.fn(), deleteSop: vi.fn() }));

const response = <T,>(data: T) => ({ code: 200, message: '', data });
const render = (component: ReactElement) => renderPage(<BrowserRouter>{component}</BrowserRouter>);
const labels = skillLabels['en-US'];
async function editorFor(label = 'knowledge.skillContent') {
  const view = EditorView.findFromDOM(await screen.findByLabelText(label, { selector: '.cm-content' }, { timeout: 5000 }));
  if (!view) throw new Error('No document editor');
  return view;
}
async function setMarkdown(insert: string, label = 'knowledge.markdown') {
  const view = await editorFor(label);
  act(() => view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert } }));
}

function escape(element: Element) {
  fireEvent.keyDown(element, { key: 'Escape', keyCode: 27, which: 27 });
}

function discardPrompt() {
  return vi.spyOn(Modal, 'confirm').mockImplementation(() => ({ destroy: vi.fn(), update: vi.fn() }));
}

function previewDocument() {
  vi.mocked(previewKnowledgeDocument).mockImplementation(async (_, draft) => response({
    previewDigest: 'reviewed', blockCount: 1, changes: { added: 1, updated: 0, removed: 0, unchanged: 0 },
    blocks: [{ title: draft.title, headingPath: [draft.title], ordinal: 1, lines: [1, 2], content: draft.content, complete: true }],
  }));
}

const systemBase: KnowledgeBase = {
  id: 'kb_system_platform', scope: 'SYSTEM', ownerUserId: null, name: 'EasyShell Platform Guide',
  description: 'English reference', enabled: true, readonly: true, agentKeys: [], entryCount: 1,
  version: 0, createdAt: null, updatedAt: null,
};
const userBase: KnowledgeBase = {
  ...systemBase, id: 'kb_user', scope: 'SHARED', ownerUserId: null, name: 'Team runbook',
  description: 'Operations notes', readonly: false, agentKeys: ['operations'], entryCount: 0,
};
const systemEntry: KnowledgeEntry = {
  id: 'kbe_system', knowledgeBaseId: systemBase.id, title: 'Workflow authoring',
  whenToUse: 'When creating a workflow', content: '# Workflow\nUse validate then save.',
  enabled: true, sortOrder: 0, version: 0, createdAt: null, updatedAt: null,
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({
      matches: false,
      addListener() {}, removeListener() {},
      addEventListener() {}, removeEventListener() {},
    }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  Object.defineProperty(Range.prototype, 'getClientRects', { configurable: true, value: () => [] });
  Object.defineProperty(Range.prototype, 'getBoundingClientRect', { configurable: true, value: () => new DOMRect() });
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.resetAllMocks(); sessionStorage.clear(); window.history.replaceState(null, '', '/knowledge'); });

describe('knowledge base page', () => {
  it('keeps a document draft on cancelled discard and closes directly after undo', async () => {
    const confirm = discardPrompt();
    window.history.replaceState(null, '', `/knowledge?base=${userBase.id}`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    render(<ConfigProvider theme={{ token: { motion: false } }}><KnowledgePage /></ConfigProvider>);
    fireEvent.click(await screen.findByRole('button', { name: 'New document' }));
    await setMarkdown('Keep this draft');
    const editor = await editorFor('knowledge.markdown');
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    expect(confirm).toHaveBeenCalledOnce();
    act(() => confirm.mock.calls[0][0].onCancel?.());
    expect(editor.state.doc.toString()).toBe('Keep this draft');
    await setMarkdown('');
    fireEvent.click(screen.getByRole('button', { name: 'common.cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(confirm).toHaveBeenCalledOnce();
    expect(saveKnowledgeDocument).not.toHaveBeenCalled();
  });

  it('discards late pages after returning to the same base and rejects rows from another base', async () => {
    let finish!: (value: Awaited<ReturnType<typeof getKnowledgeEntries>>) => void;
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
    const page = { items: [systemEntry], page: 0, size: 50, total: 1, totalPages: 1 };
    vi.mocked(getKnowledgeEntries).mockReturnValueOnce(new Promise(done => { finish = done; }))
      .mockResolvedValueOnce(response(page))
      .mockResolvedValueOnce(response({ ...page, items: [{ ...systemEntry, title: 'Current guide' }] }));
    render(<KnowledgePage />);
    fireEvent.click(await screen.findByText(userBase.name));
    await screen.findByText('knowledge.loadFailed');
    expect(screen.queryByText(systemEntry.title)).toBeNull();
    fireEvent.click(screen.getByText(systemBase.name));
    await screen.findByText('Current guide');
    await act(async () => finish(response(page)));
    expect(screen.getByText('Current guide')).toBeTruthy();
    expect(screen.queryByText(systemEntry.title)).toBeNull();
    expect(getKnowledgeBases).toHaveBeenCalledTimes(1);
    expect(getKnowledgeEntries).toHaveBeenCalledTimes(3);
  });

  it('does not reopen the previous library or reload its pages after a late document save', async () => {
    window.history.replaceState(null, '', `/knowledge?base=${userBase.id}`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    let finish!: (value: Awaited<ReturnType<typeof saveKnowledgeDocument>>) => void;
    vi.mocked(saveKnowledgeDocument).mockReturnValueOnce(new Promise(done => { finish = done; }));
    previewDocument();
    render(<KnowledgePage />);
    fireEvent.click(await screen.findByRole('button', { name: 'New document' }));
    fireEvent.change(await screen.findByLabelText('knowledge.entryTitle'), { target: { value: 'Draft' } });
    await setMarkdown('Content');
    fireEvent.click(screen.getByRole('radio', { name: 'Block preview' }));
    await screen.findByText('Lines 1–2');
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));
    await waitFor(() => expect(saveKnowledgeDocument).toHaveBeenCalledTimes(1));
    act(() => {
      window.history.pushState(null, '', `/knowledge?base=${systemBase.id}`);
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    await screen.findByText('knowledge.systemReadonly');
    await act(async () => finish(response({ ...systemEntry, knowledgeBaseId: userBase.id })));
    expect(screen.getByText('knowledge.systemReadonly')).toBeTruthy();
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(getKnowledgeBases).toHaveBeenCalledTimes(1);
    expect(getKnowledgeEntries).toHaveBeenCalledTimes(2);
  });

  it('shows the English system base as read-only with its entries', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [systemEntry], page: 0, size: 50, total: 1, totalPages: 1 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [{ key: 'operations', displayName: 'Operations', systemPrompt: '', modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true }],
      defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));

    render(<KnowledgePage />);

    expect((await screen.findAllByText('EasyShell Platform Guide')).length).toBeGreaterThan(0);
    expect(await screen.findByText('When creating a workflow')).toBeTruthy();
    expect(screen.getByText('knowledge.systemReadonly')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'New document' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'knowledge.importMarkdown' })).toBeNull();
  });

  it('creates a Markdown entry in an owner base', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [{ key: 'operations', displayName: 'Operations', systemPrompt: '', modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true }],
      defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));
    previewDocument();
    vi.mocked(saveKnowledgeDocument).mockResolvedValue(response({
      ...systemEntry, id: 'kbe_new', knowledgeBaseId: userBase.id, title: 'Host onboarding',
      whenToUse: 'When adding a host', content: '# Host\nUse addHost.',
    }));

    render(<KnowledgePage />);
    fireEvent.click(await screen.findByRole('button', { name: 'New document' }));
    fireEvent.change(await screen.findByLabelText('knowledge.entryTitle'), { target: { value: 'Host onboarding' } });
    fireEvent.change(screen.getByLabelText('knowledge.whenToUse'), { target: { value: 'When adding a host' } });
    await setMarkdown('# Host\nUse addHost.');
    expect(await screen.findByRole('heading', { name: 'Host' })).toBeTruthy();
    fireEvent.click(screen.getByRole('radio', { name: 'Block preview' }));
    await screen.findByText('Lines 1–2');
    fireEvent.click(screen.getByRole('button', { name: 'common.save' }));

    await waitFor(() => expect(saveKnowledgeDocument).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      title: 'Host onboarding', content: '# Host\nUse addHost.', mode: 'MARKDOWN', headingLevel: 2, previewDigest: 'reviewed',
    })));
  });

  it('opens the accessible library named in a notebook copy link', async () => {
    window.history.replaceState(null, '', `/knowledge?base=${encodeURIComponent(userBase.id)}`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));

    render(<KnowledgePage />);

    await waitFor(() => expect(getKnowledgeEntries).toHaveBeenCalledExactlyOnceWith(userBase.id, 0, 50, undefined));
  });

  it('opens a system article outside the visible page and follows another article link', async () => {
    const guide = {
      ...systemEntry, id: 'kbe_system_rule_clusters', title: 'Rule clusters and smart classification',
      content: 'Choose a rule template and preview the result.',
    };
    window.history.replaceState(null, '', `/knowledge?base=${systemBase.id}&entry=${guide.id}`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({
      items: [systemEntry], page: 0, size: 1, total: 2, totalPages: 2,
    }));
    vi.mocked(getKnowledgeEntry).mockResolvedValueOnce(response(guide)).mockResolvedValueOnce(response(systemEntry));
    render(<KnowledgePage />);
    const dialog = await screen.findByRole('dialog', { name: guide.title });
    expect(within(dialog).getByText(guide.content)).toBeTruthy();
    expect(within(dialog).queryByRole('textbox')).toBeNull();
    act(() => {
      window.history.pushState(null, '', `/knowledge?base=${systemBase.id}&entry=${systemEntry.id}`);
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    expect(await screen.findByRole('dialog', { name: systemEntry.title })).toBeTruthy();
  });

  it('shows an unavailable linked article without opening a different entry', async () => {
    window.history.replaceState(null, '', `/knowledge?base=${systemBase.id}&entry=unavailable`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [systemEntry], page: 0, size: 50, total: 1, totalPages: 1 }));
    vi.mocked(getKnowledgeEntry).mockRejectedValue(new Error('not found'));
    render(<KnowledgePage />);
    expect(await screen.findByText('knowledge.linkUnavailable')).toBeTruthy();
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('never opens a newer article in place of a referenced revision without an explicit choice', async () => {
    window.history.replaceState(null, '', `/knowledge?base=${systemBase.id}&entry=${systemEntry.id}&revision=0`);
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getKnowledgeEntry).mockResolvedValue(response({ ...systemEntry, version: 1 }));
    render(<KnowledgePage />);
    const latest = await screen.findByRole('button', { name: 'View latest version' });
    expect(screen.queryByRole('dialog')).toBeNull();
    fireEvent.click(latest);
    const dialog = await screen.findByRole('dialog', { name: systemEntry.title });
    expect(within(dialog).getByText('Version 1')).toBeTruthy();
  });

  it('previews custom-delimiter blocks before importing Markdown', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));
    vi.mocked(importKnowledgeEntries).mockResolvedValue(response([]));
    vi.mocked(previewKnowledgeImport).mockResolvedValue(response([{ title: 'Preview from server', content: 'body', whenToUse: null }]));

    render(<KnowledgePage />);
    fireEvent.click(await screen.findByRole('button', { name: /knowledge.importMarkdown/ }));
    fireEvent.click(await screen.findByRole('radio', { name: 'Separate entries (legacy)' }));
    fireEvent.change(screen.getByLabelText('knowledge.delimiter'), { target: { value: '%%' } });
    await setMarkdown('## Host\nUse addHost.%%Cluster\nUse cluster tools.', 'knowledge.importContent');
    expect(await screen.findByText('Preview from server')).toBeTruthy();
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'knowledge.importMarkdown' }));

    await waitFor(() => expect(importKnowledgeEntries).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      delimiter: '%%', content: expect.stringContaining('## Host'),
    })));
  });
});

const skill: extensions.Extension = {
  id: 'skill/example', kind: 'SKILL', name: 'example', enabled: true, approvalMode: 'EACH_CALL',
  revision: 1, sourceUrl: null, definitionJson: JSON.stringify({ description: 'Reviewable description', content: '# Actual Skill body',
    files: { 'references/checks.md': '<img src="https://example.com/beacon">' } }),
};
const metadata = { revision: 1, version: '1.0', digest: 'reviewed-version', createdAt: '2026-12-01T00:00:00Z' };

const connection: extensions.Extension = {
  ...skill, id: 'connection', kind: 'MCP', name: 'Read-only catalog', sourceUrl: 'https://example.com/mcp', definitionJson: null,
};

const tool = { name: 'status', description: 'Current status', inputSchema: '{}', digest: 'reviewed-digest', enabled: true, eligible: true };
const memory = {
  id: 42, sessionId: 'chat-42', summary: 'Original summary', hostsInvolved: '', tags: 'notes',
  createdAt: '2026-12-01T00:00:00Z',
} as AiSessionSummary;
const procedure = {
  id: 42, title: 'Legacy procedure', description: 'Original description', triggerPattern: 'Legacy trigger',
  createdAt: '2026-12-02T00:00:00Z',
  stepsJson: JSON.stringify({
    steps: [{ index: 1, description: 'Compare the baseline', agent: 'explore', tools: ['listHosts'] }],
    estimated_risk: 'MEDIUM',
  }),
} as AiSopTemplate;

function visit(section: string, procedures: AiSopTemplate[] = [], currentSkill = skill) {
  vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
  vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
  vi.mocked(getAgentDefaults).mockResolvedValue(response({ slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true }));
  const { description, version } = JSON.parse(currentSkill.definitionJson!);
  const summary = { ...currentSkill, definitionJson: JSON.stringify({ description, version }) };
  vi.mocked(extensions.getExtensions).mockResolvedValue(response([summary, connection]));
  vi.mocked(getSkillSnapshot).mockResolvedValue(response({
    revision: { ...metadata, revision: currentSkill.revision, version: version ?? null },
    definitionJson: currentSkill.definitionJson!,
  }));
  vi.mocked(getExperienceGeneration).mockResolvedValue(response(null));
  vi.mocked(getMemoryList).mockResolvedValue(response({ content: [memory] } as Awaited<ReturnType<typeof getMemoryList>>['data']));
  vi.mocked(getSopList).mockResolvedValue(response({
    content: procedures, totalElements: procedures.length, totalPages: procedures.length ? 1 : 0, size: 100, number: 0,
  }));
  window.history.replaceState(null, '', `/knowledge?section=${section}`);
  render(<KnowledgePage />);
}

describe('knowledge workspace', () => {
  it('provides the package controls and execution guidance in every supported language', () => {
    for (const { code } of SUPPORTED_LANGUAGES) {
      expect(Object.keys(skillLabels[code]).sort()).toEqual(Object.keys(labels).sort());
      expect(Object.values(skillLabels[code]).every(text => text.trim())).toBe(true);
    }
  });

  it('shows shared Skill actions without an account access settings entry', async () => {
    visit('skills');

    await screen.findByText('Reviewable description');
    expect(getSkillSnapshot).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    const body = await editorFor();
    expect(getSkillSnapshot).toHaveBeenCalledExactlyOnceWith(skill.id, skill.revision);
    expect(body.state.doc.toString()).toBe('# Actual Skill body');
    expect(body.state.readOnly).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'references' }));
    expect(screen.queryByRole('button', { name: 'references/checks.md' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'references' }));
    fireEvent.click(screen.getByRole('button', { name: 'references/checks.md' }));
    expect((await editorFor('references/checks.md')).state.doc.toString()).toBe('<img src="https://example.com/beacon">');
    expect(screen.getByText(`@skill:${skill.id}#references/checks.md`)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'knowledge.preview' }));
    expect(document.querySelector('img[src="https://example.com/beacon"]')).toBeNull();
    expect(screen.getByRole('link', { name: 'knowledge.openSkillInChat' }).getAttribute('href')).toBe('/ai/chat?skill=skill%2Fexample');
    expect(screen.queryByRole('button', { name: 'knowledge.manageAccess' })).toBeNull();
    expect(screen.getByRole('button', { name: 'knowledge.skillHistory' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'knowledge.skillUpdate' })).toBeTruthy();
  });

  it('rejects an unpinned snapshot, retries and drops late results when the list advances', async () => {
    visit('skills');
    const next = { ...metadata, revision: 2 };
    let finish!: (result: Awaited<ReturnType<typeof getSkillSnapshot>>) => void;
    vi.mocked(getSkillSnapshot)
      .mockResolvedValueOnce(response({ revision: next, definitionJson: skill.definitionJson! }))
      .mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce(response({ revision: next, definitionJson: JSON.stringify({ content: 'Pinned replacement', files: {} }) }));
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    await screen.findByText('knowledge.skillBodyUnavailable');
    expect(screen.getByRole('button', { name: 'knowledge.skillUpdate' }).hasAttribute('disabled')).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'common.retry' }));
    await screen.findByText('common.loading');
    vi.mocked(extensions.getExtensions).mockResolvedValue(response([{ ...skill, revision: 2, definitionJson: '{}' }]));
    fireEvent.click(screen.getByRole('button', { name: 'common.refresh' }));
    const body = await editorFor();
    expect(getSkillSnapshot).toHaveBeenLastCalledWith(skill.id, 2);
    expect(body.state.doc.toString()).toBe('Pinned replacement');
    await act(async () => finish(response({ revision: metadata, definitionJson: skill.definitionJson! })));
    expect((await editorFor()).state.doc.toString()).toBe('Pinned replacement');
    expect(screen.queryByRole('button', { name: 'references/checks.md' })).toBeNull();
  });

  it('does not prompt for a cancelled file operation, preview or reverted metadata', async () => {
    const confirm = discardPrompt();
    visit('skills');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.newSkill' }));
    const dialog = await screen.findByRole('dialog', { name: 'knowledge.editSkillDraft' });
    const editor = within(dialog);
    fireEvent.click(await editor.findByRole('button', { name: labels.add }));
    const path = await screen.findByLabelText(labels.path);
    fireEvent.change(path, { target: { value: 'temporary.txt' } });
    fireEvent.click(within(path.closest<HTMLElement>('[role=dialog]')!).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByLabelText(labels.path)).toBeNull());
    fireEvent.click(editor.getByRole('button', { name: 'knowledge.preview' }));
    const name = screen.getByLabelText('knowledge.skillName');
    fireEvent.change(name, { target: { value: 'temporary' } });
    fireEvent.change(name, { target: { value: '' } });
    fireEvent.click(editor.getByRole('button', { name: 'Close' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(confirm).not.toHaveBeenCalled();
    expect(extensions.installSkill).not.toHaveBeenCalled();
  });

  it('guards an empty added file, keeps it on cancel and discards only on confirmation', async () => {
    const confirm = discardPrompt();
    visit('skills');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.newSkill' }));
    const dialog = await screen.findByRole('dialog', { name: 'knowledge.editSkillDraft' });
    fireEvent.click(await within(dialog).findByRole('button', { name: labels.add }));
    const path = await screen.findByLabelText(labels.path);
    fireEvent.change(path, { target: { value: 'notes.txt' } });
    fireEvent.click(screen.getByRole('button', { name: 'common.add' }));
    await editorFor('notes.txt');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Close' }));
    expect(confirm).toHaveBeenCalledOnce();
    act(() => confirm.mock.calls[0][0].onCancel?.());
    expect(within(dialog).getByRole('button', { name: 'notes.txt' })).toBeTruthy();
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    expect(confirm).toHaveBeenCalledTimes(2);
    act(() => confirm.mock.calls[1][0].onOk?.());
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(extensions.installSkill).not.toHaveBeenCalled();
  });

  it('saves a manual update against its reviewed revision without publishing it', async () => {
    const confirm = discardPrompt();
    vi.mocked(updateSkill).mockResolvedValue(response({ ...skill, revision: 2, enabled: false }));
    visit('skills');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    await editorFor();
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.skillUpdate' }));
    const editor = within(await screen.findByRole('dialog', { name: 'knowledge.skillUpdate' }));
    expect((editor.getByLabelText('knowledge.skillName') as HTMLInputElement).disabled).toBe(true);
    await setMarkdown('Second draft', 'knowledge.skillContent');
    escape((await editorFor()).contentDOM);
    expect(confirm).toHaveBeenCalledOnce();
    act(() => confirm.mock.calls[0][0].onCancel?.());
    fireEvent.click(editor.getByRole('button', { name: 'knowledge.saveDraft' }));

    await waitFor(() => expect(updateSkill).toHaveBeenCalledWith(skill.id, skill.revision,
      expect.objectContaining({ name: skill.name, content: 'Second draft',
        files: { 'references/checks.md': '<img src="https://example.com/beacon">' } })));
    expect(setSkillPublication).not.toHaveBeenCalled();
    expect(confirm).toHaveBeenCalledOnce();
  });

  it('keeps independent buffers across create, upload, rename, preview and delete, including mixed line endings', async () => {
    vi.mocked(extensions.installSkill).mockResolvedValue(response(skill));
    visit('skills');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.newSkill' }));
    const dialog = await screen.findByRole('dialog', { name: 'knowledge.editSkillDraft' });
    const editor = within(dialog);
    const click = (name: string) => fireEvent.click(editor.getByRole('button', { name }));
    async function path(value: string, submit = 'common.add') {
      const input = await screen.findByLabelText(labels.path);
      const controls = within(input.closest<HTMLElement>('[role=dialog]')!);
      fireEvent.change(input, { target: { value } });
      fireEvent.click(controls.getByRole('button', { name: submit }));
    }
    fireEvent.change(editor.getByLabelText('knowledge.skillName'), { target: { value: 'local-check' } });
    fireEvent.change(editor.getByLabelText('knowledge.skillDescription'), { target: { value: 'Check readiness' } });
    await setMarkdown('# First', 'knowledge.skillContent');
    click('knowledge.preview');
    expect(editor.getByRole('heading', { name: 'First' })).toBeTruthy();
    click(labels.add);
    await path('scripts/example.py');
    const program = 'def main(input):\n    return input\n';
    await setMarkdown(program, 'scripts/example.py');
    click(labels.rename);
    await path('scripts/main.py', 'common.save');
    expect((await editorFor('scripts/main.py')).state.doc.toString()).toBe(program);
    const data = '\ufeffname: α\r\nmode: on\n  \r\n';
    fireEvent.change(dialog.querySelector('input[type="file"]')!, { target: { files: [new File([data], 'settings.yml')] } });
    await path('config/settings.yml');
    const file = await editorFor('config/settings.yml');
    act(() => {
      file.dispatch({ changes: { from: file.state.doc.line(2).to, insert: 'c' } });
      file.dispatch({ changes: { from: file.state.doc.line(2).to, insert: 'e' } });
    });
    click(labels.add);
    await path('temporary.txt');
    await editorFor('temporary.txt');
    click('common.delete');
    await screen.findByText(labels.remove);
    fireEvent.click(screen.getAllByRole('button', { name: 'common.delete' }).at(-1)!);
    expect((await editorFor()).state.doc.toString()).toBe('# First');
    click('knowledge.saveDraft');
    await waitFor(() => expect(extensions.installSkill).toHaveBeenCalledWith({
      name: 'local-check', description: 'Check readiness', content: '# First', sourceUrl: null, version: '1',
      files: { 'scripts/main.py': program, 'config/settings.yml': '\ufeffname: α\r\nmode: once\n  \r\n' },
    }));
  });

  it('copies an imported revision to a local draft with a new name and no source or publication identity', async () => {
    const confirm = discardPrompt();
    const files = { 'scripts/main.js': 'function main(input) {\r\n  return input;\r\n}\r\n', 'references/raw.txt': '  untrimmed\r\n' };
    const sourceUrl = 'https://example.com/checks';
    const definition = { description: 'Global checks', content: '# Steps\r\n', files, source: sourceUrl, version: '2.1' };
    vi.mocked(extensions.installSkill).mockResolvedValue(response(skill));
    visit('skills', [], { ...skill, sourceUrl, definitionJson: JSON.stringify(definition) });
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    fireEvent.click(await screen.findByRole('button', { name: labels.fork }));
    const editor = within(await screen.findByRole('dialog', { name: 'knowledge.editSkillDraft' }));
    expect(editor.getByDisplayValue('example-local')).toBeTruthy();
    fireEvent.click(await editor.findByRole('button', { name: 'scripts/main.js' }));
    const view = await editorFor('scripts/main.js');
    act(() => view.dispatch({ changes: { from: view.state.doc.length, insert: '\n' } }));
    escape(view.contentDOM);
    expect(confirm).toHaveBeenCalledOnce();
    act(() => confirm.mock.calls[0][0].onCancel?.());
    fireEvent.click(editor.getByRole('button', { name: 'knowledge.saveDraft' }));
    await waitFor(() => expect(extensions.installSkill).toHaveBeenCalledWith({
      name: 'example-local', description: definition.description, content: definition.content, version: '2.1',
      sourceUrl: null, files: { ...files, 'scripts/main.js': files['scripts/main.js'] + '\r\n' },
    }));
    expect(updateSkill).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(confirm).toHaveBeenCalledOnce();
    expect(confirmSkillUpdate).not.toHaveBeenCalled();
    expect(setSkillPublication).not.toHaveBeenCalled();
  });

  it('opens a read-only history snapshot with its own file set and no live reference', async () => {
    visit('skills', [], { ...skill, revision: 2 });
    vi.mocked(getSkillHistory).mockResolvedValue(response([{ ...metadata, revision: 2, version: '2.0' }, metadata]));
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    await editorFor();
    vi.mocked(getSkillSnapshot).mockResolvedValueOnce(response({ revision: metadata,
      definitionJson: JSON.stringify({ description: 'Prior version', content: 'Snapshot', files: { 'scripts/v1.sh': 'echo history' } }),
    }));
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.skillHistory' }));
    await screen.findByText(/knowledge.skillRevision · 2.0/);
    expect(getSkillSnapshot).toHaveBeenCalledTimes(1);
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'knowledge.skillHistory' }));
    fireEvent.click(await screen.findByText(/knowledge.skillRevision · 1.0/));
    fireEvent.click(await screen.findByRole('button', { name: 'scripts/v1.sh' }));
    expect(getSkillSnapshot).toHaveBeenLastCalledWith(skill.id, 1);
    const view = await editorFor('scripts/v1.sh');
    expect(view.state.readOnly).toBe(true);
    expect(view.state.doc.toString()).toBe('echo history');
    expect(screen.queryByText(`@skill:${skill.id}#scripts/v1.sh`)).toBeNull();
    expect(screen.queryByRole('button', { name: 'references/checks.md' })).toBeNull();
  });

  it('reviews the body and files of an upstream update and invalidates the token when the URL changes', async () => {
    const sourceUrl = 'https://example.com/checks';
    vi.mocked(previewSkillUpdate).mockResolvedValue(response({ token: 'pinned', skill: {
      name: 'example', body: 'Upstream revision', description: 'Checks', source: sourceUrl, version: '2',
      files: { 'templates/settings.j2': '{{ option }}' },
    } }));
    visit('skills', [], { ...skill, sourceUrl });
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    await editorFor();
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.skillUpdate' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.skillUpdate' }));
    expect(dialog.getByText(labels.githubHint)).toBeTruthy();
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.previewSkill' }));
    expect((await editorFor()).state.doc.toString()).toBe('Upstream revision');
    expect(previewSkillUpdate).toHaveBeenCalledWith(skill.id, skill.revision, sourceUrl);
    fireEvent.click(dialog.getByRole('button', { name: 'templates/settings.j2' }));
    const view = await editorFor('templates/settings.j2');
    expect(view.state.readOnly).toBe(true);
    expect(view.state.doc.toString()).toBe('{{ option }}');
    fireEvent.change(dialog.getByLabelText('knowledge.skillSource'), { target: { value: 'https://example.com/other' } });
    expect(dialog.getByRole('button', { name: 'knowledge.saveDraft' }).hasAttribute('disabled')).toBe(true);
    expect(dialog.queryByRole('button', { name: 'templates/settings.j2' })).toBeNull();
    expect(confirmSkillUpdate).not.toHaveBeenCalled();
  });

  it('saves the reviewed summary only to the user-selected writable base', async () => {
    previewDocument();
    vi.mocked(saveKnowledgeDocument).mockResolvedValue(response({ ...systemEntry, knowledgeBaseId: userBase.id }));
    visit('experience');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.saveToLibrary' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.reviewSummary' }));
    const save = dialog.getByRole('button', { name: 'knowledge.saveToLibrary' });
    fireEvent.click(save);
    expect(await dialog.findByText('knowledge.selectLibraryTarget', { selector: '.ant-form-item-explain-error' })).toBeTruthy();
    expect(saveKnowledgeDocument).not.toHaveBeenCalled();

    fireEvent.mouseDown(dialog.getByRole('combobox', { name: 'knowledge.libraryTarget' }));
    expect(screen.queryByText(systemBase.name)).toBeNull();
    fireEvent.click(await screen.findByText(userBase.name));
    await setMarkdown('Reviewed summary');
    expect(await dialog.findByText('knowledge.sharedBaseHint')).toBeTruthy();
    await dialog.findByText('Lines 1–2');
    fireEvent.click(save);
    expect(await dialog.findByText('knowledge.confirmSharedExperience', { selector: '.ant-form-item-explain-error' })).toBeTruthy();
    expect(saveKnowledgeDocument).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('checkbox', { name: 'knowledge.confirmSharedExperience' }));
    fireEvent.click(save);
    await waitFor(() => expect(saveKnowledgeDocument).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      content: 'Reviewed summary', previewDigest: 'reviewed', mode: 'MARKDOWN', headingLevel: 2,
    })));
  });

  it('opens the server-prepared draft for editing before saving; never publishes it automatically', async () => {
    vi.mocked(extensions.prepareSkillDraft).mockResolvedValue(response({ name: 'new-draft', description: 'Checklist', content: 'Generated body' }));
    vi.mocked(extensions.installSkill).mockResolvedValue(response(skill));
    visit('experience');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.prepareSkillDraft' }));
    const editor = within(await screen.findByRole('dialog', { name: 'knowledge.editSkillDraft' }));
    expect(extensions.prepareSkillDraft).toHaveBeenCalledWith(memory.id);
    expect(extensions.installSkill).not.toHaveBeenCalled();
    expect((await editorFor()).state.doc.toString()).toBe('Generated body');
    await setMarkdown('Edited body', 'knowledge.skillContent');
    fireEvent.click(editor.getByRole('button', { name: 'knowledge.saveDraft' }));
    await waitFor(() => expect(extensions.installSkill).toHaveBeenCalledWith(expect.objectContaining({ content: 'Edited body' })));
    expect(extensions.publishSkill).not.toHaveBeenCalled();
  });

  it('loads repairs on demand without exposing chat actions on a verified repair', async () => {
    vi.mocked(listOpsExperiences).mockResolvedValue(response([{ id: 42, scope: 'HOST', title: 'Verified repair' }]));
    visit('experience');
    await screen.findByText('Original summary');
    expect(listOpsExperiences).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('radio', { name: 'knowledge.repairExperience' }));
    await screen.findByText('Verified repair');
    expect(screen.queryByText('Original summary')).toBeNull();
    expect(screen.queryByRole('button', { name: 'knowledge.generateSummaries' })).toBeNull();
    fireEvent.click(screen.getByRole('radio', { name: 'knowledge.chatExperience' }));
    await screen.findByText('Original summary');
    expect(screen.queryByText('Verified repair')).toBeNull();
  });

  it('lists summaries and past procedures together and lets users review an existing procedure as a Skill draft', async () => {
    visit('experience', [procedure]);

    const list = within(await screen.findByRole('list', { name: 'knowledge.chatExperience' }));
    await list.findByText('Original summary');
    await list.findByText(procedure.title);
    const [procedureRow, summaryRow] = list.getAllByRole('listitem');
    expect(within(procedureRow).getByText(procedure.title)).toBeTruthy();
    expect(within(procedureRow).getByText('knowledge.legacyProcedure')).toBeTruthy();
    expect(within(summaryRow).getByText('Original summary')).toBeTruthy();

    fireEvent.click(within(procedureRow).getByRole('button', { name: 'knowledge.reviewProcedure' }));
    const review = within(await screen.findByRole('dialog', { name: procedure.title }));
    expect(review.getByText(/1\. Compare the baseline/)).toBeTruthy();
    expect(review.getByText(/MEDIUM.*Compare the baseline.*explore.*listHosts/)).toBeTruthy();
    fireEvent.click(review.getByRole('button', { name: 'knowledge.prepareSkillDraft' }));
    const body = (await editorFor()).state.doc.toString();
    expect(body).toContain('Compare the baseline');
    expect(body).toContain('MEDIUM');
    expect(body).toContain('explore');
    expect(body).toContain('listHosts');
    expect(extensions.prepareSkillDraft).not.toHaveBeenCalled();
    expect(extensions.installSkill).not.toHaveBeenCalled();
  });

  it('keeps the help and example for pinning in chat behind the question mark', async () => {
    visit('experience');
    expect(screen.queryByText('knowledge.experienceHelp')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'knowledge.experienceGuide' }));
    expect(await screen.findByText('knowledge.experienceHelp')).toBeTruthy();
    expect(screen.getByText('knowledge.pinInChatGuide')).toBeTruthy();
  });

  it('copies a past procedure to the selected knowledge base after review', async () => {
    previewDocument();
    vi.mocked(saveKnowledgeDocument).mockResolvedValue(response({ ...systemEntry, knowledgeBaseId: userBase.id }));
    visit('experience', [procedure]);

    const list = within(await screen.findByRole('list', { name: 'knowledge.chatExperience' }));
    await list.findByText(procedure.title);
    const procedureRow = within(list.getAllByRole('listitem')[0]);
    fireEvent.click(procedureRow.getByRole('button', { name: 'knowledge.saveToLibrary' }));
    const review = within(await screen.findByRole('dialog', { name: 'knowledge.reviewProcedure' }));
    const content = await review.findByRole('textbox', { name: 'knowledge.markdown' });
    expect(EditorView.findFromDOM(content)?.state.doc.toString()).toContain('1. Compare the baseline');
    expect(saveKnowledgeDocument).not.toHaveBeenCalled();
    fireEvent.mouseDown(review.getByRole('combobox', { name: 'knowledge.libraryTarget' }));
    fireEvent.click(await screen.findByText(userBase.name));
    fireEvent.click(await review.findByRole('checkbox', { name: 'knowledge.confirmSharedExperience' }));
    await review.findByText('Lines 1–2');
    fireEvent.click(review.getByRole('button', { name: 'knowledge.saveToLibrary' }));
    await waitFor(() => expect(saveKnowledgeDocument).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      title: procedure.title,
      whenToUse: procedure.triggerPattern,
      content: expect.stringMatching(/MEDIUM[\s\S]*1\. Compare the baseline[\s\S]*explore[\s\S]*listHosts/),
    })));
  });

  it('keeps summaries visible if the procedure list fails and refreshes both sources together', async () => {
    vi.mocked(getSopList).mockRejectedValueOnce(new Error('Could not load past procedures'));
    visit('experience', [procedure]);

    expect(await screen.findByText('Could not load past procedures')).toBeTruthy();
    expect(await screen.findByText('Original summary')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'common.refresh' }));
    expect(await screen.findByText(procedure.title)).toBeTruthy();
    expect(getMemoryList).toHaveBeenCalledTimes(2);
    expect(getSopList).toHaveBeenCalledTimes(2);
  });

  it('loads older pages into the same chronological list, without exposing later rows ahead of older pages', async () => {
    const early = { ...memory, id: 99, summary: 'Earlier summary', createdAt: '2026-11-01T00:00:00Z' };
    const older = { ...procedure, id: 88, title: 'Older flow', createdAt: '2026-11-15T00:00:00Z' };
    const firstProcedures = [procedure];
    vi.mocked(getSopList)
      .mockResolvedValueOnce(response({ content: firstProcedures, totalPages: 2, totalElements: 2, size: 1, number: 0 }))
      .mockResolvedValueOnce(response({ content: [older], totalPages: 2, totalElements: 2, size: 1, number: 1 }));
    vi.mocked(getMemoryList).mockResolvedValueOnce(response({ content: [memory, early], totalPages: 1, totalElements: 2, size: 30, number: 0 }));
    visit('experience', firstProcedures);

    const list = within(await screen.findByRole('list', { name: 'knowledge.chatExperience' }));
    expect(list.queryByText('Earlier summary')).toBeNull();
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.loadOlderExperience' }));
    expect(await list.findByText(older.title)).toBeTruthy();
    expect(list.getAllByRole('listitem').map(row => row.textContent)).toEqual([
      expect.stringContaining(procedure.title), expect.stringContaining(memory.summary),
      expect.stringContaining(older.title), expect.stringContaining(early.summary),
    ]);
    expect(getSopList).toHaveBeenLastCalledWith(1, 30, undefined, 'recent');
    expect(getMemoryList).toHaveBeenCalledTimes(1);
  });

  it('shows no eligible conversations and can explicitly queue a rebuild for saved summaries', async () => {
    vi.mocked(startExperienceGeneration).mockResolvedValue(response({
      id: null, state: 'NO_ELIGIBLE', total: 0, saved: 0, skipped: 0, failed: 0,
    }));
    vi.mocked(rebuildMemoryIndex).mockResolvedValue(response(null));
    visit('experience');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.generateSummaries' }));
    expect(await screen.findByText('knowledge.generation.NO_ELIGIBLE')).toBeTruthy();
    expect(startExperienceGeneration).toHaveBeenCalledOnce();
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.rebuildIndex' }));
    expect(await screen.findByText('knowledge.rebuildIndexConfirm')).toBeTruthy();
    expect(rebuildMemoryIndex).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'OK' }));
    await waitFor(() => expect(rebuildMemoryIndex).toHaveBeenCalledOnce());
  });

  it('recovers running progress and refreshes the list of saved experiences when generation finishes', async () => {
    const running = { id: 'batch', state: 'RUNNING', total: 2, saved: 1, skipped: 0, failed: 0 } as const;
    vi.mocked(getExperienceGeneration).mockResolvedValueOnce(response(running))
      .mockResolvedValueOnce(response(running)).mockResolvedValueOnce(response({ ...running, state: 'COMPLETED', skipped: 1 }));
    visit('experience');
    expect(await screen.findByRole('progressbar')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'knowledge.generation.RUNNING' }).hasAttribute('disabled')).toBe(true);
    expect(await screen.findByText('knowledge.generation.COMPLETED', {}, { timeout: 5000 })).toBeTruthy();
    expect(getMemoryList).toHaveBeenCalledTimes(2);
    expect(startExperienceGeneration).not.toHaveBeenCalled();
  });

  it('can pin and unpin an existing private summary', async () => {
    const pinned = { ...memory, pinnedAt: '2026-12-03T00:00:00Z' };
    vi.mocked(setExperiencePinned).mockResolvedValue(response(pinned));
    visit('experience');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.pinExperience' }));
    vi.mocked(getMemoryList).mockResolvedValue(response({
      content: [pinned], totalElements: 1, totalPages: 1, size: 30, number: 0,
    }));
    expect(await screen.findByText('knowledge.pinnedExperience')).toBeTruthy();
    expect(setExperiencePinned).toHaveBeenCalledWith(memory.id, true);
    const unpin = screen.getByRole('button', { name: 'knowledge.unpinExperience' });
    expect(unpin.getAttribute('aria-pressed')).toBe('true');
    await waitFor(() => expect(unpin.hasAttribute('disabled')).toBe(false));
    vi.mocked(setExperiencePinned).mockResolvedValue(response(memory));
    vi.mocked(getMemoryList).mockResolvedValue(response({
      content: [memory], totalElements: 1, totalPages: 1, size: 30, number: 0,
    }));
    fireEvent.click(unpin);
    expect((await screen.findByRole('button', { name: 'knowledge.pinExperience' })).getAttribute('aria-pressed')).toBe('false');
    expect(setExperiencePinned).toHaveBeenLastCalledWith(memory.id, false);
  });

  it('shows the GitHub permalink hint as the import error when a commit is required', async () => {
    vi.mocked(extensions.previewSkillImport).mockResolvedValue({
      code: 400, errorCode: 'SKILL_GITHUB_COMMIT_REQUIRED', message: '', data: { choices: [], token: null, skill: null },
    });
    visit('skills');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.importSkill' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.importSkill' }));
    expect(dialog.getByText(labels.githubHint)).toBeTruthy();
    const source = dialog.getByLabelText('knowledge.skillSource');
    expect(source.getAttribute('placeholder')).toMatch(/\/tree\/[a-f0-9]{40}\/.+/);
    fireEvent.change(source, { target: { value: 'https://github.com/org/repo/tree/main/check' } });
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.previewSkill' }));
    expect((await dialog.findByRole('alert')).textContent).toContain(labels.githubHint);
    expect(dialog.getAllByText(labels.githubHint)).toHaveLength(1);
    expect(dialog.getByRole('button', { name: 'knowledge.importSkillDraft' }).hasAttribute('disabled')).toBe(true);
  });

  it('requires an explicit catalog choice and a reviewed body before importing a Skill token', async () => {
    vi.mocked(extensions.previewSkillImport)
      .mockResolvedValueOnce(response({ token: null, choices: [{ name: 'safety-check', version: '2' }], skill: null }))
      .mockResolvedValueOnce(response({ token: 'review-token', choices: [], skill: {
        name: 'safety-check', description: 'Check', content: 'Imported checklist', files: { 'scripts/check.js': 'function main(input) {}' },
        version: '2', source: 'https://example.com/catalog/safety-check',
      } }));
    vi.mocked(extensions.importSkill).mockResolvedValue(response(skill));
    visit('skills');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.importSkill' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.importSkill' }));
    const url = 'https://example.com/catalog';
    fireEvent.change(dialog.getByLabelText('knowledge.skillSource'), { target: { value: url } });
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.previewSkill' }));
    fireEvent.mouseDown(await dialog.findByRole('combobox', { name: 'knowledge.selectSkill' }));
    fireEvent.click(await screen.findByText('safety-check · 2'));
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.previewSkill' }));
    expect((await editorFor()).state.doc.toString()).toBe('Imported checklist');
    expect(dialog.getByText('https://example.com/catalog/safety-check')).toBeTruthy();
    fireEvent.click(dialog.getByRole('button', { name: 'scripts/check.js' }));
    const code = await editorFor('scripts/check.js');
    expect(code.state.readOnly).toBe(true);
    expect(code.state.doc.toString()).toBe('function main(input) {}');
    expect(dialog.queryByRole('button', { name: labels.rename })).toBeNull();
    expect(extensions.previewSkillImport).toHaveBeenNthCalledWith(1, url, null);
    expect(extensions.previewSkillImport).toHaveBeenNthCalledWith(2, url, 'safety-check');
    expect(extensions.importSkill).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.importSkillDraft' }));
    await waitFor(() => expect(extensions.importSkill).toHaveBeenCalledWith('review-token'));
  });

  it('explains invalid MCP configurations and only displays server names after reading secrets', async () => {
    visit('mcp');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.addMcp' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.addMcp' }));
    expect(dialog.getByLabelText('knowledge.mcpUrl').getAttribute('type')).toBe('password');
    fireEvent.click(dialog.getByRole('radio', { name: 'JSON' }));
    const config = dialog.getByRole('textbox', { name: 'knowledge.mcpJsonConfig' });
    const read = dialog.getByRole('button', { name: 'knowledge.mcpReadConfig' });
    fireEvent.change(config, { target: { value: '{"private-fixture":' } });
    fireEvent.click(read);
    expect(await dialog.findByText('knowledge.mcpInvalidConfig')).toBeTruthy();
    expect(config.getAttribute('aria-invalid')).toBe('true');
    expect(dialog.getByRole('alert').textContent).not.toContain('private-fixture');
    fireEvent.change(config, { target: { value: '{"servers":{"Local":{"command":"ignored"}}}' } });
    fireEvent.click(read);
    expect(await dialog.findByText('knowledge.mcpNoHttpConfig')).toBeTruthy();
    const url = 'https://example.com/mcp?token=private-fixture';
    const headers = { Authorization: 'Bearer private-fixture' };
    fireEvent.change(config, { target: { value: JSON.stringify({ mcpServers: { Catalog: { url, headers } } }) } });
    fireEvent.click(read);
    expect(dialog.queryByRole('textbox')).toBeNull();
    expect(dialog.getByRole('combobox', { name: 'knowledge.mcpChooseServer' })).toBeTruthy();
    expect(dialog.getByText('Catalog')).toBeTruthy();
    expect(dialog.queryByText(/private-fixture/)).toBeNull();
    expect(extensions.installMcp).not.toHaveBeenCalled();
    vi.mocked(extensions.installMcp).mockResolvedValue({ code: 400, errorCode: 'MCP_ENDPOINT_INVALID', message: url, data: connection });
    fireEvent.click(dialog.getByRole('button', { name: 'common.save' }));
    expect(await dialog.findByText('knowledge.mcpInvalidAddress')).toBeTruthy();
    expect(extensions.installMcp).toHaveBeenCalledExactlyOnceWith({ name: 'Catalog', sourceUrl: url, headers });
    expect(dialog.queryByText(/private-fixture/)).toBeNull();
    fireEvent.click(dialog.getByRole('button', { name: 'common.back' }));
    expect((dialog.getByRole('textbox', { name: 'knowledge.mcpJsonConfig' }) as HTMLTextAreaElement).value).toBe('');
  });

  it('requires a human lookup confirmation and uses the same request ID when the outcome is unknown', async () => {
    vi.mocked(extensions.getMcpTools).mockResolvedValue(response([tool, { ...tool, name: 'unvetted', eligible: false }]));
    vi.mocked(extensions.getMcpActivity).mockResolvedValueOnce(response([])).mockResolvedValue(response([{
      id: 'lookup-1', toolName: tool.name, state: 'DISPATCHING', resultSummary: null, createdAt: '2026-12-04T00:00:00Z',
    }]));
    vi.mocked(extensions.runMcpLookup).mockRejectedValueOnce(new Error('Timeout'));
    vi.mocked(extensions.recoverMcpLookup).mockResolvedValueOnce(response({
      id: 'lookup-1', toolName: tool.name, state: 'SUCCEEDED', resultSummary: 'Everything is available', createdAt: '2026-12-04T00:00:00Z',
    }));
    visit('mcp');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewMcp' }));
    const details = within(await screen.findByRole('dialog', { name: connection.name }));
    const run = await details.findByRole('button', { name: 'knowledge.runLookup' });
    expect(details.getByRole('button', { name: 'knowledge.mcpTestConnection' })).toBeTruthy();
    expect(details.queryByRole('button', { name: 'knowledge.manageAccess' })).toBeNull();
    fireEvent.click(run);
    const dialog = within(await details.findByRole('group', { name: tool.name }));
    expect(extensions.runMcpLookup).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.runLookup' }));
    expect(await dialog.findByText('Timeout')).toBeTruthy();
    expect(extensions.runMcpLookup).toHaveBeenCalledTimes(1);
    const [id, name, requestId] = vi.mocked(extensions.runMcpLookup).mock.calls[0];
    expect([id, name]).toEqual([connection.id, tool.name]);
    expect(requestId).toMatch(/^[0-9a-f-]{36}$/);
    cleanup();
    visit('mcp');
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewMcp' }));
    const reopened = within(await screen.findByRole('dialog', { name: connection.name }));
    fireEvent.click(await reopened.findByRole('button', { name: 'knowledge.checkLookup' }));
    const recovery = within(await reopened.findByRole('group', { name: tool.name }));
    fireEvent.click(recovery.getByRole('button', { name: 'knowledge.checkLookup' }));
    expect(await reopened.findByText('Everything is available')).toBeTruthy();
    expect(extensions.runMcpLookup).toHaveBeenCalledTimes(1);
    expect(extensions.recoverMcpLookup).toHaveBeenCalledWith(id, name, requestId);
  });
});
