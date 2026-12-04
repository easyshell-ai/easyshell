import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import KnowledgePage from '.';
import {
  createKnowledgeEntry,
  getKnowledgeBases,
  getKnowledgeEntries,
  importKnowledgeEntries,
  previewKnowledgeImport,
  type KnowledgeBase,
  type KnowledgeEntry,
} from '../../api/customKnowledge';
import { getAgentDefaults } from '../../api/agent';
import * as extensions from '../../api/extensions';
import { setSkillPublication, updateSkill } from '../../api/skillLifecycle';
import { getMemoryList } from '../../api/memory';
import { getSopList } from '../../api/sop';
import type { AiSessionSummary, AiSopTemplate } from '../../types';

vi.mock('react-i18next', () => {
  const t = (key: string) => key;
  return { useTranslation: () => ({ t, i18n: { language: 'en-US' } }) };
});
vi.mock('../../api/customKnowledge', () => ({
  getKnowledgeBases: vi.fn(),
  getKnowledgeEntries: vi.fn(),
  createKnowledgeBase: vi.fn(),
  updateKnowledgeBase: vi.fn(),
  deleteKnowledgeBase: vi.fn(),
  createKnowledgeEntry: vi.fn(),
  updateKnowledgeEntry: vi.fn(),
  deleteKnowledgeEntry: vi.fn(),
  importKnowledgeEntries: vi.fn(),
  previewKnowledgeImport: vi.fn(),
}));
vi.mock('../../api/agent', () => ({ getAgentDefaults: vi.fn() }));
vi.mock('../../api/extensions', () => ({
  getExtensionCapabilities: vi.fn(), getExtensions: vi.fn(), installSkill: vi.fn(),
  prepareSkillDraft: vi.fn(), previewSkillImport: vi.fn(), importSkill: vi.fn(), publishSkill: vi.fn(),
  getMcpTools: vi.fn(), getMcpActivity: vi.fn(), recoverMcpLookup: vi.fn(), runMcpLookup: vi.fn(), installMcp: vi.fn(),
  discoverMcpTools: vi.fn(), setMcpToolEnabled: vi.fn(), setExtensionEnabled: vi.fn(),
  assignExtension: vi.fn(),
}));
vi.mock('../../api/skillLifecycle', () => ({ updateSkill: vi.fn(), setSkillPublication: vi.fn() }));
vi.mock('../../api/memory', () => ({ getMemoryList: vi.fn(), deleteMemory: vi.fn() }));
vi.mock('../../api/sop', () => ({ getSopList: vi.fn(), deleteSop: vi.fn() }));

const response = <T,>(data: T) => ({ code: 200, message: '', data });

const systemBase: KnowledgeBase = {
  id: 'kb_system_platform', scope: 'SYSTEM', ownerUserId: null, name: 'EasyShell Platform Guide',
  description: 'English reference', enabled: true, readonly: true, agentKeys: [], entryCount: 1,
  version: 0, createdAt: null, updatedAt: null,
};
const userBase: KnowledgeBase = {
  ...systemBase, id: 'kb_user', scope: 'USER', ownerUserId: 7, name: 'Team runbook',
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
afterEach(() => { cleanup(); vi.resetAllMocks(); window.history.replaceState(null, '', '/knowledge'); });

describe('knowledge base page', () => {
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
    expect(screen.queryByRole('button', { name: 'knowledge.newEntry' })).toBeNull();
  });

  it('creates a Markdown entry in an owner base', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [{ key: 'operations', displayName: 'Operations', systemPrompt: '', modelProvider: null, modelName: null, canBePrimary: true, canBeSubagent: true }],
      defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));
    vi.mocked(createKnowledgeEntry).mockResolvedValue(response({
      ...systemEntry, id: 'kbe_new', knowledgeBaseId: userBase.id, title: 'Host onboarding',
      whenToUse: 'When adding a host', content: '# Host\nUse addHost.',
    }));

    render(<KnowledgePage />);
    fireEvent.click(await screen.findByRole('button', { name: /knowledge.newEntry/ }));
    fireEvent.change(await screen.findByLabelText('knowledge.entryTitle'), { target: { value: 'Host onboarding' } });
    fireEvent.change(screen.getByLabelText('knowledge.whenToUse'), { target: { value: 'When adding a host' } });
    fireEvent.change(screen.getByLabelText('knowledge.markdown'), { target: { value: '# Host\nUse addHost.' } });
    fireEvent.click(screen.getByRole('button', { name: /OK|Confirm/i }));

    await waitFor(() => expect(createKnowledgeEntry).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      title: 'Host onboarding', content: '# Host\nUse addHost.',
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
    fireEvent.change(await screen.findByLabelText('knowledge.importContent'), {
      target: { value: '## Host\nUse addHost.\n## Cluster\nUse cluster tools.' },
    });
    expect(await screen.findByText('Preview from server')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /OK|Confirm/i }));

    await waitFor(() => expect(importKnowledgeEntries).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      delimiter: '##', content: expect.stringContaining('## Host'),
    })));
  });
});

