import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ProjectKnowledgePanel from './ProjectKnowledgePanel';
import { createKnowledgeEntry, getKnowledgeBases, type KnowledgeBase } from '../../../api/customKnowledge';
import { getSessionProjectKnowledge, type KnowledgeItem } from '../../../api/knowledge';

vi.mock('react-i18next', async () => {
  const bundle = (await import('../../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: Record<string, unknown>) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    const fallback = typeof options?.defaultValue === 'string' ? options.defaultValue : key;
    if (typeof value !== 'string') return fallback;
    return Object.entries(options || {}).reduce((text, [name, item]) => name === 'defaultValue' ? text : text.replaceAll(`{{${name}}}`, String(item)), value);
  };
  return { useTranslation: () => ({ t: translate }) };
});
vi.mock('../../../api/knowledge', () => ({ getSessionProjectKnowledge: vi.fn() }));
vi.mock('../../../api/customKnowledge', () => ({ createKnowledgeEntry: vi.fn(), getKnowledgeBases: vi.fn() }));
vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
vi.stubGlobal('matchMedia', () => ({
  matches: false,
  addListener() {}, removeListener() {},
  addEventListener() {}, removeEventListener() {},
}));

const item = {
  id: 'k1', workspaceClusterId: 0, kind: 'NOTE' as const, title: '磁盘基线', body: '根分区保持在 80% 以下',
  completed: false, dependsOn: [], ready: true, version: 1, createdAt: '', updatedAt: '',
};
const response = (data: KnowledgeItem[] = [item]) => ({ code: 200, data, message: '' });
const personalBase: KnowledgeBase = {
  id: 'kb_personal', scope: 'USER', ownerUserId: 7, name: '运维手册', description: null, enabled: true,
  readonly: false, agentKeys: [], entryCount: 0, version: 0, createdAt: null, updatedAt: null,
};
const systemBase: KnowledgeBase = { ...personalBase, id: 'kb_system', scope: 'SYSTEM', ownerUserId: null, name: '系统指南', readonly: true };

describe('project knowledge panel', () => {
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.restoreAllMocks();
    vi.resetAllMocks();
  });
  it('pauses while hidden, replaces a stale notebook read once on return and releases it when folded', async () => {
    vi.useFakeTimers();
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    const get = vi.mocked(getSessionProjectKnowledge).mockImplementation(() => new Promise(() => {}));
    const view = render(<ProjectKnowledgePanel active sessionId="s1" clusterId={7} />);
    await act(() => vi.advanceTimersByTimeAsync(30000));
    expect(get).not.toHaveBeenCalled();
    hidden.mockReturnValue(false);
    fireEvent(document, new Event('visibilitychange'));
    await act(() => vi.advanceTimersByTimeAsync(20000));
    expect(get).toHaveBeenCalledOnce();
    hidden.mockReturnValue(true);
    fireEvent(document, new Event('visibilitychange'));
    hidden.mockReturnValue(false);
    fireEvent(document, new Event('visibilitychange'));
    fireEvent(document, new Event('visibilitychange'));
    expect(get).toHaveBeenCalledTimes(2);
    expect(get.mock.calls[0][1]?.aborted).toBe(true);
    view.rerender(<ProjectKnowledgePanel active={false} sessionId="s1" clusterId={7} />);
    expect(get.mock.calls[1][1]?.aborted).toBe(true);
    await act(() => vi.advanceTimersByTimeAsync(30000));
    expect(get).toHaveBeenCalledTimes(2);
  });
  it.each([
    [null, '当前会话未绑定集群'],
    [7, '与当前集群内的会话共享'],
  ])('explains the scope for cluster %s', async (clusterId, copy) => {
    vi.mocked(getSessionProjectKnowledge).mockResolvedValue(response());
    render(<ProjectKnowledgePanel active sessionId="s1" clusterId={clusterId} />);
    expect(await screen.findByText('磁盘基线')).toBeTruthy();
    expect(screen.getByText(new RegExp(copy))).toBeTruthy();
    expect(getSessionProjectKnowledge).toHaveBeenCalledWith('s1', expect.any(AbortSignal));
  });

  it('does not load cluster-wide data without a verified session', () => {
    render(<ProjectKnowledgePanel active sessionId={null} clusterId={7} />);
    expect(screen.getByText('选择会话后查看 AI 笔记。')).toBeTruthy();
    expect(screen.getByRole('button', { name: '刷新' })).toHaveProperty('disabled', true);
    expect(screen.queryByText('磁盘基线')).toBeNull();
    expect(getSessionProjectKnowledge).not.toHaveBeenCalled();
  });

  it('keeps notebook links readable without fetching inline images', async () => {
    vi.mocked(getSessionProjectKnowledge).mockResolvedValue(response([
      { ...item, body: '[Guide](/knowledge) ![preview](https://images.example.test/preview.png)' },
    ]));
    const view = render(<ProjectKnowledgePanel active sessionId="s1" clusterId={null} />);
    fireEvent.click(await screen.findByText(item.title));
    expect(screen.getByRole('link', { name: 'Guide' }).getAttribute('href')).toBe('/knowledge');
    expect(view.container.querySelector('.knowledge-markdown img')).toBeNull();
  });

  it('immediately hides the previous session and ignores its late refresh', async () => {
    let finishPrevious!: (value: ReturnType<typeof response>) => void;
    vi.mocked(getSessionProjectKnowledge)
      .mockResolvedValueOnce(response())
      .mockReturnValueOnce(new Promise(resolve => { finishPrevious = resolve; }))
      .mockResolvedValueOnce(response([{ ...item, id: 'k2', title: '新会话笔记' }]));

    const { rerender } = render(<ProjectKnowledgePanel active sessionId="s1" clusterId={null} />);
    expect(await screen.findByText('磁盘基线')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: '刷新' }));
    const oldSignal = vi.mocked(getSessionProjectKnowledge).mock.calls[1][1];

    rerender(<ProjectKnowledgePanel active sessionId="s2" clusterId={null} />);
    expect(screen.queryByText('磁盘基线')).toBeNull();
    expect(oldSignal?.aborted).toBe(true);
    expect(await screen.findByText('新会话笔记')).toBeTruthy();

    await act(async () => finishPrevious(response([{ ...item, title: '过期笔记' }])));
    expect(screen.queryByText('过期笔记')).toBeNull();
    expect(screen.getByText('新会话笔记')).toBeTruthy();

    rerender(<ProjectKnowledgePanel active sessionId={null} clusterId={7} />);
    expect(screen.queryByText('新会话笔记')).toBeNull();
    expect(getSessionProjectKnowledge).toHaveBeenCalledTimes(3);
  });

  it('copies only the reviewed note to a chosen personal library', async () => {
    vi.mocked(getSessionProjectKnowledge).mockResolvedValue(response());
    vi.mocked(getKnowledgeBases).mockResolvedValue({ code: 200, data: [systemBase, personalBase], message: '' });
    vi.mocked(createKnowledgeEntry).mockResolvedValue({ code: 200, message: '', data: {
      id: 'entry', knowledgeBaseId: personalBase.id, title: item.title, content: '审核后的笔记', whenToUse: null,
      enabled: true, sortOrder: 0, version: 0, createdAt: null, updatedAt: null,
    } });
    render(<ProjectKnowledgePanel active sessionId="s1" clusterId={7} />);
    fireEvent.click(await screen.findByText(item.title));
    fireEvent.click(screen.getByRole('button', { name: '保存到知识库' }));

    // Ant Design reuses the same generated ID for Collapse and Modal in test mode.
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.getByText('审核要复制的项目笔记')).toBeTruthy();
    expect(createKnowledgeEntry).not.toHaveBeenCalled();
    const content = dialog.getByRole('textbox', { name: 'Markdown 内容' });
    expect(content).toHaveProperty('value', item.body);
    fireEvent.change(content, { target: { value: '审核后的笔记' } });
    const targets = dialog.getByRole('combobox', { name: '目标知识库' });
    await waitFor(() => expect(targets).toHaveProperty('disabled', false));
    fireEvent.mouseDown(targets);
    fireEvent.click(await screen.findByText(personalBase.name));
    expect(screen.queryByText(systemBase.name)).toBeNull();
    fireEvent.click(dialog.getByRole('button', { name: '保存到知识库' }));

    await waitFor(() => expect(createKnowledgeEntry).toHaveBeenCalledExactlyOnceWith(personalBase.id, {
      title: item.title, content: '审核后的笔记', enabled: true,
    }));
    expect((await screen.findByRole('link', { name: personalBase.name })).getAttribute('href')).toBe('/knowledge?base=kb_personal');
    expect(screen.getByText(item.body)).toBeTruthy();
  });

  it('offers no write when only the system guide is available and drops the review on session change', async () => {
    vi.mocked(getSessionProjectKnowledge).mockResolvedValue(response());
    vi.mocked(getKnowledgeBases).mockResolvedValue({ code: 200, data: [systemBase], message: '' });
    const { rerender } = render(<ProjectKnowledgePanel active sessionId="s1" clusterId={7} />);
    fireEvent.click(await screen.findByText(item.title));
    fireEvent.click(screen.getByRole('button', { name: '保存到知识库' }));
    const dialog = within(await screen.findByRole('dialog'));
    expect(await dialog.findByText('请先创建个人知识库')).toBeTruthy();
    expect(dialog.getByRole('button', { name: '保存到知识库' })).toHaveProperty('disabled', true);

    rerender(<ProjectKnowledgePanel active sessionId="s2" clusterId={7} />);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(createKnowledgeEntry).not.toHaveBeenCalled();
  });
});
