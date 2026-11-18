import React, { useId, useRef, useState } from 'react';
import { Input, Select, TreeSelect, Button, Tooltip, Modal, Dropdown, Popover, Segmented, theme } from 'antd';
import { ArrowUpOutlined, StopOutlined, ApartmentOutlined, InfoCircleOutlined, PaperClipOutlined, CloseOutlined, LoadingOutlined, RobotOutlined, QuestionCircleOutlined } from '@ant-design/icons';
import { CHAT_ATTACHMENT_ACCEPT } from '../../../api/chatAttachments';
import type { PendingChatAttachment } from '../../../api/chatAttachments';
import type { AiChatAttachment } from '../../../types';
import AttachmentPreview from '../../../components/conversation/AttachmentPreview';
import { useTranslation } from 'react-i18next';
import { useWorkspaceModels } from '../../../hooks/useWorkspaceModels';
import { useResponsive } from '../../../hooks/useResponsive';
import WorkspaceModelSelect from './WorkspaceModelSelect';
import type { TreeNode } from './types';
import './chat-workspace.css';

const { TextArea } = Input;

interface ChatInputProps {
  attachments?: PendingChatAttachment[];
  attachmentsUploading?: boolean;
  onAddAttachments?: (files: File[]) => void;
  onRemoveAttachment?: (key: string) => void;
  agentKey?: string;
  agentOptions?: { value: string; label: string }[];
  onAgentChange?: (key: string) => void;
  executionMode?: 'PLAN' | 'BUILD';
  onExecutionModeChange?: (mode: 'PLAN' | 'BUILD') => void;
  resourceScopeLocked?: boolean;
  provider: string;
  model: string;
  enableTools: boolean;
  inputValue: string;
  loading: boolean;
  isStreaming: boolean;
  targetTreeData: TreeNode[];
  selectedTargetIds: string[];
  targetSelectionMode?: 'default' | 'explicit-empty' | 'selected';
  defaultTargetScope?: 'global' | 'cluster';
  onResetTargetSelection?: () => void;
  loadingTargets: boolean;
  inputRef: React.RefObject<React.ComponentRef<typeof TextArea> | null>;
  onProviderChange: (val: string) => void;
  onModelChange: (val: string) => void;
  onEnableToolsChange: (val: boolean) => void;
  onInputChange: (val: string) => void;
  onSelectedTargetIdsChange: (ids: string[]) => void;
  onSend: () => void;
  onStop: () => void;
  followUpMode?: 'queue' | 'steer';
  onFollowUpModeChange?: (mode: 'queue' | 'steer') => void;
  onKeyDown: (e: React.KeyboardEvent) => void;
}

