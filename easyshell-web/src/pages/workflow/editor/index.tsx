import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { matchPath, useBlocker, useNavigate, useParams } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Col,
  Drawer,
  Dropdown,
  Modal,
  Row,
  Space,
  Spin,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import {
  AppstoreOutlined,
  ArrowLeftOutlined,
  CheckCircleOutlined,
  CloudUploadOutlined,
  DeploymentUnitOutlined,
  MoreOutlined,
  PlusOutlined,
  FileTextOutlined,
  PlayCircleOutlined,
  QuestionCircleOutlined,
  RedoOutlined,
  SaveOutlined,
  UndoOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import { theme } from 'antd';
import {
  getWorkflowDetail,
  getWorkflowVersion,
  issuesOf,
  publishWorkflow,
  triggerWorkflowRun,
  validateWorkflow,
} from '../api';
import type { DraftToken, PublishRequest } from '../api';
import type {
  ValidationIssue,
  WorkflowDefinition,
  WorkflowDetail,
  WorkflowNode,
  WorkflowNodeType,
  WorkflowVersionDetail,
  WorkflowVersionSummary,
  VariableSpec,
} from '../types';
import {
  autoLayoutPositions,
  checkConnection,
  computeDeleteImpact,
  createWorkflowNode,
  edgeIdFor,
  ensureEntryExit,
  flowNodeOf,
  nextNodeKey,
  type WorkflowFlowEdge,
  type WorkflowFlowNode,
} from '../graph';
import WorkflowCanvas from './canvas/WorkflowCanvas';
import NodePalette from './NodePalette';
import DefinitionJsonView from './DefinitionJsonView';
import { EdgeEditModal, PublishModal, TriggerModal, VersionConflictModal } from './modals';
import { snapshotOf, useWorkflowEditor } from './useWorkflowEditor';
import { buildClipboardPayload, writeClipboard } from './canvas/clipboard';
import { NodeInspector } from './inspector/NodeInspector';
import { HelpDrawer } from './inspector/HelpDrawer';
import { TemplateGallery } from './templates/TemplateGallery';
import type { WorkflowTemplateId } from './templates';
import '../workflow.css';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';

const { Title, Text } = Typography;

const EMPTY_DEFINITION: WorkflowDefinition = {
  schemaVersion: 1,
  defaultOnUpstreamFailure: 'skip',
  onRejection: 'abort',
  variables: {},
  nodes: [],
  edges: [],
};

const EMPTY_DRAFT: WorkflowVersionDetail = {
  id: 0,
  version: 0,
  baseVersion: 0,
  isValid: false,
  createdAt: '',
  definition: EMPTY_DEFINITION,
};

const FIXED_TYPES: WorkflowNodeType[] = ['start', 'end'];

function validWorkflowId(id: string | undefined): boolean {
  return !!id && /^[1-9]\d*$/.test(id) && Number.isSafeInteger(Number(id));
}

function isFixedNode(node: WorkflowNode): boolean {
  return FIXED_TYPES.includes(node.type);
}

/** Use a Drawer for the inspector below 1200 px and switch layouts on resize. */
function useNarrowLayout(): boolean {
  const [narrow, setNarrow] = useState(() => typeof window !== 'undefined' && window.innerWidth < 1200);
  useEffect(() => {
    const onChange = () => setNarrow(window.innerWidth < 1200);
    window.addEventListener('resize', onChange);
    return () => window.removeEventListener('resize', onChange);
  }, []);
  return narrow;
}

const WorkflowEditorPageContent: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const workflowId = Number(id);
  const navigate = useNavigate();
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const narrow = useNarrowLayout();

  const [detail, setDetail] = useState<WorkflowDetail | null>(null);
  const [draft, setDraft] = useState<WorkflowVersionDetail>(EMPTY_DRAFT);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [pendingDelete, setPendingDelete] = useState<{ nodeKeys: string[]; edgeIds: string[] } | null>(null);
  const [editingEdgeId, setEditingEdgeId] = useState<string | null>(null);
  const [publishOpen, setPublishOpen] = useState(false);
  const [publishIssues, setPublishIssues] = useState<ValidationIssue[]>([]);
  const [publishLoading, setPublishLoading] = useState(false);
  const [publishToken, setPublishToken] = useState<PublishRequest | null>(null);
  const publishSnapshot = useRef<string | null>(null);
  const savedDraft = useRef<WorkflowVersionSummary | null>(null);
  const [triggerVersion, setTriggerVersion] = useState<WorkflowVersionDetail | null>(null);
  const triggerOpen = triggerVersion !== null;
  const [triggerLoading, setTriggerLoading] = useState(false);
  const [emptyGuideDismissed, setEmptyGuideDismissed] = useState(false);
  const [conflictOpen, setConflictOpen] = useState(false);
  const [conflictTarget, setConflictTarget] = useState<DraftToken | null>(null);
  const [conflictBusy, setConflictBusy] = useState(false);
  const discardInFlight = useRef(false);
  const [helpOpen, setHelpOpen] = useState(false);
  const [templatesOpen, setTemplatesOpen] = useState(false);
  const [validateOpen, setValidateOpen] = useState(false);
  const [jsonOpen, setJsonOpen] = useState(false);
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [validateIssues, setValidateIssues] = useState<ValidationIssue[]>([]);
  const [validateLoading, setValidateLoading] = useState(false);
  const detailGeneration = useRef(0);
  const activeWorkflow = useRef(workflowId);
  useLayoutEffect(() => {
    activeWorkflow.current = workflowId;
    return () => { detailGeneration.current += 1; };
  }, [workflowId]);

  const loadDetail = useCallback(async () => {
    const generation = ++detailGeneration.current;
    const epoch = getSessionEpoch();
    const current = () => epoch === getSessionEpoch() && activeWorkflow.current === workflowId && detailGeneration.current === generation;
    setConflictBusy(false);
    setConflictOpen(false);
    setConflictTarget(null);
    setLoading(true);
    setLoadError(null);
    try {
      const res = await getWorkflowDetail(workflowId);
      if (!current()) return;
      if (res.code === 200 && res.data) {
        setDetail(res.data);
        if (res.data.draft) {
          savedDraft.current = res.data.draft;
          setDraft(res.data.draft);
        } else if (res.data.workflow.currentVersionId) {
          savedDraft.current = null;
          // When a published workflow has no draft, display the published version. The next save creates a server draft.
          const versionRes = await getWorkflowVersion(workflowId, res.data.workflow.currentVersionId);
          if (!current()) return;
          if (versionRes.code === 200 && versionRes.data) {
            setDraft({
              ...versionRes.data,
              // Use a sentinel ID distinct from a draft. Reusing EMPTY_DRAFT's 0:0 key
              // would prevent useWorkflowEditor from adopting the published definition.
              id: -1,
              version: 0,
              baseVersion: 0,
              isValid: true,
            });
          } else {
            setDraft(EMPTY_DRAFT);
          }
        } else {
          savedDraft.current = null;
          setDraft(EMPTY_DRAFT);
        }
      } else if (res.code === 404) {
        setLoadError('404');
      } else if (res.code === 403) {
        setLoadError('403');
      } else {
        setLoadError(res.message || 'error');
      }
    } catch {
      if (current()) setLoadError('error');
    } finally {
      if (current()) setLoading(false);
    }
  }, [workflowId]);

  useEffect(() => {
    if (!validWorkflowId(id)) {
      setLoadError('404');
      setLoading(false);
      return;
    }
    void loadDetail();
    return () => { detailGeneration.current += 1; };
  }, [id, workflowId, loadDetail]);

  const editor = useWorkflowEditor({
    workflowId,
    draft,
    onSaved: (saved) => { savedDraft.current = saved; },
    onVersionConflict: ({ target }) => { setConflictTarget(target); setConflictOpen(true); },
  });

  const { hasUnsavedChanges, memoryDraftIds } = editor;
  const blocker = useBlocker(useCallback(({ nextLocation }: { nextLocation: { pathname: string } }) => {
    if (!hasUnsavedChanges()) return false;
    const match = matchPath({ path: '/workflow/editor/:id', end: true }, nextLocation.pathname);
    return !match || !validWorkflowId(match.params.id);
  }, [hasUnsavedChanges]));
  useEffect(() => {
    if (blocker.state === 'blocked') blocker.reset();
  }, [blocker]);
  useLayoutEffect(() => {
    const beforeUnload = (event: BeforeUnloadEvent) => {
      if (!hasUnsavedChanges()) return;
      event.preventDefault();
      event.returnValue = '';
    };
    window.addEventListener('beforeunload', beforeUnload);
    return () => window.removeEventListener('beforeunload', beforeUnload);
  }, [hasUnsavedChanges]);

  // Destructure stable references so callbacks depend only on the values and functions they use.
  const {
    definition,
    commit,
    updateNode,
    updateMeta,
    saveNow,
    undo,
    redo,
    overwriteDraft,
    saveDraftAsCopy,
    beginDiscard,
    endDiscard,
    discardAndReload,
    getSnapshot,
    exportDefinition,
  } = editor;

  // Connection validation needs only node types and edge structure. The definition reference changes on structural commits.
  const connectionContext = useMemo(
    () => ({ nodes: definition.nodes, edges: definition.edges }),
    [definition]
  );

  const selectedNodeKeys = useMemo(() => editor.nodes.filter((node) => node.selected).map((node) => node.id), [editor.nodes]);
  const selectedEdgeCount = useMemo(() => editor.edges.filter((edge) => edge.selected).length, [editor.edges]);
  const activeNodeKey = selectedNodeKeys.length === 1 ? selectedNodeKeys[0] : null;
  const activeNode = useMemo(
    () => definition.nodes.find((node) => node.key === activeNodeKey) || null,
    [definition.nodes, activeNodeKey]
  );

  const selectNode = useCallback(
    (key: string) => {
      editor.onNodesChange(
        editor.nodes.map((node) => ({ id: node.id, type: 'select' as const, selected: node.id === key }))
      );
    },
    [editor.nodes, editor.onNodesChange]
  );

  /** Close the inspector with Escape even when focus is in its tabs or form and the canvas cannot receive the key event. */
  const clearSelection = useCallback(() => {
    editor.onNodesChange(
      editor.nodes.map((node) => ({ id: node.id, type: 'select' as const, selected: false }))
    );
  }, [editor.nodes, editor.onNodesChange]);

  useEffect(() => {
    const modalOpen =
      helpOpen || templatesOpen || publishOpen || triggerOpen || conflictOpen || validateOpen ||
      !!editingEdgeId || !!pendingDelete;
    if (modalOpen) return;
    const handler = (event: KeyboardEvent) => {
      if (event.key === 'Escape') clearSelection();
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, [
    clearSelection, helpOpen, templatesOpen, publishOpen, triggerOpen, conflictOpen, validateOpen,
    editingEdgeId, pendingDelete,
  ]);

  /* Commit structural changes to the undo stack and mark them dirty for debounced saving. */

  const handleConnect = useCallback(
    (connection: { source: string; target: string; sourceHandle?: string | null }) => {
      const rejection = checkConnection(connectionContext, connection);
      if (rejection) {
        message.warning(t(`workflow.canvas.reject.${rejection}`));
        return;
      }
      const edgeId = edgeIdFor(connection.source, connection.sourceHandle, connection.target);
      const sourceType = connectionContext.nodes.find((node) => node.key === connection.source)?.type;
      const newEdge: WorkflowFlowEdge = {
        id: edgeId,
        source: connection.source,
        target: connection.target,
        sourceHandle: connection.sourceHandle,
        type: 'workflowEdge',
        data: { sourceType },
        selected: true,
      };
      const current = getSnapshot();
      commit(`connect:${edgeId}`, {
        ...current,
        // Select the new edge in React Flow after connecting it. Do not persist selection in the definition.
        edges: [
          ...current.edges.map((edge) => (edge.selected ? { ...edge, selected: false } : edge)),
          newEdge,
        ],
      });
    },
    [connectionContext, commit, getSnapshot, t]
  );

  const handleDropNode = useCallback(
    (type: WorkflowNodeType, position: { x: number; y: number }) => {
      if (FIXED_TYPES.includes(type)) {
        message.info(t('workflow.canvas.fixedNodeOnly'));
        return;
      }
      const key = nextNodeKey(definition.nodes.map((n) => n.key));
      const node = createWorkflowNode(type, key, position, t(`workflow.node.type.${type}`));
      // Keep selected: true on React Flow nodes only; omit selection from the definition.
      const newNode: WorkflowFlowNode = { ...flowNodeOf(node, definition.variables), selected: true };
      const current = getSnapshot();
      commit(`add:${key}`, {
        ...current,
        nodes: [...current.nodes.map((n) => (n.selected ? { ...n, selected: false } : n)), newNode],
        configs: { ...current.configs, [key]: node },
      });
    },
    [commit, definition.nodes, definition.variables, getSnapshot, t]
  );

  const handleMoveNodes = useCallback(
    (moves: Array<{ id: string; position: { x: number; y: number } }>) => {
      const positionById = new Map(moves.map((move) => [move.id, move.position]));
      const current = getSnapshot();
      commit('move', {
        ...current,
        nodes: current.nodes.map((node) => {
          const position = positionById.get(node.id);
          return position ? { ...node, position } : node;
        }),
        configs: Object.fromEntries(
          Object.entries(current.configs).map(([key, node]) => [
            key,
            positionById.has(key) ? { ...node, position: positionById.get(key)! } : node,
          ])
        ),
      });
    },
    [commit, getSnapshot]
  );

  const handleRequestDelete = useCallback(
    (nodeKeys: string[], edgeIds: string[]) => {
      if (nodeKeys.length === 0 && edgeIds.length === 0) return;
      const fixedKeys = new Set(definition.nodes.filter(isFixedNode).map((node) => node.key));
      const deletableKeys = nodeKeys.filter((key) => !fixedKeys.has(key));
      if (deletableKeys.length === 0 && edgeIds.length === 0) {
        message.info(t('workflow.inspector.deleteDisabled'));
        return;
      }
      setPendingDelete({ nodeKeys: deletableKeys, edgeIds });
    },
    [definition.nodes, t]
  );

  const confirmDelete = useCallback(() => {
    if (!pendingDelete) return;
    const fixedKeys = new Set(definition.nodes.filter(isFixedNode).map((node) => node.key));
    const nodeSet = new Set(pendingDelete.nodeKeys.filter((key) => !fixedKeys.has(key)));
    const edgeSet = new Set(pendingDelete.edgeIds);
    const current = getSnapshot();
    commit('delete', {
      ...current,
      nodes: current.nodes.filter((n) => !nodeSet.has(n.id)),
      edges: current.edges.filter(
        (e) => !edgeSet.has(e.id) && !nodeSet.has(e.source) && !nodeSet.has(e.target)
      ),
      configs: Object.fromEntries(Object.entries(current.configs).filter(([key]) => !nodeSet.has(key))),
    });
    setPendingDelete(null);
    message.success(t('workflow.canvas.deleted'));
  }, [pendingDelete, definition.nodes, commit, getSnapshot, t]);

  const handleCopyNodes = useCallback(
    (nodeKeys: string[]) => {
      const fixedKeys = new Set(definition.nodes.filter(isFixedNode).map((node) => node.key));
      const copyable = nodeKeys.filter((key) => !fixedKeys.has(key));
      if (copyable.length === 0) {
        message.info(t('workflow.inspector.deleteDisabled'));
        return;
      }
      const nodes = definition.nodes.filter((n) => copyable.includes(n.key));
      void writeClipboard(buildClipboardPayload(nodes, definition.edges));
      message.success(t('workflow.canvas.copied', { count: nodes.length }));
    },
    [definition, t]
  );

  /** Regenerate keys for pasted copies, skipping existing keys, and offset the positions as a group. Exclude start and end nodes. */
  const pasteNodes = useCallback(
    (payload: { nodes: WorkflowNode[]; edges: WorkflowDefinition['edges'] }) => {
      const used = new Set(definition.nodes.map((n) => n.key));
      const keyMap: Record<string, string> = {};
      const nodes = payload.nodes
        .filter((node) => !isFixedNode(node))
        .map((node) => {
          const key = nextNodeKey(used);
          used.add(key);
          keyMap[node.key] = key;
          return { ...node, key, position: { x: node.position.x + 40, y: node.position.y + 40 } };
        });
      if (nodes.length === 0) {
        message.info(t('workflow.inspector.deleteDisabled'));
        return;
      }

      // Clear the previous selection and select the pasted nodes.
      const pastedNodes: WorkflowFlowNode[] = nodes.map((node) => ({
        ...flowNodeOf(node, definition.variables),
        selected: true,
      }));
      const pastedEdges: WorkflowFlowEdge[] = payload.edges
        .filter((edge) => keyMap[edge.from] && keyMap[edge.to])
        .map((edge) => {
          const from = keyMap[edge.from];
          const to = keyMap[edge.to];
          const sourceType = nodes.find((node) => node.key === from)?.type;
          const handle = edge.sourceHandle || (sourceType === 'condition' ? 'true' : 'out');
          return {
            id: edgeIdFor(from, handle, to),
            source: from,
            target: to,
            sourceHandle: handle,
            type: 'workflowEdge',
            data: {
              condition: edge.condition,
              onUpstreamFailure: edge.onUpstreamFailure,
              sourceType,
            },
          };
        });

      const current = getSnapshot();
      commit('paste', {
        ...current,
        nodes: [
          ...current.nodes.map((node) => (node.selected ? { ...node, selected: false } : node)),
          ...pastedNodes,
        ],
        edges: [
          ...current.edges.map((edge) => (edge.selected ? { ...edge, selected: false } : edge)),
          ...pastedEdges,
        ],
        configs: {
          ...current.configs,
          ...Object.fromEntries(nodes.map((node) => [node.key, node])),
        },
      });
    },
    [commit, definition.nodes, definition.variables, getSnapshot, t]
  );

  const handleDuplicateNodes = useCallback(
    (nodeKeys: string[]) => {
      if (nodeKeys.length === 0) return;
      const fixedKeys = new Set(definition.nodes.filter(isFixedNode).map((node) => node.key));
      const copyable = nodeKeys.filter((key) => !fixedKeys.has(key));
      if (copyable.length === 0) {
        message.info(t('workflow.inspector.deleteDisabled'));
        return;
      }
      pasteNodes({
        nodes: definition.nodes.filter((n) => copyable.includes(n.key)),
        edges: definition.edges,
      });
    },
    [definition, pasteNodes, t]
  );

  const handleAutoLayout = useCallback(() => {
    const positions = autoLayoutPositions(definition.nodes, definition.edges);
    const current = getSnapshot();
    commit('auto-layout', {
      ...current,
      nodes: current.nodes.map((node) => ({
        ...node,
        position: positions[node.id] || node.position,
      })),
      configs: Object.fromEntries(
        Object.entries(current.configs).map(([key, node]) => [
          key,
          positions[key] ? { ...node, position: positions[key] } : node,
        ])
      ),
    });
    message.success(t('workflow.canvas.autoLayoutDone'));
  }, [commit, definition, getSnapshot, t]);

  /* Add missing entry and exit nodes to legacy workflows */

  const missingStart = !definition.nodes.some((node) => node.type === 'start');
  const missingEnd = !definition.nodes.some((node) => node.type === 'end');

  const completeEntryExit = useCallback(() => {
    const current = exportDefinition();
    const { definition: ensured, addedKeys, changed } = ensureEntryExit(current);
    if (!changed) return;
    const nodes = ensured.nodes.map((node) =>
      addedKeys.includes(node.key)
        ? {
            ...node,
            name:
              node.type === 'start'
                ? t('workflow.node.type.start')
                : node.type === 'end'
                  ? t('workflow.node.type.end')
                  : node.name,
          }
        : node
    );
    const startNode = nodes.find((node) => node.type === 'start');
    const endNode = nodes.find((node) => node.type === 'end');
    const contentNodes = nodes.filter((node) => node.type !== 'start' && node.type !== 'end');
    const incoming = new Set(ensured.edges.map((edge) => edge.to));
    const outgoing = new Set(ensured.edges.map((edge) => edge.from));
    const entries = contentNodes.filter((node) => !incoming.has(node.key));
    const sinks = contentNodes.filter((node) => !outgoing.has(node.key));
    const edges = [...ensured.edges];
    const hasEdge = (from: string, to: string) =>
      edges.some((edge) => edge.from === from && edge.to === to);

    if (startNode && !edges.some((edge) => edge.from === startNode.key)) {
      // Start is a single-output node under DagValidator's edge rules.
      // Connect only the first existing entry. Leave the others for the user to connect based on validation feedback.
      for (const entry of entries.slice(0, 1)) {
        if (entry.key === startNode.key || entry.key === endNode?.key || hasEdge(startNode.key, entry.key)) continue;
        edges.push({ id: edgeIdFor(startNode.key, null, entry.key), from: startNode.key, to: entry.key });
      }
    }
    if (endNode && !edges.some((edge) => edge.to === endNode.key)) {
      for (const sink of sinks) {
        if (sink.key === endNode.key || sink.key === startNode?.key || hasEdge(sink.key, endNode.key)) continue;
        edges.push({ id: edgeIdFor(sink.key, null, endNode.key), from: sink.key, to: endNode.key });
      }
    }

    commit('complete-entry-exit', snapshotOf({ ...ensured, nodes, edges }));
    message.success(t('workflow.entryExit.done'));
  }, [commit, exportDefinition, t]);

  /* Publication, triggering, and validation */

  const openPublish = useCallback(async () => {
    setPublishToken(null);
    publishSnapshot.current = null;
    setPublishLoading(true);
    setPublishOpen(true);
    try {
      if (!(await saveNow(true))) {
        message.error(t('workflow.editor.saveFailed'));
        setPublishOpen(false);
        return;
      }
      const snapshot = JSON.stringify(exportDefinition());
      const saved = savedDraft.current;
      const detailRes = await getWorkflowDetail(workflowId);
      const current = detailRes.data?.draft;
      if (detailRes.code !== 200 || !saved || !current || !current.definitionSha256
          || saved.id !== current.id || saved.baseVersion !== current.baseVersion
          || saved.definitionSha256 !== current.definitionSha256 || snapshot !== JSON.stringify(exportDefinition())) {
        message.error(t('workflow.publish.failed'));
        setPublishOpen(false);
        return;
      }
      const res = await validateWorkflow(workflowId, current.definition);
      if (res.code !== 200 || !res.data || !res.data.valid || snapshot !== JSON.stringify(exportDefinition())) {
        if (res.code === 200 && res.data && snapshot === JSON.stringify(exportDefinition())) {
          setPublishIssues(issuesOf(res.data));
        } else {
          message.error(t('workflow.publish.failed'));
          setPublishOpen(false);
        }
        return;
      }
      setPublishIssues(issuesOf(res.data));
      publishSnapshot.current = snapshot;
      setPublishToken({ draftId: current.id, baseVersion: current.baseVersion, definitionSha256: current.definitionSha256 });
    } catch {
      message.error(t('workflow.publish.failed'));
      setPublishOpen(false);
    } finally {
      setPublishLoading(false);
    }
  }, [workflowId, saveNow, exportDefinition, t]);

  const confirmPublish = useCallback(async () => {
    if (!publishToken || publishSnapshot.current !== JSON.stringify(exportDefinition())) {
      message.error(t('workflow.publish.failed'));
      return;
    }
    setPublishLoading(true);
    try {
      if (!(await saveNow()) || publishSnapshot.current !== JSON.stringify(exportDefinition())) {
        message.error(t('workflow.editor.saveFailed'));
        setPublishToken(null);
        return;
      }
      const res = await publishWorkflow(workflowId, publishToken);
      if (res.code === 200) {
        message.success(t('workflow.publish.success'));
        setPublishOpen(false);
        setPublishToken(null);
        void loadDetail();
      } else if (res.code === 422) {
        setPublishIssues(issuesOf(res.data));
        setPublishToken(null);
      } else {
        message.error(res.message || t('workflow.publish.failed'));
        setPublishToken(null);
      }
    } catch {
      message.error(t('workflow.publish.failed'));
      setPublishToken(null);
    } finally {
      setPublishLoading(false);
    }
  }, [workflowId, publishToken, saveNow, exportDefinition, loadDetail, t]);

  const handleTrigger = useCallback(
    async (inputs: Record<string, unknown>, idempotencyKey: string) => {
      if (!triggerVersion) return;
      setTriggerLoading(true);
      try {
        const res = await triggerWorkflowRun(workflowId, { input: inputs, idempotencyKey, versionId: triggerVersion.id });
        if (res.code === 200 && res.data) {
          message.success(t('workflow.trigger.success'));
          setTriggerVersion(null);
          navigate(`/workflow/run/${res.data.id}`);
        } else if (res.code === 409) {
          message.warning(t('workflow.trigger.notPublished'));
        } else if (res.code === 429) {
          message.warning(t('workflow.trigger.concurrency'));
        } else {
          message.error(res.message || t('workflow.trigger.failed'));
        }
      } finally {
        setTriggerLoading(false);
      }
    },
    [workflowId, navigate, t, triggerVersion]
  );

  const openTrigger = useCallback(async () => {
    try {
      const res = await getWorkflowDetail(workflowId);
      if (res.code !== 200 || !res.data) {
        message.error(res.message || t('workflow.list.fetchFailed'));
        return;
      }
      const versionId = res.data.workflow.currentVersionId;
      if (!versionId) {
        message.warning(t('workflow.trigger.notPublished'));
        return;
      }
      const versionRes = await getWorkflowVersion(workflowId, versionId);
      if (versionRes.code !== 200 || !versionRes.data?.definition || versionRes.data.id !== versionId) {
        message.error(versionRes.message || t('workflow.list.fetchFailed'));
        return;
      }
      setTriggerVersion(versionRes.data);
    } catch {
      message.error(t('workflow.list.fetchFailed'));
    }
  }, [workflowId, t]);

  const runValidate = useCallback(async () => {
    setValidateOpen(true);
    setValidateLoading(true);
    try {
      const res = await validateWorkflow(workflowId, exportDefinition());
      setValidateIssues(res.code === 200 ? issuesOf(res.data) : []);
    } finally {
      setValidateLoading(false);
    }
  }, [workflowId, exportDefinition]);

  /* Templates */

  const applyTemplate = useCallback(
    (next: WorkflowDefinition, templateId: WorkflowTemplateId) => {
      commit('template', snapshotOf(next));
      setTemplatesOpen(false);
      message.success(t('workflow.template.applied', { name: t(`workflow.template.${templateId}.name`) }));
    },
    [commit, t]
  );

  /* Draft conflict choices (HTTP 409) */

  const handleOverwrite = useCallback(async () => {
    if (!conflictTarget) return;
    setConflictBusy(true);
    try {
      if (!(await overwriteDraft(conflictTarget))) return;
      setConflictOpen(false);
      message.success(t('workflow.conflict.overwriteDone'));
    } finally {
      setConflictBusy(false);
    }
  }, [overwriteDraft, conflictTarget, t]);

  const handleSaveCopy = useCallback(async () => {
    setConflictBusy(true);
    try {
      // Saving a copy creates a draft row using onConflict=copy; it does not create a new workflow.
      if (!(await saveDraftAsCopy())) return;
      setConflictOpen(false);
      message.success(t('workflow.conflict.copyCreated'));
      await loadDetail();
    } finally {
      setConflictBusy(false);
    }
  }, [saveDraftAsCopy, loadDetail, t]);

  const handleDiscard = useCallback(async () => {
    if (discardInFlight.current) return;
    discardInFlight.current = true;
    const generation = ++detailGeneration.current;
    setConflictBusy(true);
    let checkpoint: Awaited<ReturnType<typeof beginDiscard>> = null;
    try {
      checkpoint = await beginDiscard();
      if (!checkpoint || activeWorkflow.current !== workflowId || detailGeneration.current !== generation) return;
      const res = await getWorkflowDetail(workflowId);
      if (activeWorkflow.current !== workflowId || detailGeneration.current !== generation) return;
      if (res.code === 200 && res.data) {
        let replacement = res.data.draft ?? EMPTY_DRAFT;
        if (!res.data.draft && res.data.workflow.currentVersionId) {
          const version = await getWorkflowVersion(workflowId, res.data.workflow.currentVersionId);
          if (activeWorkflow.current !== workflowId || detailGeneration.current !== generation) return;
          if (version.code !== 200 || !version.data) {
            message.error(t('workflow.list.fetchFailed'));
            return;
          }
          replacement = { ...version.data, id: -1, version: 0, baseVersion: 0, isValid: true };
        }
        if (!discardAndReload(replacement, checkpoint)) return;
        savedDraft.current = res.data.draft ?? null;
        setDraft(replacement);
        setDetail(res.data);
        setConflictOpen(false);
        message.info(t('workflow.conflict.discarded'));
      } else {
        message.error(t('workflow.list.fetchFailed'));
      }
    } catch {
      if (activeWorkflow.current === workflowId && detailGeneration.current === generation) {
        message.error(t('workflow.list.fetchFailed'));
      }
    } finally {
      if (checkpoint) endDiscard(checkpoint);
      discardInFlight.current = false;
      if (activeWorkflow.current === workflowId && detailGeneration.current === generation) setConflictBusy(false);
    }
  }, [workflowId, beginDiscard, endDiscard, discardAndReload, t]);

  /* Render */

  const editingEdge = useMemo(() => {
    if (!editingEdgeId) return null;
    const edge = editor.edges.find((e) => e.id === editingEdgeId);
    if (!edge) return null;
    return {
      id: edge.id,
      from: edge.source,
      to: edge.target,
      sourceHandle: edge.sourceHandle,
      condition: edge.data?.condition,
      onUpstreamFailure: edge.data?.onUpstreamFailure as 'abort' | 'skip' | 'partial' | undefined,
    };
  }, [editingEdgeId, editor.edges]);

  const deleteImpact = useMemo(
    () => (pendingDelete ? computeDeleteImpact(pendingDelete.nodeKeys, definition.edges) : null),
    [pendingDelete, definition.edges]
  );

  const handleOpenNodeConfig = useCallback(
    (key: string) => {
      selectNode(key);
    },
    [selectNode]
  );

  const handleSaveDraft = useCallback(async () => {
    const saved = await saveNow();
    if (saved) message.success(t('workflow.editor.saved'));
  }, [saveNow, t]);

  const handleSaveStartVariables = useCallback(
    (variables: Record<string, VariableSpec>, label = 'start-variables') => {
      updateMeta({ variables }, label);
    },
    [updateMeta]
  );

  const canvasEmpty = definition.nodes.filter((node) => node.type !== 'start' && node.type !== 'end').length === 0;

  const inspector = activeNode ? (
    <NodeInspector
      node={activeNode}
      workflowId={workflowId}
      definition={definition}
      onSave={updateNode}
      onSaveMeta={handleSaveStartVariables}
      onRequestDelete={(key) => handleRequestDelete([key], [])}
      remoteOptions
    />
  ) : null;

  const unsavedNotice = (editor.dirty || memoryDraftIds.length > 0) && (
    <Alert
      className="wf-unsaved-notice"
      type="warning"
      showIcon
      message={t('workflow.editor.unsavedNavigationTitle')}
      description={<Space direction="vertical" size={0}>
        <span>{t('workflow.editor.unsavedNavigationDesc')}</span>
        <span>{t('workflow.editor.memoryOnlyWarning')}</span>
      </Space>}
      action={memoryDraftIds.length > 0 ? <Space wrap>{memoryDraftIds.map((draftId) => (
        <Button key={draftId} onClick={() => navigate(`/workflow/editor/${draftId}`)}>
          {t('workflow.editor.returnToMemoryDraft', { id: draftId })}
        </Button>
      ))}</Space> : undefined}
    />
  );

  if (loading) {
    return (
      <div style={{ padding: 16 }}>
        {unsavedNotice}
        <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 160 }}><Spin size="large" /></div>
      </div>
    );
  }

  if (loadError) {
    return (
      <div style={{ padding: 16 }}>
        {unsavedNotice}
        {loadError === '403' ? (
          <Alert type="error" showIcon message={t('workflow.error.403')} description={t('workflow.error.403Desc')} />
        ) : loadError === '404' ? (
          <Alert type="error" showIcon message={t('workflow.error.404')} description={t('workflow.error.404Desc')} />
        ) : (
          <Alert type="error" showIcon message={t('workflow.error.generic')} description={loadError} />
        )}
        <Button style={{ marginTop: 16 }} onClick={() => navigate('/workflow')}>
          {t('workflow.error.backToList')}
        </Button>
      </div>
    );
  }

  return (
    <div className="wf-editor-page">
      {unsavedNotice}
      <Card size="small" className="wf-editor-toolbar" styles={{ body: { padding: '10px 16px' } }}>
        <Row gutter={[12, 12]} align="middle">
          <Col flex="auto">
            <Space size={10} wrap>
              <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/workflow')} aria-label={t('workflow.error.backToList')} />
              <Title level={5} style={{ margin: 0, color: token.colorText }}>
                {detail?.workflow.name || `#${workflowId}`}
              </Title>
              <Tag color={detail?.workflow.status === 'published' ? 'green' : 'default'}>
                {t(`workflow.status.${detail?.workflow.status || 'draft'}`)}
              </Tag>
              {editor.dirty ? <Tag color="orange">{t('workflow.editor.dirty')}</Tag> : <Tag>{t('workflow.editor.saved')}</Tag>}
              {editor.lastSavedAt && (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {t('workflow.editor.lastSaved', { time: new Date(editor.lastSavedAt).toLocaleTimeString(i18n.language) })}
                </Text>
              )}
              {selectedNodeKeys.length > 1 && (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {t('workflow.editor.selectedCount', { count: selectedNodeKeys.length })}
                </Text>
              )}
              {selectedEdgeCount > 0 && (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {t('workflow.editor.selectedEdges', { count: selectedEdgeCount })}
                </Text>
              )}
            </Space>
          </Col>
          <Col>
            <Space size={8} wrap>
              <span className="wf-editor-aux-actions">
                <Space size={8} wrap>
                  <Tooltip title={t('workflow.editor.undo')}>
                    <Button type="text" icon={<UndoOutlined />} disabled={!editor.canUndo} onClick={undo} data-testid="undo" />
                  </Tooltip>
                  <Tooltip title={t('workflow.editor.redo')}>
                    <Button type="text" icon={<RedoOutlined />} disabled={!editor.canRedo} onClick={redo} data-testid="redo" />
                  </Tooltip>
                  <Tooltip title={t('workflow.editor.autoLayout')}>
                    <Button type="text" icon={<DeploymentUnitOutlined />} onClick={handleAutoLayout} data-testid="auto-layout" />
                  </Tooltip>
                  <Button type="text" icon={<AppstoreOutlined />} onClick={() => setTemplatesOpen(true)} data-testid="workflow-templates">
                    {t('workflow.template.action')}
                  </Button>
                  <Tooltip title={t('workflow.help.action')}>
                    <Button type="text" icon={<QuestionCircleOutlined />} onClick={() => setHelpOpen(true)} aria-label={t('workflow.help.action')} data-testid="workflow-help" />
                  </Tooltip>
                  <Tooltip title={t('workflow.json.title')}>
                    <Button type="text" onClick={() => setJsonOpen(true)} aria-label={t('workflow.json.title')} data-testid="open-definition-json">{'{}'}</Button>
                  </Tooltip>
                  <Button icon={<CheckCircleOutlined />} onClick={() => void runValidate()} loading={validateLoading} data-testid="validate-workflow">
                    {t('workflow.validate.action')}
                  </Button>
                  <Button icon={<FileTextOutlined />} onClick={() => navigate(`/workflow/run?workflowId=${workflowId}`)}>
                    {t('workflow.run.title')}
                  </Button>
                  <Button icon={<PlayCircleOutlined />} onClick={() => void openTrigger()} data-testid="open-trigger">
                    {t('workflow.trigger.action')}
                  </Button>
                </Space>
              </span>
              <span className="wf-editor-mobile-more">
                <Dropdown trigger={['click']} menu={{ items: [
                  { key: 'undo', label: t('workflow.editor.undo'), disabled: !editor.canUndo, onClick: undo },
                  { key: 'redo', label: t('workflow.editor.redo'), disabled: !editor.canRedo, onClick: redo },
                  { key: 'layout', label: t('workflow.editor.autoLayout'), onClick: handleAutoLayout },
                  { key: 'templates', label: t('workflow.template.action'), onClick: () => setTemplatesOpen(true) },
                  { key: 'validate', label: t('workflow.validate.action'), onClick: () => void runValidate() },
                  { key: 'runs', label: t('workflow.run.title'), onClick: () => navigate(`/workflow/run?workflowId=${workflowId}`) },
                  { key: 'json', label: t('workflow.json.title'), onClick: () => setJsonOpen(true) },
                  { key: 'help', label: t('workflow.help.action'), onClick: () => setHelpOpen(true) },
                  { key: 'trigger', label: t('workflow.trigger.action'), onClick: () => void openTrigger() },
                ] }}>
                  <Button type="text" icon={<MoreOutlined />} aria-label={t('common.actions')} />
                </Dropdown>
              </span>
              <Button icon={<SaveOutlined />} loading={editor.saving} onClick={handleSaveDraft} data-testid="save-draft">
                {t('common.save')}
              </Button>
              <Button type="primary" icon={<CloudUploadOutlined />} onClick={() => void openPublish()} data-testid="open-publish">
                {t('workflow.publish.action')}
              </Button>
            </Space>
          </Col>
        </Row>
      </Card>
      <Modal open={jsonOpen} onCancel={() => setJsonOpen(false)} footer={null} width="min(760px, calc(100vw - 24px))" title={t('workflow.json.title')}>
        <DefinitionJsonView definition={definition} defaultOpen />
      </Modal>

      {(missingStart || missingEnd) && (
        <Alert
          className="wf-entry-exit-banner"
          type="warning"
          showIcon
          message={t('workflow.entryExit.bannerTitle')}
          description={t('workflow.entryExit.bannerDesc')}
          action={
            <Button size="small" type="primary" onClick={completeEntryExit} data-testid="complete-entry-exit">
              {t('workflow.entryExit.action')}
            </Button>
          }
        />
      )}

      <div className="wf-editor-main">
        <div className="wf-editor-palette">
          <NodePalette />
        </div>
        <div className="wf-editor-canvas-shell">
          <Button className="wf-palette-fab" icon={<PlusOutlined />} onClick={() => setPaletteOpen(true)}>
            {t('workflow.palette.title')}
          </Button>
          <WorkflowCanvas
            nodes={editor.nodes}
            edges={editor.edges}
            onNodesChange={editor.onNodesChange}
            onEdgesChange={editor.onEdgesChange}
            onConnect={handleConnect}
            connectionContext={connectionContext}
            onDropNode={handleDropNode}
            onMoveNodes={handleMoveNodes}
            onRequestDelete={handleRequestDelete}
            onCopyNodes={handleCopyNodes}
            onPasteNodes={pasteNodes}
            onDuplicateNodes={handleDuplicateNodes}
            onOpenNodeConfig={handleOpenNodeConfig}
            onEditEdge={setEditingEdgeId}
            onUndo={undo}
            onRedo={redo}
            onSave={handleSaveDraft}
          />
          {canvasEmpty && !emptyGuideDismissed && (
            <div className="wf-canvas-empty" data-testid="canvas-empty-state">
              <div className="wf-canvas-empty-card">
                <Title level={5} style={{ marginTop: 0 }}>
                  {t('workflow.canvas.empty.title')}
                </Title>
                <ol className="wf-canvas-empty-steps">
                  <li>{t('workflow.canvas.empty.step1')}</li>
                  <li>{t('workflow.canvas.empty.step2')}</li>
                  <li>{t('workflow.canvas.empty.step3')}</li>
                  <li>{t('workflow.canvas.empty.step4')}</li>
                </ol>
                <Space>
                  <Button size="small" onClick={() => setEmptyGuideDismissed(true)}>{t('common.close')}</Button>
                  <Button type="primary" size="small" onClick={() => setTemplatesOpen(true)}>
                    {t('workflow.canvas.empty.useTemplate')}
                  </Button>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    {t('workflow.canvas.empty.dragHint')}
                  </Text>
                </Space>
              </div>
            </div>
          )}
        </div>
        {!narrow && activeNode && <aside className="wf-editor-inspector-shell">{inspector}</aside>}
      </div>

      {narrow && (
        <Drawer
          open={!!activeNode}
          onClose={() => editor.onNodesChange(editor.nodes.map((node) => ({ id: node.id, type: 'select' as const, selected: false })))}
          placement="right"
          width={480}
          title={activeNode?.name}
          styles={{ body: { padding: 0 } }}
        >
          {inspector}
        </Drawer>
      )}

      <Drawer placement="bottom" height="65dvh" open={paletteOpen} onClose={() => setPaletteOpen(false)}
        title={t('workflow.palette.title')} styles={{ body: { padding: 0 } }}>
        <NodePalette onAdd={() => setPaletteOpen(false)} />
      </Drawer>

      <HelpDrawer open={helpOpen} onClose={() => setHelpOpen(false)} />
      <TemplateGallery
        open={templatesOpen}
        definition={definition}
        onCancel={() => setTemplatesOpen(false)}
        onApply={applyTemplate}
      />

      <PublishModal
        open={publishOpen}
        issues={publishIssues}
        loading={publishLoading}
        ready={!!publishToken && !editor.dirty}
        onCancel={() => setPublishOpen(false)}
        onConfirm={() => void confirmPublish()}
        onRevalidate={() => void openPublish()}
      />

      {triggerVersion && <TriggerModal
        open
        definition={triggerVersion.definition}
        workflowName={detail?.workflow.name || ''}
        version={triggerVersion.version}
        loading={triggerLoading}
        onCancel={() => setTriggerVersion(null)}
        onSubmit={handleTrigger}
      />}

      <VersionConflictModal
        open={conflictOpen}
        target={conflictTarget}
        busy={conflictBusy}
        onCancel={() => setConflictOpen(false)}
        onOverwrite={() => void handleOverwrite()}
        onSaveCopy={() => void handleSaveCopy()}
        onDiscard={() => void handleDiscard()}
      />

      <EdgeEditModal
        open={!!editingEdge}
        edge={editingEdge}
        nodes={definition.nodes}
        onCancel={() => setEditingEdgeId(null)}
        onSave={(edgeId, patch) => {
          const current = getSnapshot();
          commit(`edge:${edgeId}`, {
            ...current,
            edges: current.edges.map((edge) =>
              edge.id === edgeId
                ? {
                    ...edge,
                    data: { ...edge.data, condition: patch.condition, onUpstreamFailure: patch.onUpstreamFailure },
                  }
                : edge
            ),
          });
          setEditingEdgeId(null);
        }}
      />

      <Modal
        title={t('workflow.validate.title')}
        open={validateOpen}
        onCancel={() => setValidateOpen(false)}
        footer={<Button onClick={() => setValidateOpen(false)}>{t('common.close')}</Button>}
        width={640}
      >
        {validateLoading ? (
          <Spin />
        ) : validateIssues.length === 0 ? (
          <Alert type="success" showIcon message={t('workflow.validate.ok')} />
        ) : (
          <div className="wf-issue-list" data-testid="validate-issues">
            {validateIssues.map((issue, index) => (
              <div
                key={`${issue.code}-${issue.nodeKey || 'definition'}-${index}`}
                className={`wf-issue wf-issue-${issue.severity.toLowerCase()}`}
                role="button"
                tabIndex={0}
                onClick={() => {
                  if (!issue.nodeKey) return;
                  handleOpenNodeConfig(issue.nodeKey);
                  setValidateOpen(false);
                }}
                onKeyDown={(event) => {
                  if (event.key !== 'Enter' || !issue.nodeKey) return;
                  handleOpenNodeConfig(issue.nodeKey);
                  setValidateOpen(false);
                }}
              >
                <Space size={8} wrap>
                  <Tag color={issue.severity === 'ERROR' ? 'red' : 'orange'}>
                    {t(issue.severity === 'ERROR' ? 'common.error' : 'workflow.run.inspector.warning')}
                  </Tag>
                  {issue.nodeKey && <Tag>{issue.nodeKey}</Tag>}
                </Space>
                <div>{visibleError(t, issue.message, t('workflow.publish.errorHint'))}</div>
              </div>
            ))}
          </div>
        )}
      </Modal>

      <Modal
        title={t('workflow.canvas.deleteTitle')}
        open={!!pendingDelete}
        onCancel={() => setPendingDelete(null)}
        onOk={confirmDelete}
        okText={t('common.delete')}
        okButtonProps={{ danger: true }}
        cancelText={t('common.cancel')}
      >
        {deleteImpact && (
          <Space direction="vertical" size={8} style={{ width: '100%' }}>
            <Text>
              {t('workflow.canvas.deleteConfirm', { nodes: deleteImpact.nodes.length, edges: deleteImpact.edges.length })}
            </Text>
            {deleteImpact.nodes.length > 0 && (
              <div>
                <Text type="secondary">{t('workflow.canvas.deleteNodes')}: </Text>
                {deleteImpact.nodes.map((key) => (
                  <Tag key={key} style={{ marginBottom: 4 }}>
                    {key}
                  </Tag>
                ))}
              </div>
            )}
          </Space>
        )}
      </Modal>

      {editor.localDraft && (
        <Alert
          style={{ marginTop: 12 }}
          type="info"
          showIcon
          message={t('workflow.editor.localDraftFound')}
          description={
            <Space>
              <Button size="small" type="primary" onClick={editor.restoreLocalDraft}>
                {t('workflow.editor.localDraftRestore')}
              </Button>
              <Button size="small" onClick={editor.discardLocalDraft}>
                {t('workflow.editor.localDraftDiscard')}
              </Button>
            </Space>
          }
        />
      )}
    </div>
  );
};

const WorkflowEditorPage: React.FC = () => {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const [initialEpoch] = useState(epoch);
  const { t } = useTranslation();
  if (epoch !== initialEpoch) {
    return <Alert type="error" showIcon message={t('workflow.editor.saveFailed')} />;
  }
  return <WorkflowEditorPageContent />;
};

export default WorkflowEditorPage;
