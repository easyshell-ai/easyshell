import React, { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { Alert, Drawer, Button, Dropdown, Modal } from 'antd';
import { AimOutlined, AppstoreOutlined, ArrowLeftOutlined, BookOutlined, BranchesOutlined, CheckSquareOutlined, CodeOutlined, EyeOutlined, FileSearchOutlined, HistoryOutlined } from '@ant-design/icons';
import { useAiChat } from '../../../hooks/useAiChat';
import { useResponsive } from '../../../hooks/useResponsive';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import WorkspaceSidebar from './WorkspaceSidebar';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ProcessModal from './ProcessModal';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { useResourceSessionAdmission } from './useResourceSessionAdmission';
import { useSessionApprovals } from '../../../hooks/useSessionApprovals';
import SessionInfoPanel from './SessionInfoPanel';
import ProjectKnowledgePanel from './ProjectKnowledgePanel';
import SessionGoalPanel from './SessionGoalPanel';
import ChatReviewPanel from './ChatReviewPanel';
import MultiRunPanel from './MultiRunPanel';
import SessionShellPanel from './SessionShellPanel';
import SessionTodosPanel from './SessionTodosPanel';
import ChatQuestionsDock from './ChatQuestionsDock';
import { useChatQuestions } from '../../../hooks/useChatQuestions';
import { useChatWork } from '../../../hooks/useChatWork';
import ChildSessionsPanel from '../../../components/conversation/ChildSessionsPanel';
import { getChatContext, revertChatContext, restoreChatContext, commitChatContext, forkChatContext } from '../../../api/chatContext';
import { getChatTrace } from '../../../api/ai';
import type { ChatContextView, ChatBranchBoundary } from '../../../api/chatContext';
import { newIdempotencyKey } from '../../../utils/idempotencyKey';
import type { ProcessData } from './types';
import { getWorkspaceStatus } from '../../../api/workspaceStatus';
import type { WorkspaceStatusSnapshot } from '../../../api/workspaceStatus';

type ContextAction = { sessionId: string; epoch: number; revision: number; kind: 'revert' | 'restore' | 'commit' | 'fork'; messageId?: number; boundary?: ChatBranchBoundary; key?: string };

const clamp = (value: number, min: number, max: number) => Math.min(max, Math.max(min, value));

const AiChat: React.FC = () => {
  const { t } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const renderEpoch = getSessionEpoch();
  const routeSessionId = new URLSearchParams(location.search).get('session') || null;
  const admission = useResourceSessionAdmission(routeSessionId, location.key, renderEpoch);
  const chat = useAiChat({ resourceSession: admission });
  const sessionApprovals = useSessionApprovals(chat.currentSessionId, chat.isStreaming);
  const chatQuestions = useChatQuestions(chat.currentSessionId, chat.isStreaming);
  const chatWork = useChatWork();
  useEffect(() => { if (chat.isStreaming) void chatWork.refresh(); }, [chat.isStreaming, chatWork.refresh]);
  useEffect(() => { setTraceProcess(null); }, [chat.currentSessionId]);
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
  const [traceLoading, setTraceLoading] = useState(false);
  const [leftWidth, setLeftWidth] = useState(() => clamp(Number(localStorage.getItem('easyshell-left-width')) || 280, 220, 420));
  const [rightWidth, setRightWidth] = useState(() => clamp(Number(localStorage.getItem('easyshell-right-width')) || 300, 240, 460));
  useEffect(() => {
    localStorage.setItem('easyshell-left-width', String(leftWidth));
  }, [leftWidth]);
  useEffect(() => {
    localStorage.setItem('easyshell-right-width', String(rightWidth));
  }, [rightWidth]);
  const startResize = (side: 'left' | 'right', startWidth: number) => (event: React.PointerEvent<HTMLDivElement>) => {
    event.preventDefault();
    const startX = event.clientX;
    const move = (moveEvent: PointerEvent) => {
      const delta = side === 'left' ? moveEvent.clientX - startX : startX - moveEvent.clientX;
      if (side === 'left') setLeftWidth(clamp(startWidth + delta, 220, 420));
      else setRightWidth(clamp(startWidth + delta, 240, 460));
    };
    const stop = () => {
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
      window.removeEventListener('pointermove', move);
      window.removeEventListener('pointerup', stop);
    };
    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';
    window.addEventListener('pointermove', move);
    window.addEventListener('pointerup', stop, { once: true });
  };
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
  const [contextState, setContextState] = useState<{ epoch: number; view: ChatContextView } | null>(null);
  const [contextError, setContextError] = useState<{ epoch: number; sessionId: string; code: 'conflict' | 'unavailable' | 'failed' } | null>(null);
  const [contextAction, setContextAction] = useState<ContextAction | null>(null);
  const [contextBusy, setContextBusy] = useState(false);
  const contextMutation = useRef(false);
  const contextReadVersion = useRef(0);
  const visibleSession = useRef(chat.currentSessionId);
  useLayoutEffect(() => { visibleSession.current = chat.currentSessionId; }, [chat.currentSessionId]);
  const activeContext = contextState?.epoch === renderEpoch && contextState.view.sessionId === chat.currentSessionId
    ? contextState.view : null;
  const activeContextError = contextError?.epoch === renderEpoch && contextError.sessionId === chat.currentSessionId
    ? contextError.code : null;
  const activeContextAction = contextAction?.epoch === renderEpoch && contextAction.sessionId === chat.currentSessionId ? contextAction : null;

  useEffect(() => {
    const sessionId = chat.currentSessionId;
    if (!sessionId || chat.loading || chat.isStreaming || contextMutation.current) return;
    const controller = new AbortController();
    const version = ++contextReadVersion.current;
    void Promise.resolve().then(() => getChatContext(sessionId, controller.signal)).then(response => {
      if (controller.signal.aborted || version !== contextReadVersion.current || renderEpoch !== getSessionEpoch()) return;
      if (response.code !== 200 || response.data?.sessionId !== sessionId) {
        setContextError({ epoch: renderEpoch, sessionId, code: 'unavailable' });
        return;
      }
      setContextState({ epoch: renderEpoch, view: response.data });
      setContextError(null);
    }).catch(() => {
      if (!controller.signal.aborted && renderEpoch === getSessionEpoch()) setContextError({ epoch: renderEpoch, sessionId, code: 'unavailable' });
    });
    return () => controller.abort();
  }, [chat.currentSessionId, chat.messages, chat.loading, chat.isStreaming, renderEpoch]);
  const resourceScopeLocked = admission.status !== 'legacy';
  const resourceBlocked = !admission.conversationAvailable;
  const resource = admission.detail?.resourceAgent;
  const { isMobile } = useResponsive();
  const [sidebarVisible, setSidebarVisible] = useState(false);
  const [knowledgeOpen, setKnowledgeOpen] = useState(false);
  const [goalOpen, setGoalOpen] = useState(false);
  const [reviewOpen, setReviewOpen] = useState(false);
  const [multiRunOpen, setMultiRunOpen] = useState(false);
  const [shellOpen, setShellOpen] = useState(false);
  const [todosOpen, setTodosOpen] = useState(false);
  const [targetContext, setTargetContext] = useState<{
    epoch: number; status: 'loading' | 'ready' | 'invalid' | 'error'; label: string;
  } | null>(null);
  const targetRequest = useRef<{ key: string; epoch: number; started: boolean; finished: boolean } | null>(null);
  const targetParams = new URLSearchParams(location.search);
  const workspaceLocator = targetParams.get('workspace');
  const workspaceApplied = useRef<string | null>(null);
  const hasTargetQuery = targetParams.has('targetHost') || targetParams.has('targetCluster');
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
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash }, { replace: true });
  }), [location, navigate]);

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
    if (status === 'ready') chat.setSelectedTargetIds(ids);
    // The router is the external source; this records its consumed target for the visible context bar.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setTargetContext({ epoch: renderEpoch, status, label: host?.hostname || cluster?.title || '' });
    targetRequest.current = { key: location.key, epoch: renderEpoch, started: true, finished: true };
    params.delete('targetHost');
    params.delete('targetCluster');
    params.delete('session');
    navigate({ pathname: location.pathname, search: params.toString() ? `?${params}` : '', hash: location.hash }, { replace: true });
  }, [renderEpoch, hasTargetQuery, location, chat, navigate]);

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
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery) return;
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
      if (!initial) {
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
    if (isMobile) {
      setSidebarVisible(false);
    }
  };

  const selectSessionFromUi = (sessionId: string) => {
    void chatWork.act(sessionId, 'VIEW');
    handleSelectSession(sessionId);
  };

  useEffect(() => {
    if (!routeSessionId || hasTargetQuery || chat.currentSessionId !== routeSessionId || renderEpoch !== getSessionEpoch()) return;
    const session = chat.sessions.find(item => item.id === routeSessionId);
    if (!session) return;
    const workspace = session.workspaceClusterId == null ? null : String(session.workspaceClusterId);
    if (workspace !== workspaceLocator) navigateToSession(routeSessionId, true);
  });

  const handleNewChat = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    if (chat.activeWorkspaceClusterId == null) setTargetContext(null);
    if (new URLSearchParams(location.search).has('session') || hasTargetQuery) {
      workspaceApplied.current = null;
      navigateToSession(null);
    }
    else chat.handleNewChat();
    setSidebarVisible(false);
  };

  const handleApproveTask = (taskId: string) => {
    if (!canUseLegacyActions()) return;
    if (chat.pendingApprovals.some(approval => approval.taskId === taskId)) {
      void chat.handleApprove(taskId);
      void sessionApprovals.refresh();
      return;
    }
    void sessionApprovals.approve(taskId).then(approved => {
      if (approved) chat.handleContinueAfterApproval();
    });
  };
  const handleRejectTask = (taskId: string) => {
    if (!canUseLegacyActions()) return;
    if (chat.pendingApprovals.some(approval => approval.taskId === taskId)) {
      void chat.handleReject(taskId);
      void sessionApprovals.refresh();
      return;
    }
    void sessionApprovals.reject(taskId);
  };
  const mergedApprovals = [
    ...chat.pendingApprovals,
    ...sessionApprovals.approvals
      .filter(approval => !chat.pendingApprovals.some(pending => pending.taskId === approval.id))
      .map(approval => ({ taskId: approval.id, description: approval.name, status: 'pending' as const })),
  ];
  const handleSelectCluster = (id: string) => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    const search = new URLSearchParams(location.search);
    search.delete('session');
    search.delete('targetHost');
    search.set('targetCluster', id);
    navigate({ pathname: location.pathname, search: `?${search}`, hash: location.hash });
    setSidebarVisible(false);
  };

  const handleSelectGlobal = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    chat.handleNewChat();
    chat.setActiveWorkspaceClusterId?.(null);
    chat.resetTargetSelection?.();
    setTargetContext(null);
    workspaceApplied.current = `${renderEpoch}:`;
    const search = new URLSearchParams(location.search);
    ['session', 'workspace', 'targetHost', 'targetCluster'].forEach(key => search.delete(key));
    navigate({ pathname: location.pathname, search: search.toString() ? `?${search}` : '', hash: location.hash });
    setSidebarVisible(false);
  };

  const sessionTitle = maskChatSecrets(admission.detail?.session.title
    || chat.sessions.find(session => session.id === chat.currentSessionId)?.title || t('ai.chat.new_chat'));

  const workspaceCluster = chat.targetTreeData.find(node => node.value === `cluster_${chat.activeWorkspaceClusterId}`);
  const workspaceTitle = resource ? maskChatSecrets(resource.displayName)
    : workspaceCluster ? maskChatSecrets(workspaceCluster.title)
    : activeTargetContext?.status === 'ready' && !targetBlocked
      ? t('workspace.targetContext', { target: maskChatSecrets(activeTargetContext.label), count: chat.selectedTargetIds.length })
      : t('workspace.title');

  const currentSession = chat.sessions.find(session => session.id === chat.currentSessionId);
  const childReadOnly = !!currentSession?.parentSessionId;
  const canSend = () => !contextMutation.current && !childReadOnly && renderEpoch === getSessionEpoch() && !synced.current.resetting && !targetBlocked
    && !resourceBlocked && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const canUseLegacyActions = () => !contextMutation.current && !activeContext?.canRestore && !activeContext?.branchSourceSessionId
    && !resourceScopeLocked && renderEpoch === getSessionEpoch()
    && !synced.current.resetting && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const handleTargetChange = (ids: string[]) => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || resourceScopeLocked) return;
    chat.setSelectedTargetIds(ids);
    setTargetContext(null);
  };

  const canChangeContext = () => canSend() && !!chat.currentSessionId && !chat.loading && !chat.isStreaming && !sessionExecutionActive && !!activeContext;
  const contextActionsDisabled = contextBusy || childReadOnly || !chat.currentSessionId || chat.loading || chat.isStreaming
    || sessionExecutionActive || targetBlocked || resourceBlocked || !activeContext || activeContextError === 'unavailable'
    || (!!routeSessionId && routeSessionId !== chat.currentSessionId);
  const prepareContextAction = (kind: ContextAction['kind'], messageId?: number, boundary?: ChatBranchBoundary) => {
    if (!canChangeContext() || !activeContext) return;
    setContextError(null);
    setContextAction({ sessionId: activeContext.sessionId, epoch: renderEpoch, revision: activeContext.revision,
      kind, messageId, boundary, key: kind === 'fork' ? newIdempotencyKey() : undefined });
  };
  const confirmContextAction = async () => {
    const action = activeContextAction;
    if (!action || !canChangeContext() || contextMutation.current) return;
    contextMutation.current = true;
    contextReadVersion.current++;
    setContextBusy(true);
    const stillCurrent = () => action.epoch === getSessionEpoch() && visibleSession.current === action.sessionId;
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
          const latest = await getChatContext(action.sessionId);
          if (stillCurrent() && latest.code === 200 && latest.data?.sessionId === action.sessionId) setContextState({ epoch: action.epoch, view: latest.data });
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
        setContextState({ epoch: action.epoch, view });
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

  return (
    <div className="ai-chat-container" style={{
      '--workspace-sidebar-width': `${leftWidth}px`,
      '--workspace-info-width': `${rightWidth}px`,
    } as React.CSSProperties}>
      {isMobile ? (
        <Drawer
          placement="left"
          open={sidebarVisible}
          onClose={() => setSidebarVisible(false)}
          width={280}
          styles={{ body: { padding: 0 } }}
        >
          <WorkspaceSidebar
            workspaceStatus={currentWorkspaceStatus?.snapshot}
            workspaceStatusState={currentWorkspaceStatus?.state || 'loading'}
            activeWorkspaceClusterId={chat.activeWorkspaceClusterId}
            onSelectGlobal={handleSelectGlobal}
            targetTreeData={chat.targetTreeData}
            hosts={chat.hosts}
            targetsStatus={chat.targetsStatus}
            onSelectCluster={handleSelectCluster}
            sessions={chat.sessions}
            runningSessionIds={chat.isStreaming && chat.currentSessionId ? [chat.currentSessionId] : []}
            currentSessionId={chat.currentSessionId}
            loadingSessions={chat.loadingSessions}
            onSelectSession={selectSessionFromUi}
            onNewChat={handleNewChat}
            onDeleteSession={chat.handleDeleteSession}
            onUpdateSession={chat.handleUpdateSession}
            workStates={chatWork.states}
            onWorkAction={(id, action) => { void chatWork.act(id, action); }}
          />
        </Drawer>
      ) : (
        <>
        <WorkspaceSidebar
          workspaceStatus={currentWorkspaceStatus?.snapshot}
          workspaceStatusState={currentWorkspaceStatus?.state || 'loading'}
          activeWorkspaceClusterId={chat.activeWorkspaceClusterId}
          onSelectGlobal={handleSelectGlobal}
          targetTreeData={chat.targetTreeData}
          hosts={chat.hosts}
          targetsStatus={chat.targetsStatus}
          onSelectCluster={handleSelectCluster}
          sessions={chat.sessions}
          runningSessionIds={chat.isStreaming && chat.currentSessionId ? [chat.currentSessionId] : []}
          currentSessionId={chat.currentSessionId}
          loadingSessions={chat.loadingSessions}
          onSelectSession={selectSessionFromUi}
          onNewChat={handleNewChat}
          onDeleteSession={chat.handleDeleteSession}
          onUpdateSession={chat.handleUpdateSession}
          workStates={chatWork.states}
          onWorkAction={(id, action) => { void chatWork.act(id, action); }}
        />
        <div className="workspace-resize-handle is-left" role="separator" aria-orientation="vertical"
          aria-label={t('workspace.resizeSidebar', { defaultValue: '调整侧栏宽度' })}
          onPointerDown={startResize('left', leftWidth)} />
        </>
      )}

      <div className="ai-chat-main" style={{ background: chat.token.colorBgLayout }}>
          <header className="workspace-conversation-header" style={{
            borderBottom: `1px solid ${chat.token.colorBorderSecondary}`,
            background: chat.token.colorBgContainer,
          }}>
            {isMobile && (
            <Button
              type="text"
              icon={<HistoryOutlined />}
              aria-label={t('workspace.openSessions')}
              onClick={() => setSidebarVisible(true)}
            />
            )}
            {currentSession?.parentSessionId && (
              <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => handleSelectSession(currentSession.parentSessionId!)}
                aria-label={t('workspace.returnToParent', { defaultValue: '返回父级' })}>
                {t('workspace.returnToParent', { defaultValue: '返回父级' })}
              </Button>
            )}
            <div className="workspace-conversation-titles">
              <div className="workspace-context-title" style={{ color: chat.token.colorTextSecondary }}>{workspaceTitle}</div>
              <h1 className="workspace-conversation-title">{sessionTitle}</h1>
            </div>
            <Dropdown trigger={['click']} placement="bottomRight" menu={{
              items: [
                { key: 'process', icon: <EyeOutlined />, disabled: !chat.currentSessionId || traceLoading,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.viewSessionProcess', { defaultValue: '查看会话过程' })}</strong><small>工具调用、思考与执行记录</small></span> },
                { type: 'divider' as const },
                { key: 'todos', icon: <CheckSquareOutlined />, disabled: !chat.currentSessionId,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.sessionTodos.title', { defaultValue: '本会话任务' })}</strong><small>AI 当前这轮工作的短清单</small></span> },
                { key: 'shell', icon: <CodeOutlined />, disabled: !chat.currentSessionId,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.shellHistory.title', { defaultValue: 'Shell 执行记录' })}</strong><small>本轮 AI 实际执行过的命令与结果</small></span> },
                { key: 'knowledge', icon: <BookOutlined />,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.knowledge.title', { defaultValue: 'AI 项目笔记' })}</strong><small>AI 自动记录笔记、计划和待办；用户只读</small></span> },
                { key: 'goal', icon: <AimOutlined />,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.goal.title', { defaultValue: '会话目标' })}</strong><small>持续推进与完成/受阻状态</small></span> },
                { key: 'review', icon: <FileSearchOutlined />,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.review.title', { defaultValue: '核对结果' })}</strong><small>完成执行后核对证据与任务状态；普通聊天不需要</small></span> },
                { key: 'multirun', icon: <BranchesOutlined />,
                  label: <span className="workspace-menu-label"><strong>{t('workspace.multirun.title', { defaultValue: '多模型分析' })}</strong><small>多 lane 对照与 Fusion</small></span> },
              ],
              onClick: ({ key }) => {
                if (key === 'process') void openSessionTrace();
                else if (key === 'todos') setTodosOpen(true);
                else if (key === 'shell') setShellOpen(true);
                else if (key === 'knowledge') setKnowledgeOpen(true);
                else if (key === 'goal') setGoalOpen(true);
                else if (key === 'review') setReviewOpen(true);
                else if (key === 'multirun') setMultiRunOpen(true);
              },
            }}>
              <Button type="text" icon={<AppstoreOutlined />} style={{ marginInlineStart: 'auto' }}
                aria-label={t('workspace.workspaceMenu', { defaultValue: '工作台' })}
                title={t('workspace.workspaceMenu', { defaultValue: '工作台' })}>
                {!isMobile && t('workspace.workspaceMenu', { defaultValue: '工作台' })}
              </Button>
            </Dropdown>
          </header>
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
        {resourceScopeLocked && (admission.status !== 'bound' || resourceBlocked || !resource?.qualification.executionAvailable) && (
          <Alert
            showIcon
            type={resourceBlocked && admission.status !== 'loading' ? 'warning' : 'info'}
            style={{ margin: '12px 16px 0' }}
            title={t(admission.status === 'loading' ? 'workspace.resourceSessionLoading'
              : admission.status === 'blocked' ? 'workspace.resourceSessionUnavailable'
                : resourceBlocked ? 'workspace.resourceSessionReadOnly' : 'workspace.resourceExecutionUnavailable', {
                  defaultValue: admission.status === 'bound' && !resourceBlocked
                    ? '当前工作空间仅支持对话，暂不可执行操作' : undefined,
                })}
            description={resource ? <>
              <div>{t(`workspace.resourceQualificationReasons.${resource.qualification.reason}`)}</div>
            </> : undefined}
          />
        )}
        {(activeContextError || activeContext?.canRestore || activeContext?.branchSourceSessionId) && <Alert
          type={activeContextError ? 'warning' : 'info'} showIcon style={{ margin: '12px 16px 0' }}
          title={t(activeContextError ? `workspace.context.${activeContextError}` : activeContext?.canRestore ? 'workspace.context.reverted' : 'workspace.context.branched')}
          description={<div style={{ overflowWrap: 'anywhere' }}>{t('workspace.context.externalNotice')}
            {activeContext?.canRestore && <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              <Button disabled={contextActionsDisabled} onClick={() => prepareContextAction('restore')}>
                {t('workspace.context.restore')}
              </Button>
              <Button disabled={contextActionsDisabled} onClick={() => prepareContextAction('commit')}>
                {t('workspace.context.commit')}
              </Button>
            </div>}
          </div>} />}
        <ChatMessages
          contextActionsDisabled={contextActionsDisabled}
          onRevertMessage={messageId => prepareContextAction('revert', messageId)}
          onBranchMessage={(messageId, boundary) => prepareContextAction('fork', messageId, boundary)}
          messages={!chat.loading && !chat.isStreaming && activeContext ? activeContext.activeMessages : chat.messages}
          loading={chat.loading}
          processDataMap={chat.processDataMap}
          streamingContent={chat.streamingContent}
          streamingPlan={chat.streamingPlan}
          streamingStepIndex={chat.streamingStepIndex}
          streamingThinkingLog={chat.streamingThinkingLog}
          streamingAgent={chat.streamingAgent}
          streamingStepDescription={chat.streamingStepDescription}
          streamingToolCalls={chat.streamingToolCalls}
          isStreaming={chat.isStreaming}
          pendingApprovals={mergedApprovals}
          approvalLoading={chat.approvalLoading || sessionApprovals.loading}
          planConfirmationStatus={chat.planConfirmationStatus}
          reviewResult={chat.reviewResult}
          parallelProgress={chat.parallelProgress}
          planConfirmLoading={chat.planConfirmLoading}
          currentSessionId={chat.currentSessionId || ''}
          questionHistory={chatQuestions.history}
          messagesEndRef={chat.messagesEndRef}
          userScrolledUp={chat.userScrolledUp}
          onMessagesScroll={chat.handleMessagesScroll}
          onForceScrollToBottom={chat.forceScrollToBottom}
          onCopyMessage={chat.handleCopyMessage}
          onRetry={(...args) => { if (canSend()) chat.handleRetry(...args); }}
          onSuggestedPrompt={(...args) => { if (canSend()) chat.handleSuggestedPrompt(...args); }}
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
          onReject={(...args) => handleRejectTask(args[0])}
          onConfirmPlan={(...args) => { if (canUseLegacyActions()) chat.handleConfirmPlan(...args); }}
          onRejectPlan={(...args) => { if (canUseLegacyActions()) chat.handleRejectPlan(...args); }}
          checkpointSteps={chat.checkpointSteps}
          onApproveCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleApproveCheckpoint(...args); }}
          onRejectCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleRejectCheckpoint(...args); }}
          checkpointLoading={chat.checkpointLoading}
        />
        <div style={{ padding: '0 16px 8px' }}>
          <ChildSessionsPanel key={chat.currentSessionId} parentSessionId={resourceBlocked ? null : chat.currentSessionId}
            running={chat.isStreaming} workspaceStatus={currentWorkspaceStatus?.snapshot}
            onOpenSession={selectSessionFromUi} />
        </div>

        <ChatQuestionsDock questions={chatQuestions.questions} currentSessionId={chat.currentSessionId}
          answering={chatQuestions.answering} onDecide={chatQuestions.decide} />
        {childReadOnly ? <div className="workspace-input" style={{ padding: 16 }}>
          <span>{t('workspace.childReadOnly', { defaultValue: '子 Agent 会话只读，请在主会话中调整任务。' })}</span>
          <Button danger disabled={!chat.isStreaming} onClick={chat.handleStop} style={{ marginInlineStart: 12 }}>
            {t('workspace.childStop', { defaultValue: '停止子任务' })}
          </Button>
        </div> : <ChatInput
          executionMode={chat.executionMode}
          onExecutionModeChange={mode => {
            if (!canSend() || chat.loading || chat.isStreaming) return;
            chat.setExecutionMode(mode);
          }}
          attachments={chat.attachments}
          attachmentsUploading={chat.attachmentsUploading}
          onAddAttachments={chat.handleAddAttachments}
          onRemoveAttachment={chat.handleRemoveAttachment}
          agentKey={chat.agentKey}
          agentOptions={chat.agentOptions}
          onAgentChange={key => {
            if (key === 'expert' || key === 'operations' || key === 'security') chat.setAgentKey(key);
          }}
          resourceScopeLocked={resourceScopeLocked}
          provider={chat.provider}
          model={chat.model}
          enableTools={chat.enableTools}
          inputValue={chat.inputValue}
          loading={chat.loading || contextBusy || chat.targetPreferencesLoading || targetBlocked || resourceBlocked}
          isStreaming={chat.isStreaming}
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
          onSend={() => { if (canSend()) chat.handleSend(); }}
          onStop={chat.handleStop}
          onKeyDown={(event) => {
            if (canSend()) chat.handleKeyDown(event);
            else if (event.key === 'Enter' && !event.shiftKey) event.preventDefault();
          }}
        />}
      </div>
      <div className="workspace-resize-handle is-right" role="separator" aria-orientation="vertical"
        aria-label={t('workspace.resizeInfo', { defaultValue: '调整信息栏宽度' })}
        onPointerDown={startResize('right', rightWidth)} />
      <SessionInfoPanel
        session={currentSession}
        sessionId={chat.currentSessionId}
        isStreaming={chat.isStreaming}
        toolCalls={chat.streamingToolCalls}
        approvals={sessionApprovals.approvals}
        approvalLoading={sessionApprovals.loading}
        onApprove={handleApproveTask}
        onReject={handleRejectTask}
      />

      <ProjectKnowledgePanel open={knowledgeOpen} onClose={() => setKnowledgeOpen(false)}
        workspaceClusterId={chat.activeWorkspaceClusterId ?? 0} />
      <SessionGoalPanel open={goalOpen} onClose={() => setGoalOpen(false)} sessionId={chat.currentSessionId}
        onRunStarted={() => { if (chat.currentSessionId) chat.handleSelectSession(chat.currentSessionId); }} />
      <ChatReviewPanel open={reviewOpen} onClose={() => setReviewOpen(false)} sessionId={chat.currentSessionId} />
      <SessionShellPanel open={shellOpen} onClose={() => setShellOpen(false)} sessionId={chat.currentSessionId} />
      <SessionTodosPanel open={todosOpen} onClose={() => setTodosOpen(false)} sessionId={chat.currentSessionId} />
      <MultiRunPanel open={multiRunOpen} onClose={() => setMultiRunOpen(false)}
        workspaceClusterId={chat.activeWorkspaceClusterId}
        onOpenSession={sessionId => { setMultiRunOpen(false); selectSessionFromUi(sessionId); }} />

      <ProcessModal
        visible={chat.processModalVisible}
        onClose={() => {
          chat.setProcessModalVisible(false);
          chat.setViewingProcessMsgId(null);
          setTraceProcess(null);
        }}
        processData={traceProcess ?? (chat.viewingProcessMsgId !== null ? chat.processDataMap[chat.viewingProcessMsgId] || null : null)}
      />
      <Modal open={!!activeContextAction} title={t(`workspace.context.${activeContextAction?.kind || 'revert'}Title`)}
        onCancel={() => { if (!contextBusy) setContextAction(null); }} onOk={confirmContextAction}
        confirmLoading={contextBusy} cancelButtonProps={{ disabled: contextBusy }}
        okButtonProps={{ disabled: contextActionsDisabled }} okText={t('workspace.context.confirm')} cancelText={t('common.cancel')}
        closable={!contextBusy} maskClosable={!contextBusy}>
        <p>{t(`workspace.context.${activeContextAction?.kind || 'revert'}Description`)}</p>
        <p>{t('workspace.context.externalNotice')}</p>
        {activeContextError && <Alert showIcon type="error" title={t(`workspace.context.${activeContextError}`)} />}
      </Modal>
    </div>
  );
};

export default AiChat;
