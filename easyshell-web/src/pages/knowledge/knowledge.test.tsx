import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import KnowledgePage from '.';
import {
  createKnowledgeEntry,
  getKnowledgeBases,
  getKnowledgeEntries,
  importKnowledgeEntries,
  type KnowledgeBase,
  type KnowledgeEntry,
} from '../../api/customKnowledge';
import { getAgentDefaults } from '../../api/agent';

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
}));
vi.mock('../../api/agent', () => ({ getAgentDefaults: vi.fn() }));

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
afterEach(() => { cleanup(); vi.resetAllMocks(); });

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

  it('previews custom-delimiter blocks before importing Markdown', async () => {
    vi.mocked(getKnowledgeBases).mockResolvedValue(response([userBase]));
    vi.mocked(getKnowledgeEntries).mockResolvedValue(response({ items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
    vi.mocked(getAgentDefaults).mockResolvedValue(response({
      slots: [], defaultAgentKey: 'operations', legacyRoleMapping: {}, legacyExecutionIntegrated: true,
    }));
    vi.mocked(importKnowledgeEntries).mockResolvedValue(response([]));

    render(<KnowledgePage />);
    fireEvent.click(await screen.findByRole('button', { name: /knowledge.importMarkdown/ }));
    fireEvent.change(await screen.findByLabelText('knowledge.importContent'), {
      target: { value: '## Host\nUse addHost.\n## Cluster\nUse cluster tools.' },
    });
    expect(await screen.findByText('knowledge.importPreview')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /OK|Confirm/i }));

    await waitFor(() => expect(importKnowledgeEntries).toHaveBeenCalledWith(userBase.id, expect.objectContaining({
      delimiter: '##', content: expect.stringContaining('## Host'),
    })));
  });
});
