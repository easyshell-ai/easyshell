import { StrictMode, useState } from 'react';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import AiChat from './index';
import ComposerApproval, { type ComposerApprovalProps } from './ComposerApproval';
import type { TreeNode } from './types';
import type { ResourceChatSessionDetailVO } from '../../../types/resourceAgent';
import type { SessionApproval } from '../../../api/ai';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { mergeTimelineApprovals } from './timeline';
import { projectShellApprovalHistory } from './shellInvocations';
import type { ApprovalRequest } from './types';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import { WorkspaceSlots } from '../../../layouts/workspaceSlots';
import capabilityLabels from '../../../i18n/capabilityPreview.json';

vi.mock('../../../components/conversation/ChildSessionsPanel', () => ({ default: () => null, RunningSubagentsStrip: () => null }));
vi.mock('./components', () => ({ ApprovalCard: () => null }));

const state = vi.hoisted(() => ({
  epoch: 0, listeners: new Set<() => void>(), mobile: false,
  select: vi.fn(), newChat: vi.fn(), restored: null as string | null,
  setSession: undefined as undefined | ((id: string | null) => void),
  hosts: [{ id: 'h1', hostname: 'Web one', ip: '10.0.0.1' }, { id: 'h2', hostname: 'Web two', ip: '10.0.0.2' }],
  tree: [] as TreeNode[], status: 'ready' as 'loading' | 'ready' | 'error',
  selected: vi.fn(), send: vi.fn(), keyDown: vi.fn(), suggested: vi.fn(), retry: vi.fn(),
  refresh: undefined as undefined | (() => void),
  detail: vi.fn(), tools: vi.fn(), admission: undefined as unknown,
  rejectSelect: false,
  child: false,
  draft: 'Investigate',
  approve: vi.fn(), reject: vi.fn(),
  approvals: [] as SessionApproval[],
  approvalHistory: [] as ApprovalHistoryItem[],
  contextRead: vi.fn(), contextRevert: vi.fn(), contextRestore: vi.fn(), contextCommit: vi.fn(), contextFork: vi.fn(),
  reloadContext: vi.fn(),
  opsSetup: vi.fn(),
  opsSession: null as SessionApproval['opsSession'],
  saveOpsApprovals: vi.fn(),
  messages: [{ id: 21, sessionId: 'alpha', role: 'user', content: 'Reverted user question', createdAt: '' }],
}));
vi.mock('../../../hooks/useChatSnapshot', () => ({
  useChatSnapshot: () => ({
    opsSession: state.opsSession,
    approvals: state.approvals, approvalHistory: state.approvalHistory, questions: [], history: [], workStates: {}, answering: null, runEnded: false,
    loading: false, refresh: vi.fn(), approve: state.approve, reject: state.reject, decide: vi.fn(), act: vi.fn(),
  }),
}));
vi.mock('../../../api/chatContext', () => ({
  getChatContext: (...args: unknown[]) => state.contextRead(...args),
  revertChatContext: (...args: unknown[]) => state.contextRevert(...args),
  restoreChatContext: (...args: unknown[]) => state.contextRestore(...args),
  commitChatContext: (...args: unknown[]) => state.contextCommit(...args),
  forkChatContext: (...args: unknown[]) => state.contextFork(...args),
}));
vi.mock('../../../api/workspaceStatus', () => ({ getWorkspaceStatus: () => Promise.resolve({
  code: 200, data: { serverTime: '', sessions: [] },
}) }));
vi.mock('../../../api/resourceAgent', () => ({ getResourceChatSessionDetail: (id: string) => state.detail(id) }));
vi.mock('../../../api/request', () => ({
  default: {
    get: (url: string) => {
      if (url.includes('/ops/configurations/')) return state.opsSetup(url);
      if (url.endsWith('/plan-approval')) return state.opsSetup(url);
      if (url.includes('/auto-approve')) return Promise.resolve({ code: 200, data: { mode: 'OFF', levels: [], version: 0 } });
      if (url.includes('/snapshot')) return Promise.resolve({ code: 200, data: { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: false } });
      if (url.includes('/ai/usage')) return Promise.resolve({ code: 200, data: { totals: { complete: false, knownInputTokens: 0, knownOutputTokens: 0, inputTokens: null, outputTokens: null }, own: null, descendants: null, items: [] } });
      if (url.includes('/turn-stats')) return Promise.resolve({ code: 200, data: null });
      if (url.includes('/questions')) return Promise.resolve({ code: 200, data: [] });
      if (url.includes('/work')) return Promise.resolve({ code: 200, data: [] });
      return Promise.resolve({ code: 200, data: [] });
    },
    put: (url: string, data: unknown) => url.includes('/ops/plans/')
      ? state.saveOpsApprovals(url, data) : Promise.resolve({ code: 200, data: { mode: 'OFF', levels: [], version: 1 } }),
    post: () => Promise.resolve({ code: 200, data: {} }),
  },
  getSessionEpoch: () => state.epoch,
  subscribeSessionEpoch: (listener: () => void) => {
    state.listeners.add(listener);
    return () => { state.listeners.delete(listener); };
  },
}));
vi.mock('../../../hooks/useResponsive', () => ({
  useResponsive: () => ({ isMobile: state.mobile }),
  useMediaQuery: () => false,
}));
vi.mock('react-i18next', () => {
  const t = (key: string) => key;
  return { useTranslation: () => ({ t }), initReactI18next: { type: '3d', init: () => {} } };
});
vi.mock('../../../hooks/useAiChat', () => ({
  useAiChat: (options: unknown) => {
    state.admission = options;
    const [currentSessionId, setSession] = useState<string | null>(state.restored);
    const [context, setContext] = useState<{ revision: number; activeMessages: unknown[] }>();
    const [acceptContext] = useState(() => (view: NonNullable<typeof context>) => { setContext(view); return true; });
    const [selectedTargetIds, setSelectedTargetIds] = useState<string[]>([]);
    const [inputValue, setInputValue] = useState(state.draft);
    const [, refresh] = useState(0);
    state.refresh = () => refresh(value => value + 1);
    state.setSession = setSession;
    return {
      currentSessionId, sessions: state.child ? [{ id: 'child', title: 'Child task', parentSessionId: 'alpha' }] : [], token: {}, processDataMap: {},
      hosts: state.hosts, targetTreeData: state.tree, targetsStatus: state.status, attachments: [],
      selectedTargetIds, loadingTargets: state.status === 'loading', inputValue, setInputValue,
      setTransientInputValue: (value: string) => { setInputValue(value); return () => setInputValue(''); },
      inputRef: { current: null },
      messages: state.messages,
      acceptContext, history: context && { revision: context.revision, messages: context.activeMessages },
      setSelectedTargetIds: (ids: string[]) => { state.selected(ids); setSelectedTargetIds(ids); },
      handleSend: state.send, handleKeyDown: state.keyDown,
      reloadCurrentSessionHistory: state.reloadContext,
      handleSuggestedPrompt: state.suggested, handleRetry: state.retry,
      setEnableTools: state.tools,
      pendingApprovals: [], rememberOpsSession: vi.fn(),
      handleSelectSession: (id: string) => { state.select(id); if (state.rejectSelect) return false; setSession(id); },
      handleNewChat: () => { state.newChat(); setSession(null); },
    };
  },
}));
vi.mock('./ChatSidebar', () => ({ default: (props: {
  onSelectSession: (id: string) => void; onNewChat: () => void;
}) => <aside>
  <button onClick={() => props.onSelectSession('alpha')}>Alpha</button>
  <button onClick={() => props.onSelectSession('beta')}>Beta</button>
  <button onClick={props.onNewChat}>New</button>
</aside> }));
vi.mock('./SessionShellInline', () => ({ default: ({ approvals }: { approvals: SessionApproval[] }) =>
  <output data-testid="shell-approvals">{approvals.map(item => item.id).join(',')}</output> }));
