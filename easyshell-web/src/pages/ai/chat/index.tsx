import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import capabilityLabels from '../../../i18n/capabilityPreview.json';
import approvalLabels from '../../../i18n/approvalScope.json';
import cardReads from '../../../i18n/chatCardReads.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { Alert, Button, Input, Modal, Tag, Tooltip, message } from 'antd';
import { ArrowLeftOutlined, BookOutlined, CloseOutlined, CodeOutlined, DesktopOutlined, FileTextOutlined, InfoCircleOutlined } from '@ant-design/icons';
import { useAiChat } from '../../../hooks/useAiChat';
import { validChatTargets } from '../../../hooks/useChatTargets';
import { useAiReadiness } from '../../../hooks/useAiReadiness';
import { createPortal } from 'react-dom';
import { WorkspaceSlots } from '../../../layouts/workspaceSlots';
import PaneDivider from '../../../layouts/PaneDivider';
import { usePaneWidth } from '../../../layouts/usePaneWidth';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { readFailure, type ReadFailure } from '../../../api/readFailure';
import { useVerifiedSession, VerifiedSessionContext } from '../../../contexts/verifiedSession';
import WorkspaceSidebar from './WorkspaceSidebar';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ProcessModal from './ProcessModal';
import { showPendingObjective } from '../../../utils/chatBackground';
import { chatTitle, maskChatSecrets } from '../../../utils/chatDisplay';
import { useResourceSessionAdmission } from './useResourceSessionAdmission';
import { useChatSnapshot } from '../../../hooks/useChatSnapshot';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';
import SessionInfoPanel from './SessionInfoPanel';
import ProjectKnowledgePanel from './ProjectKnowledgePanel';
import SessionShellInline, { type ShellPanelState } from './SessionShellInline';
import SessionTodoStrip from './SessionTodoStrip';
import ChildSessionsPanel, { RunningSubagentsStrip } from '../../../components/conversation/ChildSessionsPanel';
import type { AiChatMessage, AiChatRequest } from '../../../types';
import type { FollowUpDelivery, FollowUpMode } from '../../../hooks/chatDelivery';
import { getChatContext, revertChatContext, restoreChatContext, commitChatContext, forkChatContext } from '../../../api/chatContext';
import { getChatRun, retireChildListRead } from '../../../api/ai';
import { useChatApprovals } from './useChatApprovals';
import EvidenceLayer from './EvidenceLayer';
import { ReadOnlyEvidence } from './evidenceAccess';
import { SetupDiscovery } from './setupDiscovery';
import { ReceiptGuards, receiptGuards } from './receiptGuards';
import { contextContainsTerminalAssistant, exactRunAssistantId } from './terminalReply';
import { parseChatTimestamp } from './timeline';
import type { TerminalChatReply } from './types';
import {
  deleteChatQueue, editChatQueue, getChatQueue, retryChatQueue,
} from '../../../api/ai';
import type { AiChatQueueItem } from '../../../api/ai';
import { CHAT_QUEUE_REFRESH_EVENT, requestQueueSendNow } from './queueSendNow';
import { useDeliveryView } from './useDeliveryView';
import { parseWorkspaceId, useRouteTarget } from './useRouteTarget';
import { useChatResumeSignals } from './useChatResumeSignals';
import { useOpsSetupChat } from './useOpsSetupChat';
import OpsCollectorProgress from './OpsCollectorProgress';
import OpsIncidentSummary from '../OpsIncidentSummary';
import { OpsChatPolicy, useOpsChatPolicy } from './opsChatPolicy';
import { setupErrorKey } from '../opsPlanActions';
import { opsPlanPath, opsPlansPath, readOpsPlanReturn } from '../../../router/paths';
import ChatQueueStrip from './ChatQueueStrip';
import { useFindingPrefill } from './findingPrefill';
import { hasRuleClusterCreateIntent, useRuleClusterPrefill } from './useRuleClusterPrefill';
import { confirmCancelWaitingQuestion, selectTurnWait } from './waitingQuestionConfirm';
import { selectChatLifecycle } from './chatLifecycle';
import type { ChatContextView, ChatBranchBoundary } from '../../../api/chatContext';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import { getWorkspaceStatus } from '../../../api/workspaceStatus';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';
import { approvalRequest, useAutoApprovePolicy } from '../../../hooks/useAutoApprovePolicy';
import ScanApprovalControl from '../../security/ScanApprovalControl';
import { requestSettings } from '../../../utils/settingsNavigation';
import { composeResourceDraft, hasResourceDirective, splitDraftResources } from '../../../utils/chatResources';

type ContextAction = { sessionId: string; epoch: number; chatView: number; revision: number; kind: 'revert' | 'restore' | 'commit' | 'fork'; messageId?: number; boundary?: ChatBranchBoundary; key?: string };

const TERMINAL_READ_DELAYS = [250, 750, 1_500, 2_500];
const TERMINAL_READ_BUDGET = 8_000;

async function readContext(sessionId: string, signal?: AbortSignal, assistantId?: number) {
  const response = await getChatContext(sessionId, signal, assistantId);
  if (response?.code !== 200 || response.errorCode) throw response;
  const view = response.data;
  if (view?.sessionId !== sessionId || !Array.isArray(view.activeMessages)
    || !Number.isSafeInteger(view.revision) || view.revision < 0) throw new Error('Invalid context');
  return view;
}

const AiChat: React.FC = () => {
  // Keep the outgoing layout mounted through epoch invalidation so its URL reset can finish.
  // Only a new provider identity replaces the page. Authority still comes from useVerifiedSession.
  const owner = React.useContext(VerifiedSessionContext);
  return <AccountChat key={owner ? `${owner.epoch}:${owner.userId}` : 'standalone'} />;
};

