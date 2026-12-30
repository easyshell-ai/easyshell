import { useId, useState } from 'react';
import { MAX_CHAT_ATTACHMENTS, type LibraryUpload, type PendingChatAttachment } from '../../../api/chatAttachments';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import {
  composeResourceDraft, hasResourceDirective, isReferenceValue, splitDraftResources, type ComposerResource, type ReferenceKind,
} from '../../../utils/chatResources';

export interface ComposerDraftProps {
  chatView?: number;
  inputValue: string;
  onInputChange: (val: string) => void;
  attachments?: PendingChatAttachment[];
  onReuseAttachments?: (files: LibraryUpload[]) => void;
  connectorDisabled?: boolean;
  connectorId?: string;
  connectorQueryIds?: readonly string[];
  onConnectorChange?: (id?: string, queryIds?: readonly string[]) => void;
  executionMode?: 'PLAN' | 'BUILD';
  resourceScopeLocked?: boolean;
  resourceScopeLoading?: boolean;
  extensionsAllowed?: boolean;
  targetSelectionMode?: 'default' | 'explicit-empty' | 'selected';
  enableTools: boolean;
  loading: boolean;
  readOnly?: boolean;
  isStreaming: boolean;
  submitting?: boolean;
  /** AI is explicitly unavailable (disabled or no chat model); the parent shows why. */
  blocked?: boolean;
}

export type CatalogKind = Exclude<ComposerResource, ReferenceKind> | 'connector';
type Picker = CatalogKind | 'reference' | 'library';
type Resource = { kind: ComposerResource; value: string; label: string };
type Source = { kind: 'connector'; value: string; label: string; queryIds: readonly string[] };
export type ResourceChoice = Resource | Source | { kind: 'library'; files: LibraryUpload[] };

interface Selection {
  view: number;
  picker?: Picker;
  labels?: Partial<Record<ComposerResource, Resource>>;
  source?: Source;
  undo?: Source;
}

function resourceAccess(props: ComposerDraftProps, draft: ReturnType<typeof splitDraftResources>) {
  const { blocked, loading, readOnly, submitting, isStreaming, resourceScopeLocked, resourceScopeLoading,
    extensionsAllowed = true, executionMode = 'BUILD', enableTools, targetSelectionMode, connectorDisabled,
    connectorId, onConnectorChange, onReuseAttachments, attachments = [] } = props;
  const allowExtensions = extensionsAllowed && !resourceScopeLocked && executionMode === 'BUILD';
  const reference = !resourceScopeLoading && (enableTools || executionMode === 'PLAN') && !attachments.length;
  const allowed = {
    record: reference, block: reference, skill: allowExtensions, mcp: allowExtensions && enableTools,
    knowledge: !resourceScopeLocked && targetSelectionMode !== 'explicit-empty' && (enableTools || executionMode === 'PLAN'),
  };
  // A queued question may keep a valid directive even when its picker is unavailable.
  const unavailable = draft.referenceConflict || [...draft.selected.keys()].some(kind => !allowed[kind]);
  const conflict = hasResourceDirective(props.inputValue);
  const editable = !blocked && !loading && !readOnly && !submitting;
  const add = editable && !isStreaming && !connectorId && !draft.hasReference && !draft.referenceConflict;
  const canAttach = add && !resourceScopeLoading && attachments.length < MAX_CHAT_ATTACHMENTS;
  const enabled = {
    mcp: add && allowed.mcp,
    skill: add && allowed.skill,
    knowledge: add && allowed.knowledge,
    library: canAttach && !!onReuseAttachments,
    reference: editable && reference && !connectorId && !conflict,
    connector: editable && !isStreaming && !!onConnectorChange && !connectorDisabled && !resourceScopeLoading
      && enableTools && executionMode === 'BUILD' && !conflict && !attachments.length,
  };
  return { enabled, canAttach, allowExtensions, conflict, unavailable };
}

