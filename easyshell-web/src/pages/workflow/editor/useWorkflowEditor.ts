import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { applyEdgeChanges, applyNodeChanges, type EdgeChange, type NodeChange } from '@xyflow/react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import {
  saveWorkflowDraft,
  type SaveDraftRequest,
  type DraftToken,
  type WorkflowVersionSummary,
} from '../api';
import type { WorkflowDefinition, WorkflowNode, WorkflowVersionDetail, VariableSpec } from '../types';
import {
  definitionToFlow,
  flowNodeOf,
  flowToDefinition,
  type WorkflowFlowEdge,
  type WorkflowFlowNode,
} from '../graph';
import { HistoryStack } from './canvas/HistoryStack';
import type { StoredDraft } from '../utils/draftStorage';
import { getSessionEpoch } from '../../../api/request';
import { useWorkflowOwner } from '../useWorkflowOwner';

/** Automatically PUT a dirty draft after 1.5 seconds without another structural change (§4.3). */
export const SAVE_DEBOUNCE_MS = 1500;

export interface WorkflowMeta {
  defaultOnUpstreamFailure: 'abort' | 'skip' | 'partial';
  onRejection: 'abort' | 'continue';
  variables: Record<string, VariableSpec>;
}

/**
 * An editor snapshot is the atomic unit of undo.
 *
 * nodes and edges are React Flow's render state and can change every drag frame.
 * configs contains complete node records, including type, name, config, retries,
 * timeout, and policy. Keep them separate so dragging updates only positions (NF-3).
 * flowToDefinition merges them for persistence.
 */
export interface EditorSnapshot {
  nodes: WorkflowFlowNode[];
  edges: WorkflowFlowEdge[];
  configs: Record<string, WorkflowNode>;
  meta: WorkflowMeta;
}

export interface UseWorkflowEditorOptions {
  workflowId: number;
  draft: WorkflowVersionDetail;
  /** On 409 VERSION_CONFLICT, offer overwrite, save a copy, or discard and reload. Do not merge automatically. */
  onVersionConflict: (info: { localBaseVersion: number; target: DraftToken | null }) => void;
  onSaved?: (version: WorkflowVersionSummary) => void;
}

export interface UseWorkflowEditorResult {
  nodes: WorkflowFlowNode[];
  edges: WorkflowFlowEdge[];
  meta: WorkflowMeta;
  definition: WorkflowDefinition;
  dirty: boolean;
  saving: boolean;
  lastSavedAt: number | null;
  canUndo: boolean;
  canRedo: boolean;
  localDraft: StoredDraft | null;
  onNodesChange: (changes: NodeChange<WorkflowFlowNode>[]) => void;
  onEdgesChange: (changes: EdgeChange<WorkflowFlowEdge>[]) => void;
  commit: (label: string, next: EditorSnapshot) => void;
  /** Update the selected node's config or metadata. Merge consecutive edits with the same label into one undo entry. */
  updateNode: (key: string, patch: Partial<WorkflowNode>) => void;
  updateMeta: (patch: Partial<WorkflowMeta>, label?: string) => void;
  undo: () => void;
  redo: () => void;
  /** Read the current snapshot when callbacks run instead of making them depend on snapshot identity. */
  getSnapshot: () => EditorSnapshot;
  /** force=true creates/updates the draft even when the editor is already clean. */
  saveNow: (force?: boolean) => Promise<boolean>;
  /**
   * Conflict option 1: overwrite with onConflict=overwrite and audit WORKFLOW_OVERWRITE.
   * Only accept the target token shown in the dialog; the server checks it atomically.
   */
  overwriteDraft: (target: DraftToken) => Promise<boolean>;
  /** Conflict option 2: save a new draft row with onConflict=copy, leaving the current server draft unchanged. */
  saveDraftAsCopy: () => Promise<boolean>;
  /** Conflict option 3: discard local changes and reload the server draft. */
  reloadFromServer: (draft: WorkflowVersionDetail) => void;
  getDiscardCheckpoint: () => { epoch: number; generation: number };
  beginDiscard: () => Promise<{ epoch: number; generation: number } | null>;
  endDiscard: (checkpoint: { epoch: number; generation: number }) => void;
  discardAndReload: (draft: WorkflowVersionDetail, checkpoint: { epoch: number; generation: number }) => boolean;
  hasUnsavedMemoryDrafts: () => boolean;
  hasUnsavedChanges: () => boolean;
  memoryDraftIds: number[];
  exportDefinition: () => WorkflowDefinition;
  restoreLocalDraft: () => void;
  discardLocalDraft: () => void;
}