vi.mock('./ChatMessages', () => ({ default: (props: {
  currentSessionId: string; onSuggestedPrompt: (text: string) => void; onRetry: (index: number) => void;
  onApprove: (taskId: string) => void; onReject: (taskId: string) => void;
  onAlwaysApprove: (taskId: string) => void;
  pendingApprovals: ApprovalRequest[]; approvalHistory: ApprovalHistoryItem[];
  contextActionsDisabled: boolean; onRevertMessage: (id: number) => void;
  onBranchMessage: (id: number, boundary: 'BEFORE' | 'THROUGH') => void;
}) => <>
  <output data-testid="session">{props.currentSessionId}</output>
  <output data-testid="approvals">{mergeTimelineApprovals(props.pendingApprovals, props.approvalHistory)
    .filter(item => item.status === 'pending').map(item => item.taskId).sort().join(',')}</output>
  <button onClick={() => props.onSuggestedPrompt('Investigate')}>Suggested</button>
  <button onClick={() => props.onRetry(0)}>Retry</button>
  <button onClick={() => props.onApprove('pending-task')}>Approve pending task</button>
  <button onClick={() => props.onReject('pending-task')}>Reject pending task</button>
  {props.pendingApprovals.map(approval =>
    <button key={approval.taskId} onClick={() => props.onAlwaysApprove(approval.taskId)}>Request reuse {approval.taskId}</button>)}
  <button disabled={props.contextActionsDisabled} onClick={() => props.onRevertMessage(21)}>Revert message</button>
  <button disabled={props.contextActionsDisabled} onClick={() => props.onBranchMessage(21, 'BEFORE')}>Branch before</button>
  <button disabled={props.contextActionsDisabled} onClick={() => props.onBranchMessage(22, 'THROUGH')}>Branch through</button>
</> }));
vi.mock('./ChatInput', () => ({ default: (props: {
  approval?: ComposerApprovalProps;
  loading: boolean; selectedTargetIds: string[]; onSend: () => void; resourceScopeLocked: boolean;
  inputValue: string; readOnly: boolean;
  onEnableToolsChange: (enabled: boolean) => void;
  onKeyDown: React.KeyboardEventHandler<HTMLInputElement>; onSelectedTargetIdsChange: (ids: string[]) => void;
}) => <>
  {props.approval && <ComposerApproval key={props.approval.sessionId} {...props.approval} mobile={state.mobile} allowMcp={false} />}
  <output data-testid="targets">{props.selectedTargetIds.join(',')}</output>
  <output data-testid="composer-value">{props.inputValue}</output>
  <output data-testid="scope-locked">{String(props.resourceScopeLocked)}</output>
  <button disabled={props.loading} onClick={props.onSend}>Send</button>
  <input aria-label="Composer" readOnly={props.readOnly} onKeyDown={props.onKeyDown} />
  <button onClick={() => props.onSelectedTargetIdsChange(['h2'])}>Choose host</button>
  <button onClick={() => props.onSelectedTargetIdsChange([])}>Clear targets</button>
  <button onClick={() => props.onEnableToolsChange(true)}>Enable tools</button>
</> }));
vi.mock('./ProcessModal', () => ({ default: () => null }));

function Navigation() {
  const location = useLocation();
  const navigate = useNavigate();
  return <>
    <output data-testid="url">{location.pathname}{location.search}{location.hash}</output>
    <button onClick={() => navigate(-1)}>Back</button>
    <button onClick={() => navigate(1)}>Forward</button>
    <button onClick={() => navigate('/ai/chat?targetHost=h2')}>Target two</button>
    <button onClick={() => navigate('/ai/chat?targetHost=missing')}>Missing target</button>
    <button onClick={() => navigate('/ai/chat?session=beta')}>Session beta</button>
  </>;
}
function mount(url = '/ai/chat', strict = false) {
  const content = <VerifiedSessionContext.Provider value={{ epoch: state.epoch, userId: 1 }}>
    <MemoryRouter initialEntries={[url]}><AiChat /><Navigation /></MemoryRouter>
  </VerifiedSessionContext.Provider>;
  return render(strict ? <StrictMode>{content}</StrictMode> : content);
}
function changeEpoch() {
  state.epoch++;
  state.listeners.forEach(listener => listener());
}

it.each([
  ['OPS_PLAN', capabilityLabels['en-US'].examples.OPS_PLAN],
  ['ADD_HOST', capabilityLabels['en-US'].addHost],
])('loads the %s example once as an editable new draft, without selecting hosts or sending', async (key, text) => {
  state.draft = '';
  mount(`/ai/chat?example=${key}`, true);
  await waitFor(() => expect(screen.getByTestId('url').textContent).toBe('/ai/chat'));
  expect(screen.getByTestId('composer-value').textContent).toBe(text);
  expect(state.newChat).toHaveBeenCalledOnce();
  expect(state.selected).not.toHaveBeenCalled();
  expect(state.send).not.toHaveBeenCalled();
});

it('keeps an unsent draft when the user declines an example', async () => {
  state.draft = 'unfinished question';
  mount('/ai/chat?example=OPS_PLAN');
  fireEvent.click(await screen.findByRole('button', { name: 'common.cancel' }));
  await waitFor(() => expect(screen.getByTestId('url').textContent).toBe('/ai/chat'));
  expect(screen.getByTestId('composer-value').textContent).toBe(state.draft);
  expect(state.newChat).not.toHaveBeenCalled();
  expect(state.send).not.toHaveBeenCalled();
});

it.each(['ops_config_web', 'ops_incident_example', 'scan_4_3'])('keeps an ordinary transcript independent of its name (%s)', async sessionId => {
  mount(`/ai/chat?session=${sessionId}`);
  await waitFor(() => expect(screen.getByTestId('session').textContent).toBe(sessionId));
  await waitFor(() => expect(screen.getByTestId('scope-locked').textContent).toBe('false'));
  expect(state.opsSetup).not.toHaveBeenCalled();
  expect(screen.queryByRole('button', { name: 'Ask AI about this incident' })).toBeNull();
  expect(screen.getByRole('textbox', { name: 'Composer' })).toBeTruthy();
});

it('opens the configuring plan immediately and attaches its server-started run without sending again', async () => {
  const sessionId = 'opaque-web';
  state.opsSession = 'CONFIGURATION';
  const response = {
    code: 200,
    data: { planId: 18, planName: 'Web monitoring', planDeleted: false, objective: 'Investigate 5xx responses',
      configuration: { sessionId, status: 'PENDING', runId: null as string | null } },
  };
  state.opsSetup.mockResolvedValue(response);
  mount(`/ai/chat?session=${sessionId}&returnPlan=18&plansPage=2&section=rules`);
  expect(await screen.findByRole('heading', { name: 'Web monitoring' })).toBeTruthy();
  expect(screen.getByText('Investigate 5xx responses')).toBeTruthy();
  expect(screen.getByRole('link', { name: 'aiOps.planView.title' }).getAttribute('href'))
    .toBe('/ai/ops/plans/18?section=rules&plansPage=2');
  expect(screen.getByTestId('scope-locked').textContent).toBe('true');
  expect((screen.getByRole('button', { name: 'Send' }) as HTMLButtonElement).disabled).toBe(true);
  expect(state.reloadContext).not.toHaveBeenCalled();
  state.opsSetup.mockResolvedValue({ ...response, data: { ...response.data,
    configuration: { sessionId, status: 'COMPLETED', runId: 'background-setup-run' },
  } });
  await waitFor(() => expect(state.reloadContext).toHaveBeenCalledExactlyOnceWith(true), { timeout: 4000 });
  expect(state.newChat).not.toHaveBeenCalled();
  expect(state.send).not.toHaveBeenCalled();
});

