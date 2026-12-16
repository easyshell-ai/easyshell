import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import capabilityLabels from '../../../i18n/capabilityPreview.json';
import approvalLabels from '../../../i18n/approvalScope.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { Alert, Button, Input, Modal, Tag, Tooltip, message } from 'antd';
import { ArrowLeftOutlined, BookOutlined, CloseOutlined, CodeOutlined, DesktopOutlined, FileTextOutlined, InfoCircleOutlined } from '@ant-design/icons';
import { useAiChat } from '../../../hooks/useAiChat';
import { useAiReadiness } from '../../../hooks/useAiReadiness';
import { createPortal } from 'react-dom';
import { WorkspaceSlots } from '../../../layouts/workspaceSlots';
import PaneDivider from '../../../layouts/PaneDivider';
import { usePaneWidth } from '../../../layouts/usePaneWidth';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useVerifiedSession } from '../../../contexts/verifiedSession';
import WorkspaceSidebar from './WorkspaceSidebar';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ProcessModal from './ProcessModal';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { viewerZone } from '../../../utils/timeZone';
import { useResourceSessionAdmission } from './useResourceSessionAdmission';
import { useChatSnapshot } from '../../../hooks/useChatSnapshot';
import SessionInfoPanel from './SessionInfoPanel';
import ProjectKnowledgePanel from './ProjectKnowledgePanel';
import SessionShellInline from './SessionShellInline';
import SessionTodoStrip from './SessionTodoStrip';
import ChildSessionsPanel, { RunningSubagentsStrip } from '../../../components/conversation/ChildSessionsPanel';
import { getClusterDetail } from '../../../api/cluster';
import type { ClusterDetailVO } from '../../../types';
import { getChatContext, revertChatContext, restoreChatContext, commitChatContext, forkChatContext } from '../../../api/chatContext';
import { getChatRun, getChatTrace } from '../../../api/ai';
import { isCollectorApproval, isOpsApproval, isOpsConfigurationSession, isOpsIncidentSession, isOpsSession } from '../../../api/aiOps';
import EvidenceLayer, { ReviewButton } from './EvidenceLayer';
import { contextContainsTerminalAssistant, exactRunAssistantId } from './terminalReply';
import { parseChatTimestamp } from './timeline';
import type { TerminalChatReply } from './types';
import {
  deleteChatQueue, editChatQueue, enqueueChatQueue, getChatQueue, retryChatQueue,
} from '../../../api/ai';
import type { AiChatQueueItem } from '../../../api/ai';
import { CHAT_QUEUE_REFRESH_EVENT, needsCancelQuestionConfirm, requestQueueSendNow } from './queueSendNow';
import { useChatResumeSignals } from './useChatResumeSignals';
import { useOpsSetupChat } from './useOpsSetupChat';
import OpsCollectorProgress from './OpsCollectorProgress';
import OpsAutoApproval from '../OpsAutoApproval';
import { setupErrorKey } from '../opsPlanActions';
import { opsPlanPath, opsPlansPath, readOpsPlanReturn } from '../../../router/paths';
import ChatQueueStrip from './ChatQueueStrip';
import { useFindingPrefill } from './findingPrefill';
import { hasRuleClusterCreateIntent, useRuleClusterPrefill } from './useRuleClusterPrefill';
import { confirmCancelWaitingQuestion } from './waitingQuestionConfirm';
import type { ChatContextView, ChatBranchBoundary } from '../../../api/chatContext';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import type { ApprovalRequest, ProcessData } from './types';
import { getWorkspaceStatus } from '../../../api/workspaceStatus';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';
import { approvalRequest, pageApprovalCandidate, useAutoApprovePolicy } from '../../../hooks/useAutoApprovePolicy';
import ScanApprovalControl from '../../security/ScanApprovalControl';
import { requestSettings } from '../../../utils/settingsNavigation';
import { composeResourceDraft, hasResourceDirective, splitDraftResources } from '../../../utils/chatResources';

type ContextAction = { sessionId: string; epoch: number; chatView: number; revision: number; kind: 'revert' | 'restore' | 'commit' | 'fork'; messageId?: number; boundary?: ChatBranchBoundary; key?: string };

const EMPTY_APPROVALS: ApprovalRequest[] = [];
const EMPTY_DECIDING_TASKS: ReadonlySet<string> = new Set();
const TERMINAL_READ_DELAYS = [250, 750, 1_500, 2_500];
const TERMINAL_READ_BUDGET = 8_000;
const clusterDetailCache = new Map<number, ClusterDetailVO>();

