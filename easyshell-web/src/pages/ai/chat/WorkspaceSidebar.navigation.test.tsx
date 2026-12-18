import { useState } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { WorkspaceSlots } from '../../../layouts/workspaceSlots';
import AiChat from './index';

vi.mock('../../../components/conversation/ChildSessionsPanel', () => ({ default: () => null, RunningSubagentsStrip: () => null }));

const state = vi.hoisted(() => ({
  send: vi.fn(), selectTargets: vi.fn(), newChat: vi.fn(), detail: vi.fn(), mobile: false,
  empty: false,
  workspaceStatus: vi.fn(),
  acceptContext: () => true,
}));
vi.mock('../../../api/request', () => ({
  default: {
    get: (url: string) => {
      if (url.includes('/auto-approve')) return Promise.resolve({ code: 200, data: { mode: 'OFF', levels: [] } });
      if (url.includes('/snapshot')) return Promise.resolve({ code: 200, data: { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: false } });
      if (url.includes('/ai/usage')) return Promise.resolve({ code: 200, data: { totals: { complete: false, knownInputTokens: 0, knownOutputTokens: 0, inputTokens: null, outputTokens: null }, own: null, descendants: null, items: [] } });
      if (url.includes('/turn-stats')) return Promise.resolve({ code: 200, data: null });
      if (url.includes('/questions')) return Promise.resolve({ code: 200, data: [] });
      if (url.includes('/work')) return Promise.resolve({ code: 200, data: [] });
      return Promise.resolve({ code: 200, data: [] });
    },
    put: () => Promise.resolve({ code: 200, data: { mode: 'OFF', levels: [] } }),
    post: () => Promise.resolve({ code: 200, data: {} }),
  },
  getSessionEpoch: () => 0, subscribeSessionEpoch: () => () => {}
}));
vi.mock('../../../api/chatContext', () => ({
  getChatContext: (sessionId: string) => Promise.resolve({ code: 200, data: {
    sessionId, revision: 0, branchSourceSessionId: null, branchFromMessageId: null, branchBoundary: null,
    canRestore: false, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } }),
}));
vi.mock('../../../api/workspaceStatus', () => ({ getWorkspaceStatus: (...args: unknown[]) => state.workspaceStatus(...args) }));
vi.mock('../../../api/resourceAgent', () => ({ getResourceChatSessionDetail: (id: string) => state.detail(id) }));
vi.mock('../../../hooks/useResponsive', () => ({
  useResponsive: () => ({ isMobile: state.mobile }),
  useMediaQuery: () => false,
}));
vi.mock('../../../hooks/useWorkspaceModels', () => ({ useWorkspaceModels: () => ({ status: 'empty', groups: [], failedProviders: [], configurationUnavailable: false }) }));
vi.mock('react-i18next', () => {
  const t = (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key;
  return { useTranslation: () => ({ t }), initReactI18next: { type: '3rdParty', init: () => {} } };
});
vi.mock('../../../hooks/useAiChat', () => ({ useAiChat: () => {
  const [currentSessionId, setSession] = useState<string | null>(null);
  const [selectedTargetIds, setTargets] = useState<string[]>([]);
  const [activeWorkspaceClusterId, setActiveWorkspaceClusterId] = useState<number | null>(null);
  const [inputValue, setInputValue] = useState('');
  return {
    activeWorkspaceClusterId, setActiveWorkspaceClusterId,
    activeWorkspace: activeWorkspaceClusterId === 42 ? { id: 42, name: 'Production', description: 'Current workspace',
      membershipRevision: 2, agents: state.empty ? [] : [{ id: 'h1', hostname: 'Web' }] } : undefined,
    currentSessionId, selectedTargetIds, token: {}, sessions: [], processDataMap: {}, targetsStatus: 'ready',
    pendingApprovals: [], approvalLoading: false, messages: [], loading: false, isStreaming: false,
    acceptContext: state.acceptContext,
    inputValue, setInputValue, attachments: [],
    hosts: [{ id: 'h1', hostname: 'Web' }],
    targetTreeData: [{ title: state.empty ? 'Production (0)' : 'Production (1)', key: 'cluster_42', value: 'cluster_42', children: state.empty ? [] : [{ title: 'Web', key: 'h1', value: 'h1' }] }],
    setSelectedTargetIds: (ids: string[]) => { state.selectTargets(ids); setTargets(ids); },
    handleNewChat: () => { state.newChat(); setSession(null); },
    handleSelectSession: (id: string) => setSession(id), handleSend: state.send,
    reloadCurrentSessionHistory: vi.fn(),
  };
} }));
vi.mock('./ChatMessages', () => ({ default: () => <div>Message history</div> }));
vi.mock('./ChatInput', () => ({ default: (props: { loading: boolean; onSend: () => void }) => <button disabled={props.loading} onClick={props.onSend}>Send</button> }));
vi.mock('./ProcessModal', () => ({ default: () => null }));

function Locator() {
  const location = useLocation();
  return <output data-testid="url">{location.pathname}{location.search}{location.hash}</output>;
}
function mount(url = '/ai/chat?keep=1#messages') {
  render(<MemoryRouter initialEntries={[url]}><AiChat /><Locator /></MemoryRouter>);
}
beforeEach(() => {
  vi.clearAllMocks();
  state.mobile = false;
  state.empty = false;
  state.workspaceStatus.mockResolvedValue({ code: 200, data: { serverTime: '', sessions: [] } });
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.useRealTimers(); vi.restoreAllMocks(); });

it('reports status failure instead of presenting an authoritative idle snapshot', async () => {
  state.workspaceStatus.mockRejectedValue(new Error('offline'));
  mount();
  expect(await screen.findByText('workspace.statusUnavailable')).toBeTruthy();
});

it('keeps polling requests serial and pauses while the document is hidden', async () => {
  vi.useFakeTimers();
  let hidden = false;
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
  let finish: ((value: unknown) => void) | undefined;
  state.workspaceStatus.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
  mount();
  expect(state.workspaceStatus).toHaveBeenCalledOnce();
  await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
  expect(state.workspaceStatus).toHaveBeenCalledOnce();
  await act(async () => { finish?.({ code: 200, data: { serverTime: '', sessions: [] } }); });
  act(() => { hidden = true; document.dispatchEvent(new Event('visibilitychange')); });
  await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
  expect(state.workspaceStatus).toHaveBeenCalledOnce();
  act(() => { hidden = false; document.dispatchEvent(new Event('visibilitychange')); });
  expect(state.workspaceStatus).toHaveBeenCalledTimes(2);
});

it('immediately replaces a hidden status read and ignores its late settlement', async () => {
  vi.useFakeTimers();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  let release!: () => void;
  state.workspaceStatus.mockImplementationOnce(() => new Promise(resolve => {
    release = () => resolve({ code: 500 });
  }));
  mount();
  const first = state.workspaceStatus.mock.calls[0][0] as AbortSignal;
  await act(async () => {
    hidden.mockReturnValue(true);
    document.dispatchEvent(new Event('visibilitychange'));
    hidden.mockReturnValue(false);
    document.dispatchEvent(new Event('visibilitychange'));
  });
  expect(first.aborted).toBe(true);
  expect(state.workspaceStatus).toHaveBeenCalledTimes(2);
  await act(async () => { release(); await vi.advanceTimersByTimeAsync(5000); });
  expect(screen.queryByText('workspace.statusUnavailable')).toBeNull();
  expect(state.workspaceStatus).toHaveBeenCalledTimes(3);
});

it('routes a sidebar cluster to a persistent workspace and only preselects hosts', () => {
  mount();
  fireEvent.click(screen.getByRole('button', { name: 'Production (1)' }));
  expect(state.newChat).toHaveBeenCalledOnce();
  expect(state.selectTargets).toHaveBeenLastCalledWith(['h1']);
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1&workspace=42#messages');
  expect(state.send).not.toHaveBeenCalled();
  expect(document.querySelector('.workspace-context-title')?.textContent).toBe('Production (1)');
  expect(document.querySelector('.workspace-cluster-summary')?.textContent).toContain('Current workspace');
  expect(screen.queryByRole('alert')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Send' }));
  expect(state.send).toHaveBeenCalledOnce();
});

it('clears the project binding when New Chat starts from a selected project', () => {
  mount();
  fireEvent.click(screen.getByRole('button', { name: 'Production (1)' }));
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1&workspace=42#messages');
  expect(screen.getByRole('button', { name: 'Production (1)' }).getAttribute('aria-pressed')).toBe('true');
  fireEvent.click(screen.getByRole('button', { name: /ai\.chat\.new_chat/ }));
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1#messages');
  expect(screen.getByRole('button', { name: 'Production (1)' }).getAttribute('aria-pressed')).toBe('false');
  expect(screen.queryByText('workspace.targetInvalid')).toBeNull();
  expect(state.send).not.toHaveBeenCalled();
});

it('restores a cluster workspace from the URL without sending and clears it for a new chat', () => {
  mount('/ai/chat?workspace=42&keep=1#messages');
  expect(state.selectTargets).not.toHaveBeenCalled();
  expect(screen.getByRole('button', { name: 'Production (1)' }).getAttribute('aria-pressed')).toBe('true');
  fireEvent.click(screen.getByRole('button', { name: /ai\.chat\.new_chat/ }));
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1#messages');
  expect(screen.getByRole('button', { name: 'Production (1)' }).getAttribute('aria-pressed')).toBe('false');
  expect(state.send).not.toHaveBeenCalled();
});

it.each(['url', 'sidebar'])('allows a loaded empty workspace from the %s without selecting a global host', entry => {
  state.empty = true;
  mount(entry === 'url' ? '/ai/chat?workspace=42' : '/ai/chat');
  if (entry === 'sidebar') {
    fireEvent.click(screen.getByRole('button', { name: 'Production (0)' }));
    expect(state.selectTargets).toHaveBeenLastCalledWith([]);
  }
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?workspace=42');
  expect(screen.getByRole('button', { name: 'Production (0)' }).getAttribute('aria-pressed')).toBe('true');
  expect(document.querySelector('.workspace-context-title')?.textContent).toBe('Production (0)');
  expect(screen.queryByText('workspace.targetInvalid')).toBeNull();
  expect(state.send).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'Send' }));
  expect(state.send).toHaveBeenCalledOnce();
  fireEvent.click(screen.getByRole('button', { name: /ai\.chat\.new_chat/ }));
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
  expect(screen.queryByText('workspace.targetInvalid')).toBeNull();
  expect((screen.getByRole('button', { name: 'Send' }) as HTMLButtonElement).disabled).toBe(false);
  expect(state.send).toHaveBeenCalledOnce();
});