async function openApproval() {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  const trigger = await screen.findByRole('button', { name: 'workspace.autoApprove.title' });
  expect(screen.queryByRole('switch', { name: 'workspace.autoApprove.toggle' })).toBeNull();
  fireEvent.click(trigger);
  return screen.findByRole<HTMLButtonElement>('switch', { name: 'workspace.autoApprove.toggle' });
}

it('uses the incident session owner and revision for the composer policy instead of the return link', async () => {
  state.opsSession = 'INCIDENT';
  state.opsSetup.mockResolvedValue({ code: 200, data: {
    sessionId: 'opaque-incident', planId: 14, approvals: { version: 2, approvalRevision: 5, levels: ['LOW', 'MEDIUM'] },
  } });
  state.saveOpsApprovals.mockResolvedValue({ code: 200 });
  mount('/ai/chat?session=opaque-incident&returnPlan=999');
  const toggle = await openApproval();
  expect(toggle.getAttribute('aria-checked')).toBe('true');
  expect(state.opsSetup).toHaveBeenCalledWith('/v1/ai/ops/sessions/opaque-incident/plan-approval');
  await waitFor(() => expect(toggle.disabled).toBe(false));
  fireEvent.click(toggle);
  expect(state.saveOpsApprovals).toHaveBeenCalledExactlyOnceWith('/v1/ai/ops/plans/14/auto-approve',
    { version: 2, approvalRevision: 5, levels: [], incidentScriptLevels: [] });
  expect(state.approve).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('Session beta'));
  await waitFor(() => expect(screen.queryByRole('switch', { name: 'workspace.autoApprove.toggle' })).toBeNull());
});

it.each(['disabled', 'failed'])('waits for the first incident policy and releases manual actions when %s', async outcome => {
  const sessionId = 'incident-policy-pending';
  state.opsSession = 'INCIDENT';
  state.restored = sessionId;
  let complete!: (result: unknown) => void;
  state.opsSetup.mockReturnValue(new Promise(resolve => { complete = resolve; }));
  state.approvals = [{ id: 'script', sessionId, opsSession: 'INCIDENT', name: 'Read status',
    source: 'ai_auto', canConfirm: true, riskLevel: 'MEDIUM' }];
  mount(`/ai/chat?session=${sessionId}`);
  await waitFor(() => expect(state.opsSetup).toHaveBeenCalled());
  const shown = () => screen.getByTestId('approvals').textContent;
  expect(shown()).toBe('');
  await act(async () => complete(outcome === 'failed' ? { code: 503 } : { code: 200, data: {
    sessionId, planId: 14, approvals: { version: 2, approvalRevision: 5, levels: [], incidentScriptLevels: [] },
  } }));
  expect(shown()).toBe('script');
  expect(state.approve).not.toHaveBeenCalled();
});

it('gives a matching plan script a bounded decision window without delaying uncovered risks', async () => {
  const sessionId = 'incident-with-approval';
  state.opsSession = 'INCIDENT';
  let complete!: (result: unknown) => void;
  state.opsSetup.mockReturnValue(new Promise(resolve => { complete = resolve; }));
  const script = { sessionId, opsSession: 'INCIDENT' as const, name: 'Read status', source: 'ai_auto', canConfirm: true };
  state.approvals = [{ ...script, id: 'covered', riskLevel: 'MEDIUM' }, { ...script, id: 'manual', riskLevel: 'HIGH' }];
  state.approvalHistory = projectShellApprovalHistory(['covered', 'history-only'].map(taskId =>
    ({ taskId, source: 'ai_auto', state: 'PENDING_CONFIRMATION', riskLevel: 'MEDIUM' })), [{
    invocationId: 'call', toolName: 'executeScript', command: 'df', approvalTaskId: 'shell-first',
    approvalStatus: 'pending', executionStatus: 'PENDING_CONFIRMATION', receiptAvailable: false,
  }]);
  mount(`/ai/chat?session=${sessionId}`);
  const shown = () => screen.getByTestId('approvals').textContent;
  await waitFor(() => expect(state.opsSetup).toHaveBeenCalled());
  expect(shown()).toBe('');
  fireEvent.click(screen.getAllByRole('button', { name: 'workspace.shellExecution' })[0]);
  expect((await screen.findByTestId('shell-approvals')).textContent).toBe('');
  await act(async () => complete({ code: 200, data: {
    sessionId, planId: 14, approvals: { version: 2, approvalRevision: 5, levels: ['MEDIUM', 'HIGH'], incidentScriptLevels: ['MEDIUM'] },
  } }));
  expect(shown()).toBe('manual');
  expect(screen.getByTestId('shell-approvals').textContent).toBe('manual');
  await waitFor(() => expect(shown()).toBe('covered,history-only,manual,shell-first'), { timeout: 3000 });
  expect(screen.getByTestId('shell-approvals').textContent).toBe('covered,manual');
  expect(state.approve).not.toHaveBeenCalled();
});

it('preselects only low without granting a pending medium script before the switch is enabled', async () => {
  const sessionId = 'off-incident';
  state.opsSession = 'INCIDENT';
  state.opsSetup.mockResolvedValue({ code: 200, data: {
    sessionId, planId: 14, approvals: { version: 2, approvalRevision: 5, levels: [], incidentScriptLevels: [] },
  } });
  state.approvals = [{ id: 'script', sessionId, opsSession: 'INCIDENT', name: 'Read status',
    source: 'ai_auto', canConfirm: true, riskLevel: 'MEDIUM' }];
  state.saveOpsApprovals.mockResolvedValue({ code: 200 });
  mount(`/ai/chat?session=${sessionId}`);
  const toggle = await openApproval();
  const medium = screen.getByRole<HTMLInputElement>('checkbox', { name: /workspace\.autoApprove\.risk\.medium\.label/ });
  expect(medium.checked).toBe(true);
  fireEvent.click(medium);
  expect(medium.checked).toBe(false);
  expect(state.saveOpsApprovals).not.toHaveBeenCalled();
  expect(screen.getByTestId('approvals').textContent).toBe('script');
  fireEvent.click(toggle);
  expect(state.saveOpsApprovals).toHaveBeenCalledExactlyOnceWith('/v1/ai/ops/plans/14/auto-approve',
    { version: 2, approvalRevision: 5, levels: ['LOW'], incidentScriptLevels: ['LOW'] });
  expect(state.approve).not.toHaveBeenCalled();
});