export function useComposerDraft(props: ComposerDraftProps) {
  const { chatView: view = 0, inputValue, onInputChange, connectorId, connectorQueryIds, onConnectorChange } = props;
  const draft = splitDraftResources(inputValue);
  const { enabled, canAttach, allowExtensions, conflict, unavailable } = resourceAccess(props, draft);
  const hintId = useId();
  const [selection, setSelection] = useState<Selection>({ view });
  const { source, labels } = selection;
  const picker = selection.picker && enabled[selection.picker] ? selection.picker : undefined;
  const undo = enabled.connector ? selection.undo : undefined;
  if (selection.view !== view) setSelection({ view });
  else if (picker !== selection.picker || undo !== selection.undo) setSelection({ ...selection, picker, undo });

  const pinned = source && source.value === connectorId && connectorQueryIds?.length === source.queryIds.length
    && connectorQueryIds.every((id, index) => id === source.queryIds[index]) ? source : undefined;
  const unavailableSource = !!connectorId && (!pinned || !enabled.connector);
  const changeSource = (next?: Source, previous?: Source) => {
    setSelection({ ...selection, picker: undefined, source: next, undo: previous });
    if (next) onConnectorChange?.(next.value, next.queryIds);
    else onConnectorChange?.(undefined);
  };
  const select = (choice: ResourceChoice) => {
    if (!picker) return;
    if (choice.kind === 'library') {
      if (picker !== 'library') return;
      props.onReuseAttachments?.(choice.files);
      setSelection({ ...selection, picker: undefined });
    } else if (choice.kind === 'connector') {
      if (picker === 'connector') changeSource(choice, choice.value === pinned?.value ? undefined : pinned);
    } else {
      const { kind, value } = choice;
      const reference = kind === 'record' || kind === 'block';
      if (reference ? picker !== 'reference' || !isReferenceValue(kind, value) : picker !== kind) return;
      const selected = new Map<ComposerResource, string>(reference ? [] : draft.selected);
      selected.set(kind, value);
      const label = reference ? maskChatSecrets(choice.label.trim()) : choice.label;
      setSelection({ ...selection, picker: undefined, labels: { ...labels, [kind]: { ...choice, label } } });
      onInputChange(composeResourceDraft(selected, draft.body));
    }
  };
  const tags = (kinds: ComposerResource[]) => {
    return kinds.filter(kind => draft.selected.has(kind)).map(kind => {
      const item = labels?.[kind];
      const remove = () => {
        const selected = new Map(draft.selected);
        selected.delete(kind);
        onInputChange(composeResourceDraft(selected, draft.body));
      };
      return { kind, label: item?.value === draft.selected.get(kind) ? item?.label : undefined, remove };
    });
  };
  const edit = (body: string) => {
    if (undo) setSelection({ ...selection, undo: undefined });
    onInputChange(composeResourceDraft(draft.selected, body));
  };
  return {
    body: draft.body, edit, allowExtensions,
    describedBy: connectorId || draft.hasReference ? hintId : undefined,
    sendBlocked: !!picker || unavailable || unavailableSource || ((draft.selected.size > 0 || !!connectorId) && !draft.body.trim()),
    menu: {
      enabled, canAttach, picker, select, open: (kind?: Picker) => setSelection({ ...selection, picker: kind }),
      disabled: props.loading || (props.isStreaming && !enabled.reference),
      showConnector: !!onConnectorChange, showLibrary: !!props.onReuseAttachments,
    },
    tags: {
      resources: tags(['mcp', 'skill', 'knowledge']), references: tags(['record', 'block']),
      unavailable, hintId, readOnly: props.readOnly,
      source: connectorId ? {
        label: pinned?.label, queryIds: pinned?.queryIds, conflict, unavailable: unavailableSource,
        remove: () => changeSource(undefined, pinned),
      } : undefined,
      undo: undo && { label: undo.label, restore: () => changeSource(undo) },
    },
  };
}
