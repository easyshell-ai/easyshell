import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render as renderPage, screen, waitFor, within } from '@testing-library/react';
import { BrowserRouter } from 'react-router-dom';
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
import { setSkillPublication, updateSkill } from '../../api/skillLifecycle';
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
vi.mock('../../api/skillLifecycle', () => ({ updateSkill: vi.fn(), setSkillPublication: vi.fn() }));
vi.mock('../../api/memory', () => ({
  getExperienceGeneration: vi.fn(), getMemoryList: vi.fn(), deleteMemory: vi.fn(), startExperienceGeneration: vi.fn(),
  rebuildMemoryIndex: vi.fn(), setExperiencePinned: vi.fn(), isGeneratingExperience: (state: string) => ['QUEUED', 'RUNNING'].includes(state),
}));
vi.mock('../../api/sop', () => ({ getSopList: vi.fn(), deleteSop: vi.fn() }));

const response = <T,>(data: T) => ({ code: 200, message: '', data });
const render = (component: ReactElement) => renderPage(<BrowserRouter>{component}</BrowserRouter>);
async function setMarkdown(insert: string, label = 'knowledge.markdown') {
  const view = EditorView.findFromDOM(await screen.findByRole('textbox', { name: label }));
  if (!view) throw new Error('No document editor');
  act(() => view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert } }));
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
});
afterEach(() => { cleanup(); vi.resetAllMocks(); sessionStorage.clear(); window.history.replaceState(null, '', '/knowledge'); });

describe('knowledge base page', () => {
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

function visit(section: string, procedures: AiSopTemplate[] = []) {
  vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
  vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
  vi.mocked(getAgentDefaults).mockResolvedValue(response({ slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true }));
  vi.mocked(extensions.getExtensions).mockResolvedValue(response([skill, connection]));
  vi.mocked(getExperienceGeneration).mockResolvedValue(response(null));
  vi.mocked(getMemoryList).mockResolvedValue(response({ content: [memory] } as Awaited<ReturnType<typeof getMemoryList>>['data']));
  vi.mocked(getSopList).mockResolvedValue(response({
    content: procedures, totalElements: procedures.length, totalPages: procedures.length ? 1 : 0, size: 100, number: 0,
  }));
  window.history.replaceState(null, '', `/knowledge?section=${section}`);
  render(<KnowledgePage />);
}

describe('knowledge workspace', () => {
  it('shows shared Skill actions without an account access settings entry', async () => {
    visit('skills');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    expect(await screen.findByText('# Actual Skill body')).toBeTruthy();
    fireEvent.click(screen.getByText('references/checks.md'));
    expect(await screen.findByText('<img src="https://example.com/beacon">')).toBeTruthy();
    expect(document.querySelector('img[src="https://example.com/beacon"]')).toBeNull();
    expect(screen.getByRole('link', { name: 'knowledge.openSkillInChat' }).getAttribute('href')).toBe('/ai/chat?skill=skill%2Fexample');
    expect(screen.queryByRole('button', { name: 'knowledge.manageAccess' })).toBeNull();
    expect(screen.getByRole('button', { name: 'knowledge.skillHistory' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'knowledge.skillUpdate' })).toBeTruthy();
  });

  it('saves a manual update against its reviewed revision without publishing it', async () => {
    vi.mocked(updateSkill).mockResolvedValue(response({ ...skill, revision: 2, enabled: false }));
    visit('skills');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.skillUpdate' }));
    const editor = within(await screen.findByRole('dialog', { name: 'knowledge.skillUpdate' }));
    expect((editor.getByLabelText('knowledge.skillName') as HTMLInputElement).disabled).toBe(true);
    fireEvent.change(editor.getByLabelText('knowledge.skillContent'), { target: { value: 'Second draft' } });
    fireEvent.click(editor.getByRole('button', { name: 'knowledge.saveDraft' }));

    await waitFor(() => expect(updateSkill).toHaveBeenCalledWith(skill.id, skill.revision,
      expect.objectContaining({ name: skill.name, content: 'Second draft' })));
    expect(setSkillPublication).not.toHaveBeenCalled();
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
    expect((editor.getByLabelText('knowledge.skillContent') as HTMLTextAreaElement).value).toBe('Generated body');
    fireEvent.change(editor.getByLabelText('knowledge.skillContent'), { target: { value: 'Edited body' } });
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
    const body = await screen.findByLabelText('knowledge.skillContent') as HTMLTextAreaElement;
    expect(body.value).toContain('Compare the baseline');
    expect(body.value).toContain('MEDIUM');
    expect(body.value).toContain('explore');
    expect(body.value).toContain('listHosts');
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

  it('requires an explicit catalog choice and a reviewed body before importing a Skill token', async () => {
    vi.mocked(extensions.previewSkillImport)
      .mockResolvedValueOnce(response({ token: null, choices: [{ name: 'safety-check', version: '2' }], skill: null }))
      .mockResolvedValueOnce(response({ token: 'review-token', choices: [], skill: { name: 'safety-check', description: 'Check', content: 'Imported checklist' } }));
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
    expect(await dialog.findByText('Imported checklist')).toBeTruthy();
    expect(extensions.previewSkillImport).toHaveBeenNthCalledWith(1, url, null);
    expect(extensions.previewSkillImport).toHaveBeenNthCalledWith(2, url, 'safety-check');
    expect(extensions.importSkill).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.importSkillDraft' }));
    await waitFor(() => expect(extensions.importSkill).toHaveBeenCalledWith('review-token'));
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