const AiChat: React.FC = () => {
  const { t, i18n } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const renderEpoch = getSessionEpoch();
  const verifiedSession = useVerifiedSession();
  const routeParams = new URLSearchParams(location.search);
  const routeSessionId = routeParams.get('session') || null;
  const admission = useResourceSessionAdmission(routeSessionId, location.key, renderEpoch);
  const chat = useAiChat({ resourceSession: admission });
  const opsSetup = useOpsSetupChat(routeSessionId, chat, renderEpoch);
  const setupPlan = opsSetup.context;
  const setupReturn = setupPlan && readOpsPlanReturn(setupPlan.planId, routeParams);
  const setupListPath = opsPlansPath(setupReturn?.page);
  const setupRulesPath = setupPlan ? opsPlanPath(setupPlan.planId, 'rules', setupReturn?.page) : setupListPath;
  const setupLocked = opsSetup.composerLocked
    || (isOpsConfigurationSession(chat.currentSessionId) && chat.currentSessionId !== opsSetup.sessionId);
  const setupError = opsSetup.context?.configuration.error;
  const setupFailed = !!setupError || ['FAILED', 'CANCELLED', 'INTERRUPTED'].includes(opsSetup.status ?? '');
  const pendingObjective = opsSetup.context?.objective && (setupFailed || !chat.messages.some(item =>
    item.sessionId === opsSetup.sessionId && item.role === 'user')) ? opsSetup.context.objective : undefined;
  const [retireSubmissionEpoch, setRetireSubmissionEpoch] = useState<number | null>(null);
  const aiReadiness = useAiReadiness();
  const aiBlocked = !aiReadiness.loading && !aiReadiness.error && !!aiReadiness.readiness
    && (!aiReadiness.readiness.aiEnabled || !aiReadiness.readiness.chatReady);
  const aiBlockedKey = aiReadiness.readiness?.aiEnabled === false ? 'aiDisabled' : 'aiNotConfigured';
  const { connectorId, inputValue, setInputValue } = chat;
  const exampleKey = routeParams.size === 1 ? routeParams.get('example') : null;
  const labels = capabilityLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const approvalCopy = approvalLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const example = exampleKey === 'ADD_HOST' ? labels.addHost
    : exampleKey && Object.hasOwn(labels.examples, exampleKey)
      ? labels.examples[exampleKey as keyof typeof labels.examples] : null;
  const consumedExample = useRef<string | null>(null);
  const waitingForDraft = chat.submissionChecking || chat.submitting || chat.submissionPending;
  const draftConflict = !!example && !!inputValue.trim() && inputValue !== example;
  const consumeExample = useCallback((apply: boolean) => {
    if (!example || renderEpoch !== getSessionEpoch() || consumedExample.current === location.key || waitingForDraft) return;
    consumedExample.current = location.key;
    if (apply) {
      chat.handleNewChat();
      if (exampleKey === 'ADD_HOST') chat.setTransientInputValue(example);
      else setInputValue(example);
      requestAnimationFrame(() => {
        if (renderEpoch === getSessionEpoch()) chat.inputRef?.current?.focus({ cursor: 'end' });
      });
    }
    navigate(location.pathname, { replace: true });
  }, [chat, example, exampleKey, location.key, location.pathname, navigate, renderEpoch, setInputValue, waitingForDraft]);
  useEffect(() => {
    if (!draftConflict) consumeExample(true);
  }, [consumeExample, draftConflict]);
  useFindingPrefill({ search: location.search, inputValue, setInputValue });
  const skillSelection = new URLSearchParams(location.search).get('skill');
  const appliedSkill = useRef<string | null>(null);
  useEffect(() => {
    if (!skillSelection || !/^ext_[a-f0-9]{40}$/.test(skillSelection) || routeSessionId
      || admission.status === 'blocked' || connectorId || inputValue.trim() || appliedSkill.current === skillSelection) return;
    appliedSkill.current = skillSelection;
    setInputValue(`@skill:${skillSelection} `);
  }, [skillSelection, routeSessionId, admission.status, connectorId, inputValue, setInputValue]);
  const chatSnapshot = useChatSnapshot(chat.currentSessionId, chat.isStreaming, chat.streamingRunId);
  const refreshChatSnapshot = chatSnapshot.refresh;
  useEffect(() => { if (chat.isStreaming) void refreshChatSnapshot(); }, [chat.isStreaming, refreshChatSnapshot]);
  const childAnchorAt = useMemo(() => {
    if (!chat.currentSessionId) return null;
    return chat.sessions.filter(session => session.parentSessionId === chat.currentSessionId
      && !session.archivedAt && session.createdAt)
      .map(session => session.createdAt).sort()[0] ?? null;
  }, [chat.currentSessionId, chat.sessions]);
  const openSessionTrace = async () => {
    const sessionId = chat.currentSessionId;
    if (!sessionId || traceLoading) return;
    setTraceLoading(true);
    try {
      const response = await getChatTrace(sessionId);
      if (response.code !== 200) return;
      const entries = response.data || [];
      setTraceProcess({
        plan: null,
        thinkingLog: entries.filter(entry => !entry.toolName && entry.content)
          .map(entry => `[${entry.agentName || entry.role || 'agent'} #${entry.iteration ?? '?'}] ${entry.content}`),
        toolCalls: entries.filter(entry => entry.toolName).map(entry => ({
          toolCallId: `trace-${entry.id}`, toolName: entry.toolName!, toolArgs: entry.toolArgs || '',
          toolResult: entry.toolResult,
        })),
      });
      chat.setViewingProcessMsgId(null);
      chat.setProcessModalVisible(true);
    } finally {
      setTraceLoading(false);
    }
  };
  const [workspaceStatus, setWorkspaceStatus] = useState<{
    epoch: number; state: 'loading' | 'ready' | 'error'; snapshot?: WorkspaceStatusSnapshot;
  }>(() => ({ epoch: renderEpoch, state: 'loading' }));
  const [traceProcess, setTraceProcess] = useState<ProcessData | null>(null);
  useEffect(() => { setTraceProcess(null); }, [chat.currentSessionId]);
  const [traceLoading, setTraceLoading] = useState(false);
  const slots = React.useContext(WorkspaceSlots);
  const details = usePaneWidth('right', slots?.contentWidth ?? window.innerWidth);
  const overlayPanel = !details.canDock;
  const currentWorkspaceStatus = workspaceStatus.epoch === renderEpoch ? workspaceStatus : undefined;
  const sessionExecutionActive = currentWorkspaceStatus?.snapshot?.sessions.some(status => status.sessionId === chat.currentSessionId && status.active) === true;
  useEffect(() => {
    let disposed = false;
    let inFlight = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | undefined;
    const poll = async () => {
      if (disposed || inFlight || document.hidden || renderEpoch !== getSessionEpoch()) return;
      inFlight = true;
      const requestController = new AbortController();
      controller = requestController;
      try {
        const response = await getWorkspaceStatus(requestController.signal);
        if (disposed || requestController.signal.aborted || renderEpoch !== getSessionEpoch()) return;
        if (response.code !== 200 || !Array.isArray(response.data?.sessions)) throw new Error('Workspace status unavailable');
        setWorkspaceStatus({ epoch: renderEpoch, state: 'ready', snapshot: response.data });
      } catch {
        if (!disposed && !requestController.signal.aborted && renderEpoch === getSessionEpoch()) {
          setWorkspaceStatus({ epoch: renderEpoch, state: 'error' });
        }
      } finally {
        inFlight = false;
        if (!disposed && !document.hidden && renderEpoch === getSessionEpoch()) timer = setTimeout(() => { void poll(); }, 5000);
      }
    };
    const onVisibility = () => {
      clearTimeout(timer);
      if (document.hidden) controller?.abort();
      else void poll();
    };
    document.addEventListener('visibilitychange', onVisibility);
    void poll();
    return () => {
      disposed = true;
      clearTimeout(timer);
      controller?.abort();
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [renderEpoch]);
  const [contextState, setContextState] = useState<{ epoch: number; chatView: number; terminal?: TerminalChatReply; view: ChatContextView } | null>(null);
  const [contextError, setContextError] = useState<{ epoch: number; sessionId: string; code: 'conflict' | 'unavailable' | 'failed' } | null>(null);
  const [contextAction, setContextAction] = useState<ContextAction | null>(null);
  const [contextBusy, setContextBusy] = useState(false);
  const contextMutation = useRef(false);
  const contextReadVersion = useRef(0);
  const contextReadController = useRef<AbortController | null>(null);
  const reconciledContext = useRef<{ epoch: number; chatView: number; view: ChatContextView } | null>(null);
  const visibleSession = useRef(chat.currentSessionId);
  const visibleChatView = useRef(chat.chatView);
  useLayoutEffect(() => { visibleSession.current = chat.currentSessionId; }, [chat.currentSessionId]);
  useLayoutEffect(() => { visibleChatView.current = chat.chatView; }, [chat.chatView]);
  const knownContext = contextState?.epoch === renderEpoch && contextState.view.sessionId === chat.currentSessionId
    ? contextState.view : null;
  const activeContext = contextState?.chatView === chat.chatView && contextState?.terminal === chat.terminalReply ? knownContext : null;
  const provisionalReply = chat.terminalReply?.message;
  const trustedContextMessages = useMemo(() => new Set(activeContext?.activeMessages), [activeContext]);
  const transcriptMessages = useMemo(() => {
    if (chat.loading || chat.isStreaming || !activeContext) return chat.messages;
    if (!provisionalReply) return activeContext.activeMessages;
    let latestContextMs = Number.NEGATIVE_INFINITY;
    for (const item of activeContext.activeMessages) {
      const parsed = parseChatTimestamp(item.createdAt);
      if (Number.isFinite(parsed) && parsed > latestContextMs) latestContextMs = parsed;
    }
    const provisionalMs = parseChatTimestamp(provisionalReply.createdAt);
    const anchoredProvisional = Number.isFinite(latestContextMs)
      && (!Number.isFinite(provisionalMs) || provisionalMs <= latestContextMs)
      ? { ...provisionalReply, createdAt: new Date(latestContextMs + 1).toISOString() }
      : provisionalReply;
    return [...activeContext.activeMessages, anchoredProvisional];
  }, [activeContext, chat.loading, chat.isStreaming, chat.messages, provisionalReply]);
  const activeContextError = contextError?.epoch === renderEpoch && contextError.sessionId === chat.currentSessionId
    ? contextError.code : null;
  const activeContextAction = contextAction?.epoch === renderEpoch && contextAction.sessionId === chat.currentSessionId
    && contextAction.chatView === chat.chatView ? contextAction : null;
  const { terminalReply, acceptTerminalContext } = chat;
  // A terminal reply owns one retry budget; incidental history updates must not restart it.
  const contextReadKey = terminalReply ?? chat.messages;
  const terminalContextBusy = !!terminalReply && contextBusy;

  useEffect(() => {
    const sessionId = chat.currentSessionId;
    if (!sessionId || (routeSessionId && routeSessionId !== sessionId) || chat.loading || chat.isStreaming
      || terminalContextBusy || contextMutation.current) return;
    const reconciled = reconciledContext.current;
    reconciledContext.current = null;
    if (reconciled?.view.sessionId === sessionId && reconciled.epoch === renderEpoch && reconciled.chatView === chat.chatView
      && reconciled.view.activeMessages === contextReadKey) return;

    const controller = new AbortController();
    contextReadController.current = controller;
    const unsubscribeEpoch = subscribeSessionEpoch(() => controller.abort());
    const version = ++contextReadVersion.current;
    const current = () => !controller.signal.aborted && version === contextReadVersion.current && renderEpoch === getSessionEpoch()
      && visibleSession.current === sessionId && visibleChatView.current === chat.chatView;
    const terminal = terminalReply?.sessionId === sessionId ? terminalReply : undefined;
    let assistantId = terminal?.assistantMessageId;
    const needsReconciliation = !!terminal?.message && (assistantId != null || !!terminal.runId);
    let retryTimer: ReturnType<typeof setTimeout> | undefined;
    const deadline = needsReconciliation ? setTimeout(() => controller.abort(), TERMINAL_READ_BUDGET) : undefined;
    let attempt = 0;
    const clearTimers = () => { clearTimeout(retryTimer); clearTimeout(deadline); };
    controller.signal.addEventListener('abort', clearTimers, { once: true });
    const read = async () => {
      const response = await getChatContext(sessionId, controller.signal);
      if (response.code !== 200 || response.data?.sessionId !== sessionId) throw new Error('Context unavailable');
      return response.data;
    };
    const publish = (view: ChatContextView, terminal?: TerminalChatReply) => {
      setContextState({ epoch: renderEpoch, chatView: chat.chatView, terminal, view });
      setContextError(null);
    };
    const settle = (view: ChatContextView) => {
      clearTimers();
      if (!terminal || !acceptTerminalContext(terminal, view.activeMessages)) return;
      reconciledContext.current = { epoch: renderEpoch, chatView: chat.chatView, view };
      publish(view);
    };
    function schedule() {
      if (!current() || attempt >= TERMINAL_READ_DELAYS.length) { clearTimers(); return; }
      retryTimer = setTimeout(() => void recheck(), TERMINAL_READ_DELAYS[attempt++]);
    }
    async function recheck() {
      if (!terminal || !current()) return;
      try {
        if (assistantId == null && terminal.runId) {
          const run = await getChatRun(terminal.runId, controller.signal);
          if (!current()) return;
          assistantId = exactRunAssistantId(terminal, run.code === 200 ? run.data : undefined);
        }
        if (assistantId != null) {
          const view = await read();
          if (!current()) return;
          if (contextContainsTerminalAssistant(view, assistantId)) {
            settle(view);
            return;
          }
        }
      } catch { /* A failed read is not proof that the reply was excluded. */ }
      // Schedule after the last request settled: never overlap attempts.
      schedule();
    }
    void Promise.resolve().then(async () => {
      if (!current()) return;
      const view = await read();
      if (!current()) return;
      if (terminal && (!terminal.message || contextContainsTerminalAssistant(view, assistantId))) settle(view);
      else {
        publish(view, terminal);
        if (needsReconciliation) schedule();
      }
    }).catch(() => {
      if (current()) setContextError({ epoch: renderEpoch, sessionId, code: 'unavailable' });
      if (needsReconciliation) schedule();
    });
    return () => {
      controller.abort();
      unsubscribeEpoch();
      if (contextReadController.current === controller) contextReadController.current = null;
    };
  }, [chat.currentSessionId, chat.chatView, routeSessionId, contextReadKey, chat.loading, chat.isStreaming,
    terminalReply, terminalContextBusy, acceptTerminalContext, renderEpoch]);
  const resourceScopeLocked = admission.status !== 'legacy';
  const resourceBlocked = !admission.conversationAvailable;
  const resource = admission.detail?.resourceAgent;
  const [followUpMode, setFollowUpMode] = useState<'queue' | 'steer'>(() => {
    try { return localStorage.getItem('easyshell-followup-mode') === 'steer' ? 'steer' : 'queue'; } catch { return 'queue'; }
  });
  useEffect(() => {
    try { localStorage.setItem('easyshell-followup-mode', followUpMode); } catch { /* preference remains optional */ }
  }, [followUpMode]);
  const [queuedMessages, setQueuedMessages] = useState<AiChatQueueItem[]>([]);
  const [editingQueue, setEditingQueue] = useState<AiChatQueueItem | null>(null);
  const [queueDraft, setQueueDraft] = useState('');
  const queueRequestInFlight = useRef(false);
  const queueConfirmPending = useRef(false);

  const [rightMode, setRightMode] = useState<'info' | 'shell' | 'knowledge'>('info');
  const [rightCollapsed, setRightCollapsed] = useState(() => {
    try {
      const stored = localStorage.getItem('easyshell-right-collapsed');
      if (stored === 'true') return true;
      if (stored === 'false') return false;
    } catch { /* preference remains optional */ }
    return !routeSessionId;
  });
  useEffect(() => {
    try { localStorage.setItem('easyshell-right-collapsed', String(rightCollapsed)); } catch { /* preference remains optional */ }
  }, [rightCollapsed]);
  useEffect(() => {
    if (!chat.currentSessionId) setRightCollapsed(true);
  }, [chat.currentSessionId]);
  const [mobilePanelOpen, setMobilePanelOpen] = useState(false);
  const panelVisible = overlayPanel ? mobilePanelOpen : !rightCollapsed;
  const closeRightPanel = () => {
    setMobilePanelOpen(false);
    setRightCollapsed(true);
  };
  const toggleRightPanel = (mode: 'info' | 'shell' | 'knowledge') => {
    if (rightMode === mode && panelVisible) return closeRightPanel();
    setRightMode(mode);
    setRightCollapsed(false);
    setMobilePanelOpen(true);
  };
  const [clusterDetailState, setClusterDetailState] = useState<{ clusterId: number; detail: ClusterDetailVO | null } | null>(null);
  useEffect(() => {
    const clusterId = chat.activeWorkspaceClusterId;
    if (clusterId == null) return;
    if (clusterDetailCache.has(clusterId)) return;
    let disposed = false;
    try {
      void Promise.resolve(getClusterDetail(clusterId)).then(res => {
        if (disposed || res?.code !== 200 || !res.data) return;
        clusterDetailCache.set(clusterId, res.data);
        setClusterDetailState({ clusterId, detail: res.data });
      }).catch(() => { /* keep host-tree fallback when detail request fails */ });
    } catch { /* keep host-tree fallback when cluster client is unavailable in isolated tests */ }
    return () => { disposed = true; };
  }, [chat.activeWorkspaceClusterId]);
  const [targetContext, setTargetContext] = useState<{
    epoch: number; status: 'loading' | 'ready' | 'invalid' | 'error'; label: string;
  } | null>(null);
  const [inventoryDraft, setInventoryDraft] = useState<string | null>(null);
  const inventoryStarter = 'Follow the “Host software discovery” guide in the EasyShell knowledge base to inspect the currently selected host. Read its inventory first. If evidence is missing, use the normal Shell execution tool for focused, read-only checks on this host. Cite successful task receipts, update the inventory, and propose host tags based on the evidence. Distinguish installed, running, and unverified findings.';
  const targetRequest = useRef<{ key: string; epoch: number; started: boolean; finished: boolean } | null>(null);
  const targetParams = new URLSearchParams(location.search);
  const workspaceLocator = targetParams.get('workspace');
  const workspaceApplied = useRef<string | null>(null);
  const hasTargetQuery = targetParams.has('targetHost') || targetParams.has('targetCluster');
  const ruleClusterCreate = hasRuleClusterCreateIntent(targetParams);
  const activeTargetContext = targetContext?.epoch === renderEpoch ? targetContext : null;
  const validSelectedTargets = chat.selectedTargetIds.every(id => chat.hosts.some(host => host.id === id));
  const targetBlocked = hasTargetQuery || (!!activeTargetContext && (
    activeTargetContext.status !== 'ready' || chat.targetsStatus !== 'ready' || !validSelectedTargets
  ));
  const pendingSelection = useRef<{ id: string | null } | null>(null);
  const synced = useRef<{ locationKey: string | null; sessionId: string | null; resetting: boolean }>({
    locationKey: null, sessionId: null, resetting: false,
  });

  const navigateToSession = (id: string | null, replace = false) => {
    if (renderEpoch !== getSessionEpoch()) return;
    const search = new URLSearchParams(location.search);
    search.delete('targetHost');
    search.delete('targetCluster');
    search.delete('inventory');
    if (!replace) search.delete('ruleCluster');
    const session = id ? chat.sessions.find(item => item.id === id) : undefined;
    const workspaceId = id ? session?.workspaceClusterId : chat.activeWorkspaceClusterId;
    if (workspaceId != null) search.set('workspace', String(workspaceId));
    else if (!id || session) search.delete('workspace');
    if (id) search.set('session', id);
    else search.delete('session');
    const nextSearch = search.toString();
    navigate({ pathname: location.pathname, search: nextSearch ? `?${nextSearch}` : '', hash: location.hash }, { replace });
  };

  useEffect(() => subscribeSessionEpoch(() => {
    setWorkspaceStatus({ epoch: getSessionEpoch(), state: 'loading' });
    // Clear the old account's locator before any new-epoch render can read it.
    synced.current = { locationKey: location.key, sessionId: null, resetting: true };
    pendingSelection.current = null;
    targetRequest.current = null;
    workspaceApplied.current = null;
    setTargetContext(null);
    const search = new URLSearchParams(location.search);
    search.delete('session');
    search.delete('targetHost');
    search.delete('targetCluster');
    search.delete('workspace');
    search.delete('ruleCluster');
    search.delete('inventory');
    if (inventoryDraft) {
      setInventoryDraft(null);
      chat.setInputValue(value => value === inventoryStarter ? '' : value);
    }
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash }, { replace: true });
  }), [chat.setInputValue, inventoryDraft, inventoryStarter, location, navigate]);

  useEffect(() => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    if (!hasTargetQuery) {
      if (targetRequest.current && !targetRequest.current.finished) {
        targetRequest.current = null;
        setTargetContext(null);
      }
      return;
    }
    const request = targetRequest.current;
    if (!request || request.key !== location.key || request.epoch !== renderEpoch) {
      targetRequest.current = { key: location.key, epoch: renderEpoch, started: false, finished: false };
    }
    if (targetRequest.current?.finished) return;
    if (!targetRequest.current?.started) {
      targetRequest.current = { key: location.key, epoch: renderEpoch, started: true, finished: false };
      // A dashboard target starts a clean conversation, never a restored live one.
      synced.current = { locationKey: location.key, sessionId: null, resetting: false };
      pendingSelection.current = { id: null };
      chat.handleNewChat();
      chat.setActiveWorkspaceClusterId?.(null);
      chat.setSelectedTargetIds([]);
      setTargetContext({ epoch: renderEpoch, status: 'loading', label: '' });
    }
    if (chat.targetsStatus === 'loading') return;

    const params = new URLSearchParams(location.search);
    const hostIds = params.getAll('targetHost');
    const clusterIds = params.getAll('targetCluster');
    const host = hostIds.length === 1 && clusterIds.length === 0
      ? chat.hosts.find(item => item.id === hostIds[0]) : undefined;
    const cluster = clusterIds.length === 1 && hostIds.length === 0 && clusterIds[0]
      ? chat.targetTreeData.find(item => item.value === `cluster_${clusterIds[0]}`) : undefined;
    const ids = host ? [host.id] : [...new Set(cluster?.children?.map(child => child.value) || [])];
    const valid = ids.length > 0 && ids.every(id => chat.hosts.some(item => item.id === id));
    const status = chat.targetsStatus === 'error' ? 'error' : valid ? 'ready' : 'invalid';
    const clusterId = cluster && /^[1-9]\d*$/.test(clusterIds[0]) ? Number(clusterIds[0]) : null;
    if (clusterId != null && Number.isSafeInteger(clusterId)) {
      chat.setActiveWorkspaceClusterId?.(clusterId);
      params.set('workspace', String(clusterId));
      workspaceApplied.current = `${renderEpoch}:${clusterId}`;
    } else params.delete('workspace');
    if (status === 'ready') {
      chat.setSelectedTargetIds(ids);
      const requestInventory = params.getAll('inventory').length === 1 && params.get('inventory') === 'investigate';
      if (host && requestInventory && !chat.inputValue.trim() && !chat.attachments?.length
          && !chat.submissionPending && !chat.submitting) {
        setInventoryDraft(host.id);
        chat.setTransientInputValue(inventoryStarter);
      }
    }
    // The router is the external source; this records its consumed target for the visible context bar.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setTargetContext({ epoch: renderEpoch, status, label: host?.hostname || cluster?.title || '' });
    targetRequest.current = { key: location.key, epoch: renderEpoch, started: true, finished: true };
    params.delete('targetHost');
    params.delete('targetCluster');
    params.delete('session');
    params.delete('inventory');
    navigate({ pathname: location.pathname, search: params.toString() ? `?${params}` : '', hash: location.hash }, { replace: true });
  }, [renderEpoch, hasTargetQuery, inventoryStarter, location, chat, navigate]);

  useEffect(() => {
    if (!inventoryDraft || (chat.selectedTargetIds.length === 1 && chat.selectedTargetIds[0] === inventoryDraft)) return;
    setInventoryDraft(null);
    // Only remove the generated starter. User edits belong to the user.
    chat.setInputValue(value => value === inventoryStarter ? '' : value);
  }, [chat.selectedTargetIds, chat.setInputValue, inventoryDraft, inventoryStarter]);

  useEffect(() => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || routeSessionId || synced.current.resetting) return;
    const key = `${renderEpoch}:${workspaceLocator || ''}`;
    if (workspaceApplied.current === key) return;
    if (workspaceLocator && chat.targetsStatus === 'loading') return;
    workspaceApplied.current = key;
    if (!workspaceLocator) {
      chat.setActiveWorkspaceClusterId?.(null);
      return;
    }
    const id = /^[1-9]\d*$/.test(workspaceLocator) ? Number(workspaceLocator) : NaN;
    const cluster = Number.isSafeInteger(id) ? chat.targetTreeData.find(node => node.value === `cluster_${id}`) : undefined;
    const ids = cluster?.children?.map(child => child.value) || [];
    chat.handleNewChat();
    chat.setActiveWorkspaceClusterId?.(Number.isSafeInteger(id) ? id : null);
    const valid = !!cluster && ids.length > 0 && ids.every(value => chat.hosts.some(host => host.id === value));
    if (valid) chat.resetTargetSelection?.();
    else chat.setSelectedTargetIds([]);
    // The router is the external source for a restored workspace draft.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setTargetContext({ epoch: renderEpoch, status: chat.targetsStatus === 'error' ? 'error' : valid ? 'ready' : 'invalid', label: cluster?.title || '' });
  }, [renderEpoch, hasTargetQuery, routeSessionId, workspaceLocator, chat]);

  useEffect(() => {
    // Hook cleanup invalidates in-flight recovery during StrictMode replay.
    // Reconcile the explicit URL again in the new effect lifetime so that
    // recovery is retried as a GET, without accepting the previous view's data.
    synced.current.locationKey = null;
  }, []);

  useEffect(() => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || example) return;
    const urlSessionId = new URLSearchParams(location.search).get('session') || null;
    const previous = synced.current;
    if (previous.resetting) {
      // The hook and router reset independently. Neither stale value may win.
      if (urlSessionId || chat.currentSessionId) return;
      synced.current = { locationKey: location.key, sessionId: null, resetting: false };
      return;
    }
    const initial = previous.locationKey === null;
    if (previous.locationKey !== location.key) {
      synced.current = { locationKey: location.key, sessionId: urlSessionId, resetting: false };
      if (urlSessionId) {
        if (chat.currentSessionId !== urlSessionId) {
          pendingSelection.current = { id: urlSessionId };
          if (chat.handleSelectSession(urlSessionId) === false) {
            // Keep the explicit locator: failed restoration must never open a global chat.
            return;
          }
        }
        return;
      }
      if (!initial && !ruleClusterCreate) {
        pendingSelection.current = null;
        if (chat.currentSessionId) {
          pendingSelection.current = { id: null };
          chat.handleNewChat();
        }
        return;
      }
      // With no explicit locator, retain the hook's restored live conversation.
    }
    if (pendingSelection.current) {
      if (chat.currentSessionId !== pendingSelection.current.id) return;
      pendingSelection.current = null;
    }
    if (chat.currentSessionId !== synced.current.sessionId) {
      synced.current.sessionId = chat.currentSessionId;
      navigateToSession(chat.currentSessionId, true);
    }
  });

  const handleSelectSession = (id: string) => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    setTargetContext(null);
    if (new URLSearchParams(location.search).get('session') !== id) navigateToSession(id);
    slots?.closeDrawer();
  };

  const selectSessionFromUi = (sessionId: string) => {
    void chatSnapshot.act(sessionId, 'VIEW');
    handleSelectSession(sessionId);
  };

  useEffect(() => {
    if (!routeSessionId || hasTargetQuery || chat.currentSessionId !== routeSessionId || renderEpoch !== getSessionEpoch()) return;
    const session = chat.sessions.find(item => item.id === routeSessionId);
    if (!session) return;
    const workspace = session.workspaceClusterId == null ? null : String(session.workspaceClusterId);
    if (workspace !== workspaceLocator) navigateToSession(routeSessionId, true);
  });

  /** A new conversation always starts global; project and target selections never leak into it. */
  const resetToGlobalDraft = () => {
    chat.handleNewChat();
    chat.setActiveWorkspaceClusterId?.(null);
    chat.resetTargetSelection?.();
    setTargetContext(null);
    // Match the locator being left so its effect cannot re-apply the project during navigation.
    workspaceApplied.current = `${renderEpoch}:${workspaceLocator || ''}`;
    const search = new URLSearchParams(location.search);
    ['session', 'workspace', 'targetHost', 'targetCluster', 'ruleCluster'].forEach(key => search.delete(key));
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash });
    slots?.closeDrawer();
  };

  const handleNewChat = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    resetToGlobalDraft();
  };

  const approvalActionRef = useRef<{
    sessionId: string | null;
    view: number;
    canUseLegacyActions: () => boolean;
    liveApprovals: ApprovalRequest[];
    approvals: ApprovalRequest[];
    recordLiveApproval: typeof chat.recordLiveApproval;
    approve: typeof chatSnapshot.approve;
    autoApprove: typeof chatSnapshot.autoApprove;
    reject: typeof chatSnapshot.reject;
  } | null>(null);
  const decideApprovalTask = useCallback((taskId: string, decision: 'approved' | 'rejected', onSettled?: (ok: boolean) => void, permission?: 'ALWAYS' | { version: number }) => {
    const current = approvalActionRef.current;
    if (!current || current.sessionId !== chat.currentSessionId || current.view !== chat.chatView
      || renderEpoch !== getSessionEpoch() || !current.canUseLegacyActions()) {
      onSettled?.(false);
      return;
    }
    const approval = current.approvals.find(item => item.taskId === taskId);
    const collector = !!approval && isCollectorApproval(approval);
    if ((collector && approval.status !== 'pending') || (permission === 'ALWAYS'
      && (collector || approval?.status !== 'pending' || !approval.canConfirm || !approval.eligible))) {
      onSettled?.(false);
      return;
    }
    const live = current.liveApprovals.find(item => item.taskId === taskId && item.status === 'pending');
    const anchor = live && { name: live.description, sessionId: live.sessionId, runId: live.runId };
    const epoch = getSessionEpoch();
    const stillHere = () => epoch === getSessionEpoch() && approvalActionRef.current?.sessionId === current.sessionId
      && approvalActionRef.current.view === current.view;
    const resultPromise = typeof permission === 'object' ? current.autoApprove(taskId, permission.version, anchor)
      : decision === 'rejected' ? current.reject(taskId, anchor)
      : permission ? current.approve(taskId, anchor, permission) : current.approve(taskId, anchor);
    void resultPromise.then(result => {
      if (!stillHere()) return;
      if (result.duplicate) {
        onSettled?.(true);
        return;
      }
      if (result.ok) {
        if (live) current.recordLiveApproval(taskId, decision, live);
        message.success(t(decision === 'approved'
          ? collector ? 'aiOps.collectorApprovedNotice' : 'chat.executionConfirmed'
          : collector ? 'approval.filter.rejected' : 'chat.executionCancelled'));
        onSettled?.(true);
      } else {
        message.error(result.message || t('common.error'));
        onSettled?.(false);
      }
    }).catch(() => {
      if (!stillHere()) return;
      message.error(t('common.error'));
      onSettled?.(false);
    });
  }, [chat.currentSessionId, chat.chatView, renderEpoch, t]);
  const handleApproveTask = useCallback((taskId: string, onSettled?: (ok: boolean) => void) => {
    decideApprovalTask(taskId, 'approved', onSettled);
  }, [decideApprovalTask]);
  const handleAlwaysApproveTask = useCallback((taskId: string) => decideApprovalTask(taskId, 'approved', undefined, 'ALWAYS'), [decideApprovalTask]);
  const handleRejectTask = useCallback((taskId: string) => decideApprovalTask(taskId, 'rejected'), [decideApprovalTask]);
  const liveApprovals = chat.pendingApprovals;
  const snapshotApprovals = chatSnapshot.approvals;
  const snapshotApprovalHistory = chatSnapshot.approvalHistory;
  const mergedApprovals = useMemo(() => {
    const decidedHistoryIds = new Set(
      (snapshotApprovalHistory || [])
        .filter(item => {
          const status = (item.approvalStatus || '').toLowerCase();
          return status === 'approved' || status === 'rejected' || status === 'expired';
        })
        .map(item => item.taskId),
    );
    const activeLiveApprovals = decidedHistoryIds.size > 0
      ? liveApprovals.filter(pending => pending.status !== 'pending' || !decidedHistoryIds.has(pending.taskId))
      : liveApprovals;
    if (snapshotApprovals.length === 0) return activeLiveApprovals.length ? activeLiveApprovals : EMPTY_APPROVALS;

    const snapshotByTaskId = new Map(snapshotApprovals.map(approval => [approval.id, approval]));
    const liveTaskIds = new Set<string>();
    // Keep live status and anchor; snapshot augments confirmation facts and fills placeholder descriptions.
    const merged: ApprovalRequest[] = activeLiveApprovals.map(pending => {
      liveTaskIds.add(pending.taskId);
      const snapshot = snapshotByTaskId.get(pending.taskId);
      if (!snapshot) return pending;
      const isOptimisticBridge = snapshot.riskLevel == null && snapshot.canConfirm === false && !snapshot.confirmationStatus;
      const status = pending.status !== 'pending'
        ? pending.status
        : snapshot.approvalStatus === 'expired' || snapshot.confirmationStatus === 'expired' ? 'expired' : 'pending';
      return {
        ...pending,
        description: pending.awaitingDetails && snapshot.name ? snapshot.name : pending.description,
        status,
        riskLevel: snapshot.riskLevel ?? pending.riskLevel,
        confirmationStatus: snapshot.confirmationStatus,
        expiresAt: snapshot.expiresAt,
        canConfirm: status === 'pending' ? snapshot.canConfirm : false,
        sessionId: snapshot.sessionId,
        source: snapshot.source,
        eligible: snapshot.eligible,
        dispatchedTaskId: snapshot.dispatchedTaskId,
        awaitingDetails: isOptimisticBridge ? Boolean(pending.awaitingDetails) : false,
        createdAt: snapshot.createdAt ?? pending.createdAt,
      };
    });
    for (const approval of snapshotApprovals) {
      if (liveTaskIds.has(approval.id) || decidedHistoryIds.has(approval.id)) continue;
      const isOptimisticBridge = approval.riskLevel == null && approval.canConfirm === false && !approval.confirmationStatus;
      merged.push({ taskId: approval.id, description: approval.name,
        status: approval.approvalStatus === 'expired' || approval.confirmationStatus === 'expired' ? 'expired' : 'pending',
        riskLevel: approval.riskLevel,
        sessionId: approval.sessionId,
        createdAt: approval.createdAt,
        confirmationStatus: approval.confirmationStatus, expiresAt: approval.expiresAt,
        canConfirm: approval.canConfirm, dispatchedTaskId: approval.dispatchedTaskId,
        source: approval.source, eligible: approval.eligible,
        awaitingDetails: isOptimisticBridge });
    }
    return merged;
  }, [liveApprovals, snapshotApprovals, snapshotApprovalHistory]);
  const decidingApprovalTaskIds = chatSnapshot.decidingTaskIds;
  const opsSession = isOpsSession(chat.currentSessionId);
  const currentSession = chat.sessions.find(session => session.id === chat.currentSessionId);
  const investigation = currentSession?.securityInvestigation || chatSnapshot.securityInvestigation
    || chat.currentSessionId?.startsWith('scan_');
  const childReadOnly = !!currentSession?.parentSessionId;
  const passiveView = routeParams.getAll('view').includes('evidence') || childReadOnly || !!currentSession?.archivedAt
    || chat.reviewOnly || !!currentSession?.reviewOnly || !!knownContext?.canRestore || !!knownContext?.branchSourceSessionId;
  const policyAvailable = !passiveView && !opsSession && !opsSetup.sessionId && !resourceScopeLocked && !hasTargetQuery
    && routeSessionId === chat.currentSessionId && (!chat.currentSessionId || (
      !chat.loadingMessages && !!knownContext && contextState?.chatView === chat.chatView && !activeContextError && !contextBusy
      && chatSnapshot.securityInvestigation === !!investigation && (!!currentSession || !!investigation)
    ));
  const onAutoApproveSaveError = useCallback(() => {
    message.error(approvalCopy.failed);
  }, [approvalCopy]);
  const approvalView = investigation ? `investigation:${chat.chatView}` : chat.chatView;
  const approvals = useAutoApprovePolicy(onAutoApproveSaveError, policyAvailable, chat.currentSessionId, approvalView);
  const { policy: autoApprove, ready: autoApproveReady, saving: autoApproveSaving, version: approvalVersion,
    isCurrent: policyCurrent, reload: reloadPolicy } = approvals;
  const initialApproval = () => !chat.currentSessionId && autoApproveReady && policyCurrent()
    ? approvalRequest(autoApprove) : undefined;
  const autoApprovedTaskIdsRef = useRef<Set<string>>(new Set());
  const [autoApproveInFlightIds, setAutoApproveInFlightIds] = useState<ReadonlySet<string>>(EMPTY_DECIDING_TASKS);
  const [autoApproveFailedIds, setAutoApproveFailedIds] = useState<ReadonlySet<string>>(EMPTY_DECIDING_TASKS);
  const [hydrationExpiredIds, setHydrationExpiredIds] = useState<ReadonlySet<string>>(EMPTY_DECIDING_TASKS);

  useLayoutEffect(() => {
    autoApprovedTaskIdsRef.current.clear();
    setAutoApproveInFlightIds(EMPTY_DECIDING_TASKS);
    setAutoApproveFailedIds(EMPTY_DECIDING_TASKS);
    setHydrationExpiredIds(EMPTY_DECIDING_TASKS);
  }, [renderEpoch, chat.currentSessionId, chat.chatView]);

  const autoApproveLevels = useMemo(() => new Set<string>(
    approvalVersion != null && autoApproveReady && !autoApproveSaving && autoApprove.enabled && autoApprove.mode === 'frontend'
      ? autoApprove.levels : []), [autoApprove, autoApproveReady, autoApproveSaving, approvalVersion]);
  const autoCandidates = useMemo(() => new Set((chatSnapshot.confirmedApprovals ?? [])
    .filter(item => pageApprovalCandidate(item, chat.currentSessionId, autoApproveLevels))
    .map(item => item.id)), [chatSnapshot.confirmedApprovals, chat.currentSessionId, autoApproveLevels]);

  useEffect(() => {
    if (autoApproveLevels.size === 0) return;
    const unhydrated = mergedApprovals
      .filter(a => !isOpsApproval(a) && !isCollectorApproval(a) && a.status === 'pending' && !a.riskLevel
        && (a.awaitingDetails || a.canConfirm === false) && !hydrationExpiredIds.has(a.taskId))
      .map(a => a.taskId);
    if (unhydrated.length === 0) return;
    const timer = window.setTimeout(() => {
      setHydrationExpiredIds(previous => {
        const next = new Set(previous);
        for (const id of unhydrated) next.add(id);
        return next;
      });
    }, 1500);
    return () => window.clearTimeout(timer);
  }, [autoApproveLevels, mergedApprovals, hydrationExpiredIds]);

  useEffect(() => {
    if (!autoCandidates.size || approvalVersion == null || !chat.currentSessionId) return;
    let cancelled = false;
    queueMicrotask(() => {
      if (cancelled || document.hidden || !policyCurrent() || chat.currentSessionId !== visibleSession.current
        || !approvalActionRef.current?.canUseLegacyActions()) return;
      const toStart: string[] = [];
      for (const approval of mergedApprovals) {
        if (approval.status !== 'pending' || !autoCandidates.has(approval.taskId)) continue;
        if (decidingApprovalTaskIds.has(approval.taskId) || autoApprovedTaskIdsRef.current.has(approval.taskId)) continue;
        autoApprovedTaskIdsRef.current.add(approval.taskId);
        toStart.push(approval.taskId);
      }
      if (!toStart.length) return;
      setAutoApproveInFlightIds(previous => {
        const next = new Set(previous);
        for (const id of toStart) next.add(id);
        return next;
      });
      for (const taskId of toStart) {
        decideApprovalTask(taskId, 'approved', ok => {
          if (renderEpoch !== getSessionEpoch()) return;
          setAutoApproveInFlightIds(previous => {
            if (!previous.has(taskId)) return previous;
            const next = new Set(previous);
            next.delete(taskId);
            return next.size ? next : EMPTY_DECIDING_TASKS;
          });
          if (!ok) {
            reloadPolicy();
            setAutoApproveFailedIds(previous => {
              const next = new Set(previous);
              next.add(taskId);
              return next;
            });
          }
        }, { version: approvalVersion });
      }
    });
    return () => { cancelled = true; };
  }, [autoCandidates, mergedApprovals, decidingApprovalTaskIds, chat.currentSessionId, decideApprovalTask, renderEpoch,
    approvalVersion, policyCurrent, reloadPolicy]);

  const visibleApprovals = useMemo(() => {
    if (autoApproveLevels.size === 0 || resourceScopeLocked) return mergedApprovals;
    const filtered = mergedApprovals.filter(approval => {
      if (isOpsApproval(approval) || isCollectorApproval(approval) || approval.status !== 'pending'
        || autoApproveFailedIds.has(approval.taskId)) return true;
      if (autoApproveInFlightIds.has(approval.taskId)) return false;
      if (!approval.riskLevel
        && (approval.awaitingDetails || approval.canConfirm === false) && !hydrationExpiredIds.has(approval.taskId)) {
        return false;
      }
      return !autoCandidates.has(approval.taskId);
    });
    return filtered.length ? filtered : EMPTY_APPROVALS;
  }, [autoApproveLevels, autoCandidates, mergedApprovals, resourceScopeLocked, autoApproveFailedIds, autoApproveInFlightIds, hydrationExpiredIds]);
  const handleSelectCluster = (id: string) => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    const search = new URLSearchParams(location.search);
    search.delete('session');
    search.delete('targetHost');
    search.delete('ruleCluster');
    search.set('targetCluster', id);
    navigate({ pathname: location.pathname, search: `?${search}`, hash: location.hash });
    setRightMode('knowledge');
    setMobilePanelOpen(true);
    slots?.closeDrawer();
  };

  const handleNewChatInProject = (id: string) => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    const clusterId = /^[1-9]\d*$/.test(id) ? Number(id) : null;
    chat.handleNewChat();
    chat.setActiveWorkspaceClusterId?.(clusterId);
    chat.resetTargetSelection?.();
    setTargetContext(null);
    // Match the locator being created so its effect does not reset the project again.
    workspaceApplied.current = `${renderEpoch}:${id}`;
    const search = new URLSearchParams(location.search);
    ['session', 'workspace', 'targetHost', 'targetCluster', 'ruleCluster'].forEach(key => search.delete(key));
    search.set('workspace', id);
    navigate({ pathname: location.pathname, search: `?${search}`, hash: location.hash });
    setRightMode('knowledge');
    setMobilePanelOpen(true);
    slots?.closeDrawer();
  };

  const handleSelectGlobal = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    resetToGlobalDraft();
  };

  const rawSessionTitle = opsSetup.context?.planName || admission.detail?.session.title
    || chat.sessions.find(session => session.id === chat.currentSessionId)?.title;
  const sessionTitle = rawSessionTitle === 'New chat'
    ? t('ai.chat.new_chat') : maskChatSecrets(rawSessionTitle || t('ai.chat.new_chat'));

  const workspaceCluster = chat.targetTreeData.find(node => node.value === `cluster_${chat.activeWorkspaceClusterId}`);
  const activeClusterDetail = chat.activeWorkspaceClusterId != null
    ? (clusterDetailState?.clusterId === chat.activeWorkspaceClusterId
      ? clusterDetailState.detail
      : clusterDetailCache.get(chat.activeWorkspaceClusterId) ?? null)
    : null;
  const clusterHosts = useMemo(() => {
    if (chat.activeWorkspaceClusterId == null) return [];
    const ids = new Set<string>(workspaceCluster?.children?.map(child => child.value) || []);
    const fromChatHosts = chat.hosts.filter(host => ids.has(host.id));
    if (fromChatHosts.length > 0) return fromChatHosts;
    return activeClusterDetail?.agents || [];
  }, [activeClusterDetail, chat.activeWorkspaceClusterId, chat.hosts, workspaceCluster]);
  const workspaceTitle = opsSetup.sessionId ? t('aiOps.plans')
    : resource ? maskChatSecrets(resource.displayName)
    : workspaceCluster ? maskChatSecrets(workspaceCluster.title)
    : activeTargetContext?.status === 'ready' && !targetBlocked
      ? t('workspace.targetContext', { target: maskChatSecrets(activeTargetContext.label), count: chat.selectedTargetIds.length })
      : t('workspace.title');

  const clearRuleClusterIntent = useCallback(() => {
    const search = new URLSearchParams(location.search);
    search.delete('ruleCluster');
    navigate({ pathname: location.pathname, search: search.toString(), hash: location.hash },
      { replace: true, state: location.state });
  }, [location, navigate]);
  useRuleClusterPrefill({
    requested: ruleClusterCreate,
    locationKey: location.key,
    // Wait for route synchronization and session admission before filling the composer.
    ready: renderEpoch === getSessionEpoch() && !hasTargetQuery && !chat.loadingMessages
      && chat.targetsStatus !== 'loading' && admission.status !== 'loading'
      && (admission.status === 'blocked' || routeSessionId === chat.currentSessionId),
    available: !childReadOnly && !investigation && !resourceScopeLocked && !opsSetup.sessionId && !workspaceLocator
      && chat.activeWorkspaceClusterId == null && chat.targetSelectionMode === 'default'
      && !targetBlocked && !skillSelection && !targetParams.has('finding'),
    hasDraft: !!chat.connectorId || chat.inputValue.length > 0 || chat.attachments.length > 0 || chat.submissionPending || chat.submitting,
    setInputValue: chat.setInputValue,
    onConsumed: clearRuleClusterIntent,
  });
  const canSend = () => !contextMutation.current && !childReadOnly && !investigation && !aiBlocked && renderEpoch === getSessionEpoch() && !synced.current.resetting && !targetBlocked
    && !resourceBlocked && !setupLocked && !chat.loadingMessages
    && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const canUseLegacyActions = () => !contextMutation.current && !knownContext?.canRestore && !knownContext?.branchSourceSessionId
    && !resourceScopeLocked && renderEpoch === getSessionEpoch()
    && !synced.current.resetting && (!routeSessionId || chat.currentSessionId === routeSessionId);
  useLayoutEffect(() => {
    approvalActionRef.current = {
      sessionId: chat.currentSessionId,
      view: chat.chatView,
      canUseLegacyActions,
      liveApprovals,
      approvals: mergedApprovals,
      recordLiveApproval: chat.recordLiveApproval,
      approve: chatSnapshot.approve,
      autoApprove: chatSnapshot.autoApprove,
      reject: chatSnapshot.reject,
    };
    return () => { approvalActionRef.current = null; };
  });
  const handleTargetChange = (ids: string[]) => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || resourceScopeLocked) return;
    chat.setSelectedTargetIds(ids);
    setTargetContext(null);
  };

  const currentQueuedMessages = queuedMessages.filter(item => item.sessionId === chat.currentSessionId);
  const queueSessionId = chat.currentSessionId;
  const toolExecutionActive = chat.isStreaming
    && chat.streamingToolCalls.some(call => call.toolResult === undefined);
  const currentSessionWorkspaceStatus = currentWorkspaceStatus?.snapshot?.sessions
    .find(status => status.sessionId === chat.currentSessionId);
  const turnBusy = !!(chat.loading || chat.isStreaming || chat.submitting || chat.submissionPending
    || chat.loadingMessages || contextBusy || childReadOnly || currentSession?.archivedAt || sessionExecutionActive
    || currentSessionWorkspaceStatus?.runStatus === 'WAITING_INPUT' || chatSnapshot.questions.length
    || mergedApprovals.some(approval => approval.status === 'pending') || chat.pendingPlatformOperations?.length
    || chat.planConfirmationStatus === 'awaiting');
  const reviewBusy = turnBusy || !!activeContext?.canRestore || resourceScopeLocked;
  // A bound resource can ask a question without changing its execution scope.
  const connectorDisabled = !chat.connectorAllowed || turnBusy || chat.submissionChecking || !!opsSetup.sessionId
    || routeSessionId !== chat.currentSessionId || !!chat.pendingMessages?.length
    || currentQueuedMessages.some(item => item.state !== 'FAILED');
  const sourceBlocksSend = !!chat.connectorId && (connectorDisabled || !chat.inputValue.trim() || hasResourceDirective(chat.inputValue));
  const reloadHistory = chat.reloadCurrentSessionHistory;
  const rememberReviewSession = chat.rememberReviewSession;
  const reviewSettled = useCallback((actualSession: string) => {
    if (getSessionEpoch() !== renderEpoch) return;
    rememberReviewSession(actualSession);
    if (actualSession === visibleSession.current) void reloadHistory(true);
  }, [rememberReviewSession, reloadHistory, renderEpoch]);
  const setupIsCurrent = !!opsSetup.sessionId && opsSetup.sessionId === chat.currentSessionId;
  const setupWaiting = opsSetup.status === 'WAITING' || (setupIsCurrent && setupLocked && !setupFailed && (
    currentSessionWorkspaceStatus?.runStatus === 'WAITING_INPUT'
    || chatSnapshot.questions.some(item => !item.sessionId || item.sessionId === opsSetup.sessionId)
    || mergedApprovals.some(item => item.status === 'pending' && (!item.sessionId || item.sessionId === opsSetup.sessionId))
    || (chat.pendingPlatformOperations?.length ?? 0) > 0 || chat.planConfirmationStatus === 'awaiting'
  ));
  const setupStarting = !setupWaiting && (opsSetup.preparing || (opsSetup.status === 'RUNNING' && !chat.isStreaming));
  useChatResumeSignals({
    sessionId: chat.currentSessionId,
    isStreaming: chat.isStreaming,
    hasPendingQueue: currentQueuedMessages.some(item => item.state === 'PENDING'),
    waitingForInput: setupWaiting || currentSessionWorkspaceStatus?.runStatus === 'WAITING_INPUT'
      || chatSnapshot.questions.length > 0,
    workspaceStatus: currentSessionWorkspaceStatus,
  });
  const queueRefreshSeqRef = useRef(0);
  const refreshQueue = useCallback(async (sessionId: string) => {
    if (!sessionId) { setQueuedMessages([]); return; }
    const seq = ++queueRefreshSeqRef.current;
    try {
      const response = await getChatQueue(sessionId);
      if (seq !== queueRefreshSeqRef.current) return;
      if (response.code === 200 && Array.isArray(response.data)) {
        setQueuedMessages(previous => [
          ...previous.filter(item => item.sessionId !== sessionId),
          ...response.data!,
        ]);
      }
    } catch {
      // Keep the last known queue; the strip is not the source of truth.
    }
  }, []);
  useEffect(() => {
    let active = true;
    if (!queueSessionId) { setQueuedMessages([]); return; }
    const load = () => { if (active) void refreshQueue(queueSessionId); };
    load();
    const timer = window.setInterval(load, 5000);
    return () => { active = false; window.clearInterval(timer); };
  }, [queueSessionId, refreshQueue]);
  useEffect(() => {
    const handler = (native: Event) => {
      const detail = (native as CustomEvent<{ sessionId?: string; consumedContents?: string[] }>).detail;
      if (!detail?.sessionId || detail.sessionId !== queueSessionId) return;
      const consumed = detail.consumedContents?.filter(Boolean) ?? [];
      if (consumed.length > 0) {
        const consumedSet = new Set(consumed);
        setQueuedMessages(previous => previous.filter(item =>
          !(item.sessionId === detail.sessionId && item.delivery === 'steer' && consumedSet.has(item.message)),
        ));
      }
      void refreshQueue(detail.sessionId);
    };
    window.addEventListener(CHAT_QUEUE_REFRESH_EVENT, handler);
    return () => window.removeEventListener(CHAT_QUEUE_REFRESH_EVENT, handler);
  }, [queueSessionId, refreshQueue]);
  const wasStreamingForQueue = useRef(chat.isStreaming);
  useEffect(() => {
    const ended = wasStreamingForQueue.current && !chat.isStreaming;
    wasStreamingForQueue.current = chat.isStreaming;
    if (ended && queueSessionId) void refreshQueue(queueSessionId);
  }, [chat.isStreaming, queueSessionId, refreshQueue]);

  const buildQueueRequest = (text: string) => {
    const actualTargetIds = chat.selectedTargetIds.filter(id => !id.startsWith('cluster_') && id !== 'ungrouped');
    const readyAttachments = chat.attachments.filter(item => item.status === 'ready' && item.attachment?.id)
      .map(item => item.attachment!.id);
    return {
      executionMode: chat.executionMode,
      viewerZone: viewerZone(),
      sessionId: chat.currentSessionId || undefined,
      message: text,
      ...(readyAttachments.length ? { attachmentIds: readyAttachments } : {}),
      ...(chat.agentKey ? { agentKey: chat.agentKey } : {}),
      provider: chat.provider === 'default' ? undefined : chat.provider,
      model: chat.model || undefined,
      ...(chat.reasoningEffort ? { reasoningEffort: chat.reasoningEffort } : {}),
      enableTools: chat.executionMode === 'PLAN' ? true : chat.enableTools,
      ...(admission.status === 'bound' || (chat.targetSelectionMode === 'default' && splitDraftResources(text).selected.size)
        ? {} : { targetAgentIds: actualTargetIds }),
    };
  };
  const enqueueMessage = async (text: string) => {
    const value = text.trim();
    const sessionId = chat.currentSessionId;
    if (!value || !sessionId || setupLocked || queueRequestInFlight.current) return false;
    if (currentQueuedMessages.length >= 20) {
      message.warning(t('workspace.queue.full'));
      return false;
    }
    queueRequestInFlight.current = true;
    const previousInput = chat.inputValue;
    chat.setInputValue('');
    try {
      const response = await enqueueChatQueue(buildQueueRequest(value));
      if (response.code !== 200 || !response.data) {
        chat.setInputValue(previousInput);
        message.error(t('workspace.queue.failed'));
        return false;
      }
      setQueuedMessages(previous => [...previous.filter(item => item.id !== response.data!.id), response.data!]);
      return true;
    } catch {
      chat.setInputValue(previousInput);
      message.error(t('workspace.queue.failed'));
      return false;
    } finally {
      queueRequestInFlight.current = false;
    }
  };
  const openQueueEdit = (item: AiChatQueueItem) => {
    if (setupLocked) return;
    setEditingQueue(item);
    setQueueDraft(splitDraftResources(item.message).body);
  };
  const editedMessage = editingQueue && composeResourceDraft(splitDraftResources(editingQueue.message).selected, queueDraft.trim());
  const editedResources = editedMessage && splitDraftResources(editedMessage);
  const invalidReferenceEdit = !!editedResources && (editedResources.referenceConflict
    || (editedResources.hasReference && !editedResources.body.trim()));
  const saveQueueEdit = async () => {
    if (!editingQueue || !editedMessage || invalidReferenceEdit || !queueDraft.trim() || setupLocked) return;
    try {
      const response = await editChatQueue(editingQueue.id, editedMessage);
      if (response.code === 200 && response.data) {
        setQueuedMessages(previous => previous.map(item => item.id === response.data!.id ? response.data! : item));
        setEditingQueue(null);
      } else {
        message.error(response.message || t('workspace.queue.editFailed'));
      }
    } catch {
      message.error(t('workspace.queue.editFailed'));
    }
  };
  const removeQueuedMessage = (id: number) => {
    setQueuedMessages(previous => previous.filter(item => item.id !== id));
    void deleteChatQueue(id).catch(() => { if (queueSessionId) void refreshQueue(queueSessionId); });
  };
  const deliveryLocked = setupLocked || !!investigation;
  const queueDeliveryView = useRef({ setupLocked: deliveryLocked, sessionId: queueSessionId });
  useLayoutEffect(() => {
    queueDeliveryView.current = { setupLocked: deliveryLocked, sessionId: queueSessionId };
  }, [deliveryLocked, queueSessionId]);
  const sendQueuedNow = async (item: AiChatQueueItem) => {
    const canDeliver = () => renderEpoch === getSessionEpoch() && !queueDeliveryView.current.setupLocked
      && item.sessionId === queueDeliveryView.current.sessionId;
    if (!canDeliver()) return;
    const optimistic = chat.addPendingOutgoing(item.message, 'sending', item.id);
    const outcome = (action: 'STEER' | 'DISPATCHED' | 'QUEUED' | 'QUEUED_AFTER_RUN' | 'REJECTED' | 'FAILED') => {
      if (action === 'DISPATCHED') {
        setQueuedMessages(previous => previous.filter(queued => queued.id !== item.id));
      } else if (action === 'STEER') {
        setQueuedMessages(previous => previous.map(queued =>
          queued.id === item.id ? { ...queued, delivery: 'steer' } : queued,
        ));
      }
      if (!optimistic) return;
      if (action === 'QUEUED' || action === 'QUEUED_AFTER_RUN') {
        chat.markPendingOutgoing(optimistic.id, { pendingState: 'queued', queueItemId: item.id });
      } else if (action === 'STEER' || action === 'DISPATCHED') {
        chat.markPendingOutgoing(optimistic.id, { pendingState: 'sending', queueItemId: item.id });
      } else {
        chat.removePendingOutgoing(optimistic.id);
      }
    };
    const sent = await requestQueueSendNow(item, {
      notifyResumed: detail => window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail })),
      messageSteer: () => message.info(t('workspace.queue.steerAccepted')),
      messageAfterRun: () => message.info(t('workspace.queue.afterRun')),
      messageRejected: reason => message.warning(visibleError(t, reason, t('workspace.queue.rejected'))),
      messageFailed: () => message.error(t('workspace.queue.sendFailed')),
      refreshQueue: async () => { if (queueSessionId) await refreshQueue(queueSessionId); },
      onOutcome: outcome,
    }, {
      requiresQuestionCancelConfirm: needsCancelQuestionConfirm(
        currentSessionWorkspaceStatus?.runStatus, chatSnapshot.questions.length),
      confirmQuestionCancel: () => confirmCancelWaitingQuestion(t),
      gate: { inFlight: queueRequestInFlight, confirming: queueConfirmPending },
      canDeliver,
    });
    if (!sent && optimistic) chat.removePendingOutgoing(optimistic.id);
  };
  const sendSteer = (text: string) => {
    const value = text.trim();
    if (!value || setupLocked) return;
    const optimistic = chat.addPendingOutgoing(value, 'sending');
    void chat.handleSteer(buildQueueRequest(value)).then(item => {
      if (!item) {
        if (optimistic) chat.removePendingOutgoing(optimistic.id);
        return;
      }
      chat.markPendingOutgoing(optimistic?.id, {
        queueItemId: item.id,
        pendingState: item.delivery === 'steer' ? 'sending' : 'queued',
      });
      setQueuedMessages(previous => [...previous.filter(queued => queued.id !== item.id), item]);
      if (queueSessionId) void refreshQueue(queueSessionId);
      // The server falls back to a durable queue row for attachments or a closing run.
      if (item.delivery !== 'steer') message.info(t('workspace.queue.steerQueued'));
    }).catch(() => {
      if (optimistic) chat.removePendingOutgoing(optimistic.id);
      message.error(t('common.error'));
    });
  };
  const sendOrQueue = () => {
    if (aiBlocked) {
      message.warning(t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledTitle' : 'workspace.aiNotConfiguredTitle'));
      return;
    }
    if (!canSend() || sourceBlocksSend) return;
    if (chat.submitting || chat.submissionPending || chat.submissionChecking) return;
    const text = (chat.inputValue || '').trim();
    if (!text) {
      if (!chat.isStreaming) chat.handleSend(initialApproval());
      return;
    }
    if (!chat.isStreaming) {
      chat.handleSend(initialApproval());
      return;
    }
    if (followUpMode === 'steer') {
      sendSteer(text);
      return;
    }
    void enqueueMessage(text);
  };
  const previousQueueIds = useRef<{ sessionId: string; ids: Set<number> }>({ sessionId: '', ids: new Set() });
  useEffect(() => {
    const sessionId = queueSessionId || '';
    const ids = new Set(currentQueuedMessages.map(item => item.id));
    const previous = previousQueueIds.current;
    const sameSession = previous.sessionId === sessionId;
    const consumed = sameSession && [...previous.ids].some(id => !ids.has(id));
    previousQueueIds.current = { sessionId, ids };
    if (!consumed || !sessionId || chat.isStreaming || chat.loading) return;
    // A row the server consumed becomes visible through authoritative history.
    void chat.reloadCurrentSessionHistory(true);
  }, [currentQueuedMessages, queueSessionId, chat.isStreaming, chat.loading]);

  const contextActionsDisabled = contextBusy || childReadOnly || !chat.currentSessionId || chat.loading || chat.isStreaming
    || chat.submissionPending || chat.submissionChecking || setupLocked
    || sessionExecutionActive || targetBlocked || resourceBlocked || !activeContext || activeContextError === 'unavailable'
    || (!!routeSessionId && routeSessionId !== chat.currentSessionId);
  const isContextActionAvailable = (kind: ContextAction['kind'], messageId?: number, boundary?: ChatBranchBoundary) => {
    if (contextActionsDisabled || !activeContext) return false;
    if (kind === 'commit' || kind === 'restore') return !provisionalReply && activeContext.canRestore;
    const target = activeContext.activeMessages.find(message => message.id === messageId);
    if (!target || messageId === provisionalReply?.id) return false;
    return kind === 'revert' || boundary === 'BEFORE' ? target.role === 'user' : boundary === 'THROUGH' && target.role === 'assistant';
  };
  const revertedComposerText = (messageId?: number) => {
    if (messageId == null) return null;
    // The active context view is the rendered source once it is loaded; chat.messages is
    // the fallback while the context request is still in flight.
    const contextMessages = activeContext?.activeMessages || [];
    const messages = contextMessages.length ? contextMessages : (chat.messages || []);
    const index = messages.findIndex(message => message.id === messageId);
    if (index < 0) return null;
    // Reverting an assistant reply still edits the user turn that produced it.
    for (let cursor = index; cursor >= 0; cursor -= 1) {
      const message = messages[cursor];
      if (message.role === 'user') return message.content || '';
    }
    return null;
  };
  const runContextAction = async (action: ContextAction) => {
    if (!canSend() || !isContextActionAvailable(action.kind, action.messageId, action.boundary) || contextMutation.current
      || chat.chatView !== action.chatView || activeContext?.sessionId !== action.sessionId || activeContext.revision !== action.revision) return;
    const revertText = action.kind === 'revert' ? revertedComposerText(action.messageId) : null;
    contextMutation.current = true;
    contextReadVersion.current++;
    contextReadController.current?.abort();
    setContextBusy(true);
    const stillCurrent = () => action.epoch === getSessionEpoch() && visibleSession.current === action.sessionId && visibleChatView.current === action.chatView;
    try {
      const response = action.kind === 'fork'
        ? await forkChatContext(action.sessionId, action.messageId!, action.boundary!, action.revision, action.key!)
        : action.kind === 'revert'
          ? await revertChatContext(action.sessionId, action.messageId!, action.revision)
          : action.kind === 'restore'
            ? await restoreChatContext(action.sessionId, action.revision)
            : await commitChatContext(action.sessionId, action.revision);
      if (!stillCurrent()) return;
      if (response.code !== 200 || !response.data || response.data.externalOperationsReverted !== false) {
        setContextError({ epoch: action.epoch, sessionId: action.sessionId, code: response.code === 409 ? 'conflict' : 'failed' });
        if (response.code === 409) {
          setContextAction(null);
          if (terminalReply) {
            setContextState(null);
            void chat.reloadCurrentSessionHistory(true);
          } else {
            const latest = await getChatContext(action.sessionId);
            if (stillCurrent() && latest.code === 200 && latest.data?.sessionId === action.sessionId) {
              setContextState({ epoch: action.epoch, chatView: chat.chatView, view: latest.data });
            }
          }
        }
        return;
      }
      setContextAction(null);
      setContextError(null);
      if (action.kind === 'fork') {
        navigateToSession(response.data.sessionId);
        chat.handleSelectSession(response.data.sessionId);
      } else {
        const view = response.data as ChatContextView;
        if (view.sessionId !== action.sessionId) throw new Error('Unexpected context session');
        if (terminalReply) acceptTerminalContext(terminalReply, view.activeMessages);
        setContextState({ epoch: action.epoch, chatView: chat.chatView, view });
        if (action.kind === 'revert' && revertText != null && revertText !== '') {
          if (chat.connectorId) chat.consumeConnector();
          chat.setInputValue(revertText);
          requestAnimationFrame(() => chat.inputRef?.current?.focus());
        }
        const refreshed = await chat.reloadCurrentSessionHistory();
        if (refreshed === false && stillCurrent()) {
          setContextError({ epoch: action.epoch, sessionId: action.sessionId, code: 'unavailable' });
        }
      }
    } catch {
      if (stillCurrent()) setContextError({ epoch: action.epoch, sessionId: action.sessionId, code: 'failed' });
    } finally {
      contextMutation.current = false;
      setContextBusy(false);
    }
  };
  const prepareContextAction = (kind: ContextAction['kind'], messageId?: number, boundary?: ChatBranchBoundary) => {
    if (!canSend() || !isContextActionAvailable(kind, messageId, boundary) || !activeContext) return;
    setContextError(null);
    const action: ContextAction = { sessionId: activeContext.sessionId, epoch: renderEpoch, chatView: chat.chatView, revision: activeContext.revision,
      kind, messageId, boundary, key: kind === 'fork' ? newIdempotencyKey() : undefined };
    // Revert is an inline, reversible edit: run it directly instead of interrupting with a dialog.
    if (kind === 'revert') {
      void runContextAction(action);
      return;
    }
    setContextAction(action);
  };
  const confirmContextAction = () => {
    if (activeContextAction) void runContextAction(activeContextAction);
  };

  const remember = slots?.remember;
  useEffect(() => {
    if (!remember || renderEpoch !== getSessionEpoch()) return;
    // Resume only a resolved conversation. Never replay one-shot target or setup actions.
    if (!routeSessionId || routeSessionId !== chat.currentSessionId || !rawSessionTitle) {
      remember(null);
      return;
    }
    const params = new URLSearchParams({ session: routeSessionId });
    if (currentSession?.workspaceClusterId != null) params.set('workspace', String(currentSession.workspaceClusterId));
    remember({ path: `/ai/chat?${params}`, title: sessionTitle });
  }, [remember, renderEpoch, routeSessionId, chat.currentSessionId, currentSession?.workspaceClusterId, rawSessionTitle, sessionTitle]);

  const sidebar = (
    <WorkspaceSidebar
      workspaceStatus={currentWorkspaceStatus?.snapshot}
      workspaceStatusState={currentWorkspaceStatus?.state || 'loading'}
      activeWorkspaceClusterId={chat.activeWorkspaceClusterId}
      onSelectGlobal={handleSelectGlobal}
      targetTreeData={chat.targetTreeData}
      hosts={chat.hosts}
      targetsStatus={chat.targetsStatus}
      onSelectCluster={handleSelectCluster}
      onNewChatInProject={handleNewChatInProject}
      sessions={chat.sessions}
      runningSessionIds={chat.isStreaming && chat.currentSessionId ? [chat.currentSessionId] : []}
      currentSessionId={chat.currentSessionId}
      loadingSessions={chat.loadingSessions}
      onSelectSession={selectSessionFromUi}
      onNewChat={handleNewChat}
      onDeleteSession={chat.handleDeleteSession}
      onUpdateSession={chat.handleUpdateSession}
      workStates={chatSnapshot.workStates}
      onWorkAction={(id, action) => { void chatSnapshot.act(id, action); }}
    />
  );
  const conversationHeader = (
    <header className="workspace-conversation-header" style={slots?.header ? undefined : {
      borderBottom: `1px solid ${chat.token.colorBorderSecondary}`,
      background: chat.token.colorBgContainer,
    }}>
      {currentSession?.parentSessionId && (
        <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => handleSelectSession(currentSession.parentSessionId!)}
          aria-label={t('workspace.returnToParent')}>
          {t('workspace.returnToParent')}
        </Button>
      )}
      <div className="workspace-conversation-titles">
        <span className="workspace-context-title" style={{ color: chat.token.colorTextSecondary }}>{workspaceTitle}</span>
        <span className="workspace-conversation-separator" aria-hidden="true">/</span>
        <h1 className="workspace-conversation-title">{sessionTitle}</h1>
      </div>
      {setupPlan && !setupPlan.planDeleted &&
        <Link className="workspace-ops-plan-link" to={opsPlanPath(setupPlan.planId, setupReturn?.section, setupReturn?.page)}>
          <FileTextOutlined aria-hidden />{t('aiOps.planView.title')}
        </Link>}

      <div className="workspace-header-panel-tools" role="group" aria-label={t('workspace.panelTools')}>
        <Tooltip title={t('workspace.sessionInfo')}>
          <Button type="text" icon={<InfoCircleOutlined />} aria-pressed={rightMode === 'info' && panelVisible}
            aria-label={t('workspace.sessionInfo')}
            onClick={() => toggleRightPanel('info')} />
        </Tooltip>
        <Tooltip title={t('workspace.shellExecution')}>
          <Button type="text" icon={<CodeOutlined />} aria-pressed={rightMode === 'shell' && panelVisible}
            aria-label={t('workspace.shellExecution')}
            disabled={!chat.currentSessionId} onClick={() => toggleRightPanel('shell')} />
        </Tooltip>
        <Tooltip title={t('workspace.knowledge.title')}>
          <Button type="text" icon={<BookOutlined />} aria-pressed={rightMode === 'knowledge' && panelVisible}
            aria-label={t('workspace.knowledge.title')}
            disabled={!chat.currentSessionId} onClick={() => toggleRightPanel('knowledge')} />
        </Tooltip>
      </div>
    </header>
  );
  return (
    <div className="ai-chat-container" style={{
      '--workspace-info-width': `${details.width}px`,
    } as React.CSSProperties}>
      {slots?.sidebar ? createPortal(sidebar, slots.sidebar) : !slots && sidebar}
      <Modal open={draftConflict && !waitingForDraft} title={labels.replaceDraft}
        onOk={() => consumeExample(true)} onCancel={() => consumeExample(false)}
        okText={t('common.confirm')} cancelText={t('common.cancel')}>
        {example}
      </Modal>
      <div className="ai-chat-main" style={{ background: chat.token.colorBgLayout }}>
        {slots?.header ? createPortal(conversationHeader, slots.header) : conversationHeader}
        {(setupWaiting || setupStarting || (setupIsCurrent && setupPlan?.approvals && !setupPlan.planDeleted))
          && <Alert showIcon type="info" className="workspace-ops-setup-notice"
          title={<div className="workspace-ops-setup-line">
            <span>{t(setupWaiting ? 'aiOps.setupWaitingForDecision' : `aiOps.status.${opsSetup.status ?? 'STARTING'}`)}</span>
            {setupIsCurrent && setupPlan?.approvals && !setupPlan.planDeleted && <OpsAutoApproval
              key={`${renderEpoch}:${setupPlan.planId}`} planId={setupPlan.planId} settings={setupPlan.approvals}
              disabled={!verifiedSession || opsSetup.error || passiveView || resourceScopeLocked || routeSessionId !== chat.currentSessionId}
              reload={opsSetup.reload} />}
          </div>} />}
        {pendingObjective && <div className="workspace-ops-setup-notice workspace-ops-objective">
          <strong>{t('aiOps.planView.userGoal')}</strong>
          <p>{maskChatSecrets(pendingObjective)}</p>
        </div>}
        {opsSetup.error && !resourceBlocked && <Alert showIcon type="warning" className="workspace-ops-setup-notice"
          title={t('aiOps.plansUnavailable')} action={<Button size="small" onClick={opsSetup.reload}>{t('common.retry')}</Button>} />}
        {setupFailed && opsSetup.context && <Alert showIcon type="warning" className="workspace-ops-setup-notice"
          title={t(setupErrorKey(setupError))}
          action={setupError === 'AI_OPS_MODEL_UNAVAILABLE'
            ? <Button size="small" onClick={() => requestSettings('ai')}>{t('workspace.aiOpenSettings')}</Button>
            : <Link to={opsSetup.context.planDeleted ? setupListPath : setupRulesPath}>
              {t(opsSetup.context.planDeleted ? 'aiOps.plans' : 'aiOps.setupReturnToRules')}
            </Link>} />}
        {chat.activeWorkspaceClusterId != null && !currentSession?.parentSessionId && (
          <div className="workspace-cluster-summary" aria-label={workspaceCluster?.title || activeClusterDetail?.name || t('workspace.projects')}>
            <div className="workspace-cluster-summary-head">
              <DesktopOutlined />
              <span className="workspace-cluster-summary-name">
                {maskChatSecrets(activeClusterDetail?.name || workspaceCluster?.title || `#${chat.activeWorkspaceClusterId}`)}
              </span>
              <Tag style={{ margin: 0, fontSize: 12 }}>
                {clusterHosts.filter(host => host.status === 1).length}/{clusterHosts.length}
              </Tag>
              {activeClusterDetail?.description && (
                <span className="workspace-cluster-summary-desc" title={maskChatSecrets(activeClusterDetail.description)}>
                  {maskChatSecrets(activeClusterDetail.description)}
                </span>
              )}
            </div>
            {clusterHosts.length > 0 && (
              <div className="workspace-cluster-hosts">
                {clusterHosts.slice(0, 12).map(host => {
                  const online = host.status === 1;
                  const meta = [
                    host.ip,
                    host.os,
                    host.cpuUsage != null ? `CPU ${Math.round(host.cpuUsage)}%` : null,
                    host.memUsage != null ? `MEM ${Math.round(host.memUsage)}%` : null,
                    host.diskUsage != null ? `DISK ${Math.round(host.diskUsage)}%` : null,
                  ].filter(Boolean).join(' · ');
                  return (
                    <Tooltip key={host.id} title={meta || host.hostname}>
                      <span className="workspace-cluster-host-chip" data-online={online ? 'true' : 'false'}>
                        <span className="workspace-cluster-host-dot" aria-hidden="true" />
                        <span>{maskChatSecrets(host.hostname || host.id)}</span>
                        {host.ip && <span className="workspace-cluster-host-ip">{host.ip}</span>}
                      </span>
                    </Tooltip>
                  );
                })}
                {clusterHosts.length > 12 && (
                  <span className="workspace-cluster-host-more">+{clusterHosts.length - 12}</span>
                )}
              </div>
            )}
          </div>
        )}
        {currentSession?.parentSessionId && (
          <div className="workspace-child-context">
            <span>{t('workspace.childContextTitle')}</span>
            <span>{t('workspace.childContextHint')}</span>
            <Button type="link" size="small" onClick={() => handleSelectSession(currentSession.parentSessionId!)}>
              {t('workspace.openParent')}
            </Button>
          </div>
        )}
        {aiBlocked && !setupFailed && (
          <Alert
            showIcon
            type="warning"
            style={{ margin: '12px 16px 0' }}
            title={t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledTitle' : 'workspace.aiNotConfiguredTitle')}
            description={t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledDescription' : 'workspace.aiNotConfiguredDescription')}
            action={<Button size="small" onClick={() => requestSettings('ai')}>{t('workspace.aiOpenSettings')}</Button>}
          />
        )}
        {(hasTargetQuery || activeTargetContext) && targetBlocked && (
          <Alert
            showIcon
            type={targetBlocked ? (hasTargetQuery || activeTargetContext?.status === 'loading' ? 'info' : 'warning') : 'info'}
            style={{ margin: '12px 16px 0' }}
            title={hasTargetQuery || activeTargetContext?.status === 'loading'
              ? t('workspace.targetLoading')
              : targetBlocked
                ? t(activeTargetContext?.status === 'error' || chat.targetsStatus === 'error' ? 'workspace.targetLoadFailed' : 'workspace.targetInvalid')
                : t('workspace.targetContext', { target: maskChatSecrets(activeTargetContext?.label || ''), count: chat.selectedTargetIds.length })}
          />
        )}
        {resourceScopeLocked && !currentSession?.parentSessionId && (admission.status !== 'bound' || resourceBlocked || !resource?.qualification.executionAvailable) && (
          <Alert
            showIcon
            type={resourceBlocked && admission.status !== 'loading' ? 'warning' : 'info'}
            style={{ margin: '12px 16px 0' }}
            title={t(admission.status === 'loading' ? 'workspace.resourceSessionLoading'
              : admission.status === 'blocked' ? 'workspace.resourceSessionUnavailable'
                : resourceBlocked ? 'workspace.resourceSessionReadOnly' : 'workspace.resourceExecutionUnavailable')}
            description={resource ? <>
              <div>{t(`workspace.resourceQualificationReasons.${resource.qualification.reason}`)}</div>
            </> : undefined}
          />
        )}
        {chat.submissionPending && <Alert
          className="workspace-submission-status"
          showIcon
          type="warning"
          title={t('workspace.submission.title')}
          description={t('workspace.submission.unresolved')}
          action={<div className="workspace-submission-actions">
            <Button size="small" loading={chat.submissionChecking} disabled={chat.isStreaming}
              onClick={() => chat.handleResolveSubmission()}>{t('workspace.submission.check')}</Button>
            {chat.submissionCanRetire && <Button size="small" disabled={chat.submissionChecking || chat.isStreaming}
              onClick={() => setRetireSubmissionEpoch(renderEpoch)}>{t('workspace.submission.retire')}</Button>}
          </div>}
        />}
        <EvidenceLayer view={chat.chatView} review={{
          sessionId: chat.currentSessionId || undefined, busy: reviewBusy, onSettled: reviewSettled,
          model: { provider: chat.provider === 'default' ? undefined : chat.provider, model: chat.model || undefined,
            reasoningEffort: chat.reasoningEffort || undefined, enableTools: chat.executionMode === 'PLAN' || chat.enableTools },
        }}>
        <ChatMessages
          contextActionsDisabled={contextActionsDisabled}
          trustedContextMessages={trustedContextMessages}
          onRevertMessage={messageId => prepareContextAction('revert', messageId)}
          onBranchMessage={(messageId, boundary) => prepareContextAction('fork', messageId, boundary)}
          messages={transcriptMessages}
          showSuggestions={!opsSetup.sessionId}
          setupDetails={opsSetup.context && !opsSetup.context.planDeleted && <OpsCollectorProgress
            epoch={renderEpoch} planId={opsSetup.context.planId} rulesPath={setupRulesPath}
            sessionId={opsSetup.context.configuration.sessionId} />}
          childSessions={<ChildSessionsPanel key={chat.currentSessionId} parentSessionId={resourceBlocked ? null : chat.currentSessionId}
            running={chat.isStreaming} workspaceStatus={currentWorkspaceStatus?.snapshot}
            onOpenSession={selectSessionFromUi} />}
          childAnchorAt={childAnchorAt}
          loading={chat.loading}
          loadingMessages={chat.loadingMessages || (!!routeSessionId && routeSessionId !== chat.currentSessionId)}
          hasOlderMessages={chat.hasOlderMessages}
          loadingOlderMessages={chat.loadingOlderMessages}
          onLoadOlderMessages={() => { void chat.loadOlderMessages(); }}
          compaction={chat.compaction}
          liveReplySelected={admission.status !== 'blocked' && (!routeSessionId || routeSessionId === chat.currentSessionId)}
          processDataMap={chat.processDataMap}
          liveReply={chat.liveReply}
          streamingPlan={chat.streamingPlan}
          streamingStepIndex={chat.streamingStepIndex}
          streamingRunId={chat.streamingRunId}
          terminalReply={chat.terminalReply}
          streamingAgent={chat.streamingAgent}
          streamingStepDescription={chat.streamingStepDescription}
          streamingToolCalls={chat.streamingToolCalls}
          streamingHasDelegate={chat.streamingHasDelegate}
          isStreaming={chat.isStreaming}
          pendingApprovals={visibleApprovals}
          liveApprovals={liveApprovals}
          approvalLoading={chat.approvalLoading || chatSnapshot.loading}
          decidingApprovalTaskIds={decidingApprovalTaskIds}
          pendingPlatformOperations={chat.pendingPlatformOperations}
          onPlatformOperation={(...args) => { if (canUseLegacyActions() && !childReadOnly) void chat.handlePlatformOperation(...args); }}
          planConfirmationStatus={chat.planConfirmationStatus}
          reviewResult={chat.reviewResult}
          parallelProgress={chat.parallelProgress}
          planConfirmLoading={chat.planConfirmLoading}
          currentSessionId={chat.currentSessionId || ''}
          pendingQuestions={chatSnapshot.questions.filter(item => !item.sessionId || item.sessionId === chat.currentSessionId)}
          questionHistory={chatSnapshot.history.filter(item => !item.sessionId || item.sessionId === chat.currentSessionId)}
          investigationFailure={chat.investigationFailure}
          approvalHistory={chatSnapshot.approvalHistory}
          shellInvocations={chatSnapshot.shellInvocations}
          answeringQuestionId={chatSnapshot.answering}
          onDecideQuestion={chatSnapshot.decide}
          runEnded={chatSnapshot.runEnded}
          pendingMessages={chat.pendingMessages}
          chatView={chat.chatView}
          onCopyMessage={chat.handleCopyMessage}
          onRetry={(...args) => { if (canSend()) chat.handleRetry(...args); }}
          onSuggestedPrompt={text => {
            if (opsSetup.sessionId) return;
            if (aiBlocked) { requestSettings('ai'); return; }
            if (canSend()) chat.handleSuggestedPrompt(text, initialApproval());
          }}
          onViewProcess={(msgId) => {
            if (chat.processDataMap[msgId]) {
              setTraceProcess(null);
              chat.setViewingProcessMsgId(msgId);
              chat.setProcessModalVisible(true);
            } else {
              void openSessionTrace();
            }
          }}
          onApprove={(...args) => handleApproveTask(args[0])}
          onAlwaysApprove={handleAlwaysApproveTask}
          onReject={(...args) => handleRejectTask(args[0])}
          onConfirmPlan={(...args) => { if (canUseLegacyActions()) chat.handleConfirmPlan(...args); }}
          onRejectPlan={(...args) => { if (canUseLegacyActions()) chat.handleRejectPlan(...args); }}
          checkpointSteps={chat.checkpointSteps}
          onApproveCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleApproveCheckpoint(...args); }}
          onRejectCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleRejectCheckpoint(...args); }}
          checkpointLoading={chat.checkpointLoading}
        />
        {chat.currentSessionId && isOpsIncidentSession(chat.currentSessionId) && chat.currentSessionId === routeSessionId &&
          <div className="workspace-context-inline chat-review-bar">
            <ReviewButton source={{ originalSession: chat.currentSessionId }} />
          </div>}
        </EvidenceLayer>
        {investigation ? <div className="workspace-input" style={{ padding: 16 }}>
          <ScanApprovalControl key={chat.currentSessionId} approvals={approvals} />
          <span>{t('security.invest.detail.protectedChat')}</span>{' '}
          <Link to="/security?tab=scans">{t('nav.security')}</Link>
        </div> : childReadOnly ? <div className="workspace-input" style={{ padding: 16 }}>
          <span>{t('workspace.childReadOnly')}</span>
          <Button danger disabled={!chat.isStreaming} onClick={chat.handleStop} style={{ marginInlineStart: 12 }}>
            {t('workspace.childStop')}
          </Button>
        </div> : <>
          <RunningSubagentsStrip
            parentSessionId={resourceBlocked ? null : chat.currentSessionId}
            sessions={chat.sessions}
            workspaceStatus={currentWorkspaceStatus?.snapshot}
            onOpenSession={selectSessionFromUi}
          />
          <SessionTodoStrip sessionId={chat.currentSessionId} isStreaming={chat.isStreaming} />
          {(activeContextError || activeContext?.canRestore) && <div
            className={`workspace-context-inline${activeContextError ? ' is-error' : ''}`} role="status">
            <span>{t(activeContextError ? `workspace.context.${activeContextError}` : 'workspace.context.reverted')}</span>
            {activeContext?.canRestore && <span className="workspace-context-inline-actions">
              <Button type="link" size="small" disabled={!isContextActionAvailable('restore')} onClick={() => prepareContextAction('restore')}>
                {t('workspace.context.restore')}
              </Button>
              <Button type="link" size="small" disabled={!isContextActionAvailable('commit')} onClick={() => prepareContextAction('commit')}>
                {t('workspace.context.commit')}
              </Button>
            </span>}
          </div>}
          {!!currentQueuedMessages.length && (
            <ChatQueueStrip
              items={currentQueuedMessages}
              toolExecutionActive={toolExecutionActive}
              deliveryLocked={setupLocked}
              onEdit={openQueueEdit}
              onSendNow={item => void sendQueuedNow(item)}
              onRetry={id => {
                if (setupLocked) return;
                void retryChatQueue(id).then(() => { if (queueSessionId) void refreshQueue(queueSessionId); })
                  .catch(() => message.error(t('common.error')));
              }}
              onRemove={removeQueuedMessage}
            />
          )}
          <ChatInput
          executionMode={chat.executionMode}
          onExecutionModeChange={mode => {
            if (!canSend() || chat.loading || chat.isStreaming) return;
            chat.setExecutionMode(mode);
          }}
          attachments={chat.attachments}
          attachmentsUploading={chat.attachmentsUploading}
          onAddAttachments={chat.handleAddAttachments}
          onReuseAttachments={chat.handleReuseAttachments}
          onRemoveAttachment={chat.handleRemoveAttachment}
          agentKey={chat.agentKey}
          agentOptions={chat.agentOptions}
          onAgentChange={key => {
            if (key === 'expert' || key === 'operations' || key === 'security') chat.setAgentKey(key);
          }}
           resourceScopeLocked={resourceScopeLocked || !!opsSetup.sessionId}
          resourceScopeLoading={admission.status === 'loading'}
           extensionsAllowed={!opsSetup.sessionId && chat.activeWorkspaceClusterId == null && !chat.currentSessionId?.startsWith('scan_')
            && chat.targetSelectionMode === 'default'}
          provider={chat.provider}
          model={chat.model}
          reasoningEffort={chat.reasoningEffort}
          onReasoningEffortChange={chat.setReasoningEffort}
          autoApprove={autoApproveReady ? autoApprove : undefined}
          onAutoApproveChange={autoApproveReady ? approvals.setPolicy : undefined}
          autoApproveSaving={autoApproveSaving || (!chat.currentSessionId && waitingForDraft)}
          retryApprovalLoad={approvals.failed ? reloadPolicy : undefined}
          approvalSessionId={policyAvailable ? chat.currentSessionId : null}
          enableTools={chat.enableTools}
          chatView={chat.chatView}
          connectorDisabled={connectorDisabled}
          connectorId={chat.submitting || chat.submissionPending ? undefined : chat.connectorId}
          onConnectorChange={chat.setConnectorId}
          inputValue={chat.inputValue}
           loading={setupLocked || (!chat.isStreaming && chat.loading) || chat.loadingMessages || contextBusy || chat.targetPreferencesLoading || targetBlocked || resourceBlocked
             || chat.submissionPending || chat.submissionChecking}
           readOnly={setupLocked}
           submitting={chat.submitting}
          isStreaming={chat.isStreaming}
          blocked={aiBlocked}
          blockedHint={t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledDescription' : 'workspace.aiNotConfiguredDescription')}
          followUpMode={followUpMode}
           onFollowUpModeChange={setupLocked ? undefined : setFollowUpMode}
          targetTreeData={resourceScopeLocked ? [] : chat.targetTreeData}
          selectedTargetIds={resourceScopeLocked ? [] : chat.selectedTargetIds}
          targetSelectionMode={chat.targetSelectionMode}
          defaultTargetScope={chat.activeWorkspaceClusterId == null ? 'global' : 'cluster'}
          onResetTargetSelection={() => {
            if (renderEpoch !== getSessionEpoch() || hasTargetQuery || resourceScopeLocked) return;
            chat.resetTargetSelection?.();
            setTargetContext(null);
          }}
          loadingTargets={chat.loadingTargets}
          inputRef={chat.inputRef}
          onProviderChange={chat.handleProviderChange}
          onModelChange={chat.setModel}
          onEnableToolsChange={(enabled) => { if (!resourceScopeLocked) chat.setEnableTools(enabled); }}
          onInputChange={chat.setInputValue}
          onSelectedTargetIdsChange={handleTargetChange}
          onSend={sendOrQueue}
          onStop={chat.handleStop}
           onKeyDown={(event) => {
             if (event.key === 'Enter' && (setupLocked || (sourceBlocksSend && (!event.shiftKey || event.ctrlKey || event.metaKey))
               || (!event.shiftKey && (chat.submitting || chat.submissionPending || chat.submissionChecking)))) {
               event.preventDefault();
               return;
             }
            if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
              event.preventDefault();
              const text = (chat.inputValue || '').trim();
              if (!text) return;
              if (chat.isStreaming) sendSteer(text);
              else if (canSend()) chat.handleSend(initialApproval());
              return;
            }
            if (event.key === 'Enter' && !event.shiftKey && chat.isStreaming) {
              event.preventDefault();
              sendOrQueue();
              return;
            }
            if (canSend()) chat.handleKeyDown(event, initialApproval());
            else if (event.key === 'Enter' && !event.shiftKey) event.preventDefault();
          }}
        />
        </>}
      </div>
      {panelVisible && !overlayPanel && <PaneDivider {...details} />}
      <div className={`workspace-right-dock${overlayPanel ? ' is-overlay' : ''}${panelVisible ? '' : ' is-collapsed'}`}>
        <div className="workspace-right-content">
          {rightMode === 'info' && <SessionInfoPanel
            session={currentSession}
            sessionId={chat.currentSessionId}
            isStreaming={chat.isStreaming}
            compaction={chat.compaction}
          />}
          {rightMode === 'shell' && <SessionShellInline
            sessionId={chat.currentSessionId}
            isStreaming={chat.isStreaming}
            approvals={chatSnapshot.approvals}
            approvalHistory={chatSnapshot.approvalHistory}
            invocations={chatSnapshot.shellInvocations}
            messages={transcriptMessages}
            completeMessages={!chat.loadingMessages && !chat.hasOlderMessages}
            liveCalls={chat.streamingToolCalls}
            approvalLoading={chatSnapshot.loading}
            decidingTaskIds={decidingApprovalTaskIds}
            onApprove={handleApproveTask}
            onAlwaysApprove={handleAlwaysApproveTask}
            onReject={handleRejectTask}
          />}
          {rightMode === 'knowledge' && <ProjectKnowledgePanel active
            sessionId={chat.currentSessionId}
            clusterId={chat.activeWorkspaceClusterId} />}
        </div>
        <div className="workspace-right-rail" role="toolbar" aria-orientation="vertical"
          aria-label={t('workspace.panelTools')}>
          <Button className="workspace-rail-close" type="text" icon={<CloseOutlined />}
            aria-label={t('common.close')}
            onClick={closeRightPanel} />
          <Tooltip title={t('workspace.sessionInfo')} placement="left">
            <Button type="text" icon={<InfoCircleOutlined />} aria-pressed={rightMode === 'info'}
              aria-label={t('workspace.sessionInfo')}
              onClick={() => setRightMode('info')} />
          </Tooltip>
          <Tooltip title={t('workspace.shellExecution')} placement="left">
            <Button type="text" icon={<CodeOutlined />} aria-pressed={rightMode === 'shell'}
              aria-label={t('workspace.shellExecution')}
              disabled={!chat.currentSessionId} onClick={() => setRightMode('shell')} />
          </Tooltip>
          <Tooltip title={t('workspace.knowledge.title')} placement="left">
            <Button type="text" icon={<BookOutlined />} aria-pressed={rightMode === 'knowledge'}
              aria-label={t('workspace.knowledge.title')}
              disabled={!chat.currentSessionId} onClick={() => setRightMode('knowledge')} />
          </Tooltip>
        </div>
      </div>

      <ProcessModal
        visible={chat.processModalVisible}
        onClose={() => {
          chat.setProcessModalVisible(false);
          chat.setViewingProcessMsgId(null);
          setTraceProcess(null);
        }}
        processData={traceProcess ?? (chat.viewingProcessMsgId !== null ? chat.processDataMap[chat.viewingProcessMsgId] || null : null)}
      />
       <Modal open={retireSubmissionEpoch === renderEpoch && chat.submissionPending && chat.submissionCanRetire}
         title={t('workspace.submission.retire')} okText={t('workspace.submission.retire')}
         onCancel={() => setRetireSubmissionEpoch(null)} onOk={() => {
           setRetireSubmissionEpoch(null);
           if (retireSubmissionEpoch === getSessionEpoch()) chat.handleResolveSubmission('retire');
         }}>
         {t('workspace.submission.retireWarning')}
       </Modal>
       <Modal open={!!activeContextAction} title={t(`workspace.context.${activeContextAction?.kind || 'revert'}Title`)}
        onCancel={() => { if (!contextBusy) setContextAction(null); }} onOk={confirmContextAction}
        confirmLoading={contextBusy} cancelButtonProps={{ disabled: contextBusy }}
        okButtonProps={{ disabled: !activeContextAction || !isContextActionAvailable(activeContextAction.kind, activeContextAction.messageId, activeContextAction.boundary)
          || activeContext?.revision !== activeContextAction.revision }} okText={t('workspace.context.confirm')} cancelText={t('common.cancel')}
        closable={!contextBusy} maskClosable={!contextBusy}>
        <p>{t(`workspace.context.${activeContextAction?.kind || 'revert'}Description`)}</p>
        <p>{t('workspace.context.externalNotice')}</p>
        {activeContextError && <Alert showIcon type="error" title={t(`workspace.context.${activeContextError}`)} />}
      </Modal>
       <Modal open={!!editingQueue && !setupLocked} title={t('workspace.queue.editTitle')}
        onCancel={() => setEditingQueue(null)} onOk={() => void saveQueueEdit()}
        okButtonProps={{ disabled: invalidReferenceEdit || !queueDraft.trim() }}
        okText={t('common.save')} cancelText={t('common.cancel')}>
        <Input.TextArea value={queueDraft} onChange={event => setQueueDraft(event.target.value)} rows={4} maxLength={60000}
          placeholder={t('workspace.queue.editPlaceholder')} />
        {invalidReferenceEdit && <div role="alert">{t('workspace.composer.unavailableSelection')}</div>}
      </Modal>
    </div>
  );
};

export default AiChat;