const skill: extensions.Extension = {
  id: 'skill/example', kind: 'SKILL', name: 'example', enabled: true, approvalMode: 'EACH_CALL',
  revision: 1, sourceUrl: null, definitionJson: JSON.stringify({ description: 'Reviewable description', content: '# Actual Skill body',
    files: { 'references/checks.md': '<img src="https://example.com/beacon">' } }),
  assigned: true,
};

const connection: extensions.Extension = {
  ...skill, id: 'connection', kind: 'MCP', name: 'Read-only catalog', sourceUrl: 'https://example.com/mcp', definitionJson: null,
};

const tool = { name: 'status', description: 'Current status', inputSchema: '{}', digest: 'reviewed-digest', enabled: true, eligible: true };
const memory = { id: 42, sessionId: 'chat-42', summary: 'Original summary', hostsInvolved: '', tags: 'notes' } as AiSessionSummary;
const procedure = {
  id: 43, title: 'Legacy procedure', description: 'Original description', triggerPattern: 'Legacy trigger',
  stepsJson: JSON.stringify({ steps: [{ description: 'Compare the baseline' }] }),
} as AiSopTemplate;

function visit(section: string) {
  vi.mocked(getKnowledgeBases).mockResolvedValue(response([systemBase, userBase]));
  vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
  vi.mocked(getAgentDefaults).mockResolvedValue(response({ slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true }));
  vi.mocked(extensions.getExtensions).mockResolvedValue(response([skill, connection]));
  vi.mocked(getMemoryList).mockResolvedValue(response({ content: [memory] } as Awaited<ReturnType<typeof getMemoryList>>['data']));
  vi.mocked(getSopList).mockResolvedValue(response({ content: [procedure] } as Awaited<ReturnType<typeof getSopList>>['data']));
  window.history.replaceState(null, '', `/knowledge?section=${section}`);
  render(<KnowledgePage />);
}

