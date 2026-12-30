import { useCallback, useRef, useState, type ComponentRef, type KeyboardEvent, type RefObject } from 'react';
import { Button, Input, Segmented, Select, Tooltip, theme } from 'antd';
import { ArrowUpOutlined, RobotOutlined, StopOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { CHAT_ATTACHMENT_ACCEPT } from '../../../api/chatAttachments';
import type { ReasoningEffort } from '../../../hooks/useAiChat';
import { useWorkspaceModels } from '../../../hooks/useWorkspaceModels';
import { useMediaQuery, useResponsive } from '../../../hooks/useResponsive';
import WorkspaceModelSelect from './WorkspaceModelSelect';
import ComposerApproval, { type ComposerApprovalProps } from './ComposerApproval';
import ComposerAttachments from './ComposerAttachments';
import { ComposerContextMenu, ComposerTags } from './ComposerContext';
import { ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import ComposerTargets from './ComposerTargets';
import { useComposerDraft, type ComposerDraftProps } from './useComposerDraft';
import type { TreeNode } from './types';
import './chat-workspace.css';

const { TextArea } = Input;

interface ChatInputProps extends ComposerDraftProps {
  approval?: ComposerApprovalProps;
  attachmentsUploading?: boolean;
  onAddAttachments?: (files: File[]) => void;
  onRemoveAttachment?: (key: string) => void;
  agentKey?: string;
  agentOptions?: { value: string; label: string; binding?: { provider: string; model: string } }[];
  onAgentChange?: (key: string) => void;
  onExecutionModeChange?: (mode: 'PLAN' | 'BUILD') => void;
  lockedTargetLabel?: string;
  provider: string;
  model: string;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (val: ReasoningEffort) => void;
  canStop?: boolean;
  deliveryPending?: boolean;
  sendBlocked?: boolean;
  steerBlocked?: boolean;
  blockedHint?: string;
  targetTreeData: TreeNode[];
  selectedTargetIds: string[];
  defaultTargetScope?: 'global' | 'cluster';
  onResetTargetSelection?: () => void;
  loadingTargets: boolean;
  inputRef: RefObject<ComponentRef<typeof TextArea> | null>;
  onProviderChange: (val: string) => void;
  onModelChange: (val: string) => void;
  onEnableToolsChange: (val: boolean) => void;
  onSelectedTargetIdsChange: (ids: string[]) => void;
  onSend: () => void;
  onStop: () => void;
  followUpMode?: 'queue' | 'steer';
  onFollowUpModeChange?: (mode: 'queue' | 'steer') => void;
  onKeyDown: (e: KeyboardEvent) => void;
}

function ExecutionMode({ mobile, mode = 'BUILD', disabled, onChange }: {
  mobile: boolean;
  mode?: ChatInputProps['executionMode'];
  disabled: boolean;
  onChange?: ChatInputProps['onExecutionModeChange'];
}) {
  const { t } = useTranslation();
  return <div className="workspace-mode-switch-wrap" role="group" aria-label={t('workspace.executionMode.label')}
    aria-description={t(mode === 'PLAN' ? 'workspace.executionMode.planHint' : 'workspace.executionMode.buildHint')}>
    <Tooltip trigger={['hover', 'focus']} open={mobile ? false : undefined} placement="topLeft"
      title={<div className="workspace-mode-help">
        <div className="workspace-mode-help-item">
          <strong>{t('workspace.executionMode.PLAN')} · {t('workspace.executionMode.readOnly')}</strong>
          <p>{t('workspace.executionMode.planDetail')}</p>
        </div>
        <div className="workspace-mode-help-item">
          <strong>{t('workspace.executionMode.BUILD')} · {t('workspace.executionMode.canExecute')}</strong>
          <p>{t('workspace.executionMode.buildDetail')}</p>
        </div>
      </div>}>
      <Segmented className="workspace-mode-switch" size="small" value={mode} disabled={!onChange || disabled}
        options={[
          { value: 'PLAN', label: t('workspace.executionMode.PLAN') },
          { value: 'BUILD', label: t('workspace.executionMode.BUILD') },
        ]}
        onChange={value => { if (value !== mode) onChange?.(value as 'PLAN' | 'BUILD'); }} />
    </Tooltip>
  </div>;
}

function AgentSelect({ mobile, value, options, onChange }: {
  mobile: boolean;
  value?: string;
  options: NonNullable<ChatInputProps['agentOptions']>;
  onChange: (key: string) => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const title = t('workspace.agent');
  if (!mobile) return <Select aria-label={title} value={value} options={options} onChange={onChange}
    size="small" variant="borderless" popupMatchSelectWidth={false} className="workspace-agent-select" />;
  return <>
    <Button type="text" size="small" icon={<RobotOutlined aria-hidden />} aria-label={title}
      aria-description={options.find(option => option.value === value)?.label}
      aria-haspopup="dialog" aria-expanded={open} onClick={() => setOpen(true)} />
    <ComposerSheet title={title} open={open} onClose={() => setOpen(false)}>
      {options.map(option => (
        <ComposerSheetOption key={option.value} selected={option.value === value}
          onClick={() => { onChange(option.value); setOpen(false); }}>
          {option.label}
        </ComposerSheetOption>
      ))}
    </ComposerSheet>
  </>;
}

export default function ChatInput(props: ChatInputProps) {
  const {
    attachments = [], onAddAttachments, agentKey, agentOptions, onAgentChange, approval,
    chatView = 0, resourceScopeLocked, lockedTargetLabel, selectedTargetIds,
    targetSelectionMode = selectedTargetIds.length ? 'selected' : 'default', defaultTargetScope = 'global',
    inputRef, loading, readOnly = false, blocked, isStreaming, canStop = isStreaming, submitting,
    deliveryPending = false, followUpMode = 'queue', onFollowUpModeChange, steerBlocked = false,
  } = props;
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const shortTouchScreen = useMediaQuery('(pointer: coarse) and (max-height: 500px)');
  const mobile = isMobile || shortTouchScreen;
  const workspaceModels = useWorkspaceModels();
  const draft = useComposerDraft(props);
  const composing = useRef(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const focusInput = useCallback(() => inputRef.current?.focus({ preventScroll: true }), [inputRef]);
  const addFiles = (files: FileList | null) => {
    if (draft.menu.canAttach) onAddAttachments?.(Array.from(files || []));
  };
  const sendDisabled = blocked || props.sendBlocked || deliveryPending || readOnly || loading || submitting
    || (isStreaming && steerBlocked && followUpMode === 'steer') || draft.sendBlocked
    || (!props.inputValue.trim() && !attachments.length) || props.attachmentsUploading
    || attachments.some(item => item.status !== 'ready');
  const handleKeyDown = (event: KeyboardEvent) => {
    if (composing.current || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
    const immediate = event.ctrlKey || event.metaKey;
    if (event.key === 'Enter' && (!event.shiftKey || immediate)
      && (sendDisabled || event.repeat || (isStreaming && steerBlocked && immediate))) {
      event.preventDefault();
      return;
    }
    props.onKeyDown(event);
  };
  const sendLabel = !isStreaming ? t('workspace.sendMessage')
    : followUpMode === 'steer' ? t('workspace.steerMessage') : t('workspace.queueMessage');
  const send = <Button aria-label={sendLabel} title={blocked ? props.blockedHint : isStreaming ? undefined : sendLabel}
    icon={<ArrowUpOutlined />} onClick={() => { if (!composing.current) props.onSend(); }} disabled={sendDisabled}
    shape="circle" loading={deliveryPending} aria-busy={deliveryPending} className="workspace-send-button"
    style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }} />;

  return <div className="ai-chat-input-wrapper workspace-input" style={{ color: token.colorText }}>
    <div className="workspace-composer"
      onDragOver={event => { if (onAddAttachments && event.dataTransfer.types.includes('Files')) event.preventDefault(); }}
      onDrop={event => {
        if (!onAddAttachments || !event.dataTransfer.types.includes('Files')) return;
        event.preventDefault();
        // Picker portals share the React tree but are outside the drop zone.
        if (event.currentTarget.contains(event.target as Node)) addFiles(event.dataTransfer.files);
      }}>
      {onAddAttachments && <input ref={fileInput} type="file" multiple accept={CHAT_ATTACHMENT_ACCEPT} hidden
        aria-label={t('chat.attachments.add')} onChange={event => {
          addFiles(event.target.files);
          event.target.value = '';
        }} />}
      {!!attachments.length && <ComposerAttachments key={chatView} attachments={attachments} onRemove={props.onRemoveAttachment} />}
      <ComposerTags tags={draft.tags} focusInput={focusInput} />
      <TextArea
        ref={inputRef}
        value={draft.body}
        readOnly={readOnly}
        aria-describedby={draft.describedBy}
        onChange={event => draft.edit(event.target.value)}
        onCompositionStart={() => { composing.current = true; }}
        onCompositionEnd={() => { composing.current = false; }}
        onBlur={() => { composing.current = false; }}
        onKeyDown={handleKeyDown}
        placeholder={blocked ? t('workspace.aiBlockedPlaceholder') : t('workspace.inputPlaceholder')}
        aria-label={t('workspace.messageInput')}
        autoSize={{ minRows: mobile ? 1 : 2, maxRows: 8 }}
        variant="borderless"
        className="workspace-textarea"
      />
      <div className="workspace-composer-toolbar">
        <ExecutionMode mobile={mobile} mode={props.executionMode} disabled={loading || isStreaming} onChange={props.onExecutionModeChange} />
        <div className="workspace-composer-options">
          <ComposerContextMenu key={chatView} menu={draft.menu} mobile={mobile} focusInput={focusInput}
            attachments={attachments} upload={onAddAttachments && (() => fileInput.current?.click())} />
          {!!agentOptions?.length && onAgentChange && <AgentSelect mobile={mobile} value={agentKey} options={agentOptions} onChange={onAgentChange} />}
          {(!resourceScopeLocked || props.resourceScopeLoading || lockedTargetLabel) && (
            <ComposerTargets mobile={mobile} locked={resourceScopeLocked} lockedLabel={lockedTargetLabel}
              scope={targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}
              groups={props.targetTreeData} ids={selectedTargetIds} loading={props.loadingTargets}
              onChange={props.onSelectedTargetIdsChange} onReset={props.onResetTargetSelection} />
          )}
          <WorkspaceModelSelect {...workspaceModels} mobile={mobile}
            agentBinding={agentOptions?.find(option => option.value === agentKey)?.binding}
            provider={props.provider === 'default' ? '' : props.provider} model={props.model}
            reasoningEffort={props.reasoningEffort} onReasoningEffortChange={props.onReasoningEffortChange}
            onChange={(provider, model) => {
              // Changing provider clears the model. Apply the exact selection afterwards.
              props.onProviderChange(provider || 'default');
              props.onModelChange(model);
            }} />
          {approval && <ComposerApproval key={`${chatView}:${approval.sessionId ?? ''}`} {...approval}
            mobile={mobile} allowMcp={draft.allowExtensions} />}
        </div>
        <div className="workspace-composer-actions">
          {isStreaming && !submitting && onFollowUpModeChange && (
            <Segmented className="workspace-followup-mode" size="small" value={followUpMode} disabled={deliveryPending}
              aria-label={t('workspace.followUpMode')}
              options={[
                { value: 'queue', label: t('workspace.followUpQueue') },
                { value: 'steer', label: t('workspace.followUpSteer'), disabled: steerBlocked },
              ]}
              onChange={value => onFollowUpModeChange(value as 'queue' | 'steer')} />
          )}
          {!isStreaming ? send : !submitting && <Tooltip open={mobile ? false : undefined}
            title={t(followUpMode === 'steer' ? 'workspace.steerMessageHint' : 'workspace.queueMessageHint')}>
            {send}
          </Tooltip>}
          {isStreaming && canStop && <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')}
            icon={<StopOutlined />} onClick={props.onStop} shape="circle" />}
        </div>
      </div>
    </div>
  </div>;
}