function AccountChat() {
  const verifiedSession = useVerifiedSession();
  const [shellPanels] = useState(() => new Map<string, ShellPanelState>());
  useLayoutEffect(() => {
    retireChildListRead();
    return retireChildListRead;
  }, []);
  const { t, i18n } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const renderEpoch = getSessionEpoch();
  const routeParams = new URLSearchParams(location.search);
  const routeSessionId = routeParams.get('session') || null;
  const workspaceLocator = routeParams.get('workspace');
  const targetProject = !routeParams.has('targetHost') && routeParams.getAll('targetCluster').length === 1
    ? parseWorkspaceId(routeParams.get('targetCluster')) : null;
  const requestedHost = !routeParams.has('targetCluster') && routeParams.getAll('targetHost').length === 1
    ? routeParams.get('targetHost') || undefined : undefined;
  const projectId = targetProject ?? (routeParams.getAll('workspace').length === 1 ? parseWorkspaceId(workspaceLocator) : null);
  const draftRoute = routeSessionId ? undefined : location.key;
  const admission = useResourceSessionAdmission(routeSessionId, location.key, renderEpoch);
  const chat = useAiChat({ resourceSession: admission, draftRoute, projectId });
  const routeMismatch = !!routeSessionId && routeSessionId !== chat.currentSessionId;
  const readableSessionId = chat.runUnavailable || routeMismatch ? null : chat.currentSessionId;
  const chatSnapshot = useChatSnapshot(readableSessionId, chat.isStreaming, chat.streamingRunId);
  const currentSession = chat.sessions.find(session => session.id === chat.currentSessionId);
  const opsSession = chatSnapshot.opsSession ?? chat.opsSession ?? currentSession?.opsSession;
  const { rememberOpsSession } = chat;
  useLayoutEffect(() => {
    // A snapshot can identify an operations session before recovery or the session directory.
    if (readableSessionId && chatSnapshot.opsSession && chatSnapshot.opsSession !== chat.opsSession) {
      rememberOpsSession(readableSessionId, chatSnapshot.opsSession);
    }
  }, [readableSessionId, chatSnapshot.opsSession, chat.opsSession, rememberOpsSession]);
  const investigation = chat.securityInvestigation || currentSession?.securityInvestigation || chatSnapshot.securityInvestigation;
  const findingGeneration = !!(currentSession?.findingGeneration || chatSnapshot.findingGeneration || chat.findingGeneration);
  const setupSession = !investigation && opsSession === 'CONFIGURATION' ? readableSessionId : null;
  const opsSetup = useOpsSetupChat(setupSession, chat, renderEpoch);
  const setupPlan = opsSetup.context;
  const setupReturn = setupPlan && readOpsPlanReturn(setupPlan.planId, routeParams);
  const setupListPath = opsPlansPath(setupReturn?.page);
  const setupRulesPath = setupPlan ? opsPlanPath(setupPlan.planId, 'rules', setupReturn?.page) : setupListPath;
  const setupLocked = opsSetup.composerLocked
    || (opsSession === 'CONFIGURATION' && chat.currentSessionId !== opsSetup.sessionId);
  const setupError = opsSetup.context?.configuration.error;
  const setupFailed = !!setupError || ['FAILED', 'CANCELLED', 'INTERRUPTED'].includes(opsSetup.status ?? '');
  const [retireSubmissionEpoch, setRetireSubmissionEpoch] = useState<number | null>(null);
  const aiReadiness = useAiReadiness();
  const aiBlocked = !aiReadiness.loading && !aiReadiness.error && !!aiReadiness.readiness
    && (!aiReadiness.readiness.aiEnabled || !aiReadiness.readiness.chatReady);
  const aiBlockedKey = aiReadiness.readiness?.aiEnabled === false ? 'aiDisabled' : 'aiNotConfigured';
  const { connectorId, inputValue, setInputValue } = chat;
  const exampleKey = routeParams.size === 1 ? routeParams.get('example') : null;
  const transientExample = exampleKey === 'ADD_HOST';
  const labels = capabilityLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const approvalCopy = approvalLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const cardCopy = cardReads[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const example = transientExample ? labels.addHost
    : exampleKey && Object.hasOwn(labels.examples, exampleKey)
      ? labels.examples[exampleKey as keyof typeof labels.examples] : null;
  const consumedExample = useRef<string | null>(null);
  const waitingForDraft = chat.submissionChecking || chat.submitting || chat.submissionPending;
  const draftConflict = !!example && !!inputValue.trim() && inputValue !== example;
  const { handleNewChat: startExampleChat, setTransientInputValue, inputRef } = chat;
  const consumeExample = useCallback((apply: boolean) => {
    if (!example || renderEpoch !== getSessionEpoch() || consumedExample.current === location.key || waitingForDraft) return;
    consumedExample.current = location.key;
    if (apply) {
      startExampleChat();
      if (transientExample) setTransientInputValue(example);
      else setInputValue(example);
      requestAnimationFrame(() => {
        if (renderEpoch === getSessionEpoch()) inputRef?.current?.focus({ cursor: 'end' });
      });
    }
    navigate(location.pathname, { replace: true });
  }, [startExampleChat, setTransientInputValue, inputRef, example, transientExample, location.key, location.pathname, navigate, renderEpoch, setInputValue, waitingForDraft]);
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
  const refreshChatSnapshot = chatSnapshot.refresh;
  const childAnchorAt = useMemo(() => {
    if (!chat.currentSessionId) return null;
    return chat.sessions.filter(session => session.parentSessionId === chat.currentSessionId
      && !session.archivedAt && session.createdAt)
      .map(session => session.createdAt).sort()[0] ?? null;
  }, [chat.currentSessionId, chat.sessions]);
  const traceScope = JSON.stringify([readableSessionId, renderEpoch, chat.chatView, location.key, chat.historyVersion, chat.history?.revision]);
  const [trace, setTrace] = useState<{ scope: string; message: AiChatMessage } | null>(null);
  const [workspaceStatus, setWorkspaceStatus] = useState<{
    epoch: number; state: 'loading' | 'ready' | 'error'; snapshot?: WorkspaceStatusSnapshot;
  }>(() => ({ epoch: renderEpoch, state: 'loading' }));
  const slots = React.useContext(WorkspaceSlots);
  const details = usePaneWidth('right', slots?.contentWidth ?? window.innerWidth);
  const overlayPanel = !details.canDock;
  const currentWorkspaceStatus = workspaceStatus.epoch === renderEpoch ? workspaceStatus : undefined;
  const currentSessionWorkspaceStatus = currentWorkspaceStatus?.snapshot?.sessions
    .find(status => status.sessionId === readableSessionId);
  const lifecycle = selectChatLifecycle({
    sessionId: readableSessionId, run: chat.runState, workspace: currentSessionWorkspaceStatus,
    issue: chat.runUnavailable ? 'denied' : chat.runIssue, reading: chat.readingHistory || chat.loadingMessages,
    streaming: chat.isStreaming, recovering: chat.recovering, stopPending: chat.stopPending,
  });
  const { settledRunId, workspaceRunning, sessionExecutionActive, active: followUpActive, expectedRunId } = lifecycle;
  useEffect(() => {
    let disposed = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | undefined;
    const poll = async () => {
      if (disposed || controller || document.hidden || renderEpoch !== getSessionEpoch()) return;
      const requestController = new AbortController();
      controller = requestController;
      try {
        const response = await getWorkspaceStatus(requestController.signal);
        if (disposed || requestController.signal.aborted || renderEpoch !== getSessionEpoch()) return;
        if (response.code !== 200 || !Array.isArray(response.data?.sessions)) throw new Error('Workspace status unavailable');
        setWorkspaceStatus({ epoch: renderEpoch, state: 'ready', snapshot: response.data });
      } catch {
        if (!disposed && !requestController.signal.aborted && renderEpoch === getSessionEpoch()) {
          setWorkspaceStatus(previous => previous.epoch === renderEpoch ? { ...previous, state: 'error' } : previous);
        }
      } finally {
        if (controller === requestController) {
          controller = undefined;
          if (!disposed && !document.hidden && renderEpoch === getSessionEpoch()) timer = setTimeout(() => { void poll(); }, 5000);
        }
      }
    };
    const onVisibility = () => {
      if (document.hidden) {
        clearTimeout(timer);
        timer = undefined;
        controller?.abort();
        controller = undefined;
      } else if (timer === undefined) void poll();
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
  // Back/forward can reuse the same location key. Only the current visit may publish a read.
  const visit = useMemo(() => ({ epoch: renderEpoch, sessionId: chat.currentSessionId, chatView: chat.chatView, key: location.key }),
    [renderEpoch, chat.currentSessionId, chat.chatView, location.key]);
  const receiptVisit = useMemo(() => receiptGuards(JSON.stringify(visit)), [visit]);
  const visibleVisit = useRef<typeof visit | null>(null);
  useLayoutEffect(() => {
    visibleVisit.current = visit;
    return () => { visibleVisit.current = null; };
  }, [visit]);
  const [contextState, setContextState] = useState<{ visit: typeof visit; terminal?: TerminalChatReply; view: ChatContextView } | null>(null);
  const [contextError, setContextError] = useState<{
    visit: typeof visit; code: 'conflict' | 'unavailable' | 'failed'; failure?: ReadFailure;
  } | null>(null);
  const [contextRetry, setContextRetry] = useState(0);
  const [contextAction, setContextAction] = useState<ContextAction | null>(null);
  const [contextBusy, setContextBusy] = useState(false);
  const contextMutation = useRef(false);
  const contextReadVersion = useRef(0);
  const contextReadController = useRef<AbortController | null>(null);
  const reconciledContext = useRef<{ visit: typeof visit; historyVersion: number } | null>(null);
  const visibleSession = useRef(chat.currentSessionId);
  useLayoutEffect(() => { visibleSession.current = chat.currentSessionId; }, [chat.currentSessionId]);
  const knownContext = contextState?.visit === visit && contextState.view.sessionId === readableSessionId
    ? contextState.view : null;
  const activeContext = contextState?.terminal === chat.terminalReply
    && knownContext?.revision === chat.history?.revision ? knownContext : null;
  const contextMessages = activeContext && chat.history?.messages;
  const provisionalReply = chat.terminalReply?.message;
  const trustedContextMessages = useMemo(() => new Set(contextMessages), [contextMessages]);
  const hideTranscript = lifecycle.transcript === 'withdrawn' || routeMismatch;
  const transcriptMessages = useMemo(() => {
    if (hideTranscript) return [];
    if (chat.loading || chat.isStreaming || !contextMessages) return chat.messages;
    if (!provisionalReply || contextMessages.some(row => row.id === chat.terminalReply?.assistantMessageId && row.role === 'assistant')) {
      return contextMessages;
    }
    let latestContextMs = Number.NEGATIVE_INFINITY;
    for (const item of contextMessages) {
      const parsed = parseChatTimestamp(item.createdAt);
      if (Number.isFinite(parsed) && parsed > latestContextMs) latestContextMs = parsed;
    }
    const provisionalMs = parseChatTimestamp(provisionalReply.createdAt);
    const anchoredProvisional = Number.isFinite(latestContextMs)
      && (!Number.isFinite(provisionalMs) || provisionalMs <= latestContextMs)
      ? { ...provisionalReply, createdAt: new Date(latestContextMs + 1).toISOString() }
      : provisionalReply;
    return [...contextMessages, anchoredProvisional];
  }, [contextMessages, chat.loading, chat.isStreaming, chat.messages, chat.terminalReply, hideTranscript, provisionalReply]);
  const pendingObjective = setupPlan?.objective && showPendingObjective(transcriptMessages, setupPlan.configuration.sessionId)
    ? setupPlan.objective : undefined;
  const contextFailure = contextError?.visit === visit && !routeMismatch ? contextError.failure : undefined;
  const activeContextError = contextError?.visit === visit && readableSessionId ? contextError.code : null;
  const traceMessage = trace?.scope === traceScope && readableSessionId && !activeContextError && admission.conversationAvailable
    && admission.status !== 'blocked' && transcriptMessages.includes(trace.message) ? trace.message : null;
  if (trace && !traceMessage) setTrace(null);
  // History contains persisted rows, including older pages. The transcript also has local replies with positive IDs.
  const requestTarget = traceMessage && readableSessionId && Number.isSafeInteger(traceMessage.id) && traceMessage.id > 0
    && traceMessage.sessionId === readableSessionId && (traceMessage.sourceSessionId == null || traceMessage.sourceSessionId === readableSessionId)
    && traceMessage.toolName == null && chat.history?.messages.includes(traceMessage)
    ? { sessionId: readableSessionId, messageId: traceMessage.id } : undefined;
  const activeContextAction = contextAction?.epoch === renderEpoch && contextAction.sessionId === chat.currentSessionId
    && contextAction.chatView === chat.chatView ? contextAction : null;
  const { terminalReply, acceptContext, withdrawTranscript, historyVersion } = chat;
  const canReadContext = !!readableSessionId && !chat.loading && !chat.isStreaming && !chat.readingHistory
    && !(contextBusy && (terminalReply || !activeContext));
  const retryContext = () => {
    if (!canReadContext || contextMutation.current || visibleVisit.current !== visit || renderEpoch !== getSessionEpoch()
      || activeContextError !== 'unavailable' || contextFailure === 'denied' || contextFailure === 'missing') return;
    contextReadController.current?.abort();
    setContextState(null);
    setContextError(null);
    setContextRetry(previous => previous + 1);
  };

  useEffect(() => {
    const sessionId = readableSessionId;
    if (!sessionId || !canReadContext || contextMutation.current) return;
    const reconciled = reconciledContext.current;
    reconciledContext.current = null;
    if (!terminalReply && reconciled?.visit === visit && reconciled.historyVersion === historyVersion) return;

    const controller = new AbortController();
    contextReadController.current = controller;
    const unsubscribeEpoch = subscribeSessionEpoch(() => controller.abort());
    const version = ++contextReadVersion.current;
    const current = () => !controller.signal.aborted && version === contextReadVersion.current && renderEpoch === getSessionEpoch()
      && visibleVisit.current === visit;
    const terminal = terminalReply?.sessionId === sessionId ? terminalReply : undefined;
    let assistantId = terminal?.assistantMessageId;
    const needsReconciliation = !chat.stopPending && !!terminal?.message && (assistantId != null || !!terminal.runId);
    let retryTimer: ReturnType<typeof setTimeout> | undefined;
    const unavailable = (failure: ReadFailure) => {
      if (!current()) return;
      setContextState(null);
      setContextError({ visit, code: 'unavailable', failure });
    };
    let initialSettled = false;
    const deadline = needsReconciliation ? setTimeout(() => {
      // An unconfirmed run association does not invalidate already verified history.
      if (!initialSettled) unavailable('temporary');
      controller.abort();
    }, TERMINAL_READ_BUDGET) : undefined;
    let attempt = 0;
    const clearTimers = () => { clearTimeout(retryTimer); clearTimeout(deadline); };
    const withdrawn = (error: unknown) => {
      if (!current()) return true;
      if (readFailure(error) !== 'denied') return false;
      unavailable('denied');
      controller.abort();
      withdrawTranscript(sessionId);
      return true;
    };
    controller.signal.addEventListener('abort', clearTimers, { once: true });
    const read = () => readContext(sessionId, controller.signal, assistantId ?? undefined);
    const publish = (view: ChatContextView, terminal?: TerminalChatReply) => {
      setContextState({ visit, terminal, view });
      setContextError(null);
    };
    const settle = (view: ChatContextView) => {
      if (!terminal || !acceptContext(view, terminal, true)) {
        unavailable('invalid');
        if (needsReconciliation) schedule();
        return;
      }
      clearTimers();
      reconciledContext.current = { visit, historyVersion };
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
          if (run.code !== 200 || run.errorCode) throw run;
          assistantId = exactRunAssistantId(terminal, run.data);
        }
        if (assistantId != null) {
          const view = await read();
          if (!current()) return;
          if (contextContainsTerminalAssistant(view, assistantId)) {
            settle(view);
            return;
          }
        }
      } catch (error) { if (withdrawn(error)) return; }
      // Schedule after the last request settled: never overlap attempts.
      schedule();
    }
    void Promise.resolve().then(async () => {
      if (!current()) return;
      const view = await read();
      if (!current()) return;
      initialSettled = true;
      if (!chat.stopPending && terminal && (!terminal.message || contextContainsTerminalAssistant(view, assistantId))) settle(view);
      else {
        if (acceptContext(view, terminal)) publish(view, terminal);
        else unavailable('invalid');
        if (needsReconciliation) schedule();
      }
    }).catch(error => {
      if (withdrawn(error)) return;
      initialSettled = true;
      unavailable(readFailure(error));
      if (needsReconciliation) schedule();
    });
    return () => {
      controller.abort();
      unsubscribeEpoch();
      if (contextReadController.current === controller) contextReadController.current = null;
    };
  }, [visit, readableSessionId, canReadContext, contextRetry, historyVersion, chat.stopPending, terminalReply,
    acceptContext, withdrawTranscript, renderEpoch]);
  const resourceScopeLocked = admission.status !== 'legacy';
  const composerScopeLocked = resourceScopeLocked || !!opsSession || !!opsSetup.sessionId;
  const resourceBlocked = !admission.conversationAvailable;
  const admissionError = admission.reason === 'temporary' ? 'workspace.resourceSessionTemporary'
    : admission.reason === 'denied' ? 'workspace.resourceSessionDenied'
    : admission.reason === 'missing' ? 'workspace.resourceSessionMissing' : 'workspace.resourceSessionUnavailable';
  const displayScope = admission.preview ?? admission;
  const resource = displayScope.detail?.resourceAgent;
  const [followUpMode, setFollowUpMode] = useState<'queue' | 'steer'>(() => {
    try { return localStorage.getItem('easyshell-followup-mode') === 'steer' ? 'steer' : 'queue'; } catch { return 'queue'; }
  });
  useEffect(() => {
    try { localStorage.setItem('easyshell-followup-mode', followUpMode); } catch { /* preference remains optional */ }
  }, [followUpMode]);
  const [modal, modalContext] = Modal.useModal();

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
  const [panelSession, setPanelSession] = useState(chat.currentSessionId);
  if (panelSession !== chat.currentSessionId) {
    setPanelSession(chat.currentSessionId);
    if (!chat.currentSessionId) setRightCollapsed(true);
  }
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
  const inventoryDraft = useRef<{ host: string; discard: () => void } | null>(null);
  const inventoryStarter = 'Follow the “Host software discovery” guide in the EasyShell knowledge base to inspect the currently selected host. Read its inventory first. If evidence is missing, use the normal Shell execution tool for focused, read-only checks on this host. Cite successful task receipts, update the inventory, and propose host tags based on the evidence. Distinguish installed, running, and unverified findings.';
  const targetRequest = useRef<{ key: string; epoch: number; started: boolean; finished: boolean } | null>(null);
  const { dashboard: hasTargetQuery, target: activeTargetContext, clear: clearTarget } =
    useRouteTarget(renderEpoch, location.key, routeParams, chat);
  const ruleClusterCreate = hasRuleClusterCreateIntent(routeParams);
  const visibleHostIds = useMemo(() => new Set(chat.hosts.map(host => host.id)), [chat.hosts]);
  const validSelection = useMemo(() => validChatTargets(chat.activeWorkspaceClusterId, chat.activeWorkspace,
    chat.selectedTargetIds, visibleHostIds), [chat.activeWorkspaceClusterId, chat.activeWorkspace, chat.selectedTargetIds, visibleHostIds]);
  const invalidSelection = !composerScopeLocked && (
    (!routeSessionId && workspaceLocator != null && (projectId === null || chat.activeWorkspaceClusterId !== projectId))
    || (chat.activeWorkspaceClusterId != null && chat.targetsStatus !== 'ready')
    || !validSelection
  );
  const hostMismatch = activeTargetContext?.hostId && (chat.selectedTargetIds.length !== 1
    || chat.selectedTargetIds[0] !== activeTargetContext.hostId);
  const targetBlocked = hasTargetQuery || invalidSelection || !!hostMismatch || (!!activeTargetContext && (
    activeTargetContext.status !== 'ready' || chat.targetsStatus !== 'ready'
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
    // Commit explicit navigation before the next paint so the new URL cannot display the old transcript.
    navigate({ pathname: location.pathname, search: nextSearch ? `?${nextSearch}` : '', hash: location.hash },
      { replace, flushSync: !replace });
  };

  useEffect(() => subscribeSessionEpoch(() => {
    setWorkspaceStatus({ epoch: getSessionEpoch(), state: 'loading' });
    // Clear the old account's locator before any new-epoch render can read it.
    synced.current = { locationKey: location.key, sessionId: null, resetting: true };
    pendingSelection.current = null;
    targetRequest.current = null;
    const search = new URLSearchParams(location.search);
    search.delete('session');
    search.delete('targetHost');
    search.delete('targetCluster');
    search.delete('workspace');
    search.delete('ruleCluster');
    search.delete('inventory');
    inventoryDraft.current = null;
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash }, { replace: true });
  }), [location, navigate]);

  useEffect(() => {
    const starter = inventoryDraft.current;
    if (!starter || (chat.selectedTargetIds.length === 1 && chat.selectedTargetIds[0] === starter.host)) return;
    inventoryDraft.current = null;
    starter.discard();
  }, [chat.selectedTargetIds]);

  useEffect(() => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    if (!hasTargetQuery) {
      if (targetRequest.current && !targetRequest.current.finished) {
        targetRequest.current = null;
      }
      return;
    }
    const request = targetRequest.current;
    if (!request || request.key !== location.key || request.epoch !== renderEpoch) {
      targetRequest.current = { key: location.key, epoch: renderEpoch, started: false, finished: false };
    }
    if (targetRequest.current?.finished || chat.targetPreferencesLoading) return;
    let empty = !chat.inputValue.trim() && !chat.attachments?.length;
    if (!targetRequest.current?.started) {
      targetRequest.current = { key: location.key, epoch: renderEpoch, started: true, finished: false };
      // A dashboard target starts a clean conversation, never a restored live one.
      synced.current = { locationKey: location.key, sessionId: null, resetting: false };
      pendingSelection.current = { id: null };
      empty = chat.handleNewChat(targetProject, requestedHost) ?? empty;
      chat.setSelectedTargetIds([], 'prefill');
    }
    if (!activeTargetContext || activeTargetContext.status === 'loading') return;
    const { ids, status, clusterId, hostId } = activeTargetContext;
    const params = new URLSearchParams(location.search);
    if (clusterId != null) {
      params.set('workspace', String(clusterId));
    } else params.delete('workspace');
    if (status === 'ready') {
      chat.setSelectedTargetIds(ids, hostId ? undefined : 'prefill');
      const requestInventory = params.getAll('inventory').length === 1 && params.get('inventory') === 'investigate';
      if (hostId && requestInventory && empty
          && !chat.submissionPending && !chat.submitting) {
        inventoryDraft.current = { host: hostId, discard: chat.setTransientInputValue(inventoryStarter) };
      }
    }
    targetRequest.current = { key: location.key, epoch: renderEpoch, started: true, finished: true };
    params.delete('targetHost');
    params.delete('targetCluster');
    params.delete('session');
    params.delete('inventory');
    navigate({ pathname: location.pathname, search: params.toString() ? `?${params}` : '', hash: location.hash }, { replace: true });
  }, [renderEpoch, hasTargetQuery, activeTargetContext, inventoryStarter, location, chat, navigate, targetProject, requestedHost]);

  // The URL binds the project. Catalog readiness validates it without reopening the editor.
  const previousDraftRoute = useRef(draftRoute);
  useLayoutEffect(() => {
    const previous = previousDraftRoute.current;
    previousDraftRoute.current = draftRoute;
    if (previous && draftRoute && previous !== draftRoute && !hasTargetQuery && !chat.currentSessionId
      && (chat.isStreaming || chat.submissionChecking)) chat.handleNewChat(projectId);
  }, [draftRoute, hasTargetQuery, chat, projectId]);
  const bindProject = chat.setActiveWorkspaceClusterId;
  const projectPending = !hasTargetQuery && !routeSessionId && !chat.currentSessionId
    && !chat.targetPreferencesLoading && chat.activeWorkspaceClusterId !== projectId;
  useEffect(() => {
    if (projectPending && renderEpoch === getSessionEpoch() && !synced.current.resetting) bindProject?.(projectId);
  }, [renderEpoch, projectPending, projectId, bindProject]);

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
      if (workspaceLocator !== null || (!initial && !ruleClusterCreate)) {
        pendingSelection.current = null;
        if (chat.currentSessionId) {
          pendingSelection.current = { id: null };
          chat.handleNewChat(projectId);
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
    clearTarget();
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
    clearTarget();
    const search = new URLSearchParams(location.search);
    ['session', 'workspace', 'targetHost', 'targetCluster', 'ruleCluster'].forEach(key => search.delete(key));
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash });
    slots?.closeDrawer();
  };

  const handleNewChat = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    resetToGlobalDraft();
  };

  const childReadOnly = !!currentSession?.parentSessionId;
  const historicalView = routeParams.getAll('view').includes('evidence') || childReadOnly || findingGeneration
    || !!currentSession?.archivedAt || !!knownContext?.canRestore || !!knownContext?.branchSourceSessionId;
  const passiveView = historicalView || chat.reviewOnly || !!currentSession?.reviewOnly;
  const { current: chatPolicy, loading: loadingPlanPolicy, approval: planApproval,
    summary: incidentSummary, planDeleted } = useOpsChatPolicy(readableSessionId,
    !investigation && opsSession === 'INCIDENT', renderEpoch,
    !verifiedSession || passiveView || resourceScopeLocked || routeSessionId !== chat.currentSessionId, opsSetup, visit);
  const policyAvailable = !passiveView && !opsSession && !opsSetup.sessionId && !resourceScopeLocked && !hasTargetQuery
    && routeSessionId === chat.currentSessionId && (!chat.currentSessionId || (
      !chat.loadingMessages && !!knownContext && !activeContextError && !contextBusy
      && chatSnapshot.securityInvestigation === !!investigation && (!!currentSession || !!investigation)
    ));
  const onAutoApproveSaveError = useCallback(() => {
    message.error(approvalCopy.failed);
  }, [approvalCopy]);
  const approvalView = investigation ? `investigation:${chat.chatView}` : chat.chatView;
  const approvals = useAutoApprovePolicy(onAutoApproveSaveError, policyAvailable, chat.currentSessionId, approvalView);
  const { policy: autoApprove, ready: autoApproveReady, saving: autoApproveSaving,
    isCurrent: policyCurrent, reload: reloadPolicy } = approvals;
  const initialApproval = () => !chat.currentSessionId && autoApproveReady && policyCurrent()
    ? approvalRequest(autoApprove) : undefined;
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
    chat.handleNewChat(parseWorkspaceId(id));
    chat.setActiveWorkspaceClusterId?.(parseWorkspaceId(id));
    clearTarget();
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

  const explicitTitle = opsSetup.context?.planName || displayScope.detail?.session.title;
  const rawSessionTitle = explicitTitle || currentSession?.title;
  const sessionTitle = explicitTitle ? maskChatSecrets(explicitTitle) : chatTitle(currentSession, t('ai.chat.new_chat'));

  const workspaceCluster = chat.activeWorkspace;
  const clusterHosts = workspaceCluster?.agents ?? [];
  const workspaceTitle = opsSetup.sessionId ? t('aiOps.plans')
    : resource ? maskChatSecrets(resource.displayName)
    : workspaceCluster ? maskChatSecrets(`${workspaceCluster.name} (${clusterHosts.length})`)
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
    available: !childReadOnly && !investigation && !findingGeneration && !resourceScopeLocked && !opsSetup.sessionId && !workspaceLocator
      && chat.activeWorkspaceClusterId == null && chat.targetSelectionMode === 'default'
      && !targetBlocked && !skillSelection && !routeParams.has('finding'),
    hasDraft: !!chat.connectorId || chat.inputValue.length > 0 || chat.attachments.length > 0 || chat.submissionPending || chat.submitting,
    setInputValue: chat.setInputValue,
    onConsumed: clearRuleClusterIntent,
  });
  const sendAvailable = !contextBusy && !childReadOnly && !investigation && !findingGeneration && !aiBlocked && !targetBlocked
    && !resourceBlocked && !setupLocked && lifecycle.execution !== 'unverified'
    && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const canSend = () => sendAvailable && !contextMutation.current && renderEpoch === getSessionEpoch() && !synced.current.resetting;
  const canUseLegacyActions = () => !contextMutation.current && !knownContext?.canRestore && !knownContext?.branchSourceSessionId
    && !resourceScopeLocked && !chat.runUnavailable && renderEpoch === getSessionEpoch()
    && !synced.current.resetting && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const incidentPolicy = opsSession === 'INCIDENT' && !passiveView;
  const { merged: mergedApprovals, actions: approvalActions, visibleApprovals, visibleHistory, shellApprovals } = useChatApprovals({
    epoch: renderEpoch, chat, snapshot: chatSnapshot, policy: approvals, canDecide: canUseLegacyActions,
    planLoading: incidentPolicy && loadingPlanPolicy,
    scriptLevels: incidentPolicy ? chatPolicy?.settings.incidentScriptLevels : undefined,
  });
  const handleTargetChange = (ids: string[]) => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || composerScopeLocked) return;
    chat.setSelectedTargetIds(ids);
    clearTarget();
  };

  const queueSessionId = readableSessionId;
  const { deliveryView, queuedMessages: currentQueuedMessages, setQueuedMessages, editingQueue, setEditingQueue,
    queueDraft, setQueueDraft, queueActionPending, setQueueActionPending } =
    useDeliveryView(renderEpoch, queueSessionId, chat.chatView, location.key);
  const toolExecutionActive = chat.isStreaming
    && chat.streamingToolCalls.some(call => call.toolResult === undefined);
  const turnBusy = !!(chat.loading || followUpActive || chat.runIssue || chat.runUnavailable || chat.submitting || chat.submissionPending
    || chat.loadingMessages || contextBusy || childReadOnly || currentSession?.archivedAt || sessionExecutionActive
    || currentSessionWorkspaceStatus?.runStatus === 'WAITING_INPUT' || chatSnapshot.questions.length
    || mergedApprovals.some(approval => approval.status === 'pending') || chat.pendingPlatformOperations?.length);
  // A bound resource can ask a question without changing its execution scope.
  const connectorDisabled = !chat.connectorAllowed || turnBusy || chat.submissionChecking || !!opsSetup.sessionId
    || routeSessionId !== chat.currentSessionId || !!chat.pendingMessages?.length || !!chat.draftDelivery
    || currentQueuedMessages.some(item => item.state !== 'FAILED');
  const sourceBlocksSend = !!chat.connectorId && (connectorDisabled || !chat.connectorQueryIds?.length
    || !chat.inputValue.trim() || hasResourceDirective(chat.inputValue));
  const reloadHistory = chat.reloadCurrentSessionHistory;
  const setupIsCurrent = !!opsSetup.sessionId && opsSetup.sessionId === chat.currentSessionId;
  const setupWaiting = opsSetup.status === 'WAITING' || (setupIsCurrent && setupLocked && !setupFailed && (
    currentSessionWorkspaceStatus?.runStatus === 'WAITING_INPUT'
    || chatSnapshot.questions.some(item => !item.sessionId || item.sessionId === opsSetup.sessionId)
    || mergedApprovals.some(item => item.status === 'pending' && (!item.sessionId || item.sessionId === opsSetup.sessionId))
    || (chat.pendingPlatformOperations?.length ?? 0) > 0
  ));
  const setupStarting = !setupWaiting && (opsSetup.preparing || (opsSetup.status === 'RUNNING' && !chat.isStreaming));
  const { question, waitBlocked, waitingForInput, resolvedApprovalRunId } = selectTurnWait({
    sessionId: queueSessionId, run: chat.runState, snapshot: chatSnapshot, workspace: currentSessionWorkspaceStatus,
    workspaceRunning,
    protectedWait: setupWaiting || setupLocked || !!investigation || findingGeneration || !!chat.pendingPlatformOperations?.length,
    allowReplacement: !opsSession && !opsSetup.sessionId && !followUpActive && !chat.reviewOnly
      && !currentSession?.reviewOnly && !currentSession?.archivedAt,
  });
  useChatResumeSignals({
    sessionId: chat.currentSessionId,
    isStreaming: chat.isStreaming,
    streamingRunId: chat.streamingRunId,
    settledRunId,
    resolvedApprovalRunId,
    disabled: lifecycle.execution === 'unverified' || chat.stopPending || routeMismatch
      || admission.status === 'loading' || admission.status === 'blocked',
    hasPendingQueue: currentQueuedMessages.some(item => item.state === 'PENDING'),
    waitingForInput,
    workspaceStatus: lifecycle.resumeStatus,
  });
  const deliveryCurrent = useCallback(() => deliveryView.active() && renderEpoch === getSessionEpoch()
    && queueSessionId === visibleSession.current, [deliveryView, renderEpoch, queueSessionId]);
  const deliveryLocked = !sendAvailable || waitBlocked || chat.stopPending || chat.submitting || chat.submissionChecking || chat.submissionPending;
  const deliveryBusy = !!chat.deliveryPending || queueActionPending;
  const deliveryState = { question, deliveryLocked, deliveryBusy, chat, sourceBlocksSend, currentQueuedMessages, expectedRunId, followUpActive };
  const latestDelivery = useRef(deliveryState);
  useLayoutEffect(() => { latestDelivery.current = deliveryState; });
  const sameWait = () => {
    const latest = latestDelivery.current;
    return deliveryCurrent() && canSend() && !latest.deliveryLocked && question !== false && latest.question !== false
      && latest.question?.id === question?.id && latest.question?.version === question?.version;
  };
  const gateFree = () => sameWait() && !deliveryLocked && !deliveryBusy && !latestDelivery.current.deliveryBusy
    && latestDelivery.current.followUpActive === followUpActive && latestDelivery.current.expectedRunId === expectedRunId
    && !deliveryView.busy();
  const sameComposer = () => {
    const latest = latestDelivery.current.chat;
    return latest.inputVersion === chat.inputVersion && latest.attachments === chat.attachments
      && latest.connectorId === chat.connectorId && latest.connectorQueryIds === chat.connectorQueryIds
      && latest.draftDelivery?.revision === chat.draftDelivery?.revision;
  };
  const confirmQuestion = () => confirmCancelWaitingQuestion(t, deliveryView.signal(), modal);
  const queueRefreshSeqRef = useRef(0);
  const previousQueueIds = useRef<{ sessionId: string; ids: Set<number> }>({ sessionId: '', ids: new Set() });
  const reconcileQueue = chat.reconcileQueue;
  const readQueue = useChatRead(deliveryView);
  const pollQueue = useCallback((reason: ChatReadReason) => {
    return readQueue(async current => {
      if (!queueSessionId || !deliveryCurrent()) return;
      const seq = queueRefreshSeqRef.current;
      const response = await getChatQueue(queueSessionId);
      if (!current() || !deliveryCurrent() || seq !== queueRefreshSeqRef.current) return;
      if (response.code === 200 && Array.isArray(response.data)) {
        const rows = response.data.filter(item => item.sessionId === queueSessionId);
        setQueuedMessages(rows);
        // The queue can drop a row before its SSE event reaches the timeline.
        // Retire placeholders only after admission, explicit removal or stream end.
        if (deliveryView.takeCheck() || !latestDelivery.current.followUpActive) {
          reconcileQueue?.(queueSessionId, new Set(rows.filter(item => item.state !== 'FAILED').map(item => item.id)));
        }
      }
    }, reason);
  }, [deliveryCurrent, deliveryView, readQueue, reconcileQueue, queueSessionId, setQueuedMessages]);
  useVisibleChatPoll(pollQueue, queueSessionId ? 5000 : null);
  const refreshQueue = useCallback((sessionId: string, reconcile = false) => {
    if (!sessionId || !deliveryCurrent() || sessionId !== queueSessionId) return;
    if (reconcile) deliveryView.requestCheck();
    return pollQueue('invalidate');
  }, [deliveryCurrent, deliveryView, pollQueue, queueSessionId]);
  useEffect(() => {
    const handler = (native: Event) => {
      const detail = (native as CustomEvent<{ sessionId?: string }>).detail;
      if (!deliveryCurrent() || !detail?.sessionId || detail.sessionId !== queueSessionId) return;
      deliveryView.changed();
      void refreshQueue(detail.sessionId, true);
    };
    window.addEventListener(CHAT_QUEUE_REFRESH_EVENT, handler);
    return () => window.removeEventListener(CHAT_QUEUE_REFRESH_EVENT, handler);
  }, [queueSessionId, refreshQueue, deliveryCurrent, deliveryView]);
  const wasStreamingForQueue = useRef({ streaming: chat.isStreaming, sessionId: queueSessionId });
  useEffect(() => {
    const ended = wasStreamingForQueue.current.streaming && wasStreamingForQueue.current.sessionId === queueSessionId && !chat.isStreaming;
    wasStreamingForQueue.current = { streaming: chat.isStreaming, sessionId: queueSessionId };
    if (ended && queueSessionId) void refreshQueue(queueSessionId, true);
  }, [chat.isStreaming, queueSessionId, refreshQueue]);

  const editableQueueRow = (item: AiChatQueueItem) => item.sessionId === queueSessionId
    && latestDelivery.current.currentQueuedMessages.some(row => row.id === item.id && row.message === item.message
      && row.state === 'PENDING' && row.delivery !== 'steer');
  const openQueueEdit = (item: AiChatQueueItem) => {
    if (!gateFree() || !editableQueueRow(item)) return;
    setEditingQueue(item);
    setQueueDraft(splitDraftResources(item.message).body);
  };
  const editedMessage = editingQueue && composeResourceDraft(splitDraftResources(editingQueue.message).selected, queueDraft);
  const editedResources = editedMessage && splitDraftResources(editedMessage);
  const invalidReferenceEdit = !!editedResources && (editedResources.referenceConflict
    || (editedResources.hasReference && !editedResources.body.trim()));
  const saveQueueEdit = async () => {
    if (!editingQueue || !editedMessage || invalidReferenceEdit || !queueDraft.trim()
      || !gateFree() || !editableQueueRow(editingQueue)) return;
    deliveryView.setSending(true);
    setQueueActionPending(true);
    try {
      const response = await editChatQueue(editingQueue.id, editedMessage);
      if (!deliveryCurrent()) return;
      if (response.code === 200 && response.data?.id === editingQueue.id && response.data.sessionId === queueSessionId) {
        queueRefreshSeqRef.current++;
        setQueuedMessages(previous => previous.map(item => item.id === response.data!.id ? response.data! : item));
        setEditingQueue(null);
      } else {
        message.error(response.message || t('workspace.queue.editFailed'));
      }
    } catch {
      if (deliveryCurrent()) message.error(t('workspace.queue.editFailed'));
    } finally {
      deliveryView.setSending(false);
      if (deliveryCurrent()) setQueueActionPending(false);
    }
  };
  const changeQueueRow = async (id: number, action: 'retry' | 'remove') => {
    if (!gateFree() || !queueSessionId) return;
    const row = latestDelivery.current.currentQueuedMessages.find(item => item.id === id);
    if (!row || (action === 'retry' && (question !== undefined || row.state !== 'FAILED'))) return;
    deliveryView.setSending(true);
    setQueueActionPending(true);
    try {
      const response = await (action === 'retry' ? retryChatQueue(id) : deleteChatQueue(id));
      if (!deliveryCurrent()) return;
      if (response.code !== 200) message.error(t('workspace.queue.failed'));
      else if (action === 'remove') {
        queueRefreshSeqRef.current++;
        previousQueueIds.current.ids.delete(id);
        setQueuedMessages(previous => previous.filter(item => item.id !== id));
      }
    } catch {
      if (deliveryCurrent()) message.error(t('common.error'));
    } finally {
      deliveryView.setSending(false);
      if (deliveryCurrent()) {
        setQueueActionPending(false);
        void refreshQueue(queueSessionId, action === 'remove');
      }
    }
  };
  const sendQueuedNow = async (item: AiChatQueueItem) => {
    const canDeliver = () => sameWait() && editableQueueRow(item);
    if (!gateFree() || !canDeliver() || question === false) return;
    setQueueActionPending(true);
    let optimistic: ReturnType<typeof chat.addPendingOutgoing>;
    const outcome = (action: 'STEER' | 'DISPATCHED' | 'QUEUED' | 'QUEUED_AFTER_RUN' | 'REJECTED' | 'FAILED') => {
      if (action === 'DISPATCHED') {
        // The run-specific resume signal owns this read, not the queue diff.
        previousQueueIds.current.ids.delete(item.id);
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
        chat.markPendingOutgoing(optimistic.id, { pendingState: 'sending', queueItemId: item.id, trackQueue: action === 'STEER' });
      } else {
        chat.removePendingOutgoing(optimistic.id);
      }
    };
    await requestQueueSendNow(item, {
      notifyResumed: detail => window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail })),
      messageSteer: () => message.info(t('workspace.queue.steerAccepted')),
      messageAfterRun: () => message.info(t('workspace.queue.afterRun')),
      messageRejected: reason => message.warning(visibleError(t, reason, t('workspace.queue.rejected'))),
      messageFailed: () => message.error(t('workspace.queue.sendFailed')),
      refreshQueue: () => {
        if (question) void refreshChatSnapshot();
        if (queueSessionId) void refreshQueue(queueSessionId);
      },
      onOutcome: outcome,
    }, {
      cancelQuestion: question,
      confirmQuestionCancel: confirmQuestion,
      gate: deliveryView.gate,
      isCurrent: deliveryCurrent,
      canDeliver: () => {
        if (!canDeliver()) return false;
        optimistic = chat.addPendingOutgoing(item.message, 'sending', item.id, true);
        return true;
      },
    }).finally(() => {
      if (deliveryCurrent()) setQueueActionPending(false);
    });
  };
  const deliverFollowUp = async (mode: FollowUpMode, retry?: FollowUpDelivery) => {
    if (!gateFree() || !queueSessionId || question !== undefined || (!retry && sourceBlocksSend)) return;
    if (!retry && mode === 'steer' && !expectedRunId) return;
    const value = retry?.request.message ?? (chat.inputValue.trim() ? chat.inputValue
      : chat.attachments.length ? t('chat.attachments.defaultPrompt') : '');
    if (!value.trim()) return;
    if (!retry && mode === 'queue' && currentQueuedMessages.length >= 20) {
      message.warning(t('workspace.queue.full'));
      return;
    }
    deliveryView.setSending(true);
    const evidence = deliveryView.evidence();
    const optimistic = mode === 'steer' ? chat.addPendingOutgoing(value, 'sending', undefined, true) : undefined;
    try {
      const item = await chat.handleFollowUp(mode, retry?.request ?? chat.buildQueueRequest(value),
        !retry && mode === 'steer' ? expectedRunId : undefined);
      if (!deliveryCurrent()) return;
      if (!item) {
        if (optimistic) chat.removePendingOutgoing(optimistic.id);
        return;
      }
      if (optimistic) chat.markPendingOutgoing(optimistic.id, {
        queueItemId: item.id,
        pendingState: item.delivery === 'steer' ? 'sending' : 'queued',
      });
      queueRefreshSeqRef.current++;
      setQueuedMessages(previous => [...previous.filter(queued => queued.id !== item.id), item]);
      void refreshQueue(queueSessionId, evidence !== deliveryView.evidence() || !!retry);
      // The server falls back to a durable queue row for attachments or a closing run.
      if (mode === 'steer' && item.delivery !== 'steer') message.info(t('workspace.queue.steerQueued'));
    } finally {
      deliveryView.setSending(false);
    }
  };
  const newTurn = async (send: (cancelQuestion?: AiChatRequest['cancelQuestion']) => void) => {
    if (!gateFree() || question === false || (followUpActive && !question)) return;
    if (!question) { send(); return; }
    deliveryView.setConfirming(true);
    setQueueActionPending(true);
    try {
      if (!await confirmQuestion() || !sameWait()) return;
      const latest = latestDelivery.current;
      if (!sameComposer() || latest.sourceBlocksSend || latest.chat.isStreaming) return;
      send(question);
    } finally {
      deliveryView.setConfirming(false);
      if (deliveryCurrent()) setQueueActionPending(false);
    }
  };
  const sendOrQueue = (mode: FollowUpMode = followUpMode, event?: React.KeyboardEvent) => {
    if (aiBlocked) {
      message.warning(t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledTitle' : 'workspace.aiNotConfiguredTitle'));
      return;
    }
    if (!gateFree() || sourceBlocksSend || latestDelivery.current.sourceBlocksSend || !sameComposer()) return;
    if (chat.draftDelivery) {
      void deliverFollowUp(chat.draftDelivery.mode, chat.draftDelivery);
      return;
    }
    if (followUpActive && !question) { void deliverFollowUp(mode); return; }
    void newTurn(cancel => {
      if (event && !cancel && !event.ctrlKey && !event.metaKey) chat.handleKeyDown(event, initialApproval());
      else chat.handleSend(initialApproval(), cancel);
    });
  };
  useEffect(() => {
    const sessionId = queueSessionId || '';
    const ids = new Set(currentQueuedMessages.map(item => item.id));
    const previous = previousQueueIds.current;
    const sameSession = previous.sessionId === sessionId;
    const consumed = sameSession && [...previous.ids].some(id => !ids.has(id));
    previousQueueIds.current = { sessionId, ids };
    if (!consumed || !sessionId || chat.isStreaming || chat.loading || chat.runIssue || chat.stopPending || resourceBlocked) return;
    // A row the server consumed becomes visible through authoritative history.
    void reloadHistory(true);
  }, [currentQueuedMessages, queueSessionId, chat.isStreaming, chat.loading, chat.runIssue, chat.stopPending, resourceBlocked, reloadHistory]);

  const contextActionsDisabled = contextBusy || childReadOnly || findingGeneration || !chat.currentSessionId || chat.loading || chat.isStreaming || chat.readingHistory || !!chat.runIssue
    || chat.submissionPending || chat.submissionChecking || setupLocked
    || sessionExecutionActive || targetBlocked || resourceBlocked || !activeContext || activeContextError === 'unavailable'
    || (!!routeSessionId && routeSessionId !== chat.currentSessionId);
  const isContextActionAvailable = (kind: ContextAction['kind'], messageId?: number, boundary?: ChatBranchBoundary) => {
    if (contextActionsDisabled || !activeContext) return false;
    if (kind === 'commit' || kind === 'restore') return !provisionalReply && activeContext.canRestore;
    const target = contextMessages?.find(message => message.id === messageId);
    if (!target || messageId === provisionalReply?.id) return false;
    return kind === 'revert' || boundary === 'BEFORE' ? target.role === 'user' : boundary === 'THROUGH' && target.role === 'assistant';
  };
  const revertedComposerText = (messageId?: number) => {
    if (messageId == null) return null;
    const messages = contextMessages ?? [];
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
    const stillCurrent = () => action.epoch === getSessionEpoch() && visibleVisit.current === visit;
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
        setContextError({ visit, code: response.code === 409 ? 'conflict' : 'failed' });
        if (response.code === 409) {
          setContextAction(null);
          if (terminalReply) {
            setContextState(null);
            void chat.reloadCurrentSessionHistory(true);
          } else {
            try {
              const latest = await readContext(action.sessionId);
              if (!stillCurrent()) return;
              if (!acceptContext(latest)) throw new Error('Stale context');
              setContextState({ visit, view: latest });
            } catch (error) {
              if (!stillCurrent()) return;
              const failure = readFailure(error);
              setContextState(null);
              setContextError({ visit, code: 'unavailable', failure });
              if (failure === 'denied') withdrawTranscript(action.sessionId);
            }
          }
        }
        return;
      }
      setContextAction(null);
      setContextError(null);
      if (action.kind === 'fork') {
        navigateToSession(response.data.sessionId);
      } else {
        const view = response.data as ChatContextView;
        if (view.sessionId !== action.sessionId) throw new Error('Unexpected context session');
        if (!acceptContext(view, terminalReply, true)) return;
        setContextState({ visit, view });
        if (action.kind === 'revert' && revertText != null && revertText !== '') {
          if (chat.connectorId) chat.consumeConnector();
          chat.setInputValue(revertText);
          requestAnimationFrame(() => chat.inputRef?.current?.focus());
        }
        const refreshed = await chat.reloadCurrentSessionHistory();
        if (refreshed === false && stillCurrent()) {
          setContextError({ visit, code: 'unavailable' });
        }
      }
    } catch {
      if (stillCurrent()) setContextError({ visit, code: 'failed' });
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
      key={`${renderEpoch}:${chat.accountId ?? ''}`}
      accountId={chat.accountId}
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
    <OpsChatPolicy.Provider value={chatPolicy}>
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
        {incidentSummary && verifiedSession && !historicalView && incidentSummary.sessionId === chat.currentSessionId &&
          <OpsIncidentSummary incident={incidentSummary} inChat planDeleted={planDeleted} />}
        {(setupWaiting || setupStarting)
          && <Alert showIcon type="info" className="workspace-ops-setup-notice"
          title={t(setupWaiting ? 'aiOps.setupWaitingForDecision' : `aiOps.status.${opsSetup.status ?? 'STARTING'}`)} />}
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
        {workspaceCluster && !currentSession?.parentSessionId && (
          <div className="workspace-cluster-summary" aria-label={maskChatSecrets(workspaceCluster.name)}>
            <div className="workspace-cluster-summary-head">
              <DesktopOutlined />
              <span className="workspace-cluster-summary-name">
                {maskChatSecrets(workspaceCluster.name)}
              </span>
              <Tag style={{ margin: 0, fontSize: 12 }}>
                {clusterHosts.filter(host => host.status === 1).length}/{clusterHosts.length}
              </Tag>
              {workspaceCluster.description && (
                <span className="workspace-cluster-summary-desc" title={maskChatSecrets(workspaceCluster.description)}>
                  {maskChatSecrets(workspaceCluster.description)}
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
        {targetBlocked && (
          <Alert
            showIcon
            type={hasTargetQuery || chat.targetsStatus === 'loading' ? 'info' : 'warning'}
            style={{ margin: '12px 16px 0' }}
            title={hasTargetQuery || chat.targetsStatus === 'loading'
              ? t('workspace.targetLoading')
              : t(activeTargetContext?.status === 'error' || chat.targetsStatus === 'error' ? 'workspace.targetLoadFailed' : 'workspace.targetInvalid')}
          />
        )}
        {displayScope.status !== 'legacy' && !currentSession?.parentSessionId && (displayScope.status !== 'bound'
          || !displayScope.conversationAvailable || !resource?.qualification.executionAvailable) && (
          <Alert
            showIcon
            type={!displayScope.conversationAvailable && displayScope.status !== 'loading' ? 'warning' : 'info'}
            style={{ margin: '12px 16px 0' }}
            title={t(displayScope.status === 'loading' ? 'workspace.resourceSessionLoading'
              : displayScope.status === 'blocked' ? admissionError
                : !displayScope.conversationAvailable ? 'workspace.resourceSessionReadOnly' : 'workspace.resourceExecutionUnavailable')}
            action={admission.status === 'blocked' && admission.reason === 'temporary' && admission.retry
              ? <Button size="small" onClick={admission.retry}>{t('common.retry')}</Button> : undefined}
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
        <EvidenceLayer view={chat.chatView}>
        <SetupDiscovery.Provider value={chat.discoverSetup}>
        <ReceiptGuards.Provider value={receiptVisit}>
        <ReadOnlyEvidence.Provider value={passiveView || investigation || setupLocked || displayScope.status !== 'legacy'
          || !activeContext || activeContextError === 'unavailable' || chat.runIssue || chat.readingHistory
          ? true : admission.preview ? 'checking' : false}>
        <ChatMessages
          contextActionsDisabled={contextActionsDisabled}
          trustedContextMessages={trustedContextMessages}
          onRevertMessage={messageId => prepareContextAction('revert', messageId)}
          onBranchMessage={(messageId, boundary) => prepareContextAction('fork', messageId, boundary)}
          messages={transcriptMessages}
          showSuggestions={!opsSetup.sessionId && !chat.runIssue && !chat.runUnavailable}
          setupDetails={opsSetup.context && !opsSetup.context.planDeleted && <OpsCollectorProgress
            epoch={renderEpoch} planId={opsSetup.context.planId} rulesPath={setupRulesPath}
            sessionId={opsSetup.context.configuration.sessionId} />}
          childSessions={<ChildSessionsPanel key={chat.currentSessionId} parentSessionId={resourceBlocked ? null : readableSessionId}
            running={chat.isStreaming} sessions={chat.sessions}
            workspaceStatus={currentWorkspaceStatus?.state === 'ready' ? currentWorkspaceStatus.snapshot : undefined}
            onOpenSession={selectSessionFromUi} />}
          childAnchorAt={childAnchorAt}
          loading={chat.loading}
          loadingMessages={chat.loadingMessages || (!!routeSessionId && routeSessionId !== chat.currentSessionId)}
          hasOlderMessages={chat.hasOlderMessages || chatSnapshot.hasOlderQuestions}
          loadingOlderMessages={chat.loadingOlderMessages || chatSnapshot.loadingOlderQuestions}
          onLoadOlderMessages={() => {
            if (chat.hasOlderMessages) void chat.loadOlderMessages();
            if (chatSnapshot.hasOlderQuestions) void chatSnapshot.loadOlderQuestions().then(result => {
              if (result === false) message.error(t('workspace.history.loadFailed'));
            });
          }}
          compaction={chat.compaction}
          liveReplySelected={!chat.runUnavailable && !routeMismatch}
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
          liveApprovals={chat.pendingApprovals}
          approvalLoading={chat.approvalLoading || chatSnapshot.loading}
          decidingApprovalTaskIds={chatSnapshot.decidingTaskIds}
          pendingPlatformOperations={chat.pendingPlatformOperations}
          onPlatformOperation={(...args) => { if (canUseLegacyActions() && !childReadOnly) void chat.handlePlatformOperation(...args); }}
          parallelProgress={chat.parallelProgress}
          currentSessionId={chat.currentSessionId || ''}
          opsIncident={opsSession === 'INCIDENT'}
          pendingQuestions={chatSnapshot.questions.filter(item => !item.sessionId || item.sessionId === chat.currentSessionId)}
          questionHistory={chatSnapshot.history.filter(item => !item.sessionId || item.sessionId === chat.currentSessionId)}
          runState={chat.runUnavailable ? undefined : chat.runState}
          approvalHistory={visibleHistory}
          shellInvocations={chatSnapshot.shellInvocations}
          answeringQuestionId={chatSnapshot.answering}
          onDecideQuestion={chatSnapshot.decide}
          onQuestionMounted={chatSnapshot.questionMounted}
          runEnded={chatSnapshot.runEnded}
          pendingMessages={chat.pendingMessages}
          chatView={chat.chatView}
          onCopyMessage={chat.handleCopyMessage}
          onRetry={() => { void newTurn(cancel => chat.handleRetry(cancel)); }}
          onSuggestedPrompt={text => {
            if (opsSetup.sessionId || !deliveryCurrent() || chat.runIssue || resourceBlocked || chat.attachments.length) return;
            if (aiBlocked) { requestSettings('ai'); return; }
            void newTurn(cancel => chat.handleSuggestedPrompt(text, initialApproval(), cancel));
          }}
          onViewProcess={(msgId) => {
            if (!deliveryCurrent() || chat.runUnavailable || admission.status === 'blocked') return;
            const matches = transcriptMessages.filter(row => row.id === msgId);
            if (matches.length === 1 && matches[0].role === 'assistant') setTrace({ scope: traceScope, message: matches[0] });
          }}
          {...approvalActions}
        />
        </ReadOnlyEvidence.Provider>
        </ReceiptGuards.Provider>
        </SetupDiscovery.Provider>
        {contextFailure === 'denied' ? <div className="workspace-context-inline is-error" role="alert">
          <span>{cardCopy.contextDenied}</span>
        </div> : activeContextError === 'unavailable' ? <div className="workspace-context-inline is-error" role="alert">
          <span>{contextFailure === 'missing' ? cardCopy.contextMissing
            : contextFailure ? cardCopy.contextFailed : t('workspace.context.unavailable')}</span>
          {contextFailure !== 'missing' && <Button size="small" type="link" disabled={!canReadContext || contextBusy}
            onClick={retryContext}>{t('common.retry')}</Button>}
        </div> : canReadContext && !activeContext && !contextBusy && !activeContextError && (
          <div className="workspace-context-inline" role="status">{cardCopy.contextLoading}</div>
        )}
        </EvidenceLayer>
        {investigation ? <div className="workspace-input" style={{ padding: 16 }}>
          <ScanApprovalControl key={chat.currentSessionId} approvals={approvals} />
          <span>{t('security.invest.detail.protectedChat')}</span>{' '}
          <Link to="/security?tab=scans">{t('nav.security')}</Link>
        </div> : childReadOnly || findingGeneration ? <div className="workspace-input" style={{ padding: 16 }}>
          <span>{t(findingGeneration ? 'security.findingUx.scripts.aiGen.nonExecNotice' : 'workspace.childReadOnly')}</span>
          <Button danger disabled={!chat.isStreaming} onClick={chat.handleStop} style={{ marginInlineStart: 12 }}>
            {t(findingGeneration ? 'ai.chat.stop' : 'workspace.childStop')}
          </Button>
        </div> : <>
          <RunningSubagentsStrip
            parentSessionId={resourceBlocked ? null : chat.currentSessionId}
            sessions={chat.sessions}
            workspaceStatus={currentWorkspaceStatus?.snapshot}
            onOpenSession={selectSessionFromUi}
          />
          <SessionTodoStrip sessionId={readableSessionId} isStreaming={chat.isStreaming} />
          {activeContextError !== 'unavailable' && (activeContextError || activeContext?.canRestore) && <div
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
              deliveryLocked={deliveryLocked || deliveryBusy}
              onEdit={openQueueEdit}
              onSendNow={item => void sendQueuedNow(item)}
              onRetry={id => void changeQueueRow(id, 'retry')}
              onRemove={id => void changeQueueRow(id, 'remove')}
            />
          )}
          {chat.runIssue && !routeMismatch && admission.status !== 'blocked' && contextFailure !== 'denied' ? (
            <div className="workspace-context-inline is-error" role={chat.runIssue === 'denied' ? 'alert' : 'status'}>
              <span>{t(`workspace.runAccess.${chat.runIssue}`)}</span>
              {chat.runIssue !== 'denied' && <Button type="link" size="small" loading={chat.verifyingRun}
                disabled={admission.status === 'loading'} onClick={chat.retryRun}>{t('common.retry')}</Button>}
            </div>
          ) : !resourceBlocked && lifecycle.transport === 'reconnecting' && !question && (
            <div className="workspace-context-inline" role="status">{t('workspace.queue.reconnecting')}</div>
          )}
          {!resourceBlocked && !chat.runUnavailable && chat.deliveries?.filter(item => item.request.deliveryKey !== chat.deliveryPending).map(item => (
            <div key={item.request.deliveryKey} className="workspace-context-inline is-error" role="status"
              style={{ flexWrap: 'wrap', overflowWrap: 'anywhere' }}>
              <span>{t('workspace.queue.unconfirmed')} <bdi>{maskChatSecrets(splitDraftResources(item.request.message).body).slice(0, 100)}</bdi></span>
              <span className="workspace-context-inline-actions">
                <Button type="link" size="small" disabled={deliveryBusy || deliveryLocked || question !== undefined}
                  onClick={() => void deliverFollowUp(item.mode, item)}>{t('common.retry')}</Button>
                <Button type="link" size="small" disabled={deliveryBusy}
                  onClick={() => chat.discardDelivery(item.request.deliveryKey)}>{t('workspace.queue.dismissRetry')}</Button>
              </span>
            </div>
          ))}
          <ChatInput
          executionMode={chat.executionMode}
          onExecutionModeChange={chat.reviewOnly ? undefined : mode => {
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
          resourceScopeLocked={composerScopeLocked}
          lockedTargetLabel={opsSession === 'INCIDENT' ? t('opsPlanForm.thisIncident')
            : opsSetup.sessionId ? t('opsPlanForm.thisPlan') : undefined}
          resourceScopeLoading={admission.status === 'loading' && displayScope.status !== 'bound'}
          extensionsAllowed={!opsSession && !investigation && chat.activeWorkspaceClusterId == null
            && chat.targetSelectionMode === 'default'}
          provider={chat.provider}
          model={chat.model}
          reasoningEffort={chat.reasoningEffort}
          onReasoningEffortChange={chat.setReasoningEffort}
          approval={planApproval ?? (policyAvailable ? {
            sessionId: chat.currentSessionId, policy: autoApproveReady ? autoApprove : undefined,
            onChange: approvals.setPolicy, saving: autoApproveSaving || (!chat.currentSessionId && waitingForDraft),
            retry: approvals.failed ? reloadPolicy : undefined,
          } : undefined)}
          chatView={chat.chatView}
          connectorDisabled={connectorDisabled}
          connectorId={chat.submitting || chat.submissionPending ? undefined : chat.connectorId}
          connectorQueryIds={chat.connectorQueryIds}
          onConnectorChange={chat.setConnectorId}
          inputValue={chat.inputValue}
           loading={setupLocked || (!chat.isStreaming && chat.loading) || chat.loadingMessages || contextBusy || chat.targetPreferencesLoading || targetBlocked || resourceBlocked
             || chat.submissionPending || chat.submissionChecking}
           readOnly={setupLocked}
           submitting={chat.submitting}
           isStreaming={followUpActive && !question}
           canStop={chat.isStreaming}
           deliveryPending={deliveryBusy}
           sendBlocked={deliveryLocked || (!!chat.draftDelivery && question !== undefined)}
           steerBlocked={!expectedRunId && !chat.draftDelivery}
          blocked={aiBlocked}
          blockedHint={t(aiBlockedKey === 'aiDisabled' ? 'workspace.aiDisabledDescription' : 'workspace.aiNotConfiguredDescription')}
          followUpMode={followUpMode}
           onFollowUpModeChange={setupLocked ? undefined : setFollowUpMode}
          targetTreeData={displayScope.status === 'legacy' ? chat.targetTreeData : []}
          selectedTargetIds={displayScope.status === 'legacy' ? chat.selectedTargetIds : []}
          targetSelectionMode={chat.targetSelectionMode}
          defaultTargetScope={chat.activeWorkspaceClusterId == null ? 'global' : 'cluster'}
          onResetTargetSelection={() => {
            if (renderEpoch !== getSessionEpoch() || hasTargetQuery || composerScopeLocked) return;
            chat.resetTargetSelection?.();
            clearTarget();
          }}
          loadingTargets={chat.loadingTargets}
          inputRef={chat.inputRef}
          onProviderChange={chat.handleProviderChange}
          onModelChange={chat.setModel}
          onInputChange={chat.setInputValue}
          onSelectedTargetIdsChange={handleTargetChange}
          onSend={() => sendOrQueue()}
          onStop={chat.handleStop}
           onKeyDown={(event) => {
            if (event.key !== 'Enter' || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
            const immediate = event.ctrlKey || event.metaKey;
            if (event.shiftKey && !immediate) return;
            event.preventDefault();
            if (!event.repeat) sendOrQueue(immediate ? 'steer' : followUpMode, event);
          }}
        />
        </>}
      </div>
      {panelVisible && !overlayPanel && <PaneDivider {...details} />}
      <div className={`workspace-right-dock${overlayPanel ? ' is-overlay' : ''}${panelVisible ? '' : ' is-collapsed'}`}>
        <div className="workspace-right-content">
          {panelVisible && rightMode === 'info' && <SessionInfoPanel
            session={currentSession}
            sessionId={readableSessionId}
            messages={transcriptMessages}
            isStreaming={!!readableSessionId && chat.isStreaming}
            compaction={chat.compaction}
          />}
          {panelVisible && rightMode === 'shell' && !routeMismatch && !chat.runUnavailable && <SessionShellInline
            cache={shellPanels}
            sessionId={readableSessionId}
            sessions={chat.sessions}
            workspaceStatus={currentWorkspaceStatus?.state === 'ready' ? currentWorkspaceStatus.snapshot : undefined}
            isStreaming={chat.isStreaming}
            approvals={shellApprovals}
            approvalHistory={visibleHistory}
            invocations={chatSnapshot.shellInvocations}
            messages={transcriptMessages}
            completeMessages={!chat.loadingMessages && !chat.hasOlderMessages}
            liveCalls={chat.streamingToolCalls}
            approvalLoading={chatSnapshot.loading}
            decidingTaskIds={chatSnapshot.decidingTaskIds}
            {...approvalActions}
          />}
          {panelVisible && rightMode === 'knowledge' && <ProjectKnowledgePanel active
            sessionId={readableSessionId}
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

      {modalContext}
      {traceMessage && readableSessionId && <ProcessModal
        key={`${traceScope}:${traceMessage.id}`}
        visible
        onClose={() => setTrace(null)}
        processData={chat.processDataMap[traceMessage.id] ?? null}
        assistantSegments={traceMessage.role === 'assistant' ? traceMessage.segments : undefined}
        requestTarget={requestTarget}
      />}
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
        closable={!contextBusy} mask={{ closable: !contextBusy }}>
        <p>{t(`workspace.context.${activeContextAction?.kind || 'revert'}Description`)}</p>
        <p>{t('workspace.context.externalNotice')}</p>
        {activeContextError && <Alert showIcon type="error" title={t(`workspace.context.${activeContextError}`)} />}
      </Modal>
       <Modal open={!!editingQueue && !setupLocked} title={t('workspace.queue.editTitle')}
        onCancel={() => setEditingQueue(null)} onOk={() => void saveQueueEdit()}
        okButtonProps={{ disabled: deliveryLocked || deliveryBusy || invalidReferenceEdit || !queueDraft.trim() }}
        okText={t('common.save')} cancelText={t('common.cancel')}>
        <Input.TextArea value={queueDraft} onChange={event => setQueueDraft(event.target.value)} rows={4} maxLength={60000}
          placeholder={t('workspace.queue.editPlaceholder')} />
        {invalidReferenceEdit && <div role="alert">{t('workspace.composer.unavailableSelection')}</div>}
      </Modal>
    </div>
    </OpsChatPolicy.Provider>
  );
}

export default AiChat;