it('never extends a partial script grant by selecting another risk and allows independent revocation', async () => {
  const sessionId = 'partial-incident';
  state.opsSession = 'INCIDENT';
  const policy = (approvalRevision: number, levels: string[]) => ({ code: 200, data: {
    sessionId, planId: 14, approvals: { version: 2, approvalRevision, levels, incidentScriptLevels: ['LOW'] },
  } });
  state.opsSetup.mockResolvedValue(policy(5, ['LOW', 'MEDIUM']));
  state.saveOpsApprovals.mockResolvedValue({ code: 200 });
  mount(`/ai/chat?session=${sessionId}`);
  await openApproval();
  const levels = ['LOW', 'MEDIUM', 'HIGH'];
  state.opsSetup.mockResolvedValue(policy(6, levels));
  const high = screen.getByRole<HTMLInputElement>('checkbox', { name: /workspace\.autoApprove\.risk\.high\.label/ });
  fireEvent.click(high);
  const path = '/v1/ai/ops/plans/14/auto-approve';
  expect(state.saveOpsApprovals).toHaveBeenCalledExactlyOnceWith(path,
    { version: 2, approvalRevision: 5, levels, incidentScriptLevels: ['LOW'] });
  await waitFor(() => expect(high.checked && !high.disabled).toBe(true));
  fireEvent.click(screen.getByRole('button', { name: 'opsPlanForm.manualScripts' }));
  expect(state.saveOpsApprovals).toHaveBeenLastCalledWith(path,
    { version: 2, approvalRevision: 6, levels, incidentScriptLevels: [] });
});

it('restores the previous script scope after cycling an older plan and allows explicit extension', async () => {
  state.opsSession = 'INCIDENT';
  const sessionId = 'legacy-incident';
  const policy = (approvalRevision: number, levels: string[]) => ({ code: 200, data: {
    sessionId, planId: 14, approvals: { version: 2, approvalRevision, levels, incidentScriptLevels: [] },
  } });
  state.opsSetup.mockResolvedValue(policy(5, ['HIGH']));
  state.saveOpsApprovals.mockResolvedValue({ code: 200, data: policy(6, []).data.approvals });
  mount(`/ai/chat?session=${sessionId}`);
  const toggle = await openApproval();
  const ready = (checked: boolean) => waitFor(() => {
    expect(toggle.disabled).toBe(false);
    expect(toggle.getAttribute('aria-checked')).toBe(String(checked));
  });
  await ready(true);
  state.opsSetup.mockResolvedValue(policy(6, []));
  fireEvent.click(toggle);
  await ready(false);
  state.opsSetup.mockResolvedValue(policy(7, ['HIGH']));
  fireEvent.click(toggle);
  await ready(true);
  const path = '/v1/ai/ops/plans/14/auto-approve';
  expect(state.saveOpsApprovals).toHaveBeenLastCalledWith(path,
    { version: 2, approvalRevision: 6, levels: ['HIGH'], incidentScriptLevels: [] });
  fireEvent.click(await screen.findByRole('button', { name: 'aiOps.includeScripts' }));
  expect(state.saveOpsApprovals).toHaveBeenLastCalledWith(path,
    { version: 2, approvalRevision: 7, levels: ['HIGH'], incidentScriptLevels: ['HIGH'] });
});

it('keeps configuration waiting for its original decision instead of starting a new message', async () => {
  const sessionId = 'ops_config_waiting';
  state.opsSession = 'CONFIGURATION';
  state.saveOpsApprovals.mockResolvedValue({ code: 200, data: { version: 3, approvalRevision: 8, levels: ['LOW', 'MEDIUM'] } });
  state.opsSetup.mockResolvedValue({ code: 200, data: {
    planId: 18, planName: 'Web monitoring', planDeleted: false,
    approvals: { version: 3, approvalRevision: 7, levels: [] },
    configuration: { sessionId, status: 'WAITING', runId: 'waiting-run' },
  } });
  mount(`/ai/chat?session=${sessionId}`);
  expect(await screen.findByText('aiOps.setupWaitingForDecision')).toBeTruthy();
  fireEvent.click(await openApproval());
  expect(state.saveOpsApprovals).toHaveBeenCalledExactlyOnceWith('/v1/ai/ops/plans/18/auto-approve',
    { version: 3, approvalRevision: 7, levels: ['LOW', 'MEDIUM'], incidentScriptLevels: ['LOW', 'MEDIUM'] });
  expect(state.approve).not.toHaveBeenCalled();
  const send = screen.queryByRole<HTMLButtonElement>('button', { name: 'Send' });
  expect(send?.disabled ?? true).toBe(true);
  const composer = screen.queryByRole('textbox', { name: 'Composer' });
  if (composer) fireEvent.keyDown(composer, { key: 'Enter', code: 'Enter' });
  fireEvent.click(screen.getByRole('button', { name: 'Suggested' }));
  expect(state.send).not.toHaveBeenCalled();
  expect(state.suggested).not.toHaveBeenCalled();
});

it.each(['WAITING', 'CANCELLED', 'UNKNOWN'])('keeps the original %s setup without approval settings read-only', async status => {
  const sessionId = 'original-setup';
  state.opsSession = 'CONFIGURATION';
  state.opsSetup.mockResolvedValue({ code: 200, data: {
    planId: 18, planName: 'Web monitoring', planDeleted: false,
    configuration: { sessionId, status, runId: 'original-run' },
  } });
  mount(`/ai/chat?session=${sessionId}`);
  await screen.findByRole('heading', { name: 'Web monitoring' });
  expect(screen.getByTestId('session').textContent).toBe(sessionId);
  expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Composer' }).readOnly).toBe(true);
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(true);
  expect(screen.queryByRole('button', { name: 'workspace.autoApprove.title' })).toBeNull();
  expect(state.send).not.toHaveBeenCalled();
});

it('edits the actual plan after setup is complete and keeps unversioned or passive controls disabled', async () => {
  const sessionId = 'ops_config_complete';
  state.opsSession = 'CONFIGURATION';
  const setup = (approvalRevision?: number) => ({ code: 200, data: {
    planId: 18, planName: 'Web monitoring', planDeleted: false,
    approvals: { version: 6, approvalRevision, levels: ['HIGH'] },
    configuration: { sessionId, status: 'COMPLETED', runId: 'done' },
  } });
  state.opsSetup.mockResolvedValue(setup());
  const first = mount(`/ai/chat?session=${sessionId}`);
  expect((await openApproval()).disabled).toBe(true);
  first.unmount();
  state.opsSetup.mockResolvedValue(setup(13));
  const evidence = mount(`/ai/chat?session=${sessionId}&view=evidence`);
  expect((await openApproval()).disabled).toBe(true);
  evidence.unmount();
  expect(state.saveOpsApprovals).not.toHaveBeenCalled();
  state.saveOpsApprovals.mockResolvedValue({ code: 200, data: { version: 6, approvalRevision: 14, levels: [] } });
  mount(`/ai/chat?session=${sessionId}&returnPlan=999`);
  const current = await openApproval();
  await waitFor(() => expect(current.disabled).toBe(false));
  fireEvent.click(current);
  expect(state.saveOpsApprovals).toHaveBeenCalledExactlyOnceWith('/v1/ai/ops/plans/18/auto-approve',
    { version: 6, approvalRevision: 13, levels: [], incidentScriptLevels: [] });
});

