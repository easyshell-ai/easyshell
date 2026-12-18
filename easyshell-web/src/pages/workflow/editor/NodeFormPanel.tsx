import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import {
  Alert,
  Button,
  Col,
  Divider,
  Form,
  Input,
  InputNumber,
  Row,
  Select,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import { DeleteOutlined, SaveOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { theme } from 'antd';
import type {
  AiAnalyzeConfig,
  AiOutputMode,
  ApprovalConfig,
  ApprovalMode,
  ClassifierClass,
  ClassifierConfig,
  CodeConfig,
  CodeLanguage,
  ConditionConfig,
  EndOutput,
  LlmConfig,
  NotifyConfig,
  ScriptExecConfig,
  ScriptLibrarySource,
  TargetsConfig,
  TransformMapping,
  VariableSpec,
  WaitConfig,
  WorkflowDefinition,
  WorkflowNode,
  WorkflowNodeType,
} from '../types';
import {
  MAX_CLASSIFIER_CLASSES,
  classifierClassNamesOf,
  nodeHeight,
  NODE_WIDTH,
  sourceHandlesForNode,
} from '../graph';
import { availableVariablesForNode } from '../variables';
import type { WorkflowVariableGroup } from '../variables';
import { ChannelsEditor, ParametersEditor, TargetsEditor, type TargetOptions } from './NodeConfigFields';
import { EMPTY_TARGETS, NOTIFY_CHANNELS, TARGETS_MODES, type TargetsMode, type TargetsValue } from './nodeConfig';
import { getHostList } from '../../../api/host';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { getClusterList } from '../../../api/cluster';
import { getTagList } from '../../../api/tag';
import { getScript, getScriptList } from '../../../api/script';
import type { Script, ScriptSummary } from '../../../types';
import { VariableInput } from './inspector/VariablePicker';
import { AiAnalyzeFields } from './inspector/AiAnalyzeFields';
import { LlmFields } from './inspector/LlmFields';
import { ClassifierFields } from './inspector/ClassifierFields';
import { CodeFields } from './inspector/CodeFields';
import { ConditionBuilder } from './inspector/ConditionBuilder';
import { StartVariablesEditor } from './inspector/StartVariablesEditor';
import {
  invalidVariableNames,
  rowsToVariables,
  variablesToRows,
  type StartVariableRow,
} from './inspector/startVariablesModel';
import { EndOutputsEditor } from './inspector/EndOutputsEditor';
import { TransformMappingsEditor } from './inspector/TransformMappingsEditor';

/**
 * The configuration tab edits the selected node's config (§3.3).
 *
 * Keys in {@link WorkflowNode.config} must match the server executors exactly:
 * script, targets, parameters, rawParams, channels, messageTemplate, title,
 * timeoutSec, onTimeout, expression, durationSec, mappings, instructions, input,
 * maxInputChars, and outputs. Publication rejects misspelled keys with
 * NODE_CONFIG_INVALID, so the editor does not introduce aliases.
 *
 * Start inputs are stored in definition.variables via onSaveMeta (editor.updateMeta).
 */

const { Text } = Typography;

function workflowScript(script: ScriptSummary) {
  return !script.isTemplate && (script.scriptType === 'shell' || script.scriptType === 'bash');
}

async function snapshotHash(script: Script) {
  if (script.contentSha256 && /^[0-9a-f]{64}$/.test(script.contentSha256)) return script.contentSha256;
  // Older servers do not include a digest in the detail response.
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(script.content));
  return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
}

const EMPTY_DEFINITION: WorkflowDefinition = {
  schemaVersion: 1,
  defaultOnUpstreamFailure: 'skip',
  onRejection: 'abort',
  variables: {},
  nodes: [],
  edges: [],
};

export interface NodeFormPanelProps {
  node: WorkflowNode | null;
  workflowId?: number;
  open?: boolean;
  definition?: WorkflowDefinition;
  onClose?: () => void;
  onSave: (key: string, patch: Partial<WorkflowNode>) => void;
  /** Start only: update definition.variables. */
  onSaveMeta?: (variables: Record<string, VariableSpec>, label?: string) => void;
  onRequestDelete: (key: string) => void;
  /** Populate target dropdowns from getHostList, getClusterList, and getTagList. */
  remoteOptions?: boolean;
  /** Set false when the parent inspector renders Save and Delete in its fixed footer. */
  showFooter?: boolean;
  /** Expose the submit callback to the parent that renders the fixed footer outside the tabs. */
  submitRef?: React.MutableRefObject<(() => Promise<void>) | null>;
}

/** Ant Design Form manages scalar fields. Targets, parameters, and channels use controlled state. */
interface FormValues {
  name: string;
  script?: string;
  expression?: string;
  messageTemplate?: string;
  title?: string;
  detailTemplate?: string;
  mode?: ApprovalMode;
  onTimeout?: 'approve' | 'reject' | 'fail';
  timeoutSec?: number | null;
  durationSec?: number;
  level?: NotifyConfig['level'];
  outputVar?: string;
  retryMax?: number;
  retryIntervalSec?: number;
  timeoutSecNode?: number | null;
  onFailure?: WorkflowNode['onFailure'];
  onUnsafeValue?: 'reject' | 'raw' | 'truncate';
  riskPolicy?: 'block' | 'allow_medium' | 'strict';
  aiInstructions?: string;
  aiInput?: string;
  aiMaxInputChars?: number;
  aiOutputMode?: AiOutputMode;
  aiJsonSchema?: string;
  llmProvider?: string | null;
  llmModel?: string | null;
  llmSystemPrompt?: string;
  llmUserPrompt?: string;
  llmOutputMode?: AiOutputMode;
  llmJsonSchema?: string;
  llmTemperature?: number;
  llmMaxInputChars?: number;
  classifierInput?: string;
  classifierInstructions?: string;
  classifierProvider?: string | null;
  classifierModel?: string | null;
  codeLanguage?: CodeLanguage;
  code?: string;
  codeTimeoutSec?: number;
}

/* Read legacy or hand-written config defensively: fields can be missing or have the wrong type. */

function str(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback;
}

function num(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function strList(value: unknown): string[] {
  return Array.isArray(value) ? value.map((item) => String(item)) : [];
}

function numList(value: unknown): number[] {
  return Array.isArray(value)
    ? value.filter((item): item is number => typeof item === 'number' && Number.isFinite(item))
    : [];
}

function strMap(value: unknown): Record<string, string> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
  const result: Record<string, string> = {};
  for (const [key, item] of Object.entries(value as Record<string, unknown>)) {
    result[key] = item == null ? '' : String(item);
  }
  return result;
}

function mappingRows(value: unknown): TransformMapping[] {
  if (!Array.isArray(value)) return [];
  return value.map((item) => {
    const row = (item || {}) as Record<string, unknown>;
    return { name: str(row.name), value: str(row.value) };
  });
}

/** Restore form state from config.targets. Use explicit for a missing mode in the form; server validation still rejects an omitted mode. */
function targetsOf(config: Record<string, unknown>): TargetsValue {
  const raw: Record<string, unknown> =
    config.targets && typeof config.targets === 'object' && !Array.isArray(config.targets)
      ? (config.targets as Record<string, unknown>)
      : {};
  const mode = TARGETS_MODES.includes(raw.mode as TargetsMode)
    ? (raw.mode as TargetsMode)
    : 'explicit';
  return {
    mode,
    agentIds: strList(raw.agentIds),
    clusterIds: numList(raw.clusterIds),
    tagIds: numList(raw.tagIds),
    variableRef: str(raw.variableRef),
  };
}

/** Convert target form values to config.targets using only the active mode's key. */
function targetsConfigOf(value: TargetsValue): TargetsConfig {
  switch (value.mode) {
    case 'explicit':
      return { mode: 'explicit', agentIds: value.agentIds };
    case 'cluster':
      return { mode: 'cluster', clusterIds: value.clusterIds };
    case 'tag':
      return { mode: 'tag', tagIds: value.tagIds };
    default:
      return { mode: 'variable', variableRef: value.variableRef.trim() };
  }
}

/** Omit blank keys from the definition; they are only an intermediate state while adding a row. */
function compactParameters(parameters: Record<string, string>): Record<string, string> {
  const result: Record<string, string> = {};
  for (const [key, value] of Object.entries(parameters)) {
    if (key.trim()) result[key.trim()] = value;
  }
  return result;
}

function configOutputs(value: unknown): EndOutput[] {
  return mappingRows(value);
}

const FIXED_TYPES: WorkflowNodeType[] = ['start', 'end'];

const NodeFormPanel: React.FC<NodeFormPanelProps> = ({
  node,
  workflowId,
  open = true,
  definition = EMPTY_DEFINITION,
  onSave,
  onSaveMeta,
  onRequestDelete,
  remoteOptions = false,
  showFooter = true,
  submitRef,
}) => {
  const { t } = useTranslation();
  const sourceText = (key: string) => t(`workflow.scriptSource.${key}`);
  const { token } = theme.useToken();
  const [form] = Form.useForm<FormValues>();
  const nodeType: WorkflowNodeType | undefined = node?.type;
  const renderEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const [initialEpoch] = useState(renderEpoch);
  const sessionValid = initialEpoch === renderEpoch;

  // Keep structured fields in panel state because target controls change with mode,
  // and parameter/channel additions and removals are not managed as scalar form fields.
  const [targets, setTargets] = useState<TargetsValue>(EMPTY_TARGETS);
  const [parameters, setParameters] = useState<Record<string, string>>({});
  const [parametersValid, setParametersValid] = useState(true);
  const parameterValidity = useRef(true);
  const [rawParams, setRawParams] = useState<string[]>([]);
  const [channels, setChannels] = useState<string[]>([...NOTIFY_CHANNELS.slice(0, 1)]);
  const [startRows, setStartRows] = useState<StartVariableRow[]>([]);
  const [endRows, setEndRows] = useState<EndOutput[]>([]);
  const [transformRows, setTransformRows] = useState<TransformMapping[]>([]);
  const [classifierClasses, setClassifierClasses] = useState<ClassifierClass[]>([]);
  const [codeInputs, setCodeInputs] = useState<Record<string, string>>({});
  const [targetOptions, setTargetOptions] = useState<TargetOptions | undefined>(undefined);
  const [hostAttempt, setHostAttempt] = useState(0);
  const [scriptSource, setScriptSource] = useState<ScriptLibrarySource | null>(null);
  const [sourceMode, setSourceMode] = useState<'manual' | 'library'>('manual');
  const [scripts, setScripts] = useState<ScriptSummary[]>([]);
  const manualScript = useRef('');
  const [sourceLoading, setSourceLoading] = useState(false);
  const [listLoading, setListLoading] = useState(false);
  const [listAttempt, setListAttempt] = useState(0);
  const [sourceError, setSourceError] = useState('');
  const sourceRequest = useRef(0);
  const [cacheEpoch, setCacheEpoch] = useState(renderEpoch);
  const editRevision = useRef(0);
  const parameterValidityChanged = useCallback((valid: boolean) => {
    parameterValidity.current = valid;
    setParametersValid(valid);
    editRevision.current++;
  }, []);
  const submitting = useRef(false);
  const context = useMemo(() => ({ node, open, workflowId, variables: definition.variables, targets, parameters, rawParams, channels, startRows, endRows, transformRows, classifierClasses, codeInputs, scriptSource, sourceMode, sourceLoading }), [node, open, workflowId, definition.variables, targets, parameters, rawParams, channels, startRows, endRows, transformRows, classifierClasses, codeInputs, scriptSource, sourceMode, sourceLoading]);
  const committedContext = useRef<object | null>(null);
  useLayoutEffect(() => {
    committedContext.current = context;
    return () => { committedContext.current = null; };
  }, [context]);

  useEffect(() => {
    if (cacheEpoch === renderEpoch) return;
    setCacheEpoch(renderEpoch);
    sourceRequest.current += 1;
    setTargetOptions(undefined);
    setScripts([]);
    setSourceLoading(false);
    setListLoading(false);
    setSourceError('');
  }, [renderEpoch, cacheEpoch]);

  const groups = useMemo<WorkflowVariableGroup[]>(
    () => (node ? availableVariablesForNode(definition, node.key) : []),
    [definition, node]
  );

  const initialValues = useMemo<FormValues | undefined>(() => {
    if (!node) return undefined;
    const config = node.config || {};
    return {
      name: node.name,
      script: str(config.script),
      expression: str(config.expression),
      messageTemplate: str(config.messageTemplate),
      title: str(config.title),
      detailTemplate: str(config.detailTemplate),
      mode: config.mode === 'human-confirm' ? 'human-confirm' : 'approval',
      onTimeout: (['approve', 'reject', 'fail'] as const).includes(config.onTimeout as never)
        ? (config.onTimeout as FormValues['onTimeout'])
        : 'reject',
      timeoutSec: typeof config.timeoutSec === 'number' ? config.timeoutSec : 86400,
      durationSec: num(config.durationSec, 60),
      level: (['info', 'warning', 'error'] as const).includes(config.level as never)
        ? (config.level as NotifyConfig['level'])
        : 'info',
      outputVar: node.outputVar || '',
      retryMax: node.retryMax ?? 0,
      retryIntervalSec: node.retryIntervalSec ?? 5,
      timeoutSecNode: node.timeoutSec ?? null,
      onFailure: node.onFailure || 'abort',
      onUnsafeValue:
        config.onUnsafeValue === 'raw' || config.onUnsafeValue === 'truncate'
          ? config.onUnsafeValue
          : 'reject',
      riskPolicy:
        config.riskPolicy === 'allow_medium' || config.riskPolicy === 'strict'
          ? config.riskPolicy
          : 'block',
      aiInstructions: str(config.instructions),
      aiInput: str(config.input),
      aiMaxInputChars: num(config.maxInputChars, 8000),
      aiOutputMode: str(config.outputMode, 'text'),
      aiJsonSchema: str(config.jsonSchema),
      llmProvider: typeof config.provider === 'string' ? config.provider : undefined,
      llmModel: typeof config.model === 'string' ? config.model : undefined,
      llmSystemPrompt: str(config.systemPrompt),
      llmUserPrompt: str(config.userPrompt),
      llmOutputMode: str(config.outputMode, 'text'),
      llmJsonSchema: str(config.jsonSchema),
      llmTemperature: num(config.temperature, 0.3),
      llmMaxInputChars: num(config.maxInputChars, 8000),
      classifierInput: str(config.input),
      classifierInstructions: str(config.instructions),
      classifierProvider: typeof config.provider === 'string' ? config.provider : undefined,
      classifierModel: typeof config.model === 'string' ? config.model : undefined,
      codeLanguage: config.language === 'python' ? 'python' : 'javascript',
      code: str(config.code),
      codeTimeoutSec: num(config.timeoutSec, 5),
    };
  }, [node]);

  // Reset structured fields from the current node when switching nodes or reopening the panel.
  useEffect(() => {
    sourceRequest.current += 1;
    if (!open || !node || !initialValues) return;
    const config = node.config || {};
    manualScript.current = initialValues.script || '';
    const source = config.scriptSource as ScriptLibrarySource | undefined;
    setScriptSource(source?.kind === 'library-v1' ? source : null);
    setSourceMode(source?.kind === 'library-v1' ? 'library' : 'manual');
    setSourceLoading(false);
    setSourceError('');
    setTargets(targetsOf(config));
    setParameters(strMap(config.parameters));
    setParametersValid(true);
    setRawParams(strList(config.rawParams));
    setChannels(strList(config.channels).length > 0 ? strList(config.channels) : ['telegram']);
    setStartRows(variablesToRows(definition.variables));
    setEndRows(configOutputs(config.outputs));
    setTransformRows(mappingRows(config.mappings));
    setClassifierClasses(
      Array.isArray(config.classes)
        ? config.classes.map((item) => {
            const row = (item || {}) as Record<string, unknown>;
            return { name: str(row.name), description: str(row.description) };
          })
        : []
    );
    setCodeInputs(strMap(config.inputs));
    form.setFieldsValue(initialValues);
  }, [open, node, initialValues, form, definition.variables]);

  useEffect(() => {
    if (!sessionValid || !open || nodeType !== 'script-exec' || sourceMode !== 'library') return;
    let cancelled = false;
    const epoch = renderEpoch;
    const current = () => !cancelled && epoch === getSessionEpoch();
    setListLoading(true);
    setScripts([]);
    setSourceError('');
    getScriptList().then((res) => {
      if (!current()) return;
      if (res.code !== 200 || !Array.isArray(res.data)) throw new Error('list');
      setScripts(res.data.filter(workflowScript));
    }).catch(() => {
      if (current()) setSourceError('list');
    }).finally(() => {
      if (current()) setListLoading(false);
    });
    return () => { cancelled = true; };
  }, [open, nodeType, sourceMode, listAttempt, renderEpoch, sessionValid]);

  const selectLibraryScript = async (id: number) => {
    const request = ++sourceRequest.current;
    const epoch = renderEpoch;
    const current = () => request === sourceRequest.current && epoch === getSessionEpoch();
    if (epoch !== getSessionEpoch() || cacheEpoch !== epoch) return;
    setScriptSource(null);
    form.setFieldValue('script', '');
    setSourceLoading(true);
    setSourceError('');
    try {
      if (!Number.isSafeInteger(id) || id <= 0 || !scripts.some(item => item.id === id)) throw new Error('selection');
      const response = await getScript(id);
      if (!current()) return;
      const script = response.data;
      if (response.code !== 200 || script?.id !== id || !workflowScript(script) || !script.content?.trim() ||
          !Number.isSafeInteger(script.version) || script.version <= 0) throw new Error('changed');
      const sha256 = await snapshotHash(script);
      if (!current()) return;
      const suggested = [...script.content.matchAll(/\{\{\s*([A-Z][A-Z0-9_]*)(?::raw)?\s*}}/g)].map(slot => slot[1]);
      setParameters((previous) => {
        const next = { ...previous };
        suggested.forEach((name) => { if (!Object.prototype.hasOwnProperty.call(next, name)) next[name] = ''; });
        return next;
      });
      form.setFieldsValue({ script: script.content });
      setScriptSource({ kind: 'library-v1', scriptId: script.id, version: script.version, sha256 });
    } catch {
      if (current()) setSourceError('selection');
    } finally {
      if (current()) setSourceLoading(false);
    }
  };

  // All active accounts use the global host catalog; execution validates target identity.
  useEffect(() => {
    if (!sessionValid || !remoteOptions || !open || nodeType !== 'script-exec') return;
    let cancelled = false;
    const epoch = getSessionEpoch();
    const current = () => !cancelled && epoch === getSessionEpoch();
    setTargetOptions((previous) => ({ ...previous, hosts: [], hostStatus: 'loading' }));
    const loadHosts = async () => {
      const response = await getHostList();
      if (!current()) return null;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('host list');
      return response.data.map((host) => ({ value: host.id, label: `${host.hostname} · ${host.ip}` }));
    };
    loadHosts().then((hosts) => {
      if (current() && hosts) setTargetOptions((previous) => current() ? ({ ...previous, hosts, hostStatus: 'ready' }) : previous);
    }).catch(() => {
      if (current()) setTargetOptions((previous) => current() ? ({ ...previous, hosts: [], hostStatus: 'error' }) : previous);
    });
    return () => { cancelled = true; };
  }, [remoteOptions, open, nodeType, node?.key, hostAttempt, renderEpoch, sessionValid]);

  useEffect(() => {
    if (!sessionValid || !remoteOptions || !open || nodeType !== 'script-exec') return;
    let cancelled = false;
    const epoch = getSessionEpoch();
    const current = () => !cancelled && epoch === getSessionEpoch();
    setTargetOptions((previous) => ({ ...previous, clusters: undefined, tags: undefined, fallbackClusters: true, fallbackTags: true }));
    getClusterList().then((response) => {
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('clusters');
      const clusters = response.data.map((cluster) => ({ value: String(cluster.id), label: cluster.name }));
      if (current()) setTargetOptions((previous) => current() ? ({ ...previous, clusters, fallbackClusters: clusters.length === 0 }) : previous);
    }).catch(() => {
      if (current()) setTargetOptions((previous) => current() ? ({ ...previous, clusters: [], fallbackClusters: true }) : previous);
    });
    getTagList().then((response) => {
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('tags');
      const tags = response.data.map((tag) => ({ value: String(tag.id), label: tag.name }));
      if (current()) setTargetOptions((previous) => current() ? ({ ...previous, tags, fallbackTags: tags.length === 0 }) : previous);
    }).catch(() => {
      if (current()) setTargetOptions((previous) => current() ? ({ ...previous, tags: [], fallbackTags: true }) : previous);
    });
    return () => { cancelled = true; };
  }, [remoteOptions, open, nodeType, node?.key, hostAttempt, renderEpoch, sessionValid]);

  const handleSubmit = async () => {
    if (!parametersValid) return;
    if (!node || !open || submitting.current || initialEpoch !== getSessionEpoch()) return;
    const epoch = renderEpoch;
    const revision = editRevision.current;
    const current = () => epoch === getSessionEpoch() && committedContext.current === context && revision === editRevision.current;
    if (!current() || !parameterValidity.current) return;
    submitting.current = true;
    try {
    let values: FormValues;
    try {
      values = await form.validateFields();
    } catch {
      return; // Do not submit after validation fails; Ant Design already marks the invalid fields.
    }
    if (!current() || !parameterValidity.current) return;

    if (nodeType === 'start') {
      if (invalidVariableNames(startRows).length > 0) {
        message.error(t('workflow.start.invalidName'));
        return;
      }
      onSaveMeta?.(rowsToVariables(startRows), 'start-variables');
      onSave(node.key, {
        name: values.name,
        config: {},
        outputVar: values.outputVar || undefined,
        retryMax: values.retryMax ?? 0,
        retryIntervalSec: values.retryIntervalSec ?? 5,
        timeoutSec: values.timeoutSecNode ?? null,
        onFailure: values.onFailure,
      });
      message.success(t('workflow.inspector.saved'));
      return;
    }

    const config: Record<string, unknown> = { ...(node.config || {}) };
    delete config.approverRole;

    if (nodeType === 'script-exec') {
      if (sourceMode === 'library' && (!scriptSource || sourceLoading)) {
        setSourceError('selection');
        return;
      }
      const scriptExec: ScriptExecConfig = {
        script: values.script || '',
        targets: targetsConfigOf(targets),
        parameters: compactParameters(parameters),
        rawParams,
        onUnsafeValue: values.onUnsafeValue || 'reject',
        riskPolicy: values.riskPolicy || 'block',
      };
      delete config.scriptId;
      delete config.scriptSource;
      if (sourceMode === 'library' && scriptSource) scriptExec.scriptSource = scriptSource;
      Object.assign(config, scriptExec);
    }
    if (nodeType === 'condition') {
      const condition: ConditionConfig = { expression: values.expression || '' };
      Object.assign(config, condition);
    }
    if (nodeType === 'notify') {
      const notify: NotifyConfig = {
        channels,
        messageTemplate: values.messageTemplate || '',
        parameters: compactParameters(parameters),
        level: values.level || 'info',
      };
      Object.assign(config, notify);
    }
    if (nodeType === 'approval') {
      delete config.detailTemplate;
      const approval: ApprovalConfig = {
        mode: values.mode || 'approval',
        title: values.title || '',
        timeoutSec: values.timeoutSec ?? 86400,
        onTimeout: values.onTimeout || 'reject',
        parameters: compactParameters(parameters),
      };
      if (values.detailTemplate && values.detailTemplate.trim()) {
        approval.detailTemplate = values.detailTemplate;
      }
      Object.assign(config, approval);
    }
    if (nodeType === 'wait') {
      const wait: WaitConfig = { durationSec: values.durationSec ?? 60 };
      Object.assign(config, wait);
    }
    if (nodeType === 'transform') {
      Object.assign(config, { mappings: transformRows.filter((row) => row.name.trim()) });
    }
    if (nodeType === 'end') {
      Object.assign(config, { outputs: endRows.filter((row) => row.name.trim()) });
    }
    if (nodeType === 'ai-analyze') {
      const ai: AiAnalyzeConfig = {
        instructions: values.aiInstructions || '',
        input: values.aiInput || '',
        maxInputChars: values.aiMaxInputChars ?? 8000,
        outputMode: values.aiOutputMode || 'text',
      };
      if (values.aiJsonSchema !== undefined && values.aiJsonSchema !== '') {
        ai.jsonSchema = values.aiJsonSchema;
      }
      delete config.jsonSchema;
      Object.assign(config, ai);
    }
    if (nodeType === 'llm') {
      const llm: LlmConfig = {
        provider: values.llmProvider && values.llmProvider.trim() ? values.llmProvider.trim() : null,
        model: values.llmModel && values.llmModel.trim() ? values.llmModel.trim() : null,
        systemPrompt: values.llmSystemPrompt || '',
        userPrompt: values.llmUserPrompt || '',
        outputMode: values.llmOutputMode || 'text',
        temperature: values.llmTemperature ?? 0.3,
        maxInputChars: values.llmMaxInputChars ?? 8000,
      };
      if (values.llmJsonSchema !== undefined && values.llmJsonSchema !== '') {
        llm.jsonSchema = values.llmJsonSchema;
      }
      delete config.jsonSchema;
      Object.assign(config, llm);
    }
    if (nodeType === 'classifier') {
      const classes = classifierClasses
        .filter((item) => item.name.trim())
        .map((item) => ({
          name: item.name.trim(),
          ...(item.description && item.description.trim() ? { description: item.description.trim() } : {}),
        }));
      const classNames = classifierClassNamesOf({ classes });
      const nonEmpty = classifierClasses.filter((item) => item.name.trim()).length;
      if (
        classes.length === 0 ||
        classNames.length !== nonEmpty ||
        classes.length > MAX_CLASSIFIER_CLASSES
      ) {
        message.error(t('workflow.classifier.invalidClassList'));
        return;
      }
      const classifier: ClassifierConfig = {
        input: values.classifierInput || '',
        classes,
        instructions: values.classifierInstructions || '',
        provider:
          values.classifierProvider && values.classifierProvider.trim()
            ? values.classifierProvider.trim()
            : null,
        model: values.classifierModel && values.classifierModel.trim() ? values.classifierModel.trim() : null,
      };
      Object.assign(config, classifier);
    }
    if (nodeType === 'code') {
      const code: CodeConfig = {
        language: values.codeLanguage === 'python' ? 'python' : 'javascript',
        code: values.code || '',
        inputs: compactParameters(codeInputs),
        timeoutSec: values.codeTimeoutSec ?? 5,
      };
      Object.assign(config, code);
    }

    const strict = (nodeType === 'llm' && values.llmOutputMode === 'json_schema_v1') ||
      (nodeType === 'ai-analyze' && values.aiOutputMode === 'json_schema_v1');
    onSave(node.key, {
      name: values.name,
      config,
      outputVar: values.outputVar || undefined,
      retryMax: strict ? 0 : values.retryMax ?? 0,
      retryIntervalSec: values.retryIntervalSec ?? 5,
      timeoutSec: values.timeoutSecNode ?? null,
      onFailure: strict ? 'abort' : values.onFailure,
    });
    message.success(t('workflow.inspector.saved'));
    } finally {
      submitting.current = false;
    }
  };

  // When NodeInspector owns the fixed footer, register the submit callback through a ref in an effect.
  useEffect(() => {
    if (submitRef) {
      submitRef.current = sessionValid && open && node ? handleSubmit : null;
      return () => { if (submitRef.current === handleSubmit) submitRef.current = null; };
    }
  });

  /** Raw parameters need a risk policy that permits at least allow_medium. Warn before server validation without changing the policy automatically. */
  const rawNeedsMedium =
    nodeType === 'script-exec' && rawParams.length > 0 && form.getFieldValue('riskPolicy') === 'block';
  const targetIdsEmpty =
    nodeType === 'script-exec' &&
    ((targets.mode === 'explicit' && targets.agentIds.length === 0) ||
      (targets.mode === 'cluster' && targets.clusterIds.length === 0) ||
      (targets.mode === 'tag' && targets.tagIds.length === 0) ||
      (targets.mode === 'variable' && !targets.variableRef.trim()));
  const fixed = !!nodeType && FIXED_TYPES.includes(nodeType);

  if (!sessionValid || !open || !node || !nodeType) {
    return <Text type="secondary">{t('workflow.form.empty')}</Text>;
  }

  return (
    <Form form={form} layout="vertical" initialValues={initialValues} requiredMark="optional" className="wf-node-form"
      onValuesChange={(changed) => {
        editRevision.current += 1;
        if (changed.llmOutputMode === 'json_schema_v1' || changed.aiOutputMode === 'json_schema_v1') {
          form.setFieldsValue({ retryMax: 0, onFailure: 'abort' });
        }
      }}>
      <Form.Item name="name" label={t('workflow.form.name')} rules={[{ required: true, message: t('workflow.form.nameRequired') }]}>
        <Input />
      </Form.Item>

      {nodeType === 'start' && (
        <StartVariablesEditor value={startRows} onChange={setStartRows} />
      )}

      {nodeType === 'end' && <EndOutputsEditor value={endRows} onChange={setEndRows} groups={groups} />}

      {nodeType === 'transform' && (
        <TransformMappingsEditor value={transformRows} onChange={setTransformRows} groups={groups} />
      )}

      {nodeType === 'ai-analyze' && <AiAnalyzeFields groups={groups} />}

      {nodeType === 'llm' && <LlmFields groups={groups} />}

      {nodeType === 'classifier' && (
        <ClassifierFields
          groups={groups}
          classes={classifierClasses}
          onClassesChange={setClassifierClasses}
        />
      )}

      {nodeType === 'code' && (
        <CodeFields key={`${workflowId ?? ''}:${node.key}`} workflowId={workflowId} groups={groups} inputs={codeInputs} onInputsChange={setCodeInputs} onInputsValidityChange={parameterValidityChanged} />
      )}

      {nodeType === 'script-exec' && (
        <>
          <Form.Item label={sourceText('label')}>
            <Select aria-label={sourceText('label')} value={sourceMode} onChange={(mode: 'manual' | 'library') => {
              sourceRequest.current += 1;
              if (mode === 'library') manualScript.current = form.getFieldValue('script') || '';
              form.setFieldValue('script', mode === 'manual' ? manualScript.current : '');
              setSourceMode(mode);
              setScriptSource(null);
              setSourceLoading(false);
              setSourceError('');
            }} options={[
              { value: 'manual', label: sourceText('manual') },
              { value: 'library', label: sourceText('library') },
            ]} />
          </Form.Item>
          {sourceMode === 'library' && <>
            <Form.Item label={sourceText('select')}>
              <Select key={renderEpoch} aria-label={sourceText('select')} allowClear loading={sourceLoading || listLoading}
                value={scriptSource?.scriptId} options={(cacheEpoch === renderEpoch ? scripts : []).map((script) => ({ value: script.id, label: script.name }))}
                onChange={(id: number | undefined) => {
                  if (id === undefined) {
                    sourceRequest.current += 1;
                    setScriptSource(null);
                    form.setFieldValue('script', '');
                    setSourceLoading(false);
                    setSourceError('');
                  }
                  else void selectLibraryScript(id);
                }} />
            </Form.Item>
            <Alert type="info" showIcon message={sourceText('snapshotHint')} />
            {sourceError && <Alert type="error" showIcon message={sourceError === 'list'
              ? sourceText('listError')
              : sourceText('selectionError')} />}
            {sourceError === 'list' && <Button onClick={() => setListAttempt((value) => value + 1)}>{sourceText('retry')}</Button>}
          </>}
          <Form.Item
            name="script"
            label={t('workflow.form.script')}
            rules={[{ required: true, message: t('workflow.form.scriptRequired') }]}
            tooltip={t('workflow.form.scriptHint')}
          >
            <Input.TextArea readOnly={sourceMode === 'library'} rows={8} style={{ fontFamily: 'monospace', fontSize: 12 }} />
          </Form.Item>
          <Form.Item
            label={t('workflow.form.targets')}
            required
            tooltip={t('workflow.form.targetsHint')}
            extra={targetIdsEmpty ? t('workflow.form.targetsEmpty') : undefined}
          >
            <TargetsEditor value={targets} onChange={setTargets} options={cacheEpoch === renderEpoch ? targetOptions : undefined} groups={groups} onRetryHosts={remoteOptions ? () => setHostAttempt((attempt) => attempt + 1) : undefined} />
          </Form.Item>
          <Form.Item label={t('workflow.form.parameters')} tooltip={t('workflow.form.parametersHint')}>
            <ParametersEditor value={parameters} onChange={setParameters} onValidityChange={parameterValidityChanged} ariaLabel={t('workflow.form.parameters')} groups={groups} />
          </Form.Item>
          <Form.Item label={t('workflow.form.rawParams')} tooltip={t('workflow.form.rawParamsHint')}>
            <Select
              mode="multiple"
              value={rawParams}
              onChange={(next: string[]) => setRawParams(next)}
              options={Object.keys(parameters).map((key) => ({ value: key, label: key }))}
              placeholder={t('workflow.form.rawParamsPlaceholder')}
              style={{ width: '100%' }}
              aria-label={t('workflow.form.rawParams')}
            />
          </Form.Item>
          <Alert type="warning" showIcon message={t('workflow.form.riskHint')} style={{ marginBottom: 12 }} />
          {rawNeedsMedium && (
            <Alert
              type="error"
              showIcon
              message={t('workflow.form.rawNeedsMedium')}
              style={{ marginBottom: 12 }}
            />
          )}
        </>
      )}

      {nodeType === 'condition' && (
        <>
          <Form.Item
            name="expression"
            label={t('workflow.form.expression')}
            rules={[{ required: true, message: t('workflow.form.expressionRequired') }]}
            tooltip={t('workflow.form.expressionHint')}
            extra={t('workflow.form.expressionSyntax')}
          >
            <ConditionBuilder groups={groups} />
          </Form.Item>
          <Alert
            type="info"
            showIcon
            message={t('workflow.form.conditionBranchHint')}
            description={t('workflow.form.conditionBranchDesc')}
            style={{ marginBottom: 12 }}
          />
        </>
      )}

      {nodeType === 'notify' && (
        <>
          <Form.Item
            label={t('workflow.form.channels')}
            required
            tooltip={t('workflow.form.channelsHint')}
            extra={channels.length === 0 ? t('workflow.form.channelsRequired') : undefined}
          >
            <ChannelsEditor value={channels} onChange={setChannels} />
          </Form.Item>
          <Form.Item
            name="messageTemplate"
            label={t('workflow.form.messageTemplate')}
            rules={[{ required: true, message: t('workflow.form.messageTemplateRequired') }]}
            tooltip={t('workflow.form.messageTemplateHint')}
          >
            <VariableInput
              groups={groups}
              mode="template"
              ariaLabel={t('workflow.form.messageTemplate')}
              multiline
              rows={5}
              monospace
            />
          </Form.Item>
          <Form.Item label={t('workflow.form.parameters')} tooltip={t('workflow.form.parametersHint')}>
            <ParametersEditor value={parameters} onChange={setParameters} onValidityChange={parameterValidityChanged} ariaLabel={t('workflow.form.parameters')} groups={groups} />
          </Form.Item>
          <Form.Item name="level" label={t('workflow.form.level')} tooltip={t('workflow.form.levelHint')}>
            <Select
              options={[
                { value: 'info', label: 'info' },
                { value: 'warning', label: 'warning' },
                { value: 'error', label: 'error' },
              ]}
            />
          </Form.Item>
        </>
      )}

      {nodeType === 'approval' && (
        <>
          <Form.Item name="mode" label={t('workflow.form.approvalMode')} tooltip={t('workflow.form.approvalModeHint')}>
            <Select
              options={[
                { value: 'approval', label: t('workflow.form.approvalModeApproval') },
                { value: 'human-confirm', label: t('workflow.form.approvalModeHumanConfirm') },
              ]}
            />
          </Form.Item>
          <Form.Item
            name="title"
            label={t('workflow.form.approvalTitle')}
            rules={[{ required: true, message: t('workflow.form.approvalTitleRequired') }]}
            tooltip={t('workflow.form.approvalTitleHint')}
          >
            <Input />
          </Form.Item>
          <Form.Item name="detailTemplate" label={t('workflow.form.detailTemplate')} tooltip={t('workflow.form.detailTemplateHint')}>
            <VariableInput
              groups={groups}
              mode="template"
              ariaLabel={t('workflow.form.detailTemplate')}
              multiline
              rows={3}
              monospace
            />
          </Form.Item>
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item
                name="timeoutSec"
                label={t('workflow.form.approvalTimeout')}
                tooltip={t('workflow.form.approvalTimeoutHint')}
                rules={[{ required: true, message: t('workflow.form.approvalTimeoutRequired') }]}
              >
                <InputNumber min={60} max={604800} style={{ width: '100%' }} addonAfter={t('common.seconds')} />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="onTimeout" label={t('workflow.form.onTimeout')} tooltip={t('workflow.form.onTimeoutHint')}>
            <Select
              options={[
                { value: 'reject', label: 'reject' },
                { value: 'approve', label: 'approve' },
                { value: 'fail', label: 'fail' },
              ]}
            />
          </Form.Item>
          <Form.Item label={t('workflow.form.parameters')} tooltip={t('workflow.form.parametersHint')}>
            <ParametersEditor value={parameters} onChange={setParameters} onValidityChange={parameterValidityChanged} ariaLabel={t('workflow.form.parameters')} groups={groups} />
          </Form.Item>
        </>
      )}

      {nodeType === 'wait' && (
        <Form.Item
          name="durationSec"
          label={t('workflow.form.durationSec')}
          rules={[{ required: true, message: t('workflow.form.durationSecRequired') }]}
          tooltip={t('workflow.form.durationSecHint')}
        >
          <InputNumber min={1} max={3600} style={{ width: '100%' }} addonAfter={t('common.seconds')} />
        </Form.Item>
      )}

      {nodeType !== 'start' && nodeType !== 'end' && (
        <>
          <Divider style={{ marginTop: 0 }}>{t('workflow.form.advanced')}</Divider>

          <Form.Item name="outputVar" label={t('workflow.form.outputVar')} tooltip={t('workflow.form.outputVarHint')}>
            <Input placeholder="result" style={{ fontFamily: 'monospace' }} />
          </Form.Item>

      <Row gutter={12}>
        <Col span={12}>
          <Form.Item name="retryMax" label={t('workflow.form.retryMax')}>
            <InputNumber disabled={['script-exec', 'notify', 'code'].includes(nodeType)} min={0} max={10} style={{ width: '100%' }} />
          </Form.Item>
        </Col>
        <Col span={12}>
          <Form.Item name="retryIntervalSec" label={t('workflow.form.retryInterval')}>
            <InputNumber disabled={['script-exec', 'notify', 'code'].includes(nodeType)} min={1} max={3600} style={{ width: '100%' }} addonAfter="s" />
          </Form.Item>
        </Col>
      </Row>
      {['script-exec', 'notify', 'code'].includes(nodeType) && <Alert type="info" showIcon title={t('workflow.form.sideEffectRetryHint')} />}

      <Row gutter={12}>
        <Col span={12}>
          <Form.Item name="timeoutSecNode" label={t('workflow.form.timeout')} tooltip={t('workflow.form.timeoutHint')}>
            <InputNumber min={1} max={86400} style={{ width: '100%' }} addonAfter="s" />
          </Form.Item>
        </Col>
        <Col span={12}>
          <Form.Item name="onFailure" label={t('workflow.form.onFailure')}>
            <Select
              options={[
                { value: 'abort', label: 'abort' },
                { value: 'skip', label: 'skip' },
                { value: 'partial', label: 'partial' },
              ]}
            />
          </Form.Item>
        </Col>
      </Row>

      {nodeType === 'script-exec' && (
        <Row gutter={12}>
          <Col span={12}>
            <Form.Item name="onUnsafeValue" label={t('workflow.form.onUnsafeValue')} tooltip={t('workflow.form.onUnsafeValueHint')}>
              <Select
                options={[
                  { value: 'reject', label: 'reject' },
                  { value: 'raw', label: 'raw' },
                  { value: 'truncate', label: 'truncate' },
                ]}
              />
            </Form.Item>
          </Col>
          <Col span={12}>
            <Form.Item name="riskPolicy" label={t('workflow.form.riskPolicy')} tooltip={t('workflow.form.riskPolicyHint')}>
              <Select
                options={[
                  { value: 'block', label: 'block' },
                  { value: 'allow_medium', label: 'allow_medium' },
                  { value: 'strict', label: 'strict' },
                ]}
              />
            </Form.Item>
          </Col>
        </Row>
      )}

          <div style={{ color: token.colorTextTertiary, fontSize: 12 }}>
            {t('workflow.form.nodeShape', { width: NODE_WIDTH, height: nodeHeight(nodeType) })}
            {' · '}
            {t('workflow.form.handles', {
              in: 1,
              out: sourceHandlesForNode(node).length,
            })}
          </div>
        </>
      )}

      {showFooter && (
        <div className="wf-inspector-footer">
          <Space>
            <Button icon={<SaveOutlined />} type="primary" onClick={() => void handleSubmit()}>
              {t('common.save')}
            </Button>
            <Tooltip title={fixed ? t('workflow.inspector.deleteDisabled') : undefined}>
              <Button danger icon={<DeleteOutlined />} disabled={fixed} onClick={() => onRequestDelete(node.key)}>
                {t('common.delete')}
              </Button>
            </Tooltip>
            {fixed && <Tag>{t('workflow.node.fixed')}</Tag>}
          </Space>
        </div>
      )}
    </Form>
  );
};

export default NodeFormPanel;
