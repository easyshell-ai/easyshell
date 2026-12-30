import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { Alert, Input, Select, TreeSelect, Button, Tooltip, Dropdown, Segmented, Switch, Checkbox, Tag, Modal, theme, Space, Typography, Spin } from 'antd';
import type { RefSelectProps } from 'antd';
import { ArrowUpOutlined, StopOutlined, ApartmentOutlined, PaperClipOutlined, CloseOutlined, LoadingOutlined, RobotOutlined, DownOutlined, SafetyCertificateOutlined, SettingOutlined, PlusOutlined, ApiOutlined, BookOutlined, SearchOutlined, GlobalOutlined, FileSearchOutlined } from '@ant-design/icons';
import type { ReasoningEffort } from '../../../hooks/useAiChat';
import { FolderOpenOutlined } from '@ant-design/icons';
import { CHAT_ATTACHMENT_ACCEPT, MAX_CHAT_ATTACHMENTS, type LibraryUpload, type PendingChatAttachment } from '../../../api/chatAttachments';
import libraryLabels from '../../../i18n/attachmentLibrary.json';
import approvalLabels from '../../../i18n/approvalScope.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import AttachmentLibrary from '../../../components/conversation/AttachmentLibrary';
import type { AiChatAttachment } from '../../../types';
import { getChatMcpConnections, getChatSkills } from '../../../api/extensions';
import { getKnowledgeBases } from '../../../api/customKnowledge';
import { getAvailableConnectors, isConnectorSelection, isQueryToken, MAX_CONNECTOR_QUERY_IDS, validConnectorQuery } from '../../../api/availableConnectors';
import { chatConnectorLabels } from '../../../i18n/chatConnectors';
import AttachmentPreview from '../../../components/conversation/AttachmentPreview';
import { extractionSummary, imageReady } from '../../../components/conversation/attachmentExtraction';
import { useTranslation } from 'react-i18next';
import { useWorkspaceModels } from '../../../hooks/useWorkspaceModels';
import { useMediaQuery, useResponsive } from '../../../hooks/useResponsive';
import WorkspaceModelSelect from './WorkspaceModelSelect';
import McpAutoApprovalSwitch from './McpAutoApprovalSwitch';
import { ComposerPopup, ComposerSheet, ComposerSheetOption } from './ComposerSheet';
import ReferencePicker, { referencePickerLabels } from './ReferencePicker';
import MobileTargetChooser from './MobileTargetChooser';
import type { TreeNode } from './types';
import { requestSettings } from '../../../utils/settingsNavigation';
import {
  composeResourceDraft, hasResourceDirective, isReferenceValue, splitDraftResources, type ComposerResource, type ReferenceKind,
} from '../../../utils/chatResources';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import {
  ALL_AUTO_APPROVE_LEVELS,
  type AutoApprovePolicy,
  type AutoApproveRiskLevel,
} from '../../../hooks/useAutoApprovePolicy';
import './chat-workspace.css';

const { TextArea } = Input;

type ResourceKind = Exclude<ComposerResource, ReferenceKind> | 'connector' | 'reference' | 'library';
type ResourceOption = { value: string; label: string; selection?: string; queryIds?: string[] };
type SourceLabel = { view: number; id: string; name: string };
type PinnedSource = SourceLabel & { queryIds: readonly string[] };

function DesktopTargetChooser({ groups, ids, onChange, loading }: React.ComponentProps<typeof MobileTargetChooser>) {
  const { t } = useTranslation();
  // TreeSelect has one namespace across the entire tree. A host may occur
  // in several groups, and its opaque ID may itself be a group name.
  const { treeData, members } = React.useMemo(() => {
    const members = new Map<string, string[]>();
    const treeData = groups.map(group => {
      const hosts = group.children ?? [];
      members.set(group.key, hosts.map(host => host.value));
      const children = hosts.map(host => {
        members.set(host.key, [host.value]);
        return { ...host, value: host.key };
      });
      return { ...group, value: group.key, children, disabled: !children.length };
    });
    return { treeData, members };
  }, [groups]);
  const selected = new Set(ids);
  const checked = groups.flatMap(group => (group.children ?? []).filter(host => selected.has(host.value)).map(host => host.key));
  return <TreeSelect
    aria-label={t('chat.selectTargets')}
    treeData={treeData} value={checked}
    onChange={(values, _labels, info) => {
      if (info.triggerValue == null && !values.length) return onChange([]);
      const targets = members.get(String(info.triggerValue));
      if (!targets?.length || info.checked == null) return;
      const next = new Set(selected);
      for (const id of targets) {
        if (info.checked) next.add(id);
        else next.delete(id);
      }
      onChange([...next]);
    }}
    treeCheckable showCheckedStrategy={TreeSelect.SHOW_CHILD}
    placeholder={t('chat.selectTargets')} style={{ width: '100%' }}
    allowClear loading={loading} treeDefaultExpandAll
    showSearch treeNodeFilterProp="title"
  />;
}