it('reverts immediately without a dialog or top alert, then restores inline', async () => {
  state.contextRevert.mockResolvedValue({ code: 200, data: {
    sessionId: 'alpha', revision: 8, canRestore: true, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } });
  state.contextRestore.mockResolvedValue({ code: 200, data: {
    sessionId: 'alpha', revision: 9, canRestore: false, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } });
  mount('/ai/chat?session=alpha');
  await waitFor(() => expect((screen.getByRole('button', { name: 'Revert message' }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: 'Revert message' }));
  await waitFor(() => expect(state.contextRevert).toHaveBeenCalledWith('alpha', 21, 7));
  await waitFor(() => expect(screen.getByTestId('composer-value').textContent).toBe('Reverted user question'));
  expect(screen.queryByRole('dialog')).toBeNull();
  const status = await waitFor(() => {
    const node = document.querySelector<HTMLElement>('.workspace-context-inline');
    expect(node).toBeTruthy();
    return node!;
  });
  expect(status.textContent).toContain('workspace.context.reverted');
  expect(status.closest('.ant-alert')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.restore' }));
  await waitFor(() => expect((screen.getByRole('button', { name: /workspace.context.confirm/ }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: /workspace.context.confirm/ }));
  await waitFor(() => expect(state.contextRestore).toHaveBeenCalledWith('alpha', 8));
  expect(state.approve).not.toHaveBeenCalled();
});
it('finalizes a revert only after explicit confirmation', async () => {
  state.contextRead.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: {
    sessionId, revision: 8, canRestore: true, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } }));
  state.contextCommit.mockResolvedValue({ code: 200, data: {
    sessionId: 'alpha', revision: 9, canRestore: false, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } });
  mount('/ai/chat?session=alpha');
  await waitFor(() => expect(screen.getByRole('button', { name: 'workspace.context.commit' })).toBeTruthy());
  expect(state.contextCommit).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.commit' }));
  expect(screen.getByRole('dialog').textContent).toContain('workspace.context.commitDescription');
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.confirm' }));
  await waitFor(() => expect(state.contextCommit).toHaveBeenCalledWith('alpha', 8));
  expect(state.contextRestore).not.toHaveBeenCalled();
});

it('retries a failed branch with its original idempotency key and opens the returned user session', async () => {
  state.contextFork.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ code: 200, data: {
    sessionId: 'forked', revision: 0, externalOperationsReverted: false,
  } });
  mount('/ai/chat?session=alpha');
  await waitFor(() => expect((screen.getByRole('button', { name: 'Branch through' }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: 'Branch through' }));
  fireEvent.click(screen.getByRole('button', { name: 'workspace.context.confirm' }));
  await waitFor(() => expect(screen.getByRole('dialog').textContent).toContain('workspace.context.failed'));
  await waitFor(() => expect((screen.getByRole('button', { name: /workspace.context.confirm/ }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: /workspace.context.confirm/ }));
  await waitFor(() => expect(state.contextFork).toHaveBeenCalledTimes(2));
  expect(state.contextFork.mock.calls[0]).toEqual(['alpha', 22, 'THROUGH', 7, expect.any(String)]);
  expect(state.contextFork.mock.calls[1]).toEqual(state.contextFork.mock.calls[0]);
  await waitFor(() => expect(screen.getByTestId('url').textContent).toContain('session=forked'));
  expect(state.select.mock.calls.filter(([id]) => id === 'forked')).toHaveLength(1);
});
it('refreshes a stale revision conflict without applying a local mutation', async () => {
  state.contextRevert.mockResolvedValue({ code: 409 });
  mount('/ai/chat?session=alpha');
  await waitFor(() => expect((screen.getByRole('button', { name: 'Revert message' }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: 'Revert message' }));
  await waitFor(() => expect(screen.getByText('workspace.context.conflict')).toBeTruthy());
  expect(screen.getByText('workspace.context.conflict').closest('.ant-alert')).toBeNull();
  expect(state.contextRead.mock.calls.length).toBeGreaterThan(1);
  expect(screen.getByTestId('session').textContent).toBe('alpha');
});
it('shows context unavailable when the committed mutation cannot refresh hook history', async () => {
  state.reloadContext.mockResolvedValue(false);
  state.contextRevert.mockResolvedValue({ code: 200, data: {
    sessionId: 'alpha', revision: 8, canRestore: true, activeMessages: [], revertedMessages: [], externalOperationsReverted: false,
  } });
  mount('/ai/chat?session=alpha');
  await waitFor(() => expect((screen.getByRole('button', { name: 'Revert message' }) as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByRole('button', { name: 'Revert message' }));
  await waitFor(() => expect(state.reloadContext).toHaveBeenCalledOnce());
  expect(await screen.findByText('workspace.context.unavailable')).toBeTruthy();
  expect((screen.getByRole('button', { name: 'Revert message' }) as HTMLButtonElement).disabled).toBe(true);
});
it('makes a server-identified child conversation read-only and returns to its parent', async () => {
  state.child = true;
  mount('/ai/chat?session=child');
  await waitFor(() => expect(screen.getByTestId('session').textContent).toBe('child'));
  expect(screen.queryByRole('textbox', { name: 'Composer' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Suggested' }));
  expect(state.suggested).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'workspace.returnToParent' }));
  await waitFor(() => expect(state.select).toHaveBeenCalledWith('alpha'));
});
beforeEach(() => {
  state.draft = 'Investigate';
  vi.clearAllMocks();
  state.opsSetup.mockResolvedValue({ code: 404 });
  state.opsSession = null;
  state.approve.mockResolvedValue({ ok: true });
  state.approvals = [];
  state.approvalHistory = [];
  localStorage.removeItem('easyshell-chat-auto-approve:user:1');
  state.reject.mockResolvedValue({ ok: true });
  state.child = false;
  state.epoch = 0;
  state.mobile = false;
  state.restored = null;
  state.rejectSelect = false;
  state.listeners.clear();
  state.status = 'ready';
  state.reloadContext.mockResolvedValue(true);
  state.contextRead.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: {
    sessionId, revision: 7, canRestore: false, activeMessages: [
      { id: 21, sessionId, role: 'user', content: 'Reverted user question' },
      { id: 22, sessionId, role: 'assistant', content: 'Earlier reply' },
    ], revertedMessages: [], externalOperationsReverted: false,
  } }));
  state.detail.mockImplementation((id: string) => Promise.resolve({ code: 200, data: {
    session: { id, resourceAgentId: null }, resourceAgent: null,
  } }));
  state.tree = [{ title: 'Production (2)', key: 'cluster_c1', value: 'cluster_c1', selectable: false, children: [
    { title: 'Web one (10.0.0.1)', key: 'h1', value: 'h1' },
    { title: 'Web two (10.0.0.2)', key: 'h2', value: 'h2' },
  ] }];
});