describe('knowledge workspace', () => {
  it('hides management until permission is known, while letting a reader view the actual Skill and open it in chat', async () => {
    let resolveCapabilities!: (value: Awaited<ReturnType<typeof extensions.getExtensionCapabilities>>) => void;
    vi.mocked(extensions.getExtensionCapabilities).mockImplementation(() => new Promise(resolve => { resolveCapabilities = resolve; }));
    visit('skills');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewSkill' }));
    expect(await screen.findByText('# Actual Skill body')).toBeTruthy();
    fireEvent.click(screen.getByText('references/checks.md'));
    expect(await screen.findByText('<img src="https://example.com/beacon">')).toBeTruthy();
    expect(document.querySelector('img[src="https://example.com/beacon"]')).toBeNull();
    expect(screen.getByRole('link', { name: 'knowledge.openSkillInChat' }).getAttribute('href')).toBe('/ai/chat?skill=skill%2Fexample');
    expect(screen.queryByRole('button', { name: 'knowledge.newSkill' })).toBeNull();
    resolveCapabilities(response({ manage: false }));
    await waitFor(() => expect(screen.queryByLabelText('knowledge.loadingCapabilities')).toBeNull());
    expect(screen.queryByRole('button', { name: 'knowledge.manageAccess' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'knowledge.skillHistory' })).toBeNull();
  });

  it('saves a manual update against its reviewed revision without publishing it', async () => {
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: true }));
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
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: false }));
    vi.mocked(createKnowledgeEntry).mockResolvedValue(response(systemEntry));
    visit('experience');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.saveToLibrary' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'knowledge.reviewSummary' }));
    const save = dialog.getByRole('button', { name: 'knowledge.saveToLibrary' });
    fireEvent.click(save);
    expect(await dialog.findByText('knowledge.selectLibraryTarget', { selector: '.ant-form-item-explain-error' })).toBeTruthy();
    expect(createKnowledgeEntry).not.toHaveBeenCalled();

    fireEvent.mouseDown(dialog.getByRole('combobox', { name: 'knowledge.libraryTarget' }));
    expect(screen.queryByText(systemBase.name)).toBeNull();
    fireEvent.click(await screen.findByText(userBase.name));
    fireEvent.change(dialog.getByLabelText('knowledge.markdown'), { target: { value: 'Reviewed summary' } });
    fireEvent.click(save);
    await waitFor(() => expect(createKnowledgeEntry).toHaveBeenCalledWith(userBase.id, expect.objectContaining({ content: 'Reviewed summary' })));
  });

  it('opens the server-prepared draft for editing before saving; never publishes it automatically', async () => {
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: true }));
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

  it('shows legacy procedure steps in a review dialog before opening an unsaved draft', async () => {
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: true }));
    visit('experience');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.reviewProcedure' }));
    const review = within(await screen.findByRole('dialog', { name: procedure.title }));
    expect(review.getByText('1. Compare the baseline')).toBeTruthy();
    fireEvent.click(await review.findByRole('button', { name: 'knowledge.prepareSkillDraft' }));
    const body = await screen.findByLabelText('knowledge.skillContent') as HTMLTextAreaElement;
    expect(body.value).toContain('Compare the baseline');
    expect(extensions.installSkill).not.toHaveBeenCalled();
  });

  it('requires an explicit catalog choice and a reviewed body before importing a Skill token', async () => {
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: true }));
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
    vi.mocked(extensions.getExtensionCapabilities).mockResolvedValue(response({ manage: false }));
    vi.mocked(extensions.getMcpTools).mockResolvedValue(response([tool, { ...tool, name: 'unvetted', eligible: false }]));
    vi.mocked(extensions.getMcpActivity).mockResolvedValue(response([]));
    vi.mocked(extensions.runMcpLookup).mockRejectedValueOnce(new Error('Timeout'));
    vi.mocked(extensions.recoverMcpLookup).mockResolvedValueOnce(response({
      id: 'lookup-1', toolName: tool.name, state: 'SUCCEEDED', resultSummary: 'Everything is available', createdAt: '2026-12-04T00:00:00Z',
    }));
    visit('mcp');

    fireEvent.click(await screen.findByRole('button', { name: 'knowledge.viewMcp' }));
    const details = within(await screen.findByRole('dialog', { name: connection.name }));
    const run = await details.findByRole('button', { name: 'knowledge.runLookup' });
    expect(details.getByRole('button', { name: 'knowledge.mcpTestConnection' })).toBeTruthy();
    expect(extensions.getExtensionCapabilities).not.toHaveBeenCalled();
    fireEvent.click(run);
    const dialog = within(await details.findByRole('group', { name: tool.name }));
    expect(extensions.runMcpLookup).not.toHaveBeenCalled();
    fireEvent.click(dialog.getByRole('button', { name: 'knowledge.runLookup' }));
    expect(await dialog.findByText('Timeout')).toBeTruthy();
    expect(extensions.runMcpLookup).toHaveBeenCalledTimes(1);
    const [id, name, requestId] = vi.mocked(extensions.runMcpLookup).mock.calls[0];
    expect([id, name]).toEqual([connection.id, tool.name]);
    expect(requestId).toMatch(/^[0-9a-f-]{36}$/);
    fireEvent.click(await dialog.findByRole('button', { name: 'knowledge.checkLookup' }));
    expect(await details.findByText('Everything is available')).toBeTruthy();
    expect(extensions.runMcpLookup).toHaveBeenCalledTimes(1);
    expect(extensions.recoverMcpLookup).toHaveBeenCalledWith(id, name, requestId);
  });
});
