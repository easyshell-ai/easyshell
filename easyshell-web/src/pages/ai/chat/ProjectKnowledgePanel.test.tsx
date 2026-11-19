import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import ProjectKnowledgePanel from './ProjectKnowledgePanel';
import { getProjectKnowledge, getSessionProjectKnowledge } from '../../../api/knowledge';

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }),
}));
vi.mock('../../../api/knowledge', () => ({ getSessionProjectKnowledge: vi.fn(), getProjectKnowledge: vi.fn() }));
vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });

const item = {
  id: 'k1', workspaceClusterId: 0, kind: 'NOTE' as const, title: '磁盘基线', body: '根分区保持在 80% 以下',
  completed: false, dependsOn: [], ready: true, version: 1, createdAt: '', updatedAt: '',
};

describe('project knowledge panel', () => {
  afterEach(cleanup);
  it.each([
    [null, '当前会话未绑定集群'],
    [7, '与当前集群/项目内的会话共享'],
  ])('explains the scope for cluster %s', async (clusterId, copy) => {
    vi.mocked(getSessionProjectKnowledge).mockResolvedValue({ code: 200, data: [item] } as never);
    render(<ProjectKnowledgePanel active sessionId="s1" clusterId={clusterId} />);
    expect(await screen.findByText('磁盘基线')).toBeTruthy();
    expect(screen.getByText(new RegExp(copy))).toBeTruthy();
    expect(getSessionProjectKnowledge).toHaveBeenCalledWith('s1');
  });

  it('loads shared project knowledge before a session exists', async () => {
    vi.mocked(getProjectKnowledge).mockResolvedValue({ code: 200, data: [item] } as never);
    render(<ProjectKnowledgePanel active sessionId={null} clusterId={7} />);
    expect(await screen.findByText('磁盘基线')).toBeTruthy();
    expect(getProjectKnowledge).toHaveBeenCalledWith(7);
  });
});