describe('dashboard target URL navigation', () => {
  it('prefills an English inventory request for the resolved host without sending', () => {
    state.draft = '';
    try {
      mount('/ai/chat?targetHost=h1&inventory=investigate&keep=1');
      expect(screen.getByTestId('targets').textContent).toBe('h1');
      expect(screen.getByTestId('composer-value').textContent).toContain('Host software discovery');
      expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1');
      expect(state.send).not.toHaveBeenCalled();
      fireEvent.click(screen.getByText('Choose host'));
      expect(screen.getByTestId('composer-value').textContent).toBe('');
    } finally {
      state.draft = 'Investigate';
    }
  });

  it('does not overwrite another draft or add an inventory prompt for a missing host', () => {
    mount('/ai/chat?targetHost=h1&inventory=investigate');
    expect(screen.getByTestId('composer-value').textContent).toBe('Investigate');
    cleanup();
    state.draft = '';
    try {
      mount('/ai/chat?targetHost=missing&inventory=investigate');
      expect(screen.getByTestId('composer-value').textContent).toBe('');
      expect(state.send).not.toHaveBeenCalled();
    } finally {
      state.draft = 'Investigate';
    }
  });

  it('removes a persisted workspace across account epochs', () => {
    mount('/ai/chat?workspace=42&keep=1');
    act(changeEpoch);
    act(() => { state.setSession?.(null); state.refresh?.(); });
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1');
    expect(state.send).not.toHaveBeenCalled();
  });
  it.each([false, true])('starts a new targeted conversation and consumes only target/session locators (strict=%s)', strict => {
    state.restored = 'live';
    mount('/ai/chat?session=alpha&targetHost=h1&keep=1#messages', strict);
    expect(screen.getByTestId('session').textContent).toBe('');
    expect(screen.getByTestId('targets').textContent).toBe('h1');
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1#messages');
    expect(state.newChat).toHaveBeenCalledTimes(1);
    expect(state.select).not.toHaveBeenCalled();
    expect(screen.getByText('workspace.targetContext')).toBeTruthy();
    expect(state.send).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
  });

  it('expands the actual cluster tree children into host IDs', () => {
    mount('/ai/chat?targetCluster=c1');
    expect(screen.getByTestId('targets').textContent).toBe('h1,h2');
    expect(state.selected).toHaveBeenLastCalledWith(['h1', 'h2']);
    expect(state.send).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('Send'));
    expect(state.send).toHaveBeenCalledTimes(1);
  });

  it.each(['targetHost=unknown', 'targetCluster=unknown', 'targetHost=', 'targetHost=h1&targetCluster=c1', 'targetHost=h1&targetHost=h2'])('warns and blocks every send path for %s until explicit valid selection', query => {
    mount(`/ai/chat?${query}`);
    expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByText('Send'));
    fireEvent.click(screen.getByText('Suggested'));
    fireEvent.click(screen.getByText('Retry'));
    fireEvent.keyDown(screen.getByLabelText('Composer'), { key: 'Enter' });
    expect(state.send).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
    expect(state.retry).not.toHaveBeenCalled();
    expect(state.keyDown).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('Choose host'));
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByText('Send'));
    expect(state.send).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByText('Clear targets'));
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false);
  });

  it('rejects cluster children that do not exist in the host catalog', () => {
    state.tree[0].children!.push({ key: 'ghost', value: 'ghost', title: 'Ghost' });
    mount('/ai/chat?targetCluster=c1');
    expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
    expect(screen.getByTestId('targets').textContent).toBe('');
  });

  it('keeps a loading target blocked, then applies only the latest route', () => {
    state.status = 'loading';
    mount('/ai/chat?targetHost=h1');
    expect(screen.getByText('workspace.targetLoading')).toBeTruthy();
    fireEvent.click(screen.getByText('Target two'));
    act(() => { state.status = 'ready'; state.refresh?.(); });
    expect(screen.getByTestId('targets').textContent).toBe('h2');
    expect(state.selected.mock.calls.some(([ids]) => ids.includes('h1'))).toBe(false);
    expect(state.send).not.toHaveBeenCalled();
  });

  it('does not apply a late catalog to a route that restored a session instead', async () => {
    state.status = 'loading';
    mount('/ai/chat?targetHost=h1');
    fireEvent.click(screen.getByText('Session beta'));
    act(() => { state.status = 'ready'; state.refresh?.(); });
    expect(screen.getByTestId('session').textContent).toBe('beta');
    expect(screen.getByTestId('targets').textContent).toBe('');
    expect(state.selected).toHaveBeenCalledTimes(1);
    expect(screen.queryByText('workspace.targetLoading')).toBeNull();
    await waitFor(() => expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false));
  });

  it.each(['Beta', 'New'])('allows sidebar %s to cancel a pending dashboard target', action => {
    state.status = 'loading';
    mount('/ai/chat?targetHost=h1');
    fireEvent.click(screen.getByText(action));
    act(() => { state.status = 'ready'; state.refresh?.(); });
    expect(screen.getByTestId('session').textContent).toBe(action === 'Beta' ? 'beta' : '');
    expect(screen.queryByText('workspace.targetLoading')).toBeNull();
    expect(screen.getByTestId('targets').textContent).toBe('');
  });

  it('reports catalog failure without falling back to all hosts or auto applying a late success', () => {
    state.status = 'loading';
    mount('/ai/chat?targetHost=h1');
    act(() => { state.status = 'error'; state.refresh?.(); });
    expect(screen.getByText('workspace.targetLoadFailed')).toBeTruthy();
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
    act(() => { state.status = 'ready'; state.refresh?.(); });
    expect(screen.getByTestId('targets').textContent).toBe('');
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(true);
  });

  it('clears the old selection when a new target is invalid', () => {
    mount('/ai/chat?targetHost=h1');
    fireEvent.click(screen.getByText('Missing target'));
    expect(screen.getByTestId('targets').textContent).toBe('');
    expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
  });

  it('discards an unresolved target across account epochs and ignores late catalog completion', () => {
    state.status = 'loading';
    mount('/ai/chat?targetHost=h1&keep=1');
    act(changeEpoch);
    act(() => { state.setSession?.(null); state.status = 'ready'; state.refresh?.(); });
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1');
    expect(screen.getByTestId('targets').textContent).toBe('');
    expect(screen.queryByText('workspace.targetContext')).toBeNull();
    expect(state.selected.mock.calls.some(([ids]) => ids.includes('h1'))).toBe(false);
  });

  it('clears consumed target context on account change', () => {
    mount('/ai/chat?targetHost=h1');
    expect(screen.getByText('workspace.targetContext')).toBeTruthy();
    act(changeEpoch);
    act(() => { state.setSession?.(null); state.refresh?.(); });
    expect(screen.queryByText('workspace.targetContext')).toBeNull();
    expect(state.send).not.toHaveBeenCalled();
  });

  it('blocks a consumed target if its selected host disappears from the catalog', () => {
    mount('/ai/chat?targetHost=h1');
    const hosts = state.hosts;
    act(() => { state.hosts = hosts.filter(host => host.id !== 'h1'); state.refresh?.(); });
    expect(screen.getByText('workspace.targetInvalid')).toBeTruthy();
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(true);
    state.hosts = hosts;
  });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

function resourceDetail(id: string, available = true): ResourceChatSessionDetailVO {
  return {
    session: { id, resourceAgentId: 'resource-1', archivedAt: null,
      title: 'Resource history', provider: null, messageCount: 1, createdAt: null, updatedAt: null },
    resourceAgent: { id: 'resource-1', resourceType: 'HOST', resourceId: 'h1', resourceGeneration: 7,
      displayName: 'Frozen host', templateKey: 'host', qualification: {
        historyReadable: true, resourceState: available ? 'ACTIVE' : 'ARCHIVED',
        conversationAvailable: available, executionAvailable: false,
        reason: available ? 'READ_ONLY_AVAILABLE' : 'HOST_GENERATION_CHANGED',
      } },
  };
}

function attemptEverySend() {
  fireEvent.click(screen.getByText('Send'));
  fireEvent.click(screen.getByText('Suggested'));
  fireEvent.click(screen.getByText('Retry'));
  fireEvent.keyDown(screen.getByLabelText('Composer'), { key: 'Enter' });
}