it.each(['workspace=99', 'workspace=', 'workspace=042', 'workspace=42&workspace=42', 'targetCluster=99'])(
  'does not treat an unresolved locator as an empty workspace: %s', query => {
    state.empty = true;
    mount(`/ai/chat?${query}`);
    expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    expect(state.send).not.toHaveBeenCalled();
  },
);

it('blocks preselected members that are still global hosts after the workspace empties', () => {
  const tree = () => <MemoryRouter initialEntries={['/ai/chat']}><AiChat /><Locator /></MemoryRouter>;
  const view = render(tree());
  fireEvent.click(screen.getByRole('button', { name: 'Production (1)' }));
  expect(state.selectTargets).toHaveBeenLastCalledWith(['h1']);
  state.empty = true;
  view.rerender(tree());
  expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Send' }));
  expect(state.send).not.toHaveBeenCalled();
});

it.each([true, false])('renders verified resource and session titles with a clear read-only state (available=%s)', async available => {
  state.detail.mockResolvedValue({ code: 200, data: {
    session: { id: 's1', title: 'Incident investigation', resourceAgentId: 'r1' },
    resourceAgent: { id: 'r1', displayName: 'Production', resourceType: 'CLUSTER', resourceId: '42', resourceGeneration: 7,
      qualification: { conversationAvailable: available, executionAvailable: available, historyReadable: true, reason: 'READ_ONLY_AVAILABLE' } },
  } });
  mount('/ai/chat?session=s1');
  await screen.findByRole('heading', { name: 'Incident investigation' });
  expect(document.querySelector('.workspace-context-title')?.textContent).toBe('Production');
  expect(screen.getByText('Message history')).toBeTruthy();
  if (available) expect(screen.queryByText('workspace.resourceSessionReadOnly')).toBeNull();
  else expect(screen.getByText('workspace.resourceSessionReadOnly')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Send' }));
  expect(state.send).toHaveBeenCalledTimes(available ? 1 : 0);
});

it('offers the same cluster shortcut in the mobile drawer and closes it after selection', async () => {
  state.mobile = true;
  function MobileFrame() {
    const [open, setOpen] = useState(true);
    const [sidebar, setSidebar] = useState<HTMLDivElement | null>(null);
    return <WorkspaceSlots.Provider value={{ sidebar, header: null, contentWidth: 360, remember: vi.fn(), closeDrawer: () => setOpen(false) }}>
      {open && <div role="dialog" ref={setSidebar} />}
      <AiChat />
      <Locator />
    </WorkspaceSlots.Provider>;
  }
  render(<MemoryRouter initialEntries={['/ai/chat']}><MobileFrame /></MemoryRouter>);
  expect(screen.getByRole('dialog').contains(screen.getByRole('button', { name: 'Production (1)' }))).toBe(true);
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Production (1)' })); });
  expect(state.selectTargets).toHaveBeenLastCalledWith(['h1']);
  expect(state.send).not.toHaveBeenCalled();
  expect(screen.getByTestId('url').textContent).toBe('/ai/chat?workspace=42');
  expect(screen.queryByRole('dialog')).toBeNull();
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Production (1)' })).toBeNull());
});