export function metaOf(definition: WorkflowDefinition): WorkflowMeta {
  return {
    defaultOnUpstreamFailure: definition.defaultOnUpstreamFailure || 'skip',
    onRejection: definition.onRejection || 'abort',
    variables: definition.variables || {},
  };
}

export function snapshotOf(definition: WorkflowDefinition): EditorSnapshot {
  const { nodes, edges } = definitionToFlow(definition);
  const configs: Record<string, WorkflowNode> = {};
  for (const node of definition.nodes || []) configs[node.key] = node;
  return { nodes, edges, configs, meta: metaOf(definition) };
}

/** Sort object keys recursively before serializing so key order alone does not count as a change. */
function sortKeysDeep(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(sortKeysDeep);
  if (value && typeof value === 'object') {
    const source = value as Record<string, unknown>;
    return Object.fromEntries(Object.keys(source).sort().map((key) => [key, sortKeysDeep(source[key])]));
  }
  return value;
}

export function definitionsEqual(a: WorkflowDefinition, b: WorkflowDefinition): boolean {
  return JSON.stringify(sortKeysDeep(a)) === JSON.stringify(sortKeysDeep(b));
}

/**
 * Refresh derived node data after config or input changes without rebuilding nodes,
 * preserving selection, positions, and measurements. This keeps Start input counts,
 * Transform mapping counts, and End output counts current.
 */
function withRefreshedNodeData(
  nodes: WorkflowFlowNode[],
  definition: WorkflowDefinition
): WorkflowFlowNode[] {
  const dataById = new Map(definitionToFlow(definition).nodes.map((node) => [node.id, node.data]));
  let changed = false;
  const next = nodes.map((node) => {
    const fresh = dataById.get(node.id);
    if (!fresh) return node;
    const merged = { ...node.data, ...fresh, status: node.data.status };
    if (JSON.stringify(merged) === JSON.stringify(node.data)) return node;
    changed = true;
    return { ...node, data: merged };
  });
  return changed ? next : nodes;
}

/** Use id and baseVersion to identify a different server draft; the draft object itself may be recreated on every render. */
function draftKeyOf(workflowId: number, draft: WorkflowVersionDetail): string {
  return `${workflowId}:${draft.id}:${draft.baseVersion}:${draft.definitionSha256 || ''}`;
}

function tokenOf(draft: WorkflowVersionDetail): DraftToken | null {
  return draft.id > 0 && draft.definitionSha256
    ? { draftId: draft.id, baseVersion: draft.baseVersion, definitionSha256: draft.definitionSha256 }
    : null;
}

function conflictTarget(data: unknown): DraftToken | null {
  if (!data || typeof data !== 'object') return null;
  const value = data as Record<string, unknown>;
  if (!Number.isSafeInteger(value.draftVersionId) || (value.draftVersionId as number) <= 0
      || !Number.isSafeInteger(value.currentBaseVersion) || (value.currentBaseVersion as number) < 0
      || typeof value.currentDefinitionSha256 !== 'string' || !value.currentDefinitionSha256.trim()) return null;
  return { draftId: value.draftVersionId as number, baseVersion: value.currentBaseVersion as number, definitionSha256: value.currentDefinitionSha256 };
}

function sameToken(a: DraftToken | null, b: DraftToken): boolean {
  return !!a && a.draftId === b.draftId && a.baseVersion === b.baseVersion && a.definitionSha256 === b.definitionSha256;
}