describe('resource session admission', () => {
  it('silently rechecks this visit on foreground, blocking writes until the result and surfacing withdrawal', async () => {
    state.restored = 'alpha';
    mount('/ai/chat?session=alpha');
    await waitFor(() => expect(screen.getByTestId('scope-locked').textContent).toBe('false'));
    let finish!: (result: unknown) => void;
    state.detail.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    const hidden = vi.spyOn(document, 'hidden', 'get');
    try {
      for (const value of [true, false]) {
        hidden.mockReturnValue(value);
        act(() => { document.dispatchEvent(new Event('visibilitychange')); });
        expect(screen.queryByText('workspace.resourceSessionLoading')).toBeNull();
        expect(screen.getByTestId('scope-locked').textContent).toBe('true');
      }
      fireEvent.click(screen.getByText('Approve pending task'));
      expect(state.approve).not.toHaveBeenCalled();
      await act(async () => finish({ code: 403 }));
      expect(screen.getByText('workspace.resourceSessionDenied')).toBeTruthy();
    } finally {
      hidden.mockRestore();
    }
  });

  it('retries the failed admission lookup in place without delivering the draft', async () => {
    state.detail.mockResolvedValueOnce({ code: 503 }).mockResolvedValue({ code: 200, data: resourceDetail('alpha') });
    mount('/ai/chat?session=alpha');
    await screen.findByText('workspace.resourceSessionTemporary');
    attemptEverySend();
    fireEvent.click(screen.getByText('common.retry'));
    await screen.findByText('Frozen host');
    expect(state.detail.mock.calls).toEqual([['alpha'], ['alpha']]);
    expect(screen.getByTestId('composer-value').textContent).toBe('Investigate');
    expect(state.send).not.toHaveBeenCalled();
    expect(state.keyDown).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
    expect(state.retry).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('Send'));
    expect(state.send).toHaveBeenCalledOnce();
  });
  it('keeps the original incident composer available with its target locked', async () => {
    const sessionId = 'ops_incident_example';
    state.opsSession = 'INCIDENT';
    state.restored = sessionId;
    mount(`/ai/chat?session=${sessionId}`);
    await waitFor(() => expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false));
    expect(screen.getByTestId('scope-locked').textContent).toBe('true');
    fireEvent.click(screen.getByText('Choose host'));
    expect(state.selected).not.toHaveBeenCalledWith(['h2']);
    expect(screen.queryByRole('button', { name: 'Ask AI about this incident' })).toBeNull();
    expect(screen.getByTestId('session').textContent).toBe(sessionId);
    fireEvent.click(screen.getByText('Send'));
    expect(state.send).toHaveBeenCalledOnce();
  });

  it('rejects unsupported reuse at the decision boundary even if a stale card requests ALWAYS', async () => {
    const sessionId = 'ops_incident_example';
    state.opsSession = 'INCIDENT';
    const repair = { id: 'repair', sessionId, name: 'Proposed repair', riskLevel: 'MEDIUM', canConfirm: true, source: 'ai_ops', eligible: true };
    state.approvals = [repair, { ...repair, id: 'once-only', eligible: false },
      { ...repair, id: 'unknown-origin', source: undefined },
      { ...repair, id: 'missing', eligible: undefined }, { ...repair, id: 'blocked', repairReuseBlock: 'SCOPE_CHANGED' },
      { ...repair, id: 'collector', source: 'ai_ops_collector' }, { ...repair, id: 'script', source: 'ai_auto' }];
    state.restored = sessionId;
    mount(`/ai/chat?session=${sessionId}`);
    await waitFor(() => expect(screen.queryByText('workspace.resourceSessionLoading')).toBeNull());
    expect(screen.getByTestId('scope-locked').textContent).toBe('true');
    const always = await screen.findByRole('button', { name: 'Request reuse repair' });
    for (const item of state.approvals.slice(1)) fireEvent.click(screen.getByText(`Request reuse ${item.id}`));
    expect(state.approve).not.toHaveBeenCalled();
    fireEvent.click(always);
    expect(state.approve).toHaveBeenCalledExactlyOnceWith('repair', undefined, 'ALWAYS');
  });

  it.each(['loading', 'bound-available', 'bound-readonly', 'blocked'])('does not call approval handlers for restored visible pending cards in %s', async status => {
    if (status === 'loading') state.detail.mockReturnValue(new Promise(() => {}));
    else if (status === 'blocked') state.detail.mockRejectedValue(new Error('Unavailable'));
    else state.detail.mockResolvedValue({ code: 200, data: resourceDetail('alpha', status === 'bound-available') });
    state.restored = 'alpha';
    mount('/ai/chat?session=alpha');
    if (status === 'blocked') await screen.findByText('workspace.resourceSessionTemporary');
    else if (status !== 'loading') await screen.findByText('Frozen host');
    fireEvent.click(screen.getByText('Approve pending task'));
    fireEvent.click(screen.getByText('Reject pending task'));
    expect(state.approve).not.toHaveBeenCalled();
    expect(state.reject).not.toHaveBeenCalled();
  });

  it('allows pending approval handlers only after verifying legacy and blocks mismatched session or epoch reset', async () => {
    state.restored = 'alpha';
    state.approvals = [{ id: 'pending-task', sessionId: 'alpha', name: 'Awaiting confirmation', canConfirm: true }];
    mount('/ai/chat?session=alpha');
    await waitFor(() => expect(screen.getByTestId('scope-locked').textContent).toBe('false'));
    fireEvent.click(screen.getByText('Approve pending task'));
    fireEvent.click(screen.getByText('Reject pending task'));
    expect(state.approve).toHaveBeenCalledWith('pending-task', undefined);
    expect(state.reject).toHaveBeenCalledWith('pending-task', undefined);
    act(() => state.setSession?.('mismatched'));
    fireEvent.click(screen.getByText('Approve pending task'));
    fireEvent.click(screen.getByText('Reject pending task'));
    expect(state.approve).toHaveBeenCalledTimes(1);
    expect(state.reject).toHaveBeenCalledTimes(1);
    act(changeEpoch);
    fireEvent.click(screen.getByText('Approve pending task'));
    fireEvent.click(screen.getByText('Reject pending task'));
    expect(state.approve).toHaveBeenCalledTimes(1);
    expect(state.reject).toHaveBeenCalledTimes(1);
  });

  it('preserves a failed restoration locator across later renders and never sends globally', async () => {
    state.rejectSelect = true;
    state.detail.mockResolvedValue({ code: 404 });
    mount('/ai/chat?session=alpha');
    await screen.findByText('workspace.resourceSessionMissing');
    act(() => state.refresh?.());
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=alpha');
    expect(screen.getByTestId('session').textContent).toBe('');
    attemptEverySend();
    expect(state.send).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('New'));
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false);
  });
  it('blocks all send paths while loading and freezes scope after authoritative binding', async () => {
    let resolve!: (value: unknown) => void;
    state.detail.mockReturnValue(new Promise(done => { resolve = done; }));
    mount('/ai/chat?session=alpha&from=office');
    expect(screen.getByText('workspace.resourceSessionLoading')).toBeTruthy();
    attemptEverySend();
    expect(state.send).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
    expect(state.retry).not.toHaveBeenCalled();
    expect(state.keyDown).not.toHaveBeenCalled();
    await act(async () => resolve({ code: 200, data: resourceDetail('alpha') }));
    expect(screen.getByText('Frozen host')).toBeTruthy();
    expect(screen.getByTestId('scope-locked').textContent).toBe('true');
    fireEvent.click(screen.getByText('Choose host'));
    fireEvent.click(screen.getByText('Enable tools'));
    expect(state.selected).not.toHaveBeenCalled();
    expect(state.tools).not.toHaveBeenCalled();
    expect(state.admission).toMatchObject({ resourceSession: { sessionId: 'alpha', status: 'bound', conversationAvailable: true } });
    attemptEverySend();
    expect(state.send).toHaveBeenCalledOnce();
    expect(state.suggested).toHaveBeenCalledOnce();
    expect(state.retry).toHaveBeenCalledOnce();
    expect(state.keyDown).toHaveBeenCalledOnce();
  });

  it('keeps historical messages readable while blocking every send path when qualification is false', async () => {
    state.detail.mockResolvedValue({ code: 200, data: resourceDetail('alpha', false) });
    mount('/ai/chat?session=alpha&from=office');
    await screen.findByText('workspace.resourceSessionReadOnly');
    expect(screen.getByTestId('session').textContent).toBe('alpha');
    attemptEverySend();
    expect(state.send).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
    expect(state.retry).not.toHaveBeenCalled();
    expect(state.keyDown).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('New'));
    expect(screen.getByTestId('scope-locked').textContent).toBe('false');
    fireEvent.click(screen.getByText('Send'));
    expect(state.send).toHaveBeenCalledOnce();
  });

  it.each(['reject', '403', '404', 'mismatch', 'missing-resource'])('fails closed for %s until an explicit new conversation', async failure => {
    const detail = resourceDetail('alpha');
    if (failure === 'mismatch') detail.session.id = 'beta';
    if (failure === 'missing-resource') detail.resourceAgent = null;
    if (failure === 'reject') state.detail.mockRejectedValue(new Error('Unavailable'));
    else state.detail.mockResolvedValue({ code: failure === '404' || failure === '403' ? Number(failure) : 200, data: detail });
    mount('/ai/chat?session=alpha');
    await screen.findByText(failure === 'reject' ? 'workspace.resourceSessionTemporary'
      : failure === '403' ? 'workspace.resourceSessionDenied'
      : failure === '404' ? 'workspace.resourceSessionMissing' : 'workspace.resourceSessionUnavailable');
    expect(!!screen.queryByText('common.retry')).toBe(failure === 'reject');
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=alpha');
    attemptEverySend();
    expect(state.send).not.toHaveBeenCalled();
    expect(state.keyDown).not.toHaveBeenCalled();
    expect(state.suggested).not.toHaveBeenCalled();
    expect(state.retry).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('New'));
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false);
  });

  it('ignores a late binding from an earlier route', async () => {
    let resolveAlpha!: (value: unknown) => void;
    state.detail.mockImplementation((id: string) => id === 'alpha'
      ? new Promise(done => { resolveAlpha = done; })
      : Promise.resolve({ code: 200, data: resourceDetail('beta', false) }));
    mount('/ai/chat?session=alpha');
    fireEvent.click(screen.getByText('Beta'));
    await screen.findByText('workspace.resourceSessionReadOnly');
    await act(async () => resolveAlpha({ code: 200, data: resourceDetail('alpha') }));
    expect(state.admission).toMatchObject({ resourceSession: { sessionId: 'beta', conversationAvailable: false } });
    expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(true);
  });

  it('discards resource details from an old account epoch', async () => {
    let resolve!: (value: unknown) => void;
    state.detail.mockReturnValue(new Promise(done => { resolve = done; }));
    mount('/ai/chat?session=alpha&from=office');
    act(changeEpoch);
    act(() => state.setSession?.(null));
    await act(async () => resolve({ code: 200, data: resourceDetail('alpha') }));
    expect(screen.queryByText('workspace.resourceSessionIdentity')).toBeNull();
    expect(screen.getByTestId('session').textContent).toBe('');
    expect(screen.getByTestId('scope-locked').textContent).toBe('false');
  });

  it('retains legacy target selection and tools after confirming an unbound session', async () => {
    mount('/ai/chat?session=alpha');
    await waitFor(() => expect((screen.getByText('Send') as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByText('Choose host'));
    fireEvent.click(screen.getByText('Enable tools'));
    expect(state.selected).toHaveBeenLastCalledWith(['h2']);
    expect(state.tools).toHaveBeenCalledWith(true);
  });
});

