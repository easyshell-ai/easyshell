import React, { useEffect, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { Alert, Drawer, Button } from 'antd';
import { HistoryOutlined } from '@ant-design/icons';
import { useAiChat } from '../../../hooks/useAiChat';
import { useResponsive } from '../../../hooks/useResponsive';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import ChatSidebar from './ChatSidebar';
import ChatMessages from './ChatMessages';
import ChatInput from './ChatInput';
import ProcessModal from './ProcessModal';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { useResourceSessionAdmission } from './useResourceSessionAdmission';

const AiChat: React.FC = () => {
  const { t } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const renderEpoch = getSessionEpoch();
  const routeSessionId = new URLSearchParams(location.search).get('session') || null;
  const admission = useResourceSessionAdmission(routeSessionId, location.key, renderEpoch);
  const chat = useAiChat({ resourceSession: admission });
  const resourceScopeLocked = admission.status !== 'legacy';
  const resourceBlocked = !admission.conversationAvailable;
  const resource = admission.detail?.resourceAgent;
  const { isMobile } = useResponsive();
  const [sidebarVisible, setSidebarVisible] = useState(false);
  const [targetContext, setTargetContext] = useState<{
    epoch: number; status: 'loading' | 'ready' | 'invalid' | 'error'; label: string;
  } | null>(null);
  const targetRequest = useRef<{ key: string; epoch: number; started: boolean; finished: boolean } | null>(null);
  const targetParams = new URLSearchParams(location.search);
  const hasTargetQuery = targetParams.has('targetHost') || targetParams.has('targetCluster');
  const activeTargetContext = targetContext?.epoch === renderEpoch ? targetContext : null;
  const validSelectedTargets = chat.selectedTargetIds.length > 0 && chat.selectedTargetIds.every(
    id => chat.hosts.some(host => host.id === id),
  );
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
    if (id) search.set('session', id);
    else search.delete('session');
    const nextSearch = search.toString();
    navigate({ pathname: location.pathname, search: nextSearch ? `?${nextSearch}` : '', hash: location.hash }, { replace });
  };

  useEffect(() => subscribeSessionEpoch(() => {
    // Clear the old account's locator before any new-epoch render can read it.
    synced.current = { locationKey: location.key, sessionId: null, resetting: true };
    pendingSelection.current = null;
    targetRequest.current = null;
    setTargetContext(null);
    const search = new URLSearchParams(location.search);
    search.delete('session');
    search.delete('targetHost');
    search.delete('targetCluster');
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

  const handleNewChat = () => {
    if (renderEpoch !== getSessionEpoch() || synced.current.resetting) return;
    setTargetContext(null);
    if (new URLSearchParams(location.search).has('session') || hasTargetQuery) navigateToSession(null);
    else chat.handleNewChat();
    setSidebarVisible(false);
  };

  const canSend = () => renderEpoch === getSessionEpoch() && !synced.current.resetting && !targetBlocked
    && !resourceBlocked && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const canUseLegacyActions = () => !resourceScopeLocked && renderEpoch === getSessionEpoch()
    && !synced.current.resetting && (!routeSessionId || chat.currentSessionId === routeSessionId);
  const handleTargetChange = (ids: string[]) => {
    if (renderEpoch !== getSessionEpoch() || hasTargetQuery || resourceScopeLocked) return;
    chat.setSelectedTargetIds(ids);
    if (activeTargetContext) {
      const valid = chat.targetsStatus === 'ready' && ids.length > 0 && ids.every(id => chat.hosts.some(host => host.id === id));
      setTargetContext({ epoch: renderEpoch, status: valid ? 'ready' : 'invalid', label: t('workspace.targetSelection', { count: ids.length }) });
    }
  };

  return (
    <div className="ai-chat-container">
      {isMobile ? (
        <Drawer
          placement="left"
          open={sidebarVisible}
          onClose={() => setSidebarVisible(false)}
          width={280}
          styles={{ body: { padding: 0 } }}
        >
          <ChatSidebar
            sessions={chat.sessions}
            currentSessionId={chat.currentSessionId}
            loadingSessions={chat.loadingSessions}
            onSelectSession={handleSelectSession}
            onNewChat={handleNewChat}
            onDeleteSession={chat.handleDeleteSession}
          />
        </Drawer>
      ) : (
        <ChatSidebar
          sessions={chat.sessions}
          currentSessionId={chat.currentSessionId}
          loadingSessions={chat.loadingSessions}
          onSelectSession={handleSelectSession}
          onNewChat={handleNewChat}
          onDeleteSession={chat.handleDeleteSession}
        />
      )}

      <div className="ai-chat-main" style={{ background: chat.token.colorBgLayout }}>
        {isMobile && (
          <div className="ai-chat-mobile-header" style={{
            padding: '8px 16px',
            borderBottom: `1px solid ${chat.token.colorBorderSecondary}`,
            display: 'flex',
            alignItems: 'center',
            gap: 12,
            background: chat.token.colorBgContainer,
          }}>
            <Button
              type="text"
              icon={<HistoryOutlined />}
              aria-label={t('workspace.openSessions')}
              onClick={() => setSidebarVisible(true)}
            />
            <span style={{ 
              fontSize: 14, 
              fontWeight: 500,
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
            }}>
              {maskChatSecrets(chat.sessions.find(s => s.id === chat.currentSessionId)?.title || t('workspace.title'))}
            </span>
          </div>
        )}
        {(hasTargetQuery || activeTargetContext) && (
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
        {resourceScopeLocked && (
          <Alert
            showIcon
            type={resourceBlocked && admission.status !== 'loading' ? 'warning' : 'info'}
            style={{ margin: '12px 16px 0' }}
            title={t(admission.status === 'loading' ? 'workspace.resourceSessionLoading'
              : admission.status === 'blocked' ? 'workspace.resourceSessionUnavailable'
                : 'workspace.resourceSessionIdentity', {
              name: maskChatSecrets(resource?.displayName || ''),
              type: resource?.resourceType || '',
              id: resource?.resourceId || '',
              generation: resource?.resourceGeneration ?? '',
            })}
            description={resource ? <>
              <div>{t('workspace.resourceSessionQualification', {
                conversation: t(resource.qualification.conversationAvailable ? 'workspace.resourceAvailable' : 'workspace.resourceUnavailable'),
                execution: t(resource.qualification.executionAvailable ? 'workspace.resourceAvailable' : 'workspace.resourceUnavailable'),
                history: t(resource.qualification.historyReadable ? 'workspace.resourceAvailable' : 'workspace.resourceUnavailable'),
              })}</div>
              <div>{t(`workspace.resourceQualificationReasons.${resource.qualification.reason}`)}</div>
              {!admission.conversationAvailable && <div>{t('workspace.resourceSessionReadOnly')}</div>}
            </> : undefined}
          />
        )}
        <ChatMessages
          messages={chat.messages}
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
          pendingApprovals={chat.pendingApprovals}
          approvalLoading={chat.approvalLoading}
          planConfirmationStatus={chat.planConfirmationStatus}
          reviewResult={chat.reviewResult}
          parallelProgress={chat.parallelProgress}
          planConfirmLoading={chat.planConfirmLoading}
          currentSessionId={chat.currentSessionId || ''}
          messagesEndRef={chat.messagesEndRef}
          userScrolledUp={chat.userScrolledUp}
          onMessagesScroll={chat.handleMessagesScroll}
          onForceScrollToBottom={chat.forceScrollToBottom}
          onCopyMessage={chat.handleCopyMessage}
          onRetry={(...args) => { if (canSend()) chat.handleRetry(...args); }}
          onSuggestedPrompt={(...args) => { if (canSend()) chat.handleSuggestedPrompt(...args); }}
          onViewProcess={(msgId) => {
            chat.setViewingProcessMsgId(msgId);
            chat.setProcessModalVisible(true);
          }}
          onApprove={(...args) => { if (canUseLegacyActions()) chat.handleApprove(...args); }}
          onReject={(...args) => { if (canUseLegacyActions()) chat.handleReject(...args); }}
          onConfirmPlan={(...args) => { if (canUseLegacyActions()) chat.handleConfirmPlan(...args); }}
          onRejectPlan={(...args) => { if (canUseLegacyActions()) chat.handleRejectPlan(...args); }}
          checkpointSteps={chat.checkpointSteps}
          onApproveCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleApproveCheckpoint(...args); }}
          onRejectCheckpoint={(...args) => { if (canUseLegacyActions()) chat.handleRejectCheckpoint(...args); }}
          checkpointLoading={chat.checkpointLoading}
        />

        <ChatInput
          resourceScopeLocked={resourceScopeLocked}
          provider={chat.provider}
          model={chat.model}
          enableTools={chat.enableTools}
          inputValue={chat.inputValue}
          loading={chat.loading || targetBlocked || resourceBlocked}
          isStreaming={chat.isStreaming}
          targetTreeData={resourceScopeLocked ? [] : chat.targetTreeData}
          selectedTargetIds={resourceScopeLocked ? [] : chat.selectedTargetIds}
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
        />
      </div>

      <ProcessModal
        visible={chat.processModalVisible}
        onClose={() => {
          chat.setProcessModalVisible(false);
          chat.setViewingProcessMsgId(null);
        }}
        processData={chat.viewingProcessMsgId !== null ? chat.processDataMap[chat.viewingProcessMsgId] || null : null}
      />
    </div>
  );
};

export default AiChat;