export function useWorkflowEditor(options: UseWorkflowEditorOptions): UseWorkflowEditorResult {
  const { workflowId, draft, onVersionConflict, onSaved } = options;
  const { t } = useTranslation();
  const sessionEpoch = useRef(getSessionEpoch());
  const ownsWorkflow = useWorkflowOwner(workflowId);

  const initialSnapshot = useMemo(() => snapshotOf(draft.definition), [draft.definition]);
  /** Normalize the initial definition too: infer condition handles and omit the implicit out handle so no-op comparisons use a consistent baseline. */
  const initialDefinition = useMemo(
    () => flowToDefinition(initialSnapshot.nodes, initialSnapshot.edges, draft.definition),
    [initialSnapshot, draft.definition]
  );

  const [snapshot, setSnapshot] = useState<EditorSnapshot>(initialSnapshot);
  /** Update the definition only on structural commits. Selection and intermediate drag positions must not change callback dependencies. */
  const [definition, setDefinition] = useState<WorkflowDefinition>(initialDefinition);
  const [dirty, setDirty] = useState(false);
  /** Increment on each edit so a new change resets the debounce independently of callback identity. */
  const [saveSeq, setSaveSeq] = useState(0);
  const [saving, setSaving] = useState(false);
  const [lastSavedAt, setLastSavedAt] = useState<number | null>(null);
  // Legacy local drafts have no trustworthy owner; recovery is disabled.
  const localDraft: StoredDraft | null = null;

  const historyRef = useRef(new HistoryStack<EditorSnapshot>());
  const snapshotRef = useRef<EditorSnapshot>(initialSnapshot);
  const definitionRef = useRef<WorkflowDefinition>(initialDefinition);
  /** The optimistic lock token is the draft row's baseVersion. The server increments it on each save. */
  const baseVersionRef = useRef<number>(draft.baseVersion);
  const originRef = useRef<{ token?: DraftToken; expectedAbsent?: true }>(
    tokenOf(draft) ? { token: tokenOf(draft)! } : draft.id <= 0 ? { expectedAbsent: true } : {}
  );
  const conflictRef = useRef(false);
  const conflictTargetRef = useRef<DraftToken | null>(null);
  const dirtyRef = useRef(false);
  /** Increment on each structural edit. A successful save clears dirty only if the generation is unchanged. */
  const editGenerationRef = useRef(0);
  /** Increment when workflowId changes so late save responses from the old workflow can be discarded. */
  const workflowEpochRef = useRef(0);
  const saveInFlightRef = useRef<Promise<boolean> | null>(null);
  const copyInFlightRef = useRef<Promise<boolean> | null>(null);
  const discardRef = useRef<{ epoch: number; generation: number } | null>(null);
  const queueGenerationRef = useRef(0);
  const activeSaveRef = useRef<Promise<boolean> | null>(null);
  const loadedDraftKeyRef = useRef<string>(draftKeyOf(workflowId, draft));
  const previousWorkflowIdRef = useRef(workflowId);
  const memoryDraftsRef = useRef(new Map<number, { snapshot: EditorSnapshot; definition: WorkflowDefinition; origin: { token?: DraftToken; expectedAbsent?: true }; baseVersion: number }>());
  const [memoryDraftIds, setMemoryDraftIds] = useState<number[]>([]);
  const [canUndo, setCanUndo] = useState(false);
  const [canRedo, setCanRedo] = useState(false);

  /** Mirror mutable history depth from the ref into state for render-time access. */
  const syncHistoryFlags = useCallback(() => {
    setCanUndo(historyRef.current.canUndo);
    setCanRedo(historyRef.current.canRedo);
  }, []);

  const markDirty = useCallback(() => {
    editGenerationRef.current += 1;
    dirtyRef.current = true;
    setDirty(true);
    setSaveSeq((seq) => seq + 1);
  }, []);

  const applySnapshot = useCallback((next: EditorSnapshot) => {
    const nextDefinition = flowToDefinition(next.nodes, next.edges, {
      schemaVersion: 1,
      defaultOnUpstreamFailure: next.meta.defaultOnUpstreamFailure,
      onRejection: next.meta.onRejection,
      variables: next.meta.variables,
      nodes: Object.values(next.configs),
      edges: [],
    });
    const applied = { ...next, nodes: withRefreshedNodeData(next.nodes, nextDefinition) };
    snapshotRef.current = applied;
    definitionRef.current = nextDefinition;
    setSnapshot(applied);
    setDefinition(nextDefinition);
    markDirty();
    syncHistoryFlags();
  }, [markDirty, syncHistoryFlags]);

  const commit = useCallback(
    (label: string, next: EditorSnapshot) => {
      const nextDefinition = flowToDefinition(next.nodes, next.edges, {
        schemaVersion: 1,
        defaultOnUpstreamFailure: next.meta.defaultOnUpstreamFailure,
        onRejection: next.meta.onRejection,
        variables: next.meta.variables,
        nodes: Object.values(next.configs),
        edges: [],
      });
      // Selection is not serialized. A structurally identical commit updates only the React Flow snapshot, without adding history or marking dirty.
      if (definitionsEqual(nextDefinition, definitionRef.current)) {
        snapshotRef.current = next;
        setSnapshot(next);
        return;
      }
      historyRef.current.push(label, snapshotRef.current, next);
      applySnapshot(next);
    },
    [applySnapshot]
  );

  const onNodesChange = useCallback((changes: NodeChange<WorkflowFlowNode>[]) => {
    if (discardRef.current && changes.some((change) => change.type !== 'select' && change.type !== 'dimensions')) editGenerationRef.current += 1;
    // Keep selection and intermediate drag positions out of undo history. Commit one move in onNodeDragStop.
    const next = { ...snapshotRef.current, nodes: applyNodeChanges(changes, snapshotRef.current.nodes) };
    snapshotRef.current = next;
    setSnapshot(next);
  }, []);

  const onEdgesChange = useCallback((changes: EdgeChange<WorkflowFlowEdge>[]) => {
    if (discardRef.current && changes.some((change) => change.type !== 'select')) editGenerationRef.current += 1;
    const next = { ...snapshotRef.current, edges: applyEdgeChanges(changes, snapshotRef.current.edges) };
    snapshotRef.current = next;
    setSnapshot(next);
  }, []);

  const updateNode = useCallback(
    (key: string, patch: Partial<WorkflowNode>) => {
      const current = snapshotRef.current.configs[key];
      if (!current) return;
      const updated = { ...current, ...patch };
      // Refresh the rendered node name and summary so changes to config do not leave stale node.data values.
      const flowData = flowNodeOf(updated, snapshotRef.current.meta.variables).data;
      const fields = Object.keys(patch).sort().join(',');
      commit(`config:${key}:${fields}`, {
        ...snapshotRef.current,
        nodes: snapshotRef.current.nodes.map((node) =>
          node.id === key
            ? { ...node, data: { ...node.data, ...flowData, status: node.data.status } }
            : node
        ),
        configs: { ...snapshotRef.current.configs, [key]: updated },
      });
    },
    [commit]
  );

  const updateMeta = useCallback(
    (patch: Partial<WorkflowMeta>, label = 'meta') => {
      const meta = { ...snapshotRef.current.meta, ...patch };
      // Variable changes affect Start's inputCount. Recompute derived node data together.
      const nodes = snapshotRef.current.nodes.map((node) => {
        const config = snapshotRef.current.configs[node.id];
        if (!config) return node;
        const flowData = flowNodeOf(config, meta.variables).data;
        return { ...node, data: { ...node.data, ...flowData, status: node.data.status } };
      });
      commit(label, { ...snapshotRef.current, meta, nodes });
    },
    [commit]
  );

  const undo = useCallback(() => {
    const previous = historyRef.current.undo();
    if (!previous) {
      message.info(t('workflow.editor.nothingToUndo'));
      return;
    }
    applySnapshot(previous);
  }, [applySnapshot, t]);

  /**
   * Save using the chosen conflict policy: reject (the default, with a 409 dialog),
   * overwrite, or copy.
   *
   * Capture definition, baseVersion, and edit generation when starting the request.
   * If more edits arrive before success, keep dirty set and schedule a trailing save.
   */
  const runSave = useCallback(
    async (onConflict: SaveDraftRequest['onConflict'], target?: DraftToken) => {
      if (!ownsWorkflow() || sessionEpoch.current !== getSessionEpoch()) return false;
      const requestEpoch = workflowEpochRef.current;
      const requestGeneration = editGenerationRef.current;
      const definitionSnapshot = definitionRef.current;
      const baseVersionSnapshot = baseVersionRef.current;
      if (onConflict === 'overwrite') {
        if (!target || !sameToken(conflictTargetRef.current, target)) return false;
        conflictTargetRef.current = null; // Each confirmation authorizes at most one attempt.
      }
      if (onConflict === 'copy' && !originRef.current.token) {
        onVersionConflict({ localBaseVersion: baseVersionSnapshot, target: conflictTargetRef.current });
        return false;
      }
      if (onConflict !== 'copy' && onConflict !== 'overwrite' && (conflictRef.current || (!originRef.current.token && !originRef.current.expectedAbsent))) {
        onVersionConflict({ localBaseVersion: baseVersionSnapshot, target: conflictTargetRef.current });
        return false;
      }
      setSaving(true);
      try {
        const res = await saveWorkflowDraft(workflowId, {
          definition: definitionSnapshot,
          ...(onConflict === 'overwrite' ? target : originRef.current.token || { expectedAbsent: true as const, baseVersion: 0 }),
          onConflict,
        });
        // After a workflow switch, the old response must not update the token or clear dirty.
        if (!ownsWorkflow() || requestEpoch !== workflowEpochRef.current || sessionEpoch.current !== getSessionEpoch()) return false;

        if (res.code === 200 && res.data) {
          const token = tokenOf(res.data);
          if (!token) {
            originRef.current = {};
            message.error(t('workflow.editor.saveFailed'));
            return false;
          }
          // Use the updated token returned by the server unchanged on the next save.
          baseVersionRef.current = res.data.baseVersion;
          originRef.current = { token };
          conflictRef.current = false;
          conflictTargetRef.current = null;
          setLastSavedAt(Date.now());
          onSaved?.(res.data);
          if (discardRef.current) {
            return false;
          }
          if (editGenerationRef.current === requestGeneration) {
            dirtyRef.current = false;
            setDirty(false);
            return true;
          } else {
            // Keep edits made during the request in memory and reset the debounce for a trailing save.
            setSaveSeq((seq) => seq + 1);
            return false;
          }
        } else if (res.code === 409) {
          conflictRef.current = true;
          conflictTargetRef.current = conflictTarget(res.data);
          onVersionConflict({ localBaseVersion: baseVersionSnapshot, target: conflictTargetRef.current });
          message.error(res.message || t('workflow.editor.saveFailed'));
        } else {
          // After a network or server failure, keep the edits in memory.
          message.error(res.message || t('workflow.editor.saveFailed'));
        }
        return false;
      } catch {
        if (!ownsWorkflow() || requestEpoch !== workflowEpochRef.current || sessionEpoch.current !== getSessionEpoch()) return false;
        message.error(t('workflow.editor.saveFailed'));
        return false;
      } finally {
        if (ownsWorkflow() && requestEpoch === workflowEpochRef.current) setSaving(false);
      }
    },
    [workflowId, ownsWorkflow, onVersionConflict, onSaved, t]
  );

  /** Allow one save request at a time. Queue later saves and overwrites so each uses the correct token. */
  const saveWithConflictPolicy = useCallback(
    (onConflict: SaveDraftRequest['onConflict'], target?: DraftToken) => {
      if (discardRef.current) return Promise.resolve(false);
      if (onConflict === 'copy' && copyInFlightRef.current) return copyInFlightRef.current;
      const epoch = workflowEpochRef.current;
      const queueGeneration = queueGenerationRef.current;
      const pending = saveInFlightRef.current;
      const task = (async () => {
        if (pending) await pending;
        if (epoch !== workflowEpochRef.current || queueGeneration !== queueGenerationRef.current || discardRef.current) return false;
        const active = runSave(onConflict, target);
        activeSaveRef.current = active;
        try { return await active; } finally { if (activeSaveRef.current === active) activeSaveRef.current = null; }
      })();
      saveInFlightRef.current = task;
      if (onConflict === 'copy') copyInFlightRef.current = task;
      const cleanup = () => {
        if (saveInFlightRef.current === task) saveInFlightRef.current = null;
        if (copyInFlightRef.current === task) copyInFlightRef.current = null;
      };
      void task.then(cleanup, cleanup);
      return task;
    },
    [runSave]
  );

  /** For automatic or manual save, wait for any pending save before checking the latest dirty state. */
  const saveNow = useCallback(async (force = false) => {
    if (discardRef.current) return false;
    const generation = editGenerationRef.current;
    const epoch = workflowEpochRef.current;
    const queueGeneration = queueGenerationRef.current;
    const pending = saveInFlightRef.current;
    if (pending && !(await pending)) return false;
    if (epoch !== workflowEpochRef.current || generation !== editGenerationRef.current || queueGeneration !== queueGenerationRef.current || discardRef.current) return false;
    if (!force && !dirtyRef.current) return true;
    const saved = await saveWithConflictPolicy('reject');
    return saved && epoch === workflowEpochRef.current && generation === editGenerationRef.current && (force || !dirtyRef.current);
  }, [saveWithConflictPolicy]);

  const redo = useCallback(() => {
    const next = historyRef.current.redo();
    if (!next) {
      message.info(t('workflow.editor.nothingToRedo'));
      return;
    }
    applySnapshot(next);
  }, [applySnapshot, t]);

  // Automatically PUT after 1.5 seconds without an edit. Each change to saveSeq resets the timer.
  useEffect(() => {
    if (!dirty) return;
    const timer = window.setTimeout(() => {
      void saveNow();
    }, SAVE_DEBOUNCE_MS);
    return () => window.clearTimeout(timer);
  }, [dirty, saveSeq, saveNow]);

  // Warn before unloading the page with unsaved changes.
  useEffect(() => {
    const handler = (event: BeforeUnloadEvent) => {
      if (!dirtyRef.current && memoryDraftsRef.current.size === 0) return;
      event.preventDefault();
      event.returnValue = '';
    };
    window.addEventListener('beforeunload', handler);
    return () => window.removeEventListener('beforeunload', handler);
  }, []);

  /** Replace the local draft with the server copy, clear history and dirty state, update the token, and invalidate old asynchronous responses. */
  const adoptDraft = useCallback(
    (next: WorkflowVersionDetail) => {
      const restored = snapshotOf(next.definition);
      const normalized = flowToDefinition(restored.nodes, restored.edges, next.definition);
      workflowEpochRef.current += 1;
      discardRef.current = null;
      queueGenerationRef.current += 1;
      saveInFlightRef.current = null;
      activeSaveRef.current = null;
      copyInFlightRef.current = null;
      editGenerationRef.current = 0;
      snapshotRef.current = restored;
      definitionRef.current = normalized;
      baseVersionRef.current = next.baseVersion;
      originRef.current = tokenOf(next) ? { token: tokenOf(next)! } : next.id <= 0 ? { expectedAbsent: true } : {};
      conflictRef.current = false;
      conflictTargetRef.current = null;
      historyRef.current.clear();
      setSnapshot(restored);
      setDefinition(normalized);
      dirtyRef.current = false;
      setDirty(false);
      setSaving(false);
      syncHistoryFlags();
    },
    [syncHistoryFlags]
  );

  // Reset on workflow switches even if the current snapshot is nonempty; nodes must not carry over into another workflow.
  useEffect(() => {
    const key = draftKeyOf(workflowId, draft);
    if (previousWorkflowIdRef.current !== workflowId) {
      const previousId = previousWorkflowIdRef.current;
      if (dirtyRef.current) {
        const pending = { snapshot: snapshotRef.current, definition: definitionRef.current, origin: originRef.current, baseVersion: baseVersionRef.current };
        memoryDraftsRef.current.set(previousId, pending);
        message.warning(t('workflow.editor.saveFailed'));
      }
      previousWorkflowIdRef.current = workflowId;
      loadedDraftKeyRef.current = key;
      adoptDraft(draft);
      const pending = memoryDraftsRef.current.get(workflowId);
      if (pending) {
        memoryDraftsRef.current.delete(workflowId);
        snapshotRef.current = pending.snapshot;
        definitionRef.current = pending.definition;
        originRef.current = pending.origin;
        baseVersionRef.current = pending.baseVersion;
        setSnapshot(pending.snapshot);
        setDefinition(pending.definition);
        dirtyRef.current = true;
        setDirty(true);
        setSaveSeq((seq) => seq + 1);
      }
      setMemoryDraftIds([...memoryDraftsRef.current.keys()]);
      setLastSavedAt(null);
      return;
    }
    // On the initial fetch or a server reload, replace the draft only when its key changes, not when its object reference changes.
    if (loadedDraftKeyRef.current !== key && !dirtyRef.current) {
      loadedDraftKeyRef.current = key;
      adoptDraft(draft);
    }
  }, [workflowId, draft, adoptDraft, t]);

  const hasUnsavedMemoryDrafts = useCallback(() => memoryDraftsRef.current.size > 0, []);
  const hasUnsavedChanges = useCallback(() => dirtyRef.current || memoryDraftsRef.current.size > 0, []);

  const reloadFromServer = useCallback(
    (next: WorkflowVersionDetail) => {
      loadedDraftKeyRef.current = draftKeyOf(workflowId, next);
      adoptDraft(next);
    },
    [workflowId, adoptDraft]
  );

  const getDiscardCheckpoint = useCallback(() => ({ epoch: workflowEpochRef.current, generation: editGenerationRef.current }), []);

  const beginDiscard = useCallback(async () => {
    if (discardRef.current) return null;
    const checkpoint = { epoch: workflowEpochRef.current, generation: editGenerationRef.current };
    discardRef.current = checkpoint;
    queueGenerationRef.current += 1;
    const active = activeSaveRef.current;
    try {
      if (active) await active;
    } catch {
      if (discardRef.current === checkpoint) {
        discardRef.current = null;
        if (dirtyRef.current) setSaveSeq((seq) => seq + 1);
      }
      return null;
    }
    if (discardRef.current !== checkpoint || checkpoint.epoch !== workflowEpochRef.current || checkpoint.generation !== editGenerationRef.current) {
      if (discardRef.current === checkpoint) {
        discardRef.current = null;
        if (dirtyRef.current) setSaveSeq((seq) => seq + 1);
      }
      return null;
    }
    return checkpoint;
  }, []);

  const endDiscard = useCallback((checkpoint: { epoch: number; generation: number }) => {
    if (discardRef.current === checkpoint) {
      discardRef.current = null;
      if (dirtyRef.current) setSaveSeq((seq) => seq + 1);
    }
  }, []);

  const discardAndReload = useCallback((next: WorkflowVersionDetail, checkpoint: { epoch: number; generation: number }) => {
    if (discardRef.current !== checkpoint) return false;
    if (checkpoint.epoch !== workflowEpochRef.current || checkpoint.generation !== editGenerationRef.current) {
      discardRef.current = null;
      if (dirtyRef.current) setSaveSeq((seq) => seq + 1);
      return false;
    }
    loadedDraftKeyRef.current = draftKeyOf(workflowId, next);
    adoptDraft(next);
    return true;
  }, [workflowId, adoptDraft]);

  const overwriteDraft = useCallback(async (target: DraftToken) => {
    return saveWithConflictPolicy('overwrite', target);
  }, [saveWithConflictPolicy]);

  const saveDraftAsCopy = useCallback(async () => {
    return saveWithConflictPolicy('copy');
  }, [saveWithConflictPolicy]);

  const exportDefinition = useCallback(() => definitionRef.current, []);

  const getSnapshot = useCallback(() => snapshotRef.current, []);

  // Kept for the existing UI interface; unowned legacy data is never accessed.
  const restoreLocalDraft = useCallback(() => {}, []);
  const discardLocalDraft = useCallback(() => {}, []);

  return {
    nodes: snapshot.nodes,
    edges: snapshot.edges,
    meta: snapshot.meta,
    definition,
    dirty,
    saving,
    lastSavedAt,
    canUndo,
    canRedo,
    localDraft,
    onNodesChange,
    onEdgesChange,
    commit,
    updateNode,
    updateMeta,
    undo,
    redo,
    getSnapshot,
    saveNow,
    overwriteDraft,
    saveDraftAsCopy,
    reloadFromServer,
    getDiscardCheckpoint,
    beginDiscard,
    endDiscard,
    discardAndReload,
    hasUnsavedMemoryDrafts,
    hasUnsavedChanges,
    memoryDraftIds,
    exportDefinition,
    restoreLocalDraft,
    discardLocalDraft,
  };
}