export type { AutoApprovePolicy, AutoApproveRiskLevel } from '../../../hooks/useAutoApprovePolicy';

interface ChatInputProps {
  attachments?: PendingChatAttachment[];
  attachmentsUploading?: boolean;
  onAddAttachments?: (files: File[]) => void;
  onReuseAttachments?: (files: LibraryUpload[]) => void;
  onRemoveAttachment?: (key: string) => void;
  agentKey?: string;
  agentOptions?: { value: string; label: string; binding?: { provider: string; model: string } }[];
  onAgentChange?: (key: string) => void;
  executionMode?: 'PLAN' | 'BUILD';
  onExecutionModeChange?: (mode: 'PLAN' | 'BUILD') => void;
  resourceScopeLocked?: boolean;
  resourceScopeLoading?: boolean;
  extensionsAllowed?: boolean;
  chatView?: number;
  connectorDisabled?: boolean;
  connectorId?: string;
  connectorQueryIds?: readonly string[];
  onConnectorChange?: (id?: string, queryIds?: readonly string[]) => void;
  provider: string;
  model: string;
  reasoningEffort?: ReasoningEffort;
  onReasoningEffortChange?: (val: ReasoningEffort) => void;
  autoApprove?: AutoApprovePolicy;
  planApproval?: React.ReactNode;
  onAutoApproveChange?: (next: AutoApprovePolicy) => void;
  autoApproveSaving?: boolean;
  retryApprovalLoad?: () => void;
  approvalSessionId?: string | null;
  enableTools: boolean;
  inputValue: string;
  loading: boolean;
  readOnly?: boolean;
  isStreaming: boolean;
  canStop?: boolean;
  deliveryPending?: boolean;
  sendBlocked?: boolean;
  steerBlocked?: boolean;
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
  attachments = [], attachmentsUploading = false, onAddAttachments, onReuseAttachments, onRemoveAttachment,
  agentKey, agentOptions, onAgentChange,
  executionMode = 'BUILD', onExecutionModeChange,
  resourceScopeLocked = false, resourceScopeLoading = false, extensionsAllowed = true,
  chatView = 0, connectorDisabled = false, connectorId, connectorQueryIds, onConnectorChange,
  provider, model, reasoningEffort = '', onReasoningEffortChange,
  autoApprove, onAutoApproveChange, autoApproveSaving, retryApprovalLoad, approvalSessionId, planApproval,
  inputValue, enableTools, loading, readOnly = false, isStreaming, canStop = isStreaming,
  deliveryPending = false, sendBlocked = false, steerBlocked = false, submitting = false, blocked = false, blockedHint,
  targetTreeData, selectedTargetIds, loadingTargets, inputRef,
  targetSelectionMode = selectedTargetIds.length ? 'selected' : 'default', defaultTargetScope = 'global',
  onResetTargetSelection,
  onProviderChange, onModelChange,
  onInputChange, onSelectedTargetIdsChange, onSend, onStop, onKeyDown,
  followUpMode = 'queue', onFollowUpModeChange,
}) => {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const language = i18n?.resolvedLanguage || i18n?.language || 'en-US';
  const sourceLabels = chatConnectorLabels(language);
  const referenceLabels = referencePickerLabels(language);
  const libraryTitle = libraryLabels[normalizeLanguage(language)].title;
  const approvalCopy = approvalLabels[normalizeLanguage(language)];
  const sourceHintId = useId();
  const { isMobile: narrowScreen } = useResponsive();
  const shortTouchScreen = useMediaQuery('(pointer: coarse) and (max-height: 500px)');
  const isMobile = narrowScreen || shortTouchScreen;
  const [targetsOpen, setTargetsOpen] = useState(false);
  const [approvalPopup, setApprovalPopup] = useState<string | null>(null);
  const approvalKey = `${chatView}:${approvalSessionId ?? ''}`;
  const autoApproveOpen = approvalPopup === approvalKey;
  const setAutoApproveOpen = (open: boolean) => setApprovalPopup(open ? approvalKey : null);
  const [agentPickerOpen, setAgentPickerOpen] = useState(false);
  const [resourceMenuOpen, setResourceMenuOpen] = useState(false);
  const [picker, setPicker] = useState<{ kind: ResourceKind; view: number } | null>(null);
  const [resourceOptions, setResourceOptions] = useState<ResourceOption[]>([]);
  const [resourceLabels, setResourceLabels] = useState<Record<string, string>>({});
  const [referenceLabel, setReferenceLabel] = useState<SourceLabel>();
  const [sourceLabel, setSourceLabel] = useState<PinnedSource>();
  const [undoSource, setUndoSource] = useState<PinnedSource>();
  const addContextRef = useRef<React.ComponentRef<typeof Button>>(null);
  const resourceSelectRef = useRef<RefSelectProps>(null);
  const resourceHintRef = useRef<HTMLElement | null>(null);
  const focusResourceHint = useCallback((note: HTMLElement | null) => {
    resourceHintRef.current = note;
    note?.focus({ preventScroll: true });
  }, []);
  const returnFocus = useRef<{ view: number; reference: boolean; confirmed: boolean } | null>(null);
  const [resourcesLoading, setResourcesLoading] = useState(false);
  const [resourcesError, setResourcesError] = useState(false);
  const [selectedResourceId, setSelectedResourceId] = useState<string>();
  const [queryIds, setQueryIds] = useState<string[]>([]);
  const selectResource = (value?: string) => {
    setSelectedResourceId(value);
    setQueryIds([]);
  };
  const [resourceSearch, setResourceSearch] = useState('');
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [preview, setPreview] = useState<AiChatAttachment | null>(null);
  const previewAttachment = preview && attachments.some(item => item.attachment?.id === preview.id) ? preview : null;
  const hasReadyAttachment = attachments.some(item => item.status === 'ready');
  const draft = splitDraftResources(inputValue);
  const canSelectExtensions = extensionsAllowed && !resourceScopeLocked && executionMode === 'BUILD';
  const canSelectKnowledge = !resourceScopeLocked && targetSelectionMode !== 'explicit-empty'
    && (enableTools || executionMode === 'PLAN');
  const canUseReference = !resourceScopeLoading && (enableTools || executionMode === 'PLAN');
  const sourceConflict = hasResourceDirective(inputValue);
  const canAttach = !blocked && !loading && !readOnly && !submitting && !isStreaming && !resourceScopeLoading
    && !connectorId && !draft.hasReference && !draft.referenceConflict && attachments.length < MAX_CHAT_ATTACHMENTS;
  const canSelectResource = (kind: ResourceKind) => {
    if (blocked || loading || readOnly || submitting) return false;
    if (kind === 'library') return !!onReuseAttachments && canAttach;
    if (kind === 'reference') return canUseReference && !connectorId && !sourceConflict && !attachments.length;
    if (isStreaming || draft.hasReference || draft.referenceConflict) return false;
    if (kind === 'connector') return !!onConnectorChange && !connectorDisabled && !resourceScopeLoading
      && enableTools && executionMode === 'BUILD' && !sourceConflict && !attachments.length;
    return !connectorId && (kind === 'knowledge' ? canSelectKnowledge : canSelectExtensions && (kind === 'skill' || enableTools));
  };
  const menuDisabled = loading || (isStreaming && !canSelectResource('reference'));
  const activePicker = picker?.view === chatView && canSelectResource(picker.kind) ? picker.kind : null;
  const referenceOpen = activePicker === 'reference';
  const libraryOpen = activePicker === 'library';
  const resourcePicker = activePicker === 'reference' || activePicker === 'library' ? null : activePicker;
  if (picker && !activePicker) setPicker(null);
  if (undoSource && (undoSource.view !== chatView || !canSelectResource('connector'))) setUndoSource(undefined);
  const selectedSource = sourceLabel?.view === chatView && sourceLabel.id === connectorId
    && connectorQueryIds?.length === sourceLabel.queryIds.length
    && connectorQueryIds.every((id, index) => id === sourceLabel.queryIds[index]) ? sourceLabel : undefined;
  const sourceName = selectedSource?.name || sourceLabels.useSource;
  const unavailableSource = !!connectorId && (!selectedSource || !canSelectResource('connector'));
  const unavailableSelection = draft.referenceConflict || [...draft.selected.keys()].some(kind => {
    if (kind === 'record' || kind === 'block') return !canUseReference || !!attachments.length;
    if (kind === 'knowledge') return !canSelectKnowledge;
    return !canSelectExtensions || (kind === 'mcp' && !enableTools);
  });
  const composing = useRef(false);
  const sendDisabled = blocked || sendBlocked || deliveryPending || readOnly || (!inputValue.trim() && !hasReadyAttachment)
    || (isStreaming && steerBlocked && followUpMode === 'steer')
    || ((draft.selected.size > 0 || !!connectorId) && !draft.body.trim())
    || unavailableSource || submitting || !!activePicker
    || unavailableSelection || loading || attachmentsUploading || attachments.some(item => item.status !== 'ready');
  const hasImageAttachment = attachments.some(item => imageReady(item.attachment));
  const workspaceModels = useWorkspaceModels();

  useEffect(() => {
    if (!resourcePicker) return;
    const controller = new AbortController();
    const { signal } = controller;
    const load = async () => {
      if (resourcePicker === 'connector') {
        const response = await getAvailableConnectors(signal);
        if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('Sources unavailable');
        // Keep opaque selections out of the select's DOM and accessibility tree.
        return response.data.flatMap((item, index) => {
          if (!isConnectorSelection(item?.selection) || typeof item.name !== 'string' || !item.name.trim()
            || !Array.isArray(item.queryIds)) return [];
          const queryIds = [...new Set(item.queryIds.filter(isQueryToken))];
          return queryIds.length ? [{ value: String(index), label: maskChatSecrets(item.name.trim()), selection: item.selection, queryIds }] : [];
        });
      }
      const response = resourcePicker === 'knowledge' ? await getKnowledgeBases()
        : resourcePicker === 'mcp' ? await getChatMcpConnections() : await getChatSkills();
      if (response.code !== 200 || !response.data) throw new Error('Resources unavailable');
      return response.data.filter(item => !('enabled' in item) || item.enabled)
        .map(item => ({ value: item.id, label: item.name }));
    };
    void load().then(options => { if (!signal.aborted) setResourceOptions(options); })
      .catch(() => { if (!signal.aborted) setResourcesError(true); })
      .finally(() => { if (!signal.aborted) setResourcesLoading(false); });
    return () => controller.abort();
  }, [resourcePicker]);

  const closeResourcePicker = () => {
    setPicker(null);
    selectResource();
  };

  const afterPickerClose = useCallback((reference = false) => {
    const target = returnFocus.current;
    // The mobile menu closes as the separate picker sheet opens.
    if (!target || target.reference !== reference) return;
    returnFocus.current = null;
    if (target.view !== chatView) return;
    if (target.confirmed) inputRef.current?.focus({ preventScroll: true });
    else addContextRef.current?.focus({ preventScroll: true });
  }, [chatView, inputRef]);

  const focusDesktopResource = useCallback(() => {
    const hint = resourceHintRef.current;
    const dialog = hint?.closest('[role="dialog"]');
    const focused = document.activeElement;
    if (!hint || !dialog || (dialog.contains(focused) && focused !== hint && focused !== dialog)) return;
    if (!resourcesLoading && resourceSelectRef.current) resourceSelectRef.current.focus({ preventScroll: true });
    else hint.focus({ preventScroll: true });
  }, [resourcesLoading]);

  useEffect(() => {
    if (isMobile) return;
    if (!resourcePicker && !resourceHintRef.current) afterPickerClose();
    // Loading can finish after the modal opens. Don't move focus if the user tabbed away.
    if (resourcePicker && document.activeElement === resourceHintRef.current) focusDesktopResource();
  }, [isMobile, resourcePicker, focusDesktopResource, afterPickerClose]);

  const openResourcePicker = (kind: ResourceKind) => {
    if (!canSelectResource(kind)) return;
    const separate = kind === 'reference' || kind === 'library';
    returnFocus.current = { view: chatView, reference: separate, confirmed: false };
    setResourceMenuOpen(false);
    setPicker({ kind, view: chatView });
    setResourcesLoading(!separate);
    setResourcesError(false);
    setResourceOptions([]);
    selectResource();
    setResourceSearch('');
  };

  const option = selectedResourceId ? resourceOptions.find(item => item.value === selectedResourceId) : undefined;
  const cannotConfirmResource = resourcesLoading || resourcesError || !option
    || !resourcePicker || !canSelectResource(resourcePicker)
    || (resourcePicker === 'connector' && (!validConnectorQuery(queryIds) || !queryIds.every(id => option.queryIds?.includes(id))));
  const useSelectedResource = () => {
    if (cannotConfirmResource || !option || !resourcePicker) return;
    if (resourcePicker === 'connector') {
      if (!option.selection) return;
      setUndoSource(selectedSource?.id !== option.selection ? selectedSource : undefined);
      setSourceLabel({ view: chatView, id: option.selection, name: option.label, queryIds });
      onConnectorChange?.(option.selection, queryIds);
    } else {
      const selected = new Map(draft.selected);
      selected.set(resourcePicker, option.value);
      setResourceLabels(current => ({ ...current, [option.value]: option.label }));
      onInputChange(composeResourceDraft(selected, draft.body));
    }
    returnFocus.current = { view: chatView, reference: false, confirmed: true };
    closeResourcePicker();
  };

  const selectReference = ({ kind, value, label }: { kind: ReferenceKind; value: string; label: string }) => {
    if (!referenceOpen || !isReferenceValue(kind, value)) return;
    setReferenceLabel({ view: chatView, id: value, name: maskChatSecrets(label.trim()) });
    onInputChange(composeResourceDraft(new Map([[kind, value]]), draft.body));
    returnFocus.current = { view: chatView, reference: true, confirmed: true };
    closeResourcePicker();
  };

  const removeSelectedResource = (kind: ComposerResource) => {
    const selected = new Map(draft.selected);
    selected.delete(kind);
    onInputChange(composeResourceDraft(selected, draft.body));
    inputRef.current?.focus({ preventScroll: true });
  };

  const selectedResourceTags = (['mcp', 'skill', 'knowledge'] as const)
    .filter(kind => draft.selected.has(kind))
    .map(kind => ({ kind, label: resourceLabels[draft.selected.get(kind)!] || t(`workspace.composer.use${kind === 'mcp' ? 'Mcp' : kind === 'skill' ? 'Skill' : 'Knowledge'}`) }));
  const referenceTags = (['record', 'block'] as const).filter(kind => draft.selected.has(kind)).map(kind => ({
    kind,
    label: (referenceLabel?.view === chatView && referenceLabel.id === draft.selected.get(kind) && referenceLabel.name)
      || referenceLabels[kind],
  }));

  const resourceTitle = resourcePicker === 'connector' ? sourceLabels.useSource
    : resourcePicker === 'mcp' ? t('workspace.composer.useMcp')
    : resourcePicker === 'skill' ? t('workspace.composer.useSkill') : t('workspace.composer.useKnowledge');
  const attachmentItem = { key: 'attachment', icon: <PaperClipOutlined aria-hidden />,
    label: t('workspace.composer.upload'), disabled: !canAttach };
  const resourceMenu: { key: ResourceKind; icon: React.ReactNode; label: string; disabled: boolean }[] = [
    { key: 'mcp', icon: <ApiOutlined aria-hidden />, label: t('workspace.composer.useMcp'), disabled: !canSelectResource('mcp') },
    { key: 'skill', icon: <RobotOutlined aria-hidden />, label: t('workspace.composer.useSkill'), disabled: !canSelectResource('skill') },
    { key: 'knowledge', icon: <BookOutlined aria-hidden />, label: t('workspace.composer.useKnowledge'), disabled: !canSelectResource('knowledge') },
    { key: 'reference', icon: <FileSearchOutlined aria-hidden />, label: referenceLabels.add, disabled: !canSelectResource('reference') },
  ];
  if (onReuseAttachments) resourceMenu.unshift({
    key: 'library', icon: <FolderOpenOutlined aria-hidden />, label: libraryTitle, disabled: !canSelectResource('library'),
  });
  const library = libraryOpen && <AttachmentLibrary key={chatView} picker={{
    remaining: MAX_CHAT_ATTACHMENTS - attachments.length,
    attached: attachments.flatMap(item => item.attachment ? [item.attachment.id] : []),
    onAdd: files => {
      if (!canSelectResource('library')) return;
      onReuseAttachments?.(files);
      returnFocus.current = { view: chatView, reference: true, confirmed: true };
      closeResourcePicker();
    },
  }} />;
  if (onConnectorChange) resourceMenu.push({
    key: 'connector', icon: <GlobalOutlined aria-hidden />, label: sourceLabels.useSource, disabled: !canSelectResource('connector'),
  });
  const chooseAttachment = () => {
    setResourceMenuOpen(false);
    fileInputRef.current?.click();
  };
  const resourceHint = resourcePicker === 'connector' ? sourceLabels.sharing
    : resourcePicker === 'mcp' ? t('workspace.composer.mcpApprovalHint')
    : resourcePicker === 'skill' ? t('workspace.composer.skillHint') : t('workspace.composer.knowledgeHint');
  const queryPreview = (ids: readonly string[]) => <span className="workspace-source-preview">
    {sourceLabels.preview} <bdi dir="ltr" translate="no">{ids.join(' ')}</bdi>
  </span>;
  const queryPicker = resourcePicker === 'connector' && option?.queryIds && (
    <div className="workspace-source-query" role="group" aria-label={sourceLabels.choose}>
      <span>{sourceLabels.choose} ({queryIds.length}/{MAX_CONNECTOR_QUERY_IDS})</span>
      <div className="workspace-source-tokens">
        {option.queryIds.map(id => {
          const checked = queryIds.includes(id);
          return <label key={id}>
            <input type="checkbox" checked={checked} disabled={!checked && !validConnectorQuery([...queryIds, id])}
              onChange={() => setQueryIds(current => current.includes(id)
                ? current.filter(value => value !== id) : [...current, id])} />
            <bdi dir="ltr" translate="no">{id}</bdi>
          </label>;
        })}
      </div>
      <div aria-live="polite">{queryIds.length > 0 && queryPreview(queryIds)}</div>
    </div>
  );
  const filteredResources = resourceOptions.filter(option => option.label.toLowerCase().includes(resourceSearch.trim().toLowerCase()));
  const noSources = resourcePicker === 'connector' && !resourcesLoading && !resourceOptions.length;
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
    onAutoApproveChange({ ...autoApprove, levels: nextLevels, enabled: nextLevels.length > 0 });
  };

  const requestModeChange = (mode: 'frontend' | 'backend') => {
    if (!onAutoApproveChange || !autoApprove || mode === autoApprove.mode) return;
    if (mode === 'frontend') {
      onAutoApproveChange({ ...autoApprove, mode, enabled: autoApprove.enabled });
      return;
    }
    Modal.confirm({
      title: t('workspace.autoApprove.serverConfirmTitle'),
      content: <>{approvalSessionId ? approvalCopy.chat : approvalCopy.draft}<p>{t('workspace.autoApprove.serverConfirmContent')}</p></>,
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
          if (canAttach) onAddAttachments(Array.from(event.dataTransfer.files));
        }}>
        {onAddAttachments && <input ref={fileInputRef} type="file" multiple accept={CHAT_ATTACHMENT_ACCEPT} hidden
          aria-label={t('chat.attachments.add')} onChange={event => {
            if (canAttach) onAddAttachments(Array.from(event.target.files || []));
            event.target.value = '';
          }} />}
        {attachments.length > 0 && <div aria-live="polite" style={{ display: 'flex', flexWrap: 'wrap', gap: 8, padding: 8, maxHeight: '30dvh', overflowY: 'auto' }}>
          {attachments.map(item => {
            const name = maskChatSecrets(item.name);
            const descriptionId = `attachment-${item.key}`;
            return <div key={item.key} aria-atomic="true" style={{ border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius,
              padding: 4, minWidth: 0, maxWidth: '100%', overflowWrap: 'anywhere' }}>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Button type="text" size="small" disabled={item.status !== 'ready'} style={{ minWidth: 0, minHeight: 32 }}
                  aria-describedby={descriptionId} icon={item.status === 'uploading' ? <LoadingOutlined aria-hidden /> : <PaperClipOutlined aria-hidden />}
                  onClick={() => setPreview(item.attachment || null)}><span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>{name}</span></Button>
                <Button type="text" size="small" icon={<CloseOutlined aria-hidden />} aria-label={t('chat.attachments.remove', { name })}
                  style={{ minWidth: 32, minHeight: 32 }} onClick={() => onRemoveAttachment?.(item.key)} />
              </div>
              <div id={descriptionId} style={{ paddingInline: 4, fontSize: token.fontSizeSM, color: item.status === 'failed' ? token.colorError : token.colorTextSecondary }}>
                {item.status === 'ready' && item.attachment ? extractionSummary(t, item.attachment) : t(`chat.attachments.${item.error || item.status}`)}
              </div>
            </div>;
          })}
          <div style={{ width: '100%', color: token.colorTextSecondary }}>{t('chat.attachments.taskRequired')}</div>
          {hasImageAttachment && <div className="workspace-attachment-hint">
            {t('chat.attachments.imageModelHint')}
          </div>}
        </div>}
        {selectedResourceTags.length > 0 && <div className="workspace-composer-resource-tags">
          {selectedResourceTags.map(resource => <Tag key={resource.kind} closable={{ 'aria-label': t('common.remove') + ': ' + resource.label }}
            onClose={() => removeSelectedResource(resource.kind)}>{resource.label}</Tag>)}
        </div>}
        {draft.hasReference && <div className="workspace-composer-resource-tags workspace-composer-sources" aria-live="polite">
          {referenceTags.map(({ kind, label }) => <button key={kind} className="workspace-composer-source" type="button"
            aria-label={`${t('common.remove')}: ${label}`} title={label} disabled={readOnly}
            onClick={() => removeSelectedResource(kind)}>
            <FileSearchOutlined aria-hidden /><bdi>{label}</bdi><CloseOutlined aria-hidden />
          </button>)}
          <span id={connectorId ? undefined : sourceHintId}>{referenceLabels.readOnly}</span>
        </div>}
        {(connectorId || undoSource) && <div className="workspace-composer-resource-tags workspace-composer-sources" aria-live="polite">
          {connectorId && <button className="workspace-composer-source" type="button"
            aria-label={`${t('common.remove')}: ${sourceName}`} title={sourceName}
            onClick={() => {
              setUndoSource(selectedSource);
              onConnectorChange?.(undefined);
              inputRef.current?.focus({ preventScroll: true });
            }}>
            <GlobalOutlined aria-hidden /><bdi>{sourceName}</bdi><CloseOutlined aria-hidden />
          </button>}
          {undoSource && <Button type="link" size="small" aria-label={`${sourceLabels.undo}: ${undoSource.name}`}
            onClick={() => {
              setSourceLabel(undoSource);
              onConnectorChange?.(undoSource.id, undoSource.queryIds);
              setUndoSource(undefined);
              inputRef.current?.focus({ preventScroll: true });
            }}>{sourceLabels.undo}</Button>}
          {connectorId && <span id={sourceHintId}>{sourceConflict ? sourceLabels.conflict
            : unavailableSource ? t('workspace.composer.unavailableSelection') : sourceLabels.sharing}
            {selectedSource && queryPreview(selectedSource.queryIds)}</span>}
        </div>}
        {unavailableSelection && !connectorId && <div className="workspace-attachment-hint">{t('workspace.composer.unavailableSelection')}</div>}
        <TextArea
          ref={inputRef}
          value={draft.body}
          readOnly={readOnly}
          aria-describedby={connectorId || draft.hasReference ? sourceHintId : undefined}
          onChange={e => {
            setUndoSource(undefined);
            onInputChange(composeResourceDraft(draft.selected, e.target.value));
          }}
          onCompositionStart={() => { composing.current = true; }}
          onCompositionEnd={() => { composing.current = false; }}
          onBlur={() => { composing.current = false; }}
          onKeyDown={event => {
            if (composing.current || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
            if (event.key === 'Enter' && (!event.shiftKey || event.ctrlKey || event.metaKey)
              && (sendDisabled || event.repeat || (isStreaming && steerBlocked && (event.ctrlKey || event.metaKey)))) {
              event.preventDefault();
              return;
            }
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
              <Button ref={addContextRef} type="text" size="small" icon={<PlusOutlined aria-hidden />} aria-label={t('workspace.composer.addContext')}
                aria-expanded={resourceMenuOpen || !!activePicker} aria-haspopup="dialog" disabled={menuDisabled}
                onClick={() => {
                  returnFocus.current = { view: chatView, reference: false, confirmed: false };
                  setResourceMenuOpen(true);
                }} />
            ) : (
              <Dropdown trigger={['click']} autoFocus placement="topLeft" open={resourceMenuOpen && !menuDisabled}
                onOpenChange={setResourceMenuOpen} menu={{
                  items: onAddAttachments ? [attachmentItem, ...resourceMenu] : resourceMenu,
                  onClick: ({ key, domEvent }) => {
                    if (key === 'attachment') return chooseAttachment();
                    // Enter on a menu item must not also activate the newly focused modal control.
                    if (domEvent.type === 'keydown') domEvent.preventDefault();
                    const item = resourceMenu.find(option => option.key === key);
                    if (item) openResourcePicker(item.key);
                  },
                }}>
                <Button ref={addContextRef} type="text" size="small" icon={<PlusOutlined aria-hidden />} aria-label={t('workspace.composer.addContext')}
                  aria-expanded={resourceMenuOpen && !menuDisabled} aria-haspopup="menu" disabled={menuDisabled} />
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
                     ) : <DesktopTargetChooser groups={targetTreeData} ids={selectedTargetIds} onChange={onSelectedTargetIdsChange} loading={loadingTargets} />}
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
              agentBinding={agentOptions?.find(option => option.value === agentKey)?.binding}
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
            {planApproval}
            {retryApprovalLoad && <Tooltip title={approvalCopy.failed}>
              <Button type="text" size="small" onClick={retryApprovalLoad} icon={<SafetyCertificateOutlined />}
                aria-label={`${t('workspace.autoApprove.title')} · ${t('common.retry')}`}>{t('common.retry')}</Button>
            </Tooltip>}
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
                         <span>{t(isMobile ? 'workspace.autoApprove.toggle' : 'workspace.autoApprove.title')} · {approvalCopy.chat}</span>
                      </span>
                      <Switch
                        size="small"
                        aria-label={t('workspace.autoApprove.toggle')}
                        aria-description={approvalCopy.chat}
                        checked={autoApprove.enabled}
                        disabled={autoApproveSaving}
                        loading={autoApproveSaving}
                        onChange={enabled => onAutoApproveChange({ ...autoApprove, enabled })}
                      />
                    </div>
                    <p className="workspace-auto-approve-hint">
                      {!approvalSessionId && <>{approvalCopy.draft}{' '}</>}
                      {autoApprove.mode === 'backend'
                        ? t('workspace.autoApprove.hintServer')
                        : t('workspace.autoApprove.hintPage')}
                    </p>
                    <Segmented
                      block
                      size="small"
                      className="workspace-auto-approve-mode"
                      value={autoApprove.mode}
                      disabled={autoApproveSaving}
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
                            disabled={!autoApprove.enabled || autoApproveSaving}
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
                    {autoApproveOpen && approvalSessionId && extensionsAllowed && !resourceScopeLocked && executionMode === 'BUILD'
                      && <McpAutoApprovalSwitch sessionId={approvalSessionId} />}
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
                  aria-description={`${approvalCopy.chat} · ${autoApproveSummary}`}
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
              <Segmented className="workspace-followup-mode" size="small" value={followUpMode} disabled={deliveryPending}
                aria-label={t('workspace.followUpMode')}
                options={[
                  { value: 'queue', label: t('workspace.followUpQueue') },
                  { value: 'steer', label: t('workspace.followUpSteer'), disabled: steerBlocked },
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
                    icon={<ArrowUpOutlined />} onClick={() => { if (!composing.current) onSend(); }} disabled={sendDisabled} shape="circle"
                    loading={deliveryPending} aria-busy={deliveryPending}
                    className="workspace-send-button"
                    style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
                  />
                 </Tooltip>}
                {canStop && <Button aria-label={t('ai.chat.stop')} title={t('ai.chat.stop')} icon={<StopOutlined />} onClick={onStop} shape="circle" />}
              </>
            ) : (
              <Button
                aria-label={t('workspace.sendMessage')}
                title={blocked ? blockedHint : t('workspace.sendMessage')}
                icon={<ArrowUpOutlined />} onClick={() => { if (!composing.current) onSend(); }} disabled={sendDisabled} shape="circle"
                loading={deliveryPending} aria-busy={deliveryPending}
                className="workspace-send-button"
                style={sendDisabled ? undefined : { background: token.colorText, color: token.colorBgContainer, borderColor: token.colorText }}
              />
            )}
          </div>
        </div>
      </div>
      {isMobile ? (
        <ComposerSheet title={resourcePicker ? resourceTitle : t('workspace.composer.addContext')}
          open={!!resourcePicker || (resourceMenuOpen && !menuDisabled)}
          afterClose={afterPickerClose}
          onClose={() => { setResourceMenuOpen(false); closeResourcePicker(); }}
          footer={resourcePicker && <Button type="primary" block disabled={cannotConfirmResource} onClick={useSelectedResource}>
            {t('common.confirm')}
          </Button>}
        >
          {resourcePicker ? <>
            <p className="workspace-composer-sheet-note" tabIndex={-1} ref={focusResourceHint}>{resourceHint}</p>
            {resourcesError ? <Alert type="error" title={t('workspace.composer.loadFailed')} />
              : noSources ? <p role="status" className="workspace-composer-sheet-note">{sourceLabels.empty}</p> : <>
              <Input className="workspace-composer-sheet-search" aria-label={t('workspace.composer.selectResource')}
                prefix={<SearchOutlined aria-hidden />} placeholder={t('workspace.composer.selectResource')}
                value={resourceSearch} onChange={event => {
                  setResourceSearch(event.target.value);
                  selectResource();
                }} allowClear />
              {resourcesLoading ? <Spin /> : filteredResources.map(option => (
                <React.Fragment key={option.value}>
                  <ComposerSheetOption selected={option.value === selectedResourceId} onClick={() => selectResource(option.value)}>
                    {option.label}
                  </ComposerSheetOption>
                  {option.value === selectedResourceId && queryPicker}
                </React.Fragment>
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
      ) : <Modal open={!!resourcePicker} title={resourceTitle} onCancel={closeResourcePicker} afterClose={afterPickerClose}
        focusable={{ focusTriggerAfterClose: false, trap: true }}
        afterOpenChange={visible => { if (visible) focusDesktopResource(); }}
        onOk={useSelectedResource} okText={t('common.confirm')} cancelText={t('common.cancel')}
        okButtonProps={{ disabled: cannotConfirmResource }} destroyOnHidden>
        <Space orientation="vertical" size={8} style={{ width: '100%' }}>
          <Typography.Text type="secondary"><span tabIndex={-1} ref={focusResourceHint}>{resourceHint}</span></Typography.Text>
          {resourcesError
            ? <Typography.Text role="alert" type="danger">{t('workspace.composer.loadFailed')}</Typography.Text>
            : noSources ? <Typography.Text role="status">{sourceLabels.empty}</Typography.Text>
            : <Select ref={resourceSelectRef} aria-label={t('workspace.composer.selectResource')} showSearch optionFilterProp="label"
                style={{ width: '100%' }} loading={resourcesLoading} disabled={resourcesLoading}
                value={selectedResourceId} options={resourceOptions.map(({ value, label }) => ({ value, label }))} onChange={selectResource}
                placeholder={t('workspace.composer.selectResource')} notFoundContent={t('workspace.composer.noResources')} />}
          {queryPicker}
        </Space>
      </Modal>}
      <ReferencePicker key={chatView} open={referenceOpen} mobile={isMobile} onSelect={selectReference}
        onClose={closeResourcePicker} afterClose={() => afterPickerClose(true)} />
      {onReuseAttachments && (isMobile
        ? <ComposerSheet title={libraryTitle} open={libraryOpen} onClose={closeResourcePicker}
            afterClose={() => afterPickerClose(true)}>{library}</ComposerSheet>
        : <Modal title={libraryTitle} open={libraryOpen} footer={null} destroyOnHidden
            focusable={{ focusTriggerAfterClose: false, trap: true }} onCancel={closeResourcePicker}
            afterClose={() => afterPickerClose(true)}>{library}</Modal>)}
      <AttachmentPreview attachment={previewAttachment} onClose={() => setPreview(null)} />
    </div>
  );
};

export default ChatInput;