describe('chat session URL navigation', () => {
  it.each([false, true])('reads the initial locator without clearing it (strict=%s)', strict => {
    mount('/ai/chat?session=alpha&keep=1#messages', strict);
    expect(screen.getByTestId('session').textContent).toBe('alpha');
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=alpha&keep=1#messages');
    // StrictMode cleanup invalidates the hook's first GET recovery. Its next
    // setup must select the same URL session again, never create a new run.
    expect(state.select).toHaveBeenCalledTimes(strict ? 2 : 1);
    expect(state.select.mock.calls.every(([id]) => id === 'alpha')).toBe(true);
    expect(state.newChat).not.toHaveBeenCalled();
  });

  it('selects sessions and follows browser back/forward without effect loops', () => {
    mount('/ai/chat?session=alpha');
    fireEvent.click(screen.getByText('Beta'));
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=beta');
    expect(screen.getByTestId('session').textContent).toBe('beta');
    fireEvent.click(screen.getByText('Back'));
    expect(screen.getByTestId('session').textContent).toBe('alpha');
    fireEvent.click(screen.getByText('Forward'));
    expect(screen.getByTestId('session').textContent).toBe('beta');
    expect(state.select.mock.calls.map(([id]) => id)).toEqual(['alpha', 'beta', 'alpha', 'beta']);
  });

  it('clears only the session parameter for new chat and restores it on back', () => {
    mount('/ai/chat?session=alpha&keep=1');
    fireEvent.click(screen.getByText('New'));
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?keep=1');
    expect(screen.getByTestId('session').textContent).toBe('');
    fireEvent.click(screen.getByText('Back'));
    expect(screen.getByTestId('session').textContent).toBe('alpha');
  });

  it('replaces the URL when the server assigns a session without reloading messages', () => {
    mount();
    act(() => state.setSession?.('created session'));
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=created+session');
    expect(state.select).not.toHaveBeenCalled();
    expect(state.newChat).not.toHaveBeenCalled();
  });

  it('retains a restored live session when no locator was provided', () => {
    state.restored = 'live';
    mount();
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat?session=live');
    expect(state.newChat).not.toHaveBeenCalled();
  });

  it('removes the deleted current session locator', () => {
    mount('/ai/chat?session=alpha');
    act(() => state.setSession?.(null));
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
  });

  it('does not read or write an old locator while the hook resets across epochs', () => {
    mount('/ai/chat?session=alpha');
    act(changeEpoch);
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
    fireEvent.click(screen.getByText('Beta'));
    expect(state.select).toHaveBeenCalledTimes(1);
    act(() => state.setSession?.(null));
    expect(state.select).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId('url').textContent).toBe('/ai/chat');
    fireEvent.click(screen.getByText('Beta'));
    expect(screen.getByTestId('session').textContent).toBe('beta');
  });

  it('keeps the localized title without a second session picker when the shared mobile drawer is closed', () => {
    state.mobile = true;
    render(<WorkspaceSlots.Provider value={{ sidebar: null, header: null, contentWidth: 360, remember: vi.fn(), closeDrawer: vi.fn() }}>
      <MemoryRouter initialEntries={['/ai/chat']}><AiChat /></MemoryRouter>
    </WorkspaceSlots.Provider>);
    expect(screen.queryByRole('button', { name: 'workspace.openSessions' })).toBeNull();
    expect(screen.queryByText('Beta')).toBeNull();
    expect(screen.getByRole('heading', { name: 'ai.chat.new_chat' })).toBeTruthy();
    expect(screen.getByText('workspace.title')).toBeTruthy();
  });
});
