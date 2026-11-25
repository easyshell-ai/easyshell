import React, { useId, useRef, useState } from 'react';
import { Input, Select, TreeSelect, Button, Tooltip, Dropdown, Popover, Segmented, Switch, Checkbox, Tag, Modal, theme } from 'antd';
import { ArrowUpOutlined, StopOutlined, ApartmentOutlined, PaperClipOutlined, CloseOutlined, LoadingOutlined, RobotOutlined, QuestionCircleOutlined, DownOutlined, SafetyCertificateOutlined, SettingOutlined } from '@ant-design/icons';
import type { ReasoningEffort } from '../../../hooks/useAiChat';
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

export type AutoApproveRiskLevel = 'LOW' | 'MEDIUM' | 'HIGH';

export interface AutoApprovePolicy {
  enabled: boolean;
  levels: AutoApproveRiskLevel[];
  /** FRONTEND runs only while this page is open; BACKEND is persisted and executed by the server. */
  mode: 'frontend' | 'backend';
}

const ALL_AUTO_APPROVE_LEVELS: AutoApproveRiskLevel[] = ['LOW', 'MEDIUM', 'HIGH'];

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
  resourceScopeLoading?: boolean;
  provider: string;
  model: string;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (val: ReasoningEffort) => void;
  autoApprove?: AutoApprovePolicy;
  onAutoApproveChange?: (next: AutoApprovePolicy) => void;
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
  resourceScopeLocked = false, resourceScopeLoading = false,
  provider, model, reasoningEffort = '', onReasoningEffortChange,
  autoApprove, onAutoApproveChange,
  inputValue, loading, isStreaming,
  targetTreeData, selectedTargetIds, loadingTargets, inputRef,
  targetSelectionMode = selectedTargetIds.length ? 'selected' : 'default', defaultTargetScope = 'global',
  onResetTargetSelection,
  onProviderChange, onModelChange,
  onInputChange, onSelectedTargetIdsChange, onSend, onStop, onKeyDown,
  followUpMode = 'queue', onFollowUpModeChange,
}) => {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const isZh = (i18n?.language || 'zh-CN').toLowerCase().startsWith('zh');
  const { isMobile } = useResponsive();
  const modeHelpId = useId();
  const [targetsOpen, setTargetsOpen] = useState(false);
  const [autoApproveOpen, setAutoApproveOpen] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [preview, setPreview] = useState<AiChatAttachment | null>(null);
  const previewAttachment = preview && attachments.some(item => item.attachment?.id === preview.id) ? preview : null;
  const hasReadyAttachment = attachments.some(item => item.status === 'ready');
  const sendDisabled = (!inputValue.trim() && !hasReadyAttachment) || loading || attachmentsUploading || attachments.some(item => item.status !== 'ready');
  const hasImageAttachment = attachments.some(item => item.attachment?.mediaType?.startsWith('image/'));
  const workspaceModels = useWorkspaceModels();

  const riskLevelItems: Array<{ level: AutoApproveRiskLevel; label: string; short: string; desc: string; tagColor: string }> = [
    {
      level: 'LOW',
      label: isZh ? '低风险' : 'Low risk',
      short: isZh ? '低' : 'L',
      desc: isZh ? '只读查询类命令（后台默认直接执行）' : 'Read-only checks (auto-run by default)',
      tagColor: 'success',
    },
    {
      level: 'MEDIUM',
      label: isZh ? '中风险' : 'Medium risk',
      short: isZh ? '中' : 'M',
      desc: isZh ? '常规变更或未归类命令' : 'State changes or unclassified commands',
      tagColor: 'warning',
    },
    {
      level: 'HIGH',
      label: isZh ? '高风险' : 'High risk',
      short: isZh ? '高' : 'H',
      desc: isZh ? '破坏性或敏感系统操作，请谨慎开启' : 'Destructive or sensitive operations',
      tagColor: 'error',
    },
  ];

  const autoApproveLevels = autoApprove?.levels ?? [];
  const autoApproveTone = !autoApprove?.enabled || autoApproveLevels.length === 0
    ? 'off'
    : autoApproveLevels.includes('HIGH')
      ? 'high'
      : autoApproveLevels.includes('MEDIUM')
        ? 'medium'
        : 'low';
  const autoApproveSummary = autoApprove?.enabled && autoApproveLevels.length > 0
    ? `${isZh ? '自动' : 'Auto'}·${autoApprove.mode === 'backend' ? (isZh ? '后台' : 'Server') : (isZh ? '前台' : 'Page')}·${riskLevelItems.filter(i => autoApproveLevels.includes(i.level)).map(i => i.short).join('/')}`
    : (isZh ? '手动审批' : 'Manual');

  const toggleRiskLevel = (level: AutoApproveRiskLevel, checked: boolean) => {
    if (!onAutoApproveChange || !autoApprove) return;
    const nextLevels = checked
      ? ALL_AUTO_APPROVE_LEVELS.filter(item => item === level || autoApprove.levels.includes(item))
      : autoApprove.levels.filter(item => item !== level);
    onAutoApproveChange({ ...autoApprove, levels: nextLevels });
  };

  const requestModeChange = (mode: 'frontend' | 'backend') => {
    if (!onAutoApproveChange || !autoApprove || mode === autoApprove.mode) return;
    if (mode === 'frontend') {
      onAutoApproveChange({ ...autoApprove, mode, enabled: autoApprove.enabled });
      return;
    }
    Modal.confirm({
      title: isZh ? '开启后台自动审批？' : 'Enable server-side auto-approve?',
      content: isZh
        ? '后台自动审批由服务端执行，即使关闭页面、退出浏览器也会继续。勾选 HIGH 时，高风险命令可能在无人查看时被执行。只对开启后的新审批生效；封禁命令仍会硬拦截。'
        : 'Server-side auto-approve continues after you close this page or browser. If HIGH is selected, destructive commands may run without anyone watching. It applies only to new approvals; BANNED commands remain blocked.',
      okText: isZh ? '确认开启后台审批' : 'Enable server auto-approve',
      cancelText: isZh ? '取消' : 'Cancel',
      okButtonProps: { danger: true },
      onOk: () => onAutoApproveChange({ ...autoApprove, mode: 'backend', enabled: true }),
    });
  };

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
            {t('chat.attachments.imageModelHint')}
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
          placeholder={t('workspace.inputPlaceholder')}
          aria-label={t('workspace.messageInput')}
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
                title={t('workspace.executionMode.helpTitle')}
                content={<div id={modeHelpId} className="workspace-mode-help">
                  <div className="workspace-mode-help-item">
                    <strong>{t('workspace.executionMode.PLAN')} · {t('workspace.executionMode.readOnly')}</strong>
                    <p>{t('workspace.executionMode.planDetail')}</p>
                  </div>
                  <div className="workspace-mode-help-item">
                    <strong>{t('workspace.executionMode.BUILD')} · {t('workspace.executionMode.canExecute')}</strong>
                    <p>{t('workspace.executionMode.buildDetail')}</p>
                  </div>
                </div>}
              >
                <Button type="text" size="small" className="workspace-mode-help-button"
                  icon={<QuestionCircleOutlined />} aria-label={t('workspace.executionMode.help')} />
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
                size="small" variant="borderless" popupMatchSelectWidth={false}
                className="workspace-agent-select"
              />)}
            {(!resourceScopeLocked || resourceScopeLoading) && (
              <Popover
                trigger="click"
                placement="topLeft"
                arrow={false}
                open={!resourceScopeLocked && targetsOpen}
                onOpenChange={nextOpen => { if (!resourceScopeLocked) setTargetsOpen(nextOpen); }}
                content={
                  <div className="workspace-targets-popover">
                    <div className="workspace-targets-popover-title">{t('workspace.chooseTargets')}</div>
                    <TreeSelect
                      aria-label={t('chat.selectTargets')}
                      treeData={targetTreeData} value={selectedTargetIds} onChange={onSelectedTargetIdsChange}
                      treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
                      placeholder={t('chat.selectTargets')} style={{ width: '100%' }}
                      allowClear loading={loadingTargets} treeDefaultExpandAll
                      showSearch treeNodeFilterProp="title"
                    />
                    <p className="workspace-targets-popover-note">
                      {t(`workspace.targetScope.${targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}`, { count: selectedTargetIds.length })}
                    </p>
                    <div className="workspace-targets-popover-actions">
                      <Button size="small" onClick={() => onSelectedTargetIdsChange([])}>
                        {t('workspace.targetScope.clear')}
                      </Button>
                      {onResetTargetSelection && (
                        <Button size="small" type="link" onClick={onResetTargetSelection}>
                          {t('workspace.targetScope.reset')}
                        </Button>
                      )}
                      <Button size="small" type="primary" style={{ marginLeft: 'auto' }} onClick={() => setTargetsOpen(false)}>
                        {t('common.confirm')}
                      </Button>
                    </div>
                  </div>
                }
              >
                <button
                  type="button"
                  className="workspace-codex-trigger workspace-scope-summary"
                  aria-label={t('workspace.chooseTargets')}
                  aria-expanded={!resourceScopeLocked && targetsOpen}
                  disabled={resourceScopeLocked}
                  title={t(`workspace.targetScope.${targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}`, { count: selectedTargetIds.length })}
                >
                  <ApartmentOutlined />
                  <span className="workspace-scope-label">{targetSelectionMode === 'default'
                    ? t(`workspace.targetScope.${defaultTargetScope}`)
                    : t(`workspace.targetScope.${targetSelectionMode}`, { count: selectedTargetIds.length })}</span>
                  <DownOutlined className="workspace-codex-chevron" />
                </button>
              </Popover>
            )}
            <WorkspaceModelSelect {...workspaceModels}
              provider={provider === 'default' ? '' : provider} model={model}
              reasoningEffort={reasoningEffort}
              onReasoningEffortChange={onReasoningEffortChange}
              onChange={(nextProvider, nextModel) => {
                // The chat hook uses "default" as its inheritance sentinel and clears
                // the model when changing provider. Set the exact model afterwards.
                onProviderChange(nextProvider || 'default');
                onModelChange(nextModel);
              }}
            />
            {autoApprove && onAutoApproveChange && (
              <Popover
                trigger="click"
                placement="topLeft"
                arrow={false}
                open={autoApproveOpen}
                onOpenChange={setAutoApproveOpen}
                content={
                  <div className="workspace-auto-approve-popover">
                    <div className="workspace-auto-approve-header">
                      <span className="workspace-auto-approve-title">
                        <SafetyCertificateOutlined />
                        <span>{t('workspace.autoApprove.title', { defaultValue: isZh ? '自动审批' : 'Auto-approve' })}</span>
                      </span>
                      <Switch
                        size="small"
                        aria-label={t('workspace.autoApprove.toggle', { defaultValue: isZh ? '开启自动审批' : 'Enable auto-approve' })}
                        checked={autoApprove.enabled}
                        onChange={enabled => onAutoApproveChange({ ...autoApprove, enabled })}
                      />
                    </div>
                    <p className="workspace-auto-approve-hint">
                      {autoApprove.mode === 'backend'
                        ? (isZh
                          ? '后台模式：服务端会继续处理开启后的新审批，关闭页面也会执行。'
                          : 'Server mode: the backend keeps handling new approvals after you leave this page.')
                        : (isZh
                          ? '前台模式：仅当前页面打开时自动确认；离开或关闭页面后立即停止。'
                          : 'Page mode: auto-confirms only while this page is open; leaving or closing stops it.')}
                    </p>
                    <Segmented
                      block
                      size="small"
                      className="workspace-auto-approve-mode"
                      value={autoApprove.mode}
                      onChange={value => requestModeChange(value as 'frontend' | 'backend')}
                      options={[
                        { value: 'frontend', label: isZh ? '仅当前页面' : 'This page' },
                        { value: 'backend', label: isZh ? '后台持续' : 'Server' },
                      ]}
                    />
                    <div className={`workspace-auto-approve-levels${autoApprove.enabled ? '' : ' is-disabled'}`}>
                      {riskLevelItems.map(item => (
                        <label key={item.level} className="workspace-auto-approve-row">
                          <Checkbox
                            checked={autoApprove.levels.includes(item.level)}
                            disabled={!autoApprove.enabled}
                            onChange={e => toggleRiskLevel(item.level, e.target.checked)}
                          />
                          <span className="workspace-auto-approve-row-text">
                            <span className="workspace-auto-approve-row-head">
                              <span>{item.label}</span>
                              <Tag color={item.tagColor} style={{ margin: 0, fontSize: 10, lineHeight: '16px', paddingInline: 5 }}>
                                {item.level}
                              </Tag>
                            </span>
                            <span className="workspace-auto-approve-row-desc">{item.desc}</span>
                          </span>
                        </label>
                      ))}
                    </div>
                    <div className="workspace-auto-approve-footer">
                      <span className="workspace-auto-approve-banned-note">
                        {isZh
                          ? '封禁命令 (BANNED) 始终硬拦截，不可自动审批。'
                          : 'BANNED commands are always blocked.'}
                      </span>
                      <Button
                        type="link"
                        size="small"
                        icon={<SettingOutlined />}
                        className="workspace-auto-approve-settings-btn"
                        onClick={() => window.open('/system/risk', '_blank', 'noopener,noreferrer')}
                      >
                        {t('workspace.autoApprove.openRiskSettings', { defaultValue: isZh ? '风险规则设置' : 'Risk rules' })}
                      </Button>
                    </div>
                  </div>
                }
              >
                <button
                  type="button"
                  className="workspace-codex-trigger workspace-auto-approve-trigger"
                  aria-label={t('workspace.autoApprove.title', { defaultValue: isZh ? '自动审批' : 'Auto-approve' })}
                  aria-expanded={autoApproveOpen}
                  data-tone={autoApproveTone}
                >
                  <SafetyCertificateOutlined />
                  <span>{autoApproveSummary}</span>
                  <DownOutlined className="workspace-codex-chevron" />
                </button>
              </Popover>
            )}
          </div>
          <div className="workspace-composer-actions">
            {isStreaming && onFollowUpModeChange && (
              <Segmented className="workspace-followup-mode" size="small" value={followUpMode}
                aria-label={t('workspace.followUpMode')}
                options={[
                  { value: 'queue', label: t('workspace.followUpQueue') },
                  { value: 'steer', label: t('workspace.followUpSteer') },
                ]}
                onChange={value => onFollowUpModeChange(value as 'queue' | 'steer')} />
            )}
            {isStreaming ? (
              <>
                <Tooltip title={followUpMode === 'steer'
                  ? t('workspace.steerMessageHint')
                  : t('workspace.queueMessageHint')}>
                  <Button
                    aria-label={followUpMode === 'steer'
                      ? t('workspace.steerMessage')
                      : t('workspace.queueMessage')}
                    icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                    className="workspace-send-button"
                    style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
                  />
                </Tooltip>
                <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')} icon={<StopOutlined />} onClick={onStop} shape="circle" />
              </>
            ) : (
              <Button
                aria-label={t('workspace.sendMessage')}
                title={t('workspace.sendMessage')}
                icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                className="workspace-send-button"
                style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
              />
            )}
          </div>
        </div>
      </div>
      <AttachmentPreview attachment={previewAttachment} onClose={() => setPreview(null)} />
    </div>
  );
};

export default ChatInput;
