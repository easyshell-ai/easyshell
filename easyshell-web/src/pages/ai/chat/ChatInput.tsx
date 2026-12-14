import React, { useEffect, useRef, useState } from 'react';
import { Alert, Input, Select, TreeSelect, Button, Tooltip, Dropdown, Segmented, Switch, Checkbox, Tag, Modal, theme, Space, Typography, Spin } from 'antd';
import { ArrowUpOutlined, StopOutlined, ApartmentOutlined, PaperClipOutlined, CloseOutlined, LoadingOutlined, RobotOutlined, DownOutlined, SafetyCertificateOutlined, SettingOutlined, PlusOutlined, ApiOutlined, BookOutlined, SearchOutlined } from '@ant-design/icons';
import type { ReasoningEffort } from '../../../hooks/useAiChat';
import { CHAT_ATTACHMENT_ACCEPT } from '../../../api/chatAttachments';
import type { PendingChatAttachment } from '../../../api/chatAttachments';
import type { AiChatAttachment } from '../../../types';
import { getChatMcpConnections, getExtensions } from '../../../api/extensions';
import { getKnowledgeBases } from '../../../api/customKnowledge';
import AttachmentPreview from '../../../components/conversation/AttachmentPreview';
import { useTranslation } from 'react-i18next';
import { useWorkspaceModels } from '../../../hooks/useWorkspaceModels';
import { useMediaQuery, useResponsive } from '../../../hooks/useResponsive';
import WorkspaceModelSelect from './WorkspaceModelSelect';
import McpAutoApprovalSwitch from './McpAutoApprovalSwitch';
import { ComposerPopup, ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import MobileTargetChooser from './MobileTargetChooser';
import type { TreeNode } from './types';
import { requestSettings } from '../../../utils/settingsNavigation';
import { composeResourceDraft, splitDraftResources, type ComposerResource } from '../../../utils/chatResources';
import {
  ALL_AUTO_APPROVE_LEVELS,
  type AutoApprovePolicy,
  type AutoApproveRiskLevel,
} from '../../../hooks/useAutoApprovePolicy';
import './chat-workspace.css';

const { TextArea } = Input;

export type { AutoApprovePolicy, AutoApproveRiskLevel } from '../../../hooks/useAutoApprovePolicy';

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
  extensionsAllowed?: boolean;
  provider: string;
  model: string;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (val: ReasoningEffort) => void;
  autoApprove?: AutoApprovePolicy;
  onAutoApproveChange?: (next: AutoApprovePolicy) => void;
  enableTools: boolean;
  inputValue: string;
  loading: boolean;
  readOnly?: boolean;
  isStreaming: boolean;
  submitting?: boolean;
  /** AI is explicitly unavailable (disabled or no chat model); the parent shows why. */
  blocked?: boolean;
  blockedHint?: string;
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
  resourceScopeLocked = false, resourceScopeLoading = false, extensionsAllowed = true,
  provider, model, reasoningEffort = '', onReasoningEffortChange,
  autoApprove, onAutoApproveChange,
  inputValue, enableTools, loading, readOnly = false, isStreaming, submitting = false, blocked = false, blockedHint,
  targetTreeData, selectedTargetIds, loadingTargets, inputRef,
  targetSelectionMode = selectedTargetIds.length ? 'selected' : 'default', defaultTargetScope = 'global',
  onResetTargetSelection,
  onProviderChange, onModelChange,
  onInputChange, onSelectedTargetIdsChange, onSend, onStop, onKeyDown,
  followUpMode = 'queue', onFollowUpModeChange,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile: narrowScreen } = useResponsive();
  const shortTouchScreen = useMediaQuery('(pointer: coarse) and (max-height: 500px)');
  const isMobile = narrowScreen || shortTouchScreen;
  const [targetsOpen, setTargetsOpen] = useState(false);
  const [autoApproveOpen, setAutoApproveOpen] = useState(false);
  const [agentPickerOpen, setAgentPickerOpen] = useState(false);
  const [resourceMenuOpen, setResourceMenuOpen] = useState(false);
  const [resourcePicker, setResourcePicker] = useState<ComposerResource | null>(null);
  const [resourceOptions, setResourceOptions] = useState<{ value: string; label: string }[]>([]);
  const [resourceLabels, setResourceLabels] = useState<Record<string, string>>({});
  const [resourcesLoading, setResourcesLoading] = useState(false);
  const [resourcesError, setResourcesError] = useState(false);
  const [selectedResourceId, setSelectedResourceId] = useState<string>();
  const [resourceSearch, setResourceSearch] = useState('');
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [preview, setPreview] = useState<AiChatAttachment | null>(null);
  const previewAttachment = preview && attachments.some(item => item.attachment?.id === preview.id) ? preview : null;
  const hasReadyAttachment = attachments.some(item => item.status === 'ready');
  const draft = splitDraftResources(inputValue);
  const canSelectExtensions = extensionsAllowed && !resourceScopeLocked && executionMode === 'BUILD';
  const canSelectKnowledge = !resourceScopeLocked && targetSelectionMode !== 'explicit-empty'
    && (enableTools || executionMode === 'PLAN');
  const unavailableSelection = [...draft.selected.keys()].some(kind => kind === 'knowledge'
    ? !canSelectKnowledge : !canSelectExtensions || (kind === 'mcp' && !enableTools));
  const sendDisabled = blocked || readOnly || (!inputValue.trim() && !hasReadyAttachment)
    || (draft.selected.size > 0 && !draft.body.trim())
    || unavailableSelection || loading || attachmentsUploading || attachments.some(item => item.status !== 'ready');
  const hasImageAttachment = attachments.some(item => item.attachment?.mediaType?.startsWith('image/'));
  const workspaceModels = useWorkspaceModels();

  useEffect(() => {
    if (!resourcePicker) return;
    let active = true;
    const load = async () => {
      const response = resourcePicker === 'knowledge' ? await getKnowledgeBases()
        : resourcePicker === 'mcp' ? await getChatMcpConnections() : await getExtensions();
      if (response.code !== 200 || !response.data) throw new Error('Resources unavailable');
      return response.data.filter(item => (!('enabled' in item) || item.enabled)
        && (!('kind' in item) || item.kind === 'SKILL'))
        .map(item => ({ value: item.id, label: item.name }));
    };
    void load().then(options => { if (active) setResourceOptions(options); })
      .catch(() => { if (active) setResourcesError(true); })
      .finally(() => { if (active) setResourcesLoading(false); });
    return () => { active = false; };
  }, [resourcePicker]);

  const closeResourcePicker = () => {
    setResourcePicker(null);
    setSelectedResourceId(undefined);
  };

  const canSelectResource = (kind: ComposerResource) => !blocked && !loading && !isStreaming
    && (kind === 'knowledge' ? canSelectKnowledge : canSelectExtensions && (kind === 'skill' || enableTools));

  const openResourcePicker = (kind: ComposerResource) => {
    if (!canSelectResource(kind)) return;
    setResourceMenuOpen(false);
    setResourcePicker(kind);
    setResourcesLoading(true);
    setResourcesError(false);
    setResourceOptions([]);
    setSelectedResourceId(undefined);
    setResourceSearch('');
  };

  const useSelectedResource = () => {
    if (!selectedResourceId || !resourcePicker || !canSelectResource(resourcePicker)) return;
    const selected = new Map(draft.selected);
    selected.set(resourcePicker, selectedResourceId);
    const option = resourceOptions.find(item => item.value === selectedResourceId);
    if (!option) return;
    setResourceLabels(current => ({ ...current, [selectedResourceId]: option.label }));
    onInputChange(composeResourceDraft(selected, draft.body));
    closeResourcePicker();
  };

  const removeSelectedResource = (kind: ComposerResource) => {
    const selected = new Map(draft.selected);
    selected.delete(kind);
    onInputChange(composeResourceDraft(selected, draft.body));
  };

  const selectedResourceTags = (['mcp', 'skill', 'knowledge'] as const)
    .filter(kind => draft.selected.has(kind))
    .map(kind => ({ kind, label: resourceLabels[draft.selected.get(kind)!] || t(`workspace.composer.use${kind === 'mcp' ? 'Mcp' : kind === 'skill' ? 'Skill' : 'Knowledge'}`) }));

  const resourceTitle = resourcePicker === 'mcp' ? t('workspace.composer.useMcp')
    : resourcePicker === 'skill' ? t('workspace.composer.useSkill') : t('workspace.composer.useKnowledge');
  const attachmentItem = { key: 'attachment', icon: <PaperClipOutlined aria-hidden />,
    label: t('workspace.composer.upload'), disabled: attachments.length >= 6 };
  const resourceMenu: { key: ComposerResource; icon: React.ReactNode; label: string; disabled: boolean }[] = [
    { key: 'mcp', icon: <ApiOutlined aria-hidden />, label: t('workspace.composer.useMcp'), disabled: !canSelectResource('mcp') },
    { key: 'skill', icon: <RobotOutlined aria-hidden />, label: t('workspace.composer.useSkill'), disabled: !canSelectResource('skill') },
    { key: 'knowledge', icon: <BookOutlined aria-hidden />, label: t('workspace.composer.useKnowledge'), disabled: !canSelectResource('knowledge') },
  ];
  const chooseAttachment = () => {
    setResourceMenuOpen(false);
    fileInputRef.current?.click();
  };
  const resourceHint = resourcePicker === 'mcp' ? t('workspace.composer.mcpApprovalHint')
    : resourcePicker === 'skill' ? t('workspace.composer.skillHint') : t('workspace.composer.knowledgeHint');
  const cannotConfirmResource = resourcesLoading || resourcesError || !selectedResourceId
    || !resourcePicker || !canSelectResource(resourcePicker);
  const filteredResources = resourceOptions.filter(option => option.label.toLowerCase().includes(resourceSearch.trim().toLowerCase()));
  const targetSummary = (
    <p className="workspace-targets-popover-note">
      {t(`workspace.targetScope.${targetSelectionMode === 'default' ? defaultTargetScope : targetSelectionMode}`, { count: selectedTargetIds.length })}
    </p>
  );

  const riskLevelItems: Array<{ level: AutoApproveRiskLevel; label: string; short: string; desc: string; tagColor: string }> = [
    {
      level: 'LOW',
      label: t('workspace.autoApprove.risk.low.label'),
      short: t('workspace.autoApprove.risk.low.short'),
      desc: t('workspace.autoApprove.risk.low.desc'),
      tagColor: 'success',
    },
    {
      level: 'MEDIUM',
      label: t('workspace.autoApprove.risk.medium.label'),
      short: t('workspace.autoApprove.risk.medium.short'),
      desc: t('workspace.autoApprove.risk.medium.desc'),
      tagColor: 'warning',
    },
    {
      level: 'HIGH',
      label: t('workspace.autoApprove.risk.high.label'),
      short: t('workspace.autoApprove.risk.high.short'),
      desc: t('workspace.autoApprove.risk.high.desc'),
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
    ? `${t('workspace.autoApprove.summaryAuto')}·${autoApprove.mode === 'backend' ? t('workspace.autoApprove.modeServerShort') : t('workspace.autoApprove.modePageShort')}·${riskLevelItems.filter(i => autoApproveLevels.includes(i.level)).map(i => i.short).join('/')}`
    : t('workspace.autoApprove.summaryManual');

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
      title: t('workspace.autoApprove.serverConfirmTitle'),
      content: t('workspace.autoApprove.serverConfirmContent'),
      centered: isMobile,
      okText: t('workspace.autoApprove.serverConfirmOk'),
      cancelText: t('common.cancel'),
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
        {selectedResourceTags.length > 0 && <div className="workspace-composer-resource-tags">
          {selectedResourceTags.map(resource => <Tag key={resource.kind} closable={{ 'aria-label': t('common.remove') + ': ' + resource.label }}
            onClose={() => removeSelectedResource(resource.kind)}>{resource.label}</Tag>)}
        </div>}
        {unavailableSelection && <div className="workspace-attachment-hint">{t('workspace.composer.unavailableSelection')}</div>}
        <TextArea
          ref={inputRef}
          value={draft.body}
          readOnly={readOnly}
          onChange={(e) => onInputChange(composeResourceDraft(draft.selected, e.target.value))}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.shiftKey && sendDisabled) { event.preventDefault(); return; }
            onKeyDown(event);
          }}
          placeholder={blocked ? t('workspace.aiBlockedPlaceholder') : t('workspace.inputPlaceholder')}
          aria-label={t('workspace.messageInput')}
          autoSize={{ minRows: isMobile ? 1 : 2, maxRows: 8 }}
          variant="borderless"
          className="workspace-textarea"
        />
        <div className="workspace-composer-toolbar">
          <div className="workspace-mode-switch-wrap" role="group" aria-label={t('workspace.executionMode.label')}
            aria-description={t(executionMode === 'PLAN' ? 'workspace.executionMode.planHint' : 'workspace.executionMode.buildHint')}>
            <Tooltip
              trigger={['hover', 'focus']}
              open={isMobile ? false : undefined}
              placement="topLeft"
              title={<div className="workspace-mode-help">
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
            </Tooltip>
          </div>
          <div className="workspace-composer-options">
            {isMobile ? (
              <Button type="text" size="small" icon={<PlusOutlined aria-hidden />} aria-label={t('workspace.composer.addContext')}
                aria-expanded={resourceMenuOpen || !!resourcePicker} aria-haspopup="dialog" disabled={loading || isStreaming}
                onClick={() => setResourceMenuOpen(true)} />
            ) : (
              <Dropdown trigger={['click']} placement="topLeft" open={resourceMenuOpen && !loading && !isStreaming}
                onOpenChange={setResourceMenuOpen} menu={{
                  items: onAddAttachments ? [attachmentItem, ...resourceMenu] : resourceMenu,
                  onClick: ({ key }) => {
                    if (key === 'attachment') chooseAttachment();
                    else if (key === 'mcp' || key === 'skill' || key === 'knowledge') openResourcePicker(key);
                  },
                }}>
                <Button type="text" size="small" icon={<PlusOutlined aria-hidden />} aria-label={t('workspace.composer.addContext')}
                  aria-expanded={resourceMenuOpen && !loading && !isStreaming} aria-haspopup="menu" disabled={loading || isStreaming} />
              </Dropdown>
            )}
            {!!agentOptions?.length && onAgentChange && (isMobile
              ? <>
                <Button type="text" size="small" icon={<RobotOutlined aria-hidden />} aria-label={t('workspace.agent')}
                  aria-description={agentOptions.find(option => option.value === agentKey)?.label}
                  aria-haspopup="dialog" aria-expanded={agentPickerOpen} onClick={() => setAgentPickerOpen(true)} />
                <ComposerSheet title={t('workspace.agent')} open={agentPickerOpen} onClose={() => setAgentPickerOpen(false)}>
                  {agentOptions.map(option => (
                    <ComposerSheetOption key={option.value} selected={option.value === agentKey}
                      onClick={() => { onAgentChange(option.value); setAgentPickerOpen(false); }}>
                      {option.label}
                    </ComposerSheetOption>
                  ))}
                </ComposerSheet>
              </>
              : <Select
                aria-label={t('workspace.agent')}
                value={agentKey} options={agentOptions} onChange={onAgentChange}
                size="small" variant="borderless" popupMatchSelectWidth={false}
                className="workspace-agent-select"
              />)}
            {(!resourceScopeLocked || resourceScopeLoading) && (
              <ComposerPopup
                mobile={isMobile}
                title={t('workspace.chooseTargets')}
                open={!resourceScopeLocked && targetsOpen}
                onOpenChange={nextOpen => { if (!resourceScopeLocked) setTargetsOpen(nextOpen); }}
                content={
                  <div className="workspace-targets-popover">
                     {!isMobile && <div className="workspace-targets-popover-title">{t('workspace.chooseTargets')}</div>}
                     {isMobile && targetSummary}
                     {isMobile ? (
                       <MobileTargetChooser groups={targetTreeData} ids={selectedTargetIds} onChange={onSelectedTargetIdsChange} loading={loadingTargets} />
                     ) : <TreeSelect
                      aria-label={t('chat.selectTargets')}
                      treeData={targetTreeData} value={selectedTargetIds} onChange={onSelectedTargetIdsChange}
                      treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
                      placeholder={t('chat.selectTargets')} style={{ width: '100%' }}
                      allowClear loading={loadingTargets} treeDefaultExpandAll
                      showSearch treeNodeFilterProp="title"
                     />}
                     {!isMobile && targetSummary}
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
              </ComposerPopup>
            )}
            <WorkspaceModelSelect {...workspaceModels}
              mobile={isMobile}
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
              <ComposerPopup
                mobile={isMobile}
                title={t('workspace.autoApprove.title')}
                open={autoApproveOpen}
                onOpenChange={setAutoApproveOpen}
                content={
                  <div className="workspace-auto-approve-popover">
                    <div className="workspace-auto-approve-header">
                      <span className="workspace-auto-approve-title">
                         {!isMobile && <SafetyCertificateOutlined />}
                         <span>{t(isMobile ? 'workspace.autoApprove.toggle' : 'workspace.autoApprove.title')}</span>
                      </span>
                      <Switch
                        size="small"
                        aria-label={t('workspace.autoApprove.toggle')}
                        checked={autoApprove.enabled}
                        onChange={enabled => onAutoApproveChange({ ...autoApprove, enabled })}
                      />
                    </div>
                    <p className="workspace-auto-approve-hint">
                      {autoApprove.mode === 'backend'
                        ? t('workspace.autoApprove.hintServer')
                        : t('workspace.autoApprove.hintPage')}
                    </p>
                    <Segmented
                      block
                      size="small"
                      className="workspace-auto-approve-mode"
                      value={autoApprove.mode}
                      onChange={value => requestModeChange(value as 'frontend' | 'backend')}
                      options={[
                        { value: 'frontend', label: t('workspace.autoApprove.modePage') },
                        { value: 'backend', label: t('workspace.autoApprove.modeServer') },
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
                               {!isMobile && <Tag color={item.tagColor} style={{ margin: 0, fontSize: 12, lineHeight: '20px', paddingInline: 6 }}>
                                 {item.level}
                               </Tag>}
                            </span>
                            <span className="workspace-auto-approve-row-desc">{item.desc}</span>
                          </span>
                        </label>
                      ))}
                    </div>
                    {autoApproveOpen && !resourceScopeLocked && executionMode === 'BUILD' && <McpAutoApprovalSwitch />}
                    <div className="workspace-auto-approve-footer">
                      <span className="workspace-auto-approve-banned-note">
                        {t('workspace.autoApprove.bannedNote')}
                      </span>
                      <Button
                        type="link"
                        size="small"
                        icon={<SettingOutlined />}
                        className="workspace-auto-approve-settings-btn"
                         onClick={() => { setAutoApproveOpen(false); requestSettings('security'); }}
                      >
                        {t('workspace.autoApprove.openRiskSettings')}
                      </Button>
                    </div>
                  </div>
                }
              >
                <button
                  type="button"
                  className="workspace-codex-trigger workspace-auto-approve-trigger"
                  aria-label={t('workspace.autoApprove.title')}
                  aria-description={autoApproveSummary}
                  aria-expanded={autoApproveOpen}
                  data-tone={autoApproveTone}
                >
                  <SafetyCertificateOutlined />
                  <span>{autoApproveSummary}</span>
                  <DownOutlined className="workspace-codex-chevron" />
                </button>
              </ComposerPopup>
            )}
          </div>
          <div className="workspace-composer-actions">
            {isStreaming && !submitting && onFollowUpModeChange && (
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
                 {!submitting && <Tooltip open={isMobile ? false : undefined} title={followUpMode === 'steer'
                  ? t('workspace.steerMessageHint')
                  : t('workspace.queueMessageHint')}>
                  <Button
                    aria-label={followUpMode === 'steer'
                      ? t('workspace.steerMessage')
                      : t('workspace.queueMessage')}
                    title={blocked ? blockedHint : undefined}
                    icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                    className="workspace-send-button"
                    style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
                  />
                 </Tooltip>}
                <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')} icon={<StopOutlined />} onClick={onStop} shape="circle" />
              </>
            ) : (
              <Button
                aria-label={t('workspace.sendMessage')}
                title={blocked ? blockedHint : t('workspace.sendMessage')}
                icon={<ArrowUpOutlined />} onClick={onSend} disabled={sendDisabled} shape="circle"
                className="workspace-send-button"
                style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
              />
            )}
          </div>
        </div>
      </div>
      {isMobile ? (
        <ComposerSheet title={resourcePicker ? resourceTitle : t('workspace.composer.addContext')}
          open={!!resourcePicker || (resourceMenuOpen && !loading && !isStreaming)}
          onClose={() => { setResourceMenuOpen(false); closeResourcePicker(); }}
          footer={resourcePicker && <Button type="primary" block disabled={cannotConfirmResource} onClick={useSelectedResource}>
            {t('common.confirm')}
          </Button>}
        >
          {resourcePicker ? <>
            <p className="workspace-composer-sheet-note">{resourceHint}</p>
            {resourcesError ? <Alert type="error" title={t('workspace.composer.loadFailed')} /> : <>
              <Input className="workspace-composer-sheet-search" aria-label={t('workspace.composer.selectResource')}
                prefix={<SearchOutlined aria-hidden />} placeholder={t('workspace.composer.selectResource')}
                value={resourceSearch} onChange={event => setResourceSearch(event.target.value)} allowClear />
              {resourcesLoading ? <Spin /> : filteredResources.map(option => (
                <ComposerSheetOption key={option.value} selected={option.value === selectedResourceId}
                  onClick={() => setSelectedResourceId(option.value)}>
                  {option.label}
                </ComposerSheetOption>
              ))}
              {!resourcesLoading && !filteredResources.length && (
                <p className="workspace-composer-sheet-note">{t('workspace.composer.noResources')}</p>
              )}
            </>}
          </> : <>
            {onAddAttachments && (
              <ComposerSheetOption icon={attachmentItem.icon} disabled={attachmentItem.disabled} onClick={chooseAttachment}>
                {attachmentItem.label}
              </ComposerSheetOption>
            )}
            {resourceMenu.map(item => (
              <ComposerSheetOption key={item.key} icon={item.icon} disabled={item.disabled} onClick={() => openResourcePicker(item.key)}>
                {item.label}
              </ComposerSheetOption>
            ))}
          </>}
        </ComposerSheet>
      ) : <Modal open={!!resourcePicker} title={resourceTitle} onCancel={closeResourcePicker}
        onOk={useSelectedResource} okText={t('common.confirm')} cancelText={t('common.cancel')}
        okButtonProps={{ disabled: cannotConfirmResource }} destroyOnHidden>
        <Space orientation="vertical" size={8} style={{ width: '100%' }}>
          <Typography.Text type="secondary">{resourceHint}</Typography.Text>
          {resourcesError
            ? <Typography.Text type="danger">{t('workspace.composer.loadFailed')}</Typography.Text>
            : <Select aria-label={t('workspace.composer.selectResource')} showSearch optionFilterProp="label"
                style={{ width: '100%' }} loading={resourcesLoading} disabled={resourcesLoading}
                value={selectedResourceId} options={resourceOptions} onChange={setSelectedResourceId}
                placeholder={t('workspace.composer.selectResource')} notFoundContent={t('workspace.composer.noResources')} />}
        </Space>
      </Modal>}
      <AttachmentPreview attachment={previewAttachment} onClose={() => setPreview(null)} />
    </div>
  );
};

export default ChatInput;