const ChatInput: React.FC<ChatInputProps> = ({
  attachments = [], attachmentsUploading = false, onAddAttachments, onRemoveAttachment,
  agentKey, agentOptions, onAgentChange,
  executionMode = 'BUILD', onExecutionModeChange,
  resourceScopeLocked = false,
  provider, model, inputValue, loading, isStreaming,
  targetTreeData, selectedTargetIds, loadingTargets, inputRef,
  targetSelectionMode = selectedTargetIds.length ? 'selected' : 'default', defaultTargetScope = 'global',
  onResetTargetSelection,
  onProviderChange, onModelChange,
  onInputChange, onSelectedTargetIdsChange, onSend, onStop, onKeyDown,
  followUpMode = 'queue', onFollowUpModeChange,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const modeHelpId = useId();
  const [targetsOpen, setTargetsOpen] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [preview, setPreview] = useState<AiChatAttachment | null>(null);
  const previewAttachment = preview && attachments.some(item => item.attachment?.id === preview.id) ? preview : null;
  const hasReadyAttachment = attachments.some(item => item.status === 'ready');
  const sendDisabled = (!inputValue.trim() && !hasReadyAttachment) || loading || attachmentsUploading || attachments.some(item => item.status !== 'ready');
  const hasImageAttachment = attachments.some(item => item.attachment?.mediaType?.startsWith('image/'));
  const workspaceModels = useWorkspaceModels();

  return (
    <div className="ai-chat-input-wrapper workspace-input" style={{ color: token.colorText }}>
      <div className="workspace-composer"
        onDragOver={event => { if (onAddAttachments && event.dataTransfer.types.includes('Files')) event.preventDefault(); }}
        onDrop={event => {
          if (!onAddAttachments || !event.dataTransfer.types.includes('Files')) return;
          event.preventDefault();
          if (!loading && !isStreaming) onAddAttachments(Array.from(event.dataTransfer.files));
        }}>
        {onAddAttachments && <input ref={fileInputRef} type="file" multiple accept={CHAT_ATTACHMENT_ACCEPT} hidden
          aria-label={t('chat.attachments.add')} onChange={event => {
            onAddAttachments(Array.from(event.target.files || []));
            event.target.value = '';
          }} />}
        {attachments.length > 0 && <div aria-live="polite" style={{ display: 'flex', flexWrap: 'wrap', gap: 8, padding: 8 }}>
          {attachments.map(item => <div key={item.key} style={{ border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, padding: 4, maxWidth: '100%' }}>
            <Button type="text" size="small" disabled={item.status !== 'ready'}
              icon={item.status === 'uploading' ? <LoadingOutlined /> : <PaperClipOutlined />}
              onClick={() => setPreview(item.attachment || null)}>{item.name}</Button>
            <span style={{ color: item.status === 'failed' ? token.colorError : token.colorTextSecondary }}>
              {t(`chat.attachments.${item.error || item.status}`)}
            </span>
            <Button type="text" size="small" icon={<CloseOutlined />} aria-label={t('chat.attachments.remove', { name: item.name })}
              onClick={() => onRemoveAttachment?.(item.key)} />
          </div>)}
          <div style={{ width: '100%', color: token.colorTextSecondary }}>{t('chat.attachments.taskRequired')}</div>
          {hasImageAttachment && <div className="workspace-attachment-hint">
            {t('chat.attachments.imageModelHint', { defaultValue: '图片会作为视觉输入发送，当前模型需要支持图像；PDF 和文本附件会提取文字内容。' })}
          </div>}
        </div>}
        <TextArea
          ref={inputRef}
          value={inputValue}
          onChange={(e) => onInputChange(e.target.value)}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.shiftKey && sendDisabled) { event.preventDefault(); return; }
            onKeyDown(event);
          }}
          placeholder={t('workspace.inputPlaceholder', { defaultValue: '描述你的目标，或从一个问题开始…' })}
          aria-label={t('workspace.messageInput', { defaultValue: '消息输入' })}
          autoSize={{ minRows: isMobile ? 1 : 2, maxRows: 8 }}
          variant="borderless"
          className="workspace-textarea"
        />
        <div className="workspace-composer-toolbar">
          <div className="workspace-composer-options">
            <div className="workspace-mode-switch-wrap" role="group" aria-label={t('workspace.executionMode.label')}>
              <Segmented
                className="workspace-mode-switch"
                size="small"
                value={executionMode}
                disabled={!onExecutionModeChange || loading || isStreaming}
                options={[
                  { value: 'PLAN', label: t('workspace.executionMode.PLAN') },
                  { value: 'BUILD', label: t('workspace.executionMode.BUILD') },
                ]}
                onChange={value => {
                  const mode = value as 'PLAN' | 'BUILD';
                  if (mode !== executionMode) onExecutionModeChange?.(mode);
                }}
              />
              <Popover
                trigger={['click', 'hover']}
                placement="topLeft"
                title={t('workspace.executionMode.helpTitle', { defaultValue: 'Plan 与 Build 的区别' })}
                content={<div id={modeHelpId} className="workspace-mode-help">
                  <div className="workspace-mode-help-item">
                    <strong>{t('workspace.executionMode.PLAN')} · {t('workspace.executionMode.readOnly', { defaultValue: '只读' })}</strong>
                    <p>{t('workspace.executionMode.planDetail', { defaultValue: '只读分析：可查询主机、监控、任务、脚本、集群、审计等平台信息，也可检索知识和网络；不能执行 Shell、创建任务、变更主机或委派执行。' })}</p>
                  </div>
                  <div className="workspace-mode-help-item">
                    <strong>{t('workspace.executionMode.BUILD')} · {t('workspace.executionMode.canExecute', { defaultValue: '可执行' })}</strong>
                    <p>{t('workspace.executionMode.buildDetail', { defaultValue: '可执行 Shell、创建任务和变更主机；中高风险操作仍需人工确认，审批通过后才会执行。' })}</p>
                  </div>
                </div>}
              >
                <Button type="text" size="small" className="workspace-mode-help-button"
                  icon={<QuestionCircleOutlined />} aria-label={t('workspace.executionMode.help', { defaultValue: '查看 Plan 与 Build 的区别' })} />
              </Popover>
            </div>
            {onAddAttachments && <Tooltip title={t('chat.attachments.help')}>
              <Button type="text" size="small" icon={<PaperClipOutlined />} aria-label={t('chat.attachments.add')}
                disabled={loading || isStreaming || attachments.length >= 6} onClick={() => fileInputRef.current?.click()} />
            </Tooltip>}
            {!!agentOptions?.length && onAgentChange && (isMobile
              ? <Dropdown trigger={['click']} menu={{
                  items: agentOptions.map(option => ({ key: option.value, label: option.label })),
                  selectedKeys: agentKey ? [agentKey] : [],
                  onClick: ({ key }) => onAgentChange(key),
                }}>
                <Button type="text" size="small" icon={<RobotOutlined />}
                  aria-label={t('workspace.agent', { defaultValue: 'Agent' })}
                  title={t('workspace.agent', { defaultValue: 'Agent' })} />
              </Dropdown>
              : <Select
                aria-label={t('workspace.agent', { defaultValue: 'Agent' })}
                value={agentKey} options={agentOptions} onChange={onAgentChange}
                size="small" variant="borderless" style={{ minWidth: 100, maxWidth: 160 }}
              />)}
            {!resourceScopeLocked && <Tooltip title={t(`workspace.targetScope.${targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}`, { count: selectedTargetIds.length })}>
              <Button type="text" size="small" icon={<ApartmentOutlined />} className="workspace-scope-summary"
                aria-label={t('workspace.chooseTargets')} onClick={() => setTargetsOpen(true)}>
                <span className="workspace-scope-label">{targetSelectionMode === 'default'
                  ? t(`workspace.targetScope.${defaultTargetScope}`)
                  : t(`workspace.targetScope.${targetSelectionMode}`, { count: selectedTargetIds.length })}</span>
              </Button>
            </Tooltip>}
            <WorkspaceModelSelect {...workspaceModels}
              provider={provider === 'default' ? '' : provider} model={model}
              onChange={(nextProvider, nextModel) => {
                // The chat hook uses "default" as its inheritance sentinel and clears
                // the model when changing provider. Set the exact model afterwards.
                onProviderChange(nextProvider || 'default');
                onModelChange(nextModel);
              }}
            />
            <Tooltip title={t('workspace.displayMaskHint', { defaultValue: '常见凭据仅在消息展示中遮罩；输入与发送内容保持原样。' })}>
              <Button type="text" size="small" className="workspace-info-button" icon={<InfoCircleOutlined />} aria-label={t('workspace.displayMaskHint', { defaultValue: '常见凭据仅在消息展示中遮罩；输入与发送内容保持原样。' })} />
            </Tooltip>
          </div>
          <div className="workspace-composer-actions">
            {isStreaming && onFollowUpModeChange && (
              <Segmented className="workspace-followup-mode" size="small" value={followUpMode}
                aria-label={t('workspace.followUpMode', { defaultValue: '消息发送方式' })}
                options={[
                  { value: 'queue', label: t('workspace.followUpQueue', { defaultValue: '排队' }) },
                  { value: 'steer', label: t('workspace.followUpSteer', { defaultValue: '立即' }) },
                ]}
                onChange={value => onFollowUpModeChange(value as 'queue' | 'steer')} />
            )}
            {isStreaming ? (
              <>
                <Tooltip title={followUpMode === 'steer'
                  ? t('workspace.steerMessageHint', { defaultValue: '立即发送到当前任务，在下一轮模型调用时生效' })
                  : t('workspace.queueMessageHint', { defaultValue: '排队发送，当前任务结束后自动发送' })}>
                  <Button
                    aria-label={followUpMode === 'steer'
                      ? t('workspace.steerMessage', { defaultValue: '立即发送' })
                      : t('workspace.queueMessage', { defaultValue: '排队发送' })}
                    icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                    className="workspace-send-button"
                    style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
                  />
                </Tooltip>
                <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')} icon={<StopOutlined />} onClick={onStop} shape="circle" />
              </>
            ) : (
              <Button
                aria-label={t('workspace.sendMessage', { defaultValue: '发送消息' })}
                title={t('workspace.sendMessage', { defaultValue: '发送消息' })}
                icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                className="workspace-send-button"
                style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
              />
            )}
          </div>
        </div>
      </div>
      <AttachmentPreview attachment={previewAttachment} onClose={() => setPreview(null)} />
      {!resourceScopeLocked && <Modal
        title={t('workspace.chooseTargets')}
        open={targetsOpen} onCancel={() => setTargetsOpen(false)}
        onOk={() => setTargetsOpen(false)}
        cancelButtonProps={{ style: { display: 'none' } }}
      >
        <TreeSelect
          aria-label={t('chat.selectTargets')}
          treeData={targetTreeData} value={selectedTargetIds} onChange={onSelectedTargetIdsChange}
          treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
          placeholder={t('chat.selectTargets')} style={{ width: '100%' }}
          allowClear loading={loadingTargets} treeDefaultExpandAll
          showSearch treeNodeFilterProp="title"
        />
        <p>{t(`workspace.targetScope.${targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}`, { count: selectedTargetIds.length })}</p>
        <div style={{ display: 'flex', gap: 12, alignItems: 'center', flexWrap: 'wrap' }}>
          <Button onClick={() => onSelectedTargetIdsChange([])}>{t('workspace.targetScope.clear')}</Button>
          <Button onClick={onResetTargetSelection}>{t('workspace.targetScope.reset')}</Button>
        </div>
      </Modal>}
    </div>
  );
};

export default ChatInput;
