import { useState, useEffect, useEffectEvent, useLayoutEffect, useCallback, useMemo, useRef } from 'react';
import { useListTools } from '../../components/common/useListTools';
import { useDraftClose } from '../../components/form/useDraftClose';
import { useLocation } from 'react-router-dom';
import {
  Card,
  Button,
  Table,
  Switch,
  Modal,
  Form,
  Input,
  Select,
  Space,
  Spin,
  Typography,
  Dropdown,
  message,
  theme,
  Segmented,
  Alert,
  Tooltip,
} from 'antd';
import {
  EditOutlined,
  DeleteOutlined,
  DownOutlined,
  EllipsisOutlined,
  LoadingOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { useTheme } from '../../contexts/themeContext';
import { useMediaQuery } from '../../hooks/useResponsive';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useSessionOwner } from '../../hooks/useSessionOwner';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import type { ScheduleHistorySource } from '../../router/paths';
import OpsListToolbar from './OpsListToolbar';
import OpsStats from './OpsStats';
import { useOpsDraft } from './ai-opsDraft';
import ModelSettingsField from './ModelSettingsField';
import DetailDrawer from '../../components/common/DetailDrawer';
import ScheduledHistory from './ScheduledHistory';
import {
  getScheduledTasks,
  createScheduledTask,
  updateScheduledTask,
  deleteScheduledTask,
  enableScheduledTask,
  disableScheduledTask,
  runScheduledTask,
  getTemplates,
  getAiConfig,
  getScheduledTask,
} from '../../api/ai';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { getScript, getScriptList } from '../../api/script';
import { getUserDirectory } from '../../api/system';
import type { AiScheduledTask, AiScheduledTaskRequest, ApiResponse, Script } from '../../types';
import {
  SECURITY_POLICY_EVENTS,
  buildSecurityPolicyJson,
  parseSecurityPolicy,
  type SecurityPolicyEvent,
  type SecurityPolicySeverity,
} from '../security/securityPolicy';
import FrequencyPicker from '../../components/schedule/FrequencyPicker';
import { CalendarPreview, NextRunTime, OverlapSelect, ZoneSelect } from '../../components/schedule/CalendarFields';
import { occurrenceInstant, viewerZone } from '../../utils/timeZone';
import { describeCronSchedule } from '../../components/schedule/cronSchedule';
import { taskTypeMap } from '../../utils/status';
import { formatDateTime } from '../../utils/format';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import CodeMirror from '@uiw/react-codemirror';
import { StreamLanguage } from '@codemirror/language';
import { EditorView } from '@codemirror/view';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { Cron, converter } from 'react-js-cron';
import type { CronError } from 'react-js-cron';
import 'react-js-cron/dist/styles.css';

const { Title, Text } = Typography;
const { TextArea } = Input;

const SECURITY_TASK_TYPE = 'SECURITY_SCAN';
const isSecurityType = (type: string) => type.toUpperCase() === SECURITY_TASK_TYPE;
const IN_APP_CHANNEL = 'inapp';
const SCRIPT_CHANNELS = ['telegram', 'discord', 'dingtalk', 'feishu', 'slack', 'wechat-work'];
const SECURITY_SEVERITIES: SecurityPolicySeverity[] = ['HIGH', 'MEDIUM', 'LOW'];
const DEFAULT_SECURITY_EVENTS: SecurityPolicyEvent[] = [...SECURITY_POLICY_EVENTS];
const usesAiNotification = (strategy?: string) => strategy === 'on_alert' || strategy === 'ai_decide';

type ScriptSource = 'library' | 'manual';

async function loadChannelIds() {
  const res = await getAiConfig();
  if (res.code !== 200 || !res.data) throw new Error();
  const data = Object.entries(res.data.channels ?? {}).filter(([, channel]) => channel.enabled).map(([id]) => id);
  return { ...res, data };
}

function securityEditor(search: string) {
  const params = new URLSearchParams(search);
  if (params.getAll('taskType').length !== 1 || params.get('taskType') !== SECURITY_TASK_TYPE
    || params.getAll('tab').length > 1 || (params.has('tab') && params.get('tab') !== 'schedules')
    || ['history', 'scanId', 'reportId'].some(key => params.has(key))) return;
  const create = params.getAll('create');
  const edit = params.getAll('edit');
  if (create.length + edit.length !== 1) return;
  if (create[0] === '1') return 'create';
  if (edit.length && /^[1-9]\d*$/.test(edit[0]) && Number.isSafeInteger(Number(edit[0]))) return Number(edit[0]);
}

// Only existing plans without a saved script resolve their original script at run time.
function OriginalScript({ type, onReplace }: { type: string; onReplace: () => void }) {
  const { t } = useTranslation();
  const { data, loading, reload } = useOpsResource(getTemplates);
  const script = data?.find(template => template.type === type)?.script;
  return <div className="ops-original-script">
    <details className="ops-raw">
      <summary>{t('scheduled.previewBuiltIn', { type: t(`scheduled.taskType.${type}`) })}</summary>
      {loading ? <Text role="status">{t('common.loading')}</Text>
        : script ? <pre>{script}</pre>
          : <Alert type="warning" showIcon title={t('scheduled.templateUnavailable')}
            action={<Button size="small" onClick={reload}>{t('common.retry')}</Button>} />}
    </details>
    <Button size="small" onClick={onReplace}>{t('scheduled.replaceScript')}</Button>
  </div>;
}

function scriptOption(script: Pick<Script, 'id' | 'name' | 'version'>) {
  return { value: script.id, label: script.version == null ? script.name : `${script.name} · v${script.version}` };
}

// --- CronBuilder Component (react-js-cron wrapper for Spring 6-field cron) ---

interface CronBuilderProps {
  value?: string;
  onChange?: (val: string) => void;
  disabled?: boolean;
}

/** Convert Spring 6-field cron to 5-field for react-js-cron */
const springTo5Field = (cron: string | undefined): string => {
  if (!cron) return '0 2 * * *';
  const parts = cron.trim().split(/\s+/);
  // 6-field: sec min hour dayOfMonth month dayOfWeek
  if (parts.length === 6) {
    const fiveField = parts.slice(1).join(' ');
    // Replace '?' with '*' since react-js-cron doesn't support '?'
    return fiveField.replace(/\?/g, '*');
  }
  // Already 5-field
  if (parts.length === 5) return cron.replace(/\?/g, '*');
  return '0 2 * * *';
};

/** Convert 5-field cron back to Spring 6-field (prefix with '0' for seconds) */
const toSpring6Field = (fiveField: string): string => {
  return `0 ${fiveField}`;
};

const CronBuilder: React.FC<CronBuilderProps> = ({ value, onChange, disabled }) => {
  const { t, i18n } = useTranslation();
  const chinese = i18n.language.startsWith('zh');
  const [mode, setMode] = useState<'visual' | 'raw'>(() =>
    value && (!/^0\s/.test(value) || /[LW#]/.test(value)) ? 'raw' : 'visual');
  const [cronError, setCronError] = useState<CronError>();

  const fiveFieldValue = useMemo(() => springTo5Field(value), [value]);

  const handleCronChange = useCallback((newFiveField: string) => {
    // The visual picker emits its normalized expression on mount, including for untouched Spring schedules.
    if (disabled || fiveFieldValue === newFiveField) return;
    try {
      if (JSON.stringify(converter.parseCronString(fiveFieldValue)) === JSON.stringify(converter.parseCronString(newFiveField))) return;
    } catch {
      // A new selection can replace an expression the visual picker could not parse.
    }
    onChange?.(toSpring6Field(newFiveField));
  }, [disabled, fiveFieldValue, onChange]);

  const CRON_PRESETS_LABELS = [
    { label: t('scheduled.cron.presets.daily2am'), value: '0 0 2 * * ?' },
    { label: t('scheduled.cron.presets.hourly'), value: '0 0 * * * ?' },
    { label: t('scheduled.cron.presets.every30min'), value: '0 */30 * * * ?' },
    { label: t('scheduled.cron.presets.daily9am'), value: '0 0 9 * * ?' },
    { label: t('scheduled.cron.presets.weekly3am'), value: '0 0 3 ? * 1' },
  ];

  const cronLocale = useMemo(() => ({
    everyText: t('cron.everyText'),
    emptyMonths: t('cron.emptyMonths'),
    emptyMonthDays: t('cron.emptyMonthDays'),
    emptyMonthDaysShort: t('cron.emptyMonthDaysShort'),
    emptyWeekDays: t('cron.emptyWeekDays'),
    emptyWeekDaysShort: t('cron.emptyWeekDaysShort'),
    emptyHours: t('cron.emptyHours'),
    emptyMinutes: t('cron.emptyMinutes'),
    emptyMinutesForHourPeriod: t('cron.emptyMinutesForHourPeriod'),
    yearOption: t('cron.yearOption'),
    monthOption: t('cron.monthOption'),
    weekOption: t('cron.weekOption'),
    dayOption: t('cron.dayOption'),
    hourOption: t('cron.hourOption'),
    minuteOption: t('cron.minuteOption'),
    rebootOption: t('cron.rebootOption'),
    prefixPeriod: chinese ? '' : t('cron.prefixPeriod'),
    prefixMonths: t('cron.prefixMonths'),
    prefixMonthDays: t('cron.prefixMonthDays'),
    prefixWeekDays: t('cron.prefixWeekDays'),
    prefixWeekDaysForMonthAndYearPeriod: t('cron.prefixWeekDaysForMonthAndYearPeriod'),
    prefixHours: chinese ? '' : t('cron.prefixHours'),
    prefixMinutes: t('cron.prefixMinutes'),
    prefixMinutesForHourPeriod: t('cron.prefixMinutesForHourPeriod'),
    suffixMinutesForHourPeriod: t('cron.suffixMinutesForHourPeriod'),
    errorInvalidCron: t('cron.errorInvalidCron'),
    clearButtonText: t('cron.clearButtonText'),
    weekDays: t('cron.weekDays', { returnObjects: true }) as unknown as string[],
    months: t('cron.months', { returnObjects: true }) as unknown as string[],
    altWeekDays: t('cron.altWeekDays', { returnObjects: true }) as unknown as string[],
    altMonths: t('cron.altMonths', { returnObjects: true }) as unknown as string[],
  }), [chinese, t]);

  return (
    <div className="ops-cron">
      <div className="ops-work-toolbar">
        <Segmented<'visual' | 'raw'> name="cronMode" value={mode} onChange={setMode} options={[
          { label: t('scheduled.cron.visual'), value: 'visual' }, { label: t('scheduled.cron.raw'), value: 'raw' },
        ]} />
        {mode === 'visual' && <Dropdown trigger={['click']} menu={{
          items: CRON_PRESETS_LABELS.map(({ label, value }) => ({ key: value, label })),
          onClick: ({ key }) => { if (!disabled) onChange?.(key); },
        }}>
          <Button type="text">{t('scheduled.preset')}<DownOutlined aria-hidden /></Button>
        </Dropdown>}
      </div>
      {mode === 'raw' ? <>
        <Input
          aria-label={t('scheduled.cron.raw')}
          value={value}
          onChange={(e) => onChange?.(e.target.value)}
          placeholder="0 0 2 * * ?"
          style={{ fontFamily: 'monospace' }}
        />
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 4 }}>
          {t('scheduled.cron.hint')}
        </Text>
      </> : <>
        <Cron
          disabled={disabled}
          value={fiveFieldValue}
          setValue={handleCronChange}
          onError={setCronError}
          clearButton={false}
          allowEmpty="never"
          humanizeLabels
          leadingZero
          locale={cronLocale}
          allowedPeriods={['year', 'month', 'week', 'day', 'hour', 'minute']}
        />
        {cronError && <Text type="danger">{t('cron.errorInvalidCron')}</Text>}
      </>}
    </div>
  );
};

function validVersion(version: number | null | undefined): version is number {
  return version != null && Number.isInteger(version) && version > 0 && version <= 2_147_483_647;
}

// Scheduled scripts are snapshots. Only concrete values may reach unattended execution.
const parameterSlot = /\{\{\s*\w+\s*}}/;

function sameDefinition(row: AiScheduledTask, task: AiScheduledTask) {
  return row.id === task.id && row.createdBy === task.createdBy && row.taskType === task.taskType
    && row.definitionVersion === task.definitionVersion && row.enabled === task.enabled
    && row.creatorReviewRequired === task.creatorReviewRequired && row.name === task.name;
}

function useRowActions(tasks: AiScheduledTask[], current: () => boolean) {
  const latest = useRef(tasks);
  useLayoutEffect(() => { latest.current = tasks; }, [tasks]);
  const locks = useRef(new Set<number>());
  const [busy, setBusy] = useState(() => new Set<number>());

  const matches = (task: AiScheduledTask, allowUnlisted = false) => {
    if (!current()) return false;
    const row = latest.current.find(item => item.id === task.id);
    return row ? sameDefinition(row, task) : allowUnlisted;
  };
  const acquire = (id: number) => {
    if (!current() || locks.current.has(id)) return false;
    locks.current.add(id);
    setBusy(new Set(locks.current));
    return true;
  };
  const release = (id: number) => {
    locks.current.delete(id);
    setBusy(new Set(locks.current));
  };
  return { matches, acquire, release, busy };
}

function RunButton({ task, blocked, rows, openHistory, refresh }: {
  task: AiScheduledTask; blocked?: string; rows: ReturnType<typeof useRowActions>; openHistory: () => void; refresh: () => void;
}) {
  const { t } = useTranslation();
  const definitionVersion = task.definitionVersion ?? 0;
  const disabledReason = blocked || (!validVersion(definitionVersion) ? t('errors.VERSION_CONFLICT') : undefined);
  const scope = `easyshell-schedule-run:${task.createdBy}:${task.id}:${definitionVersion}`;
  const [retry, setRetry] = useState(() => !disabledReason && !!sessionStorage.getItem(scope));
  const [running, setRunning] = useState(false);
  const current = useSessionOwner();

  const handleRun = async () => {
    if (disabledReason || !current() || !rows.matches(task) || !rows.acquire(task.id)) return;
    setRunning(true);
    const history = <Button size="small" type="link" onClick={openHistory}>{t('scheduled.occurrence.title')}</Button>;
    const uncertain = () => {
      setRetry(true);
      message.warning(<>{t('scheduledRuns.unconfirmed')} {history}</>);
    };
    let key: string | undefined;
    try {
      // A lost response must never turn a retry into a new run or target a different definition.
      const intent = sessionStorage.getItem(scope) || newIdempotencyKey();
      sessionStorage.setItem(scope, intent);
      key = intent;
      const res = await runScheduledTask(task.id, { key, definitionVersion });
      if (!current() || !rows.matches(task) || sessionStorage.getItem(scope) !== key) return;
      const rejected = res.code >= 400 && res.code < 500 && ![408, 425, 429].includes(res.code);
      if (res.code !== 200 && !rejected) {
        uncertain();
        return;
      }
      sessionStorage.removeItem(scope);
      setRetry(false);
      if (res.code === 200) {
        message.info(<>{t('scheduledRuns.submitted')} {history}</>);
        refresh();
      } else {
        message.error(operationError(t, res, 'scheduled.runError'));
      }
    } catch {
      if (!current() || !rows.matches(task)) return;
      if (key) uncertain();
      else message.error(t('scheduled.runError'));
    } finally {
      rows.release(task.id);
      setRunning(false);
    }
  };
  const label = retry ? t('scheduledRuns.retry') : t('scheduled.runNow');
  return <Tooltip title={disabledReason || (retry ? t('scheduledRuns.unconfirmed') : undefined)}>
    <Button type="text" size="small" icon={running ? <LoadingOutlined aria-hidden /> : undefined}
      aria-label={label} aria-busy={running} disabled={!!disabledReason || rows.busy.has(task.id)}
      onClick={event => { if (event.detail < 2) void handleRun(); }}>
      {label}
    </Button>
  </Tooltip>;
}

// --- Main Component ---

interface ScheduleProps {
  embedded?: boolean;
  historyId?: number;
  source?: ScheduleHistorySource;
  clearHistory?: () => void;
}

function AiScheduled(props: ScheduleProps) {
  const session = useVerifiedSession();
  if (!session) return null;
  return <SchedulePage key={`${session.epoch}:${session.userId}`} {...props} currentAccountId={session.userId} />;
}

function SchedulePage({ embedded = false, historyId, source, clearHistory, currentAccountId }: ScheduleProps & { currentAccountId: number }) {
  const { key, search } = useLocation();
  const routeKey = `${key}:${search}`;
  const current = useSessionOwner();
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  const { t, i18n } = useTranslation();
  const compact = useMediaQuery('(max-width: 1119px)');
  const [modal, contextHolder] = Modal.useModal();
  const [loading, setLoading] = useState(true);
  const requestId = useRef(0);
  const [result, setResult] = useState<ApiResponse<AiScheduledTask[]> | null>();
  const tasks = result?.code === 200 && result.data ? result.data : [];
  const listError = result === null ? t('scheduled.fetchError')
    : result && (result.code !== 200 || !result.data) ? operationError(t, result, 'scheduled.fetchError') : '';
  const [filter, setFilter] = useState(0);
  const [saveError, setSaveError] = useState('');
  const [replaceOriginal, setReplaceOriginal] = useState(false);
  const [initialValues, setInitialValues] = useState<Record<string, unknown>>();
  const modalVisible = !!initialValues;
  const [editingTask, setEditingTask] = useState<AiScheduledTask | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const submitLock = useRef(false);
  const [selectedTask, setOccurrenceTask] = useState<AiScheduledTask | null>(null);
  const occurrenceTask = historyId == null ? selectedTask : tasks.find(task => task.id === historyId);
  const closeHistory = () => {
    setOccurrenceTask(null);
    if (historyId != null) clearHistory?.();
  };
  const [form] = Form.useForm();
  const draft = useOpsDraft(form, initialValues);
  const requestClose = useDraftClose(modalVisible, draft.dirty || replaceOriginal, submitting, () => {
    if (!submitLock.current) setInitialValues(undefined);
  });
  const manualScript = useRef<HTMLDivElement>(null);
  const calendar = useRef<HTMLElement>(null);
  const accounts = useOpsResource(getUserDirectory).data ?? [];
  const rows = useRowActions(tasks, current);
  const configuredChannels = useOpsResource(loadChannelIds).data;
  const [policyBase, setPolicyBase] = useState<Record<string, unknown>>({});
  const [policyNotifyBase, setPolicyNotifyBase] = useState<Record<string, unknown>>({});
  const [policyProblem, setPolicyProblem] = useState<
    'missing' | 'invalid' | 'notificationMissing' | null
  >(null);
  const handledRoute = useRef<string | undefined>(undefined);
  const unlistedEdit = useRef(false);
  const hosts = useOpsResource(getHostList);
  const clusters = useOpsResource(getClusterList);
  const tags = useOpsResource(getTagList);
  const scriptLabel = t('scheduled.field.scriptTemplate');
  const shellExtensions = useMemo(() => [StreamLanguage.define(shell), EditorView.contentAttributes.of({
    'aria-label': scriptLabel, 'aria-required': 'true', spellcheck: 'false',
  })], [scriptLabel]);
  const scriptSource = Form.useWatch('scriptSource', { form, preserve: true }) as ScriptSource;
  const watchedLibraryId = Form.useWatch('libraryId', { form, preserve: true });
  // Form watchers are batched. A reopened editor must not fetch or preview the previous selection.
  const libraryId = modalVisible && watchedLibraryId === form.getFieldValue('libraryId') ? watchedLibraryId : undefined;

  const targetType = Form.useWatch('targetType', form);
  const notifyStrategy = Form.useWatch('notifyStrategy', { form, preserve: true });
  const analysisEnabled = Form.useWatch('analysisEnabled', form);
  const taskType = Form.useWatch('taskType', form);
  const watchedTimeZone = Form.useWatch('timeZone', form);
  const overlap = Form.useWatch('overlapPolicy', form);
  const cron = Form.useWatch('cronExpression', form);
  const enabled = Form.useWatch('enabled', form);
  const targetIds = Form.useWatch('targetIds', form);
  const notificationLabels: Record<string, string> = {
    none: t('scheduled.field.notifyStrategyNone'),
    always: t('scheduled.field.notifyStrategyAlways'),
    on_alert: t('scheduled.field.notifyStrategyOnAlert'),
    on_failure: t('scheduled.field.notifyStrategyOnFailure'),
    ai_decide: t('scheduled.field.notifyStrategyAiDecide'),
  };
  const securityNotifyMode = Form.useWatch('securityNotifyMode', { form, preserve: true });
  const securityEvents = Form.useWatch('securityEvents', { form, preserve: true });
  const hasSecurityChannels = Form.useWatch(values => values.securityNotifyMode === 'bySeverity'
    ? [values.securityHighChannels, values.securityMediumChannels, values.securityLowChannels].some(list => list?.length)
    : !!values.securityChannels?.length, { form, preserve: true });
  const isSecurityScan = taskType === SECURITY_TASK_TYPE;
  const editingScript = editingTask && !isSecurityType(editingTask.taskType) ? editingTask : null;
  const original = editingScript && editingScript.taskType !== 'custom' && !editingScript.scriptTemplate?.trim()
    ? editingScript : null;
  const keepOriginal = original !== null && !replaceOriginal;
  const usingLibrary = !isSecurityScan && !keepOriginal && scriptSource === 'library';
  const catalog = useOpsResource(getScriptList, undefined, modalVisible && usingLibrary);
  // List responses contain metadata only. Bind preview and submission to the same authorized detail response.
  const loadScript = useCallback(() => getScript(libraryId), [libraryId]);
  const detail = useOpsResource(loadScript, undefined, libraryId != null);
  const libraryScript = detail.data?.id === libraryId && !detail.data?.isTemplate && detail.data?.content?.trim() ? detail.data : undefined;
  const unresolvedScript = usingLibrary && libraryId != null && !libraryScript;
  const needsParameters = usingLibrary && !!libraryScript && parameterSlot.test(libraryScript.content);
  const notificationSummary = !isSecurityScan ? notificationLabels[notifyStrategy]
    : !hasSecurityChannels ? t('security.policy.dashboardOnly')
    : !securityEvents?.length ? t('security.policy.noEvents')
    : [t(securityNotifyMode === 'bySeverity' ? 'security.schedUx.routing.modeBySeverity' : 'security.schedUx.routing.modeThreshold'),
      t('security.policy.eventsSummary', { count: securityEvents.length })].join(' · ');
  const channelOption = (value: string) => ({
    value,
    label: value === IN_APP_CHANNEL || SCRIPT_CHANNELS.includes(value)
      ? t(`scheduled.channel.${value === 'wechat-work' ? 'wechatWork' : value}`) : value,
  });
  // Scripts retain the legacy list; scans offer in-app delivery plus configured channels only.
  const scriptChannelOptions = configuredChannels ? SCRIPT_CHANNELS.map(channelOption) : [];
  const securityChannelOptions = [IN_APP_CHANNEL, ...(configuredChannels ?? []).filter(id => id !== IN_APP_CHANNEL)].map(channelOption);

  const loadTasks = useCallback(async () => {
    if (!current()) return;
    const id = ++requestId.current;
    const response = await getScheduledTasks().catch(() => null);
    if (current() && id === requestId.current) {
      setResult(response);
      setLoading(false);
    }
  }, [current]);
  const fetchTasks = () => {
    if (!current()) return;
    setLoading(true);
    return loadTasks();
  };
  useEffect(() => {
    void loadTasks();
  }, [loadTasks]);

  const loadingTargets = targetType === 'cluster' ? clusters.loading : targetType === 'tag' ? tags.loading : hosts.loading;
  const targetOptions = useMemo(() => {
    switch (targetType) {
      case 'agent':
        return hosts.data?.map(h => ({ label: `${h.hostname} (${h.ip})`, value: h.id }));
      case 'cluster':
        return clusters.data?.map(c => ({ label: c.name, value: String(c.id) }));
      case 'tag':
        return tags.data?.map(t => ({ label: t.name, value: String(t.id) }));
      default:
        return [];
    }
  }, [targetType, hosts.data, clusters.data, tags.data]);

  const editDraft = () => {
    draft.refresh();
    setSaveError('');
  };
  const openEditor = (values: Record<string, unknown>) => {
    draft.reset();
    setReplaceOriginal(false);
    setSaveError('');
    form.resetFields();
    form.setFieldsValue(values);
    setInitialValues(values);
  };

  const handleCreate = (initialTaskType = 'custom') => {
    if (!current() || submitLock.current) return;
    handledRoute.current = routeKey;
    setEditingTask(null);
    setPolicyBase({});
    setPolicyNotifyBase({});
    setPolicyProblem(null);
    openEditor({
      taskType: initialTaskType,
      scriptSource: 'library',
      analysisEnabled: false,
      targetType: 'agent',
      enabled: true,
      cronExpression: '0 0 2 * * ?',
      timeZone: viewerZone(),
      overlapPolicy: 'FIRST',
      notifyStrategy: 'none',
      securityNotifyMode: 'threshold',
      securityMinimumSeverity: 'MEDIUM',
      securityChannels: [],
      securityHighChannels: [],
      securityMediumChannels: [],
      securityLowChannels: [],
      securityEvents: DEFAULT_SECURITY_EVENTS,
    });
  };

  const handleEdit = (task: AiScheduledTask) => {
    if (!current() || submitLock.current || currentAccountId !== task.createdBy || rows.busy.has(task.id)) return;
    handledRoute.current = routeKey;
    unlistedEdit.current = !tasks.some(row => row.id === task.id);
    setEditingTask(task);
    const security = isSecurityType(task.taskType);
    const parsed = parseSecurityPolicy(security ? task.securityPolicyJson : null);
    setPolicyBase(parsed.base);
    setPolicyNotifyBase(parsed.notifyBase);
    setPolicyProblem(
      security
        ? parsed.invalid
          ? 'invalid'
          : parsed.missing
            ? 'missing'
            : parsed.values.events == null || (!parsed.values.channelsBySeverity
                && (parsed.values.minimumSeverity == null || parsed.values.channels == null))
              ? 'notificationMissing'
              : null
        : null,
    );
    openEditor({
      name: task.name,
      scriptSource: task.scriptTemplate?.trim() ? 'manual' : 'library',
      libraryId: undefined,
      description: task.description,
      taskType: security ? SECURITY_TASK_TYPE : 'custom',
      cronExpression: task.cronExpression,
      timeZone: task.timeZone || 'Asia/Shanghai',
      overlapPolicy: task.overlapPolicy ?? 'BOTH',
      targetType: task.targetType,
      targetIds: task.targetIds ? task.targetIds.split(',').map(s => s.trim()).filter(Boolean) : [],
      scriptTemplate: task.scriptTemplate,
      aiPrompt: task.aiPrompt,
      scriptSettings: { provider: task.provider, model: task.model, reasoningEffort: task.reasoningEffort },
      securitySettings: parsed.values.aiSettings,
      analysisEnabled: Boolean(task.aiPrompt?.trim()),
      enabled: task.enabled,
      notifyStrategy: task.notifyStrategy || 'none',
      notifyChannels: task.notifyChannels ? task.notifyChannels.split(',').map(s => s.trim()).filter(Boolean) : [],
      notifyAiPrompt: task.notifyAiPrompt || '',
      securityObjective: parsed.values.objective,
      securityScope: parsed.values.scope,
      securityNotifyMode: parsed.values.channelsBySeverity ? 'bySeverity' : 'threshold',
      securityMinimumSeverity: parsed.values.minimumSeverity ?? 'MEDIUM',
      securityChannels: parsed.values.channels ?? [],
      securityHighChannels: parsed.values.channelsBySeverity?.HIGH ?? [],
      securityMediumChannels: parsed.values.channelsBySeverity?.MEDIUM ?? [],
      securityLowChannels: parsed.values.channelsBySeverity?.LOW ?? [],
      securityEvents: parsed.values.events ?? DEFAULT_SECURITY_EVENTS,
    });
  };

  const handleSubmit = async () => {
    if (!current() || !modalVisible || submitLock.current) return;
    const validEdit = () => {
      if (!current()) return false;
      if (!editingTask || (currentAccountId === editingTask.createdBy && validVersion(editingTask.definitionVersion)
        && rows.matches(editingTask, unlistedEdit.current))) return true;
      setSaveError(t('errors.VERSION_CONFLICT'));
      return false;
    };
    if (!validEdit() || (editingTask && !rows.acquire(editingTask.id))) return;
    submitLock.current = true;
    setSubmitting(true);
    setSaveError('');
    try {
      const values = await form.validateFields();
      if (!validEdit()) return;
      const isSecurity = values.taskType === SECURITY_TASK_TYPE;
      const objective = (values.securityObjective ?? '').trim();
      if (isSecurity && !objective) {
        message.warning(t('security.policy.objectiveRequired'));
        return;
      }
      const data: AiScheduledTaskRequest = {
        ...(editingTask ? { definitionVersion: editingTask.definitionVersion! } : {}),
        name: values.name,
        description: values.description,
        taskType: values.taskType,
        cronExpression: values.cronExpression,
        timeZone: values.timeZone,
        overlapPolicy: values.overlapPolicy,
        targetType: values.targetType,
        targetIds: Array.isArray(values.targetIds) ? values.targetIds.join(',') : (values.targetIds || ''),
        enabled: values.enabled,
      };
      if (isSecurity) {
        const useBySeverity = values.securityNotifyMode === 'bySeverity';
        data.securityPolicyJson = buildSecurityPolicyJson({
          aiSettings: values.securitySettings,
          objective,
          scope: values.securityScope,
          minimumSeverity: useBySeverity ? undefined : values.securityMinimumSeverity,
          channels: useBySeverity
            ? undefined
            : Array.isArray(values.securityChannels)
              ? values.securityChannels
              : [],
          channelsBySeverity: useBySeverity
            ? {
                HIGH: Array.isArray(values.securityHighChannels) ? values.securityHighChannels : [],
                MEDIUM: Array.isArray(values.securityMediumChannels) ? values.securityMediumChannels : [],
                LOW: Array.isArray(values.securityLowChannels) ? values.securityLowChannels : [],
              }
            : null,
          events: Array.isArray(values.securityEvents) ? values.securityEvents : [],
          base: policyBase,
          notifyBase: policyNotifyBase,
        });
      } else {
        if (keepOriginal) {
          data.taskType = original.taskType;
          data.scriptTemplate = original.scriptTemplate ?? '';
        } else if (values.scriptSource === 'library') {
          if (!libraryScript || libraryScript.id !== values.libraryId) {
            setSaveError(t('scheduled.scriptUnavailable'));
            return;
          }
          data.scriptTemplate = libraryScript.content;
        } else if (values.scriptSource === 'manual' && values.scriptTemplate?.trim()) {
          data.scriptTemplate = values.scriptTemplate;
          if (editingScript && data.scriptTemplate === editingScript.scriptTemplate) data.taskType = editingScript.taskType;
        } else {
          setSaveError(t('scheduled.scriptRequired'));
          return;
        }
        if (data.scriptTemplate && parameterSlot.test(data.scriptTemplate)) {
          setSaveError(t('scheduled.resolveParameters'));
          return;
        }
        data.aiPrompt = values.analysisEnabled
          ? values.aiPrompt?.trim() || t('scheduled.defaultAnalysisPrompt')
          : '';
        if (values.analysisEnabled) {
          data.provider = values.scriptSettings?.provider ?? '';
          data.model = values.scriptSettings?.model ?? '';
          data.reasoningEffort = values.scriptSettings?.reasoningEffort ?? '';
        }
        data.notifyStrategy = values.notifyStrategy || 'none';
        data.notifyChannels = data.notifyStrategy !== 'none' ? (values.notifyChannels ?? []).join(',') : '';
        data.notifyAiPrompt = data.notifyStrategy === 'ai_decide' ? values.notifyAiPrompt || '' : '';
      }

      const res = editingTask ? await updateScheduledTask(editingTask.id, data) : await createScheduledTask(data);
      if (!validEdit()) return;
      if (res.code === 200) {
        message.success(editingTask ? t('scheduled.updateSuccess') : t('scheduled.createSuccess'));
        setInitialValues(undefined);
        fetchTasks();
      } else {
        setSaveError(operationError(t, res, 'scheduled.saveError'));
      }
    } catch (error) {
      if (!validEdit()) return;
      const first = (error as { errorFields?: { name: string[] }[] })?.errorFields?.[0];
      if (first) requestAnimationFrame(() => {
        if (!current() || submitLock.current) return;
        const custom = first.name[0] === 'scriptTemplate' ? manualScript.current?.querySelector<HTMLElement>('[contenteditable="true"], textarea')
          : first.name[0] === 'cronExpression' ? calendar.current?.querySelector<HTMLElement>('.ops-cron input[type="text"]') : null;
        if (custom) custom.focus();
        else form.scrollToField(first.name, { focus: true });
      });
      else setSaveError(t('scheduled.saveError'));
    } finally {
      if (editingTask) rows.release(editingTask.id);
      submitLock.current = false;
      setSubmitting(false);
    }
  };

  const changeTask = async (task: AiScheduledTask, action: 'enable' | 'disable' | 'delete') => {
    if (!rows.matches(task) || (action === 'enable' && currentAccountId !== task.createdBy)
      || (action !== 'delete' && task.creatorReviewRequired) || !rows.acquire(task.id)) return;
    handledRoute.current = routeKey;
    const request = action === 'delete' ? deleteScheduledTask : action === 'enable' ? enableScheduledTask : disableScheduledTask;
    const errorKey = action === 'delete' ? 'scheduled.deleteError' : 'scheduled.toggleError';
    try {
      const res = await request(task.id);
      if (!rows.matches(task)) return;
      if (res.code === 200) {
        message.success(t(`scheduled.${action}Success`));
        await fetchTasks();
      } else {
        message.error(operationError(t, res, errorKey));
      }
    } catch {
      if (rows.matches(task)) message.error(t(errorKey));
    } finally {
      rows.release(task.id);
    }
  };

  // A deep link must yield to a manual editor opened while the detail request was pending.
  const openLinkedTask = useEffectEvent((route: string, id: number | 'create', res?: ApiResponse<AiScheduledTask>) => {
    if (!current() || route !== routeKey || handledRoute.current === route || historyId != null || modalVisible || submitLock.current) return;
    handledRoute.current = route;
    if (id === 'create') return handleCreate(SECURITY_TASK_TYPE);
    if (!res || res.code !== 200 || !res.data) message.error(res ? operationError(t, res, 'scheduled.fetchError') : t('scheduled.fetchError'));
    else if (res.data.id !== id || res.data.taskType !== SECURITY_TASK_TYPE) message.error(t('scheduled.fetchError'));
    else if (res.data.createdBy !== currentAccountId) message.warning(t('scheduled.creatorOnly'));
    else if (!rows.matches(res.data, true)) message.error(t('errors.VERSION_CONFLICT'));
    else handleEdit(res.data);
  });
  useEffect(() => {
    const id = securityEditor(search);
    if (!current() || handledRoute.current === routeKey || !id || historyId != null) return;
    if (modalVisible) {
      handledRoute.current = routeKey;
      return;
    }
    if (id === 'create') return openLinkedTask(routeKey, id);
    let active = true;
    getScheduledTask(id).then(
      res => { if (active) openLinkedTask(routeKey, id, res); },
      () => { if (active) openLinkedTask(routeKey, id); },
    );
    return () => { active = false; };
  }, [current, historyId, modalVisible, routeKey, search]);

  const scheduleLabel = (value: string) => {
    if (!value?.trim()) return '—';
    if (/^0 \*\/30 \* \* \* [*?]$/.test(value)) return t('scheduled.cron.presets.every30min');
    if (/^0 0 \* \* \* [*?]$/.test(value)) return t('scheduled.cron.presets.hourly');
    return describeCronSchedule(value, t, i18n.language);
  };
  const scopeLabel = (type: string, count: number) => type === 'agent'
    ? t('security.invest.launch.clusterHostCount', { count })
    : `${t(`scheduled.targetType.${type}`, { defaultValue: t('common.unknown') })} ${count}`;
  const typeLabel = (type: string) => t(taskTypeMap[type]?.label ?? type);
  const groups = [tasks, tasks.filter(task => task.enabled && !task.creatorReviewRequired),
    tasks.filter(task => !task.enabled && !task.creatorReviewRequired), tasks.filter(task => task.creatorReviewRequired)];
  const tools = useListTools(groups[filter], [
    { key: 'name', label: t('scheduled.col.name'), value: task => `${task.name} ${typeLabel(task.taskType)}` },
    { key: 'frequency', label: t('scheduled.field.cronExpression'), value: task => `${task.cronExpression} ${scheduleLabel(task.cronExpression)}` },
    { key: 'time', label: t('scheduled.col.lastRun'), value: task => task.lastRunAt, date: true },
    { key: 'status', label: t('scheduled.col.status'), value: task => task.creatorReviewRequired ? 'review' : task.enabled ? 'on' : 'off',
      options: [{ value: 'on', label: t('security.schedules.enabled') }, { value: 'off', label: t('aiOps.paused') },
        { value: 'review', label: t('scheduled.creatorReview') }] },
  ]);
  const visibleTasks = tools.rows;
  const taskInfo = (task: AiScheduledTask) => {
    const creator = accounts.find(account => account.id === task.createdBy)?.username;
    const otherOwner = task.createdBy != null && task.createdBy !== currentAccountId;
    return <div className="ops-cell">
      <strong>{task.name}</strong>
      <small>{typeLabel(task.taskType)} · {scopeLabel(task.targetType, task.targetIds?.split(',').filter(id => id.trim()).length ?? 0)}
        {otherOwner && ` · ${t('scheduled.creator')} ${creator ?? `#${task.createdBy}`}`}</small>
      {otherOwner && <small>{t('scheduled.creatorOnly')}</small>}
    </div>;
  };
  const cadence = (task: AiScheduledTask) => <div className="ops-cell">
    <span title={task.cronExpression}>{scheduleLabel(task.cronExpression)}</span>
    <small>{task.timeZone || 'Asia/Shanghai'}</small>
  </div>;
  const times = (task: AiScheduledTask) => {
    const next = occurrenceInstant(task.nextRunAt, task.nextRunAtEpochMs);
    return <div className="ops-cell ops-times">
      <span>{t('monitor.nextRun')} {!task.enabled || task.creatorReviewRequired ? '—'
        : next ? <NextRunTime instant={next} zone={task.timeZone} /> : t('common.unknown')}</span>
      <small>{t('scheduled.col.lastRun')} {task.lastRunAt ? <time dateTime={task.lastRunAt}>{formatDateTime(task.lastRunAt)}</time> : '—'}</small>
    </div>;
  };
  const taskStatus = (task: AiScheduledTask) => task.creatorReviewRequired
    ? <span className="ops-plan-state" data-tone="warning">{t('scheduled.creatorReview')}</span>
    : <Tooltip title={!task.enabled && currentAccountId !== task.createdBy ? t('scheduled.creatorOnly') : undefined}>
      <Switch checked={task.enabled} aria-label={`${t('scheduled.col.status')} · ${task.name}`}
        disabled={rows.busy.has(task.id) || (!task.enabled && currentAccountId !== task.createdBy)}
        onChange={checked => changeTask(task, checked ? 'enable' : 'disable')} />
    </Tooltip>;
  const actions = (task: AiScheduledTask) => {
    const openHistory = () => {
      if (!rows.matches(task)) return;
      handledRoute.current = routeKey;
      setOccurrenceTask(task);
    };
    const blocked = currentAccountId !== task.createdBy ? t('scheduled.creatorOnly')
      : task.creatorReviewRequired ? t('scheduled.creatorReview') : undefined;
    return <div className="ops-row-actions">
      <Button type="text" className="ops-row-action" size="small" onClick={openHistory}>{t('scheduled.occurrence.title')}</Button>
      <RunButton key={`${task.createdBy}:${task.id}:${task.definitionVersion}:${!!blocked}`} task={task} blocked={blocked}
        rows={rows} openHistory={openHistory} refresh={fetchTasks} />
      <Dropdown disabled={rows.busy.has(task.id)} trigger={['click']} menu={{ items: [
        { key: 'edit', icon: <EditOutlined />, label: t('common.edit'),
          disabled: currentAccountId !== task.createdBy, onClick: () => { if (rows.matches(task)) handleEdit(task); } },
        { type: 'divider' },
        { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'), onClick: () => {
          if (!rows.matches(task)) return;
          handledRoute.current = routeKey;
          modal.confirm({ title: t('scheduled.confirmDelete'), content: task.name, okText: t('common.delete'),
            cancelText: t('common.cancel'), okButtonProps: { danger: true }, focusable: { autoFocusButton: 'cancel' },
            onOk: () => changeTask(task, 'delete') });
        } },
      ] }}>
        <Button type="text" size="small" icon={<EllipsisOutlined />} aria-label={`${t('common.actions')} · ${task.name}`} />
      </Dropdown>
    </div>;
  };
  const columns = compact ? [{
    key: 'task', render: (_: unknown, task: AiScheduledTask) => <article className="ops-compact-row ops-task-row">
      <div className="ops-record-main">{taskInfo(task)}{taskStatus(task)}</div>
      {cadence(task)}{times(task)}{actions(task)}
    </article>,
  }] : [
    { title: t('scheduled.col.name'), key: 'name', render: (_: unknown, task: AiScheduledTask) => taskInfo(task) },
    { title: t('scheduled.field.cronExpression'), key: 'frequency', width: '18%', render: (_: unknown, task: AiScheduledTask) => cadence(task) },
    { title: t('scheduled.runTime'), key: 'time', width: 224, render: (_: unknown, task: AiScheduledTask) => times(task) },
    { title: t('scheduled.col.status'), key: 'status', width: 80, render: (_: unknown, task: AiScheduledTask) => taskStatus(task) },
    { title: t('scheduled.col.actions'), key: 'actions', align: 'right' as const, width: 236, render: (_: unknown, task: AiScheduledTask) => actions(task) },
  ];

  return (
    <div className="ops-stack">
      {contextHolder}
      {!embedded && <Title level={4} style={{ margin: 0 }}>{t('scheduled.title')}</Title>}
      <OpsStats items={[
        { label: t('taskCenter.stats.total') },
        { label: t('security.schedules.enabled'), tone: 'active' as const },
        { label: t('aiOps.paused'), tone: 'neutral' as const },
        { label: t('scheduled.creatorReview'), tone: 'warning' as const },
      ].map((item, index) => ({ ...item, value: listError || !result ? undefined : groups[index].length }))}
        selected={filter} onSelect={setFilter} />
      <OpsListToolbar search={t('scheduled.searchTasks')} query={tools.query} onSearch={tools.search} filters={tools.button} refresh={fetchTasks}
        create={() => handleCreate()} label={t('scheduled.createTask')} />
      {listError ? <Alert showIcon type="error" title={listError} action={<Button onClick={fetchTasks}>{t('common.retry')}</Button>} />
        : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiScheduledTask>
          className="ops-table"
          dataSource={visibleTasks}
          columns={columns.map(column => ({ ...tools.column(column.key), ...column }))}
          rowKey="id"
          loading={loading}
          tableLayout="fixed"
          showHeader={!compact}
          pagination={{ defaultPageSize: 20, showSizeChanger: !compact, hideOnSinglePage: visibleTasks.length <= 10 }}
          locale={{ emptyText: t(tools.filtered || filter ? 'host.noMatchingRecords' : 'scheduled.noTasks') }}
        />
      </Card>}

      <Modal
        className="ops-editor ops-schedule-editor"
        title={editingTask ? t('scheduled.editTask') : t('scheduled.createTask')}
        open={modalVisible}
        onCancel={requestClose}
        keyboard={!submitting}
        mask={{ closable: !submitting }}
        cancelButtonProps={{ disabled: submitting }}
        closable={!submitting}
        onOk={handleSubmit}
        okButtonProps={{ disabled: unresolvedScript || needsParameters }}
        confirmLoading={submitting}
        okText={editingTask ? t('common.save') : t('common.create')}
        cancelText={t('common.cancel')}
        width="min(680px, calc(100vw - 24px))"
        destroyOnHidden
        footer={buttons => <>
          {saveError && <Alert className="ops-form-error" type="error" showIcon title={saveError} />}
          <div className="ops-schedule-footer">
            <div className="ops-cell" aria-live="polite">
              <span>{enabled ? scheduleLabel(cron) : t('security.schedules.disabled')} {enabled && watchedTimeZone}</span>
              <small>{[targetIds?.length ? scopeLabel(targetType, targetIds.length) : null, notificationSummary].filter(Boolean).join(' · ')}</small>
            </div>
            <div>{buttons}</div>
          </div>
        </>}
      >
        <Form form={form} layout="vertical" className="ops-form" disabled={submitting} onValuesChange={changed => {
          if ('targetType' in changed) form.setFieldValue('targetIds', []);
          editDraft();
        }}>
          {editingTask?.creatorReviewRequired && <Alert showIcon type="warning" title={t('scheduled.creatorReviewHint')} />}
          <div className="ops-target-fields ops-schedule-identity">
            <Form.Item name="name" label={t('scheduled.field.name')} rules={[{ required: true, whitespace: true, message: t('scheduled.field.nameRequired') }]}>
              <Input aria-label={t('scheduled.field.name')} placeholder={t('scheduled.field.namePlaceholder')} />
            </Form.Item>
            <Form.Item name="taskType" label={t('scheduled.field.taskType')} rules={[{ required: true, message: t('scheduled.field.taskTypeRequired') }]}>
              <Select aria-label={t('scheduled.field.taskType')}>
                <Select.Option value="custom">{t('scheduled.taskType.custom')}</Select.Option>
                <Select.Option value={SECURITY_TASK_TYPE}>{t('scheduled.taskType.securityScan')}</Select.Option>
              </Select>
            </Form.Item>
          </div>
          <Form.Item name="description" label={t('scheduled.field.description')}>
            <TextArea autoSize={{ minRows: 1, maxRows: 4 }} placeholder={t('scheduled.field.descriptionPlaceholder')} />
          </Form.Item>

          {!isSecurityScan && <Form.Item label={scriptLabel} required className="ops-script-source">
            {keepOriginal ? <OriginalScript type={original.taskType} onReplace={() => setReplaceOriginal(true)} /> : <>
              <Form.Item name="scriptSource" noStyle>
                <Segmented<ScriptSource> name="scriptSource" block aria-label={t('task.scriptSource')} options={[
                  { value: 'library', label: t('nav.script_library') },
                  { value: 'manual', label: t('task.manualInput') },
                ]} />
              </Form.Item>
              {scriptSource === 'library' && <>
                <Form.Item name="libraryId" noStyle rules={[{ required: true, message: t('task.pleaseSelectScript') }]}>
                  <Select aria-label={t('task.selectScript')} placeholder={t('task.pleaseSelectScript')}
                    allowClear showSearch={{ optionFilterProp: 'label' }} loading={catalog.loading || (unresolvedScript && detail.loading)}
                    options={catalog.data?.map(script => scriptOption(libraryScript?.id === script.id ? libraryScript : script))} />
                </Form.Item>
                {catalog.error && <Alert type="error" showIcon title={t('script.fetchError')}
                  action={<Button size="small" onClick={catalog.reload}>{t('common.retry')}</Button>} />}
                {!catalog.error && catalog.data?.length === 0 && <Text type="secondary">{t('scheduled.libraryEmpty')}</Text>}
                {unresolvedScript && !detail.loading && <Alert type="error" showIcon title={t('scheduled.scriptUnavailable')}
                  action={<Button size="small" onClick={detail.reload}>{t('common.retry')}</Button>} />}
                {needsParameters && <Alert type="warning" showIcon title={t('scheduled.resolveParameters')}
                  action={<Button size="small" onClick={() => {
                    if (!form.getFieldValue('scriptTemplate')?.trim()) form.setFieldValue('scriptTemplate', libraryScript.content);
                    form.setFieldValue('scriptSource', 'manual');
                    editDraft();
                  }}>{t('task.manualInput')}</Button>} />}
                {libraryScript && <details key={libraryScript.id} className="ops-raw">
                  <summary>{t('scheduled.scriptSnapshot')}</summary>
                  <pre>{libraryScript.content}</pre>
                </details>}
              </>}
              {scriptSource === 'manual' && <div ref={manualScript} style={{
                border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, overflow: 'hidden',
              }}>
                <Form.Item name="scriptTemplate" noStyle getValueProps={value => ({ value: value ?? '' })}
                  rules={[{ required: true, whitespace: true, message: t('scheduled.scriptRequired') }]}>
                  <CodeMirror height="160px" extensions={shellExtensions} theme={isDark ? 'dark' : 'light'}
                    placeholder={t('task.pleaseInputScript')} readOnly={submitting} indentWithTab={false}
                    style={{ overflow: 'auto' }} basicSetup={{
                      lineNumbers: true, foldGutter: true, highlightActiveLine: true, autocompletion: false,
                    }} />
                </Form.Item>
              </div>}
              {original && <Button type="link" size="small" onClick={() => setReplaceOriginal(false)}>
                {t('scheduled.keepScript')}
              </Button>}
            </>}
          </Form.Item>}

          <div className="ops-target-fields">
            <Form.Item name="targetType" label={t('scheduled.field.targetType')} rules={[{ required: true, message: t('scheduled.field.targetTypeRequired') }]}>
              <Select>
                <Select.Option value="agent">{t('scheduled.targetType.agent')}</Select.Option>
                <Select.Option value="cluster">{t('scheduled.targetType.cluster')}</Select.Option>
                <Select.Option value="tag">{t('scheduled.targetType.tag')}</Select.Option>
              </Select>
            </Form.Item>
            <Form.Item name="targetIds" label={t('scheduled.field.targetIds')} rules={[{ required: true, message: t('scheduled.field.targetIdsRequired') }]}>
              <Select aria-label={t('scheduled.field.targetIds')} mode="multiple" placeholder={t('scheduled.field.targetIdsPlaceholder')}
                loading={loadingTargets} options={targetOptions} showSearch={{ optionFilterProp: 'label' }} />
            </Form.Item>
          </div>

          <section className="ops-form-section" ref={calendar}>
            <h4>{t('scheduled.runTime')}</h4>
            <Form.Item name="cronExpression" label={t('scheduled.field.cronExpression')} rules={[{ required: true, whitespace: true, message: t('scheduled.field.cronRequired') }]}>
              {isSecurityScan ? <FrequencyPicker /> : <CronBuilder disabled={submitting} />}
            </Form.Item>
            <div className="ops-target-fields ops-calendar-fields">
              <Form.Item name="timeZone" label={t('scheduled.field.timeZone')} rules={[{ required: true }]}>
                <ZoneSelect aria-label={t('scheduled.field.timeZone')} />
              </Form.Item>
              <Form.Item name="overlapPolicy" label={t('calendar.overlap')} rules={[{ required: true }]}>
                <OverlapSelect aria-label={t('calendar.overlap')} />
              </Form.Item>
            </div>
            {modalVisible && <CalendarPreview cron={cron} zone={watchedTimeZone} overlap={overlap} />}
            <Form.Item className="ops-switch-field" name="enabled" label={t('scheduled.field.enabled')} valuePropName="checked">
              <Switch />
            </Form.Item>
          </section>

          <Form.Item className="ops-switch-field" name="analysisEnabled" label={t('reports.detail.aiAnalysis')} valuePropName="checked" hidden={isSecurityScan}>
            <Switch aria-label={t('reports.detail.aiAnalysis')} />
          </Form.Item>

          {!isSecurityScan && analysisEnabled && <Form.Item name="scriptSettings" noStyle>
            <ModelSettingsField disabled={submitting} />
          </Form.Item>}

          <Form.Item name="aiPrompt" label={t('scheduled.field.aiPrompt')} hidden={isSecurityScan || !analysisEnabled}>
            <TextArea
              aria-label={t('scheduled.field.aiPrompt')}
              rows={3}
              placeholder={t('scheduled.field.aiPromptPlaceholder')}
            />
          </Form.Item>

          {isSecurityScan ? (
            <section className="ops-security-policy" data-testid="security-policy-section">
              <h4>{t('security.policy.title')}</h4>
              {policyProblem === 'missing' && (
                <Alert
                  type="warning"
                  showIcon
                  title={t('security.policy.missing')}
                  style={{ marginBottom: 16 }}
                />
              )}
              {policyProblem === 'invalid' && (
                <Alert
                  type="error"
                  showIcon
                  title={t('security.policy.invalid')}
                  style={{ marginBottom: 16 }}
                />
              )}
              {policyProblem === 'notificationMissing' && (
                <Alert
                  type="warning"
                  showIcon
                  title={t('security.policy.notificationMissing')}
                  style={{ marginBottom: 16 }}
                />
              )}

              <div className="ops-policy-templates">
                <span className="ops-record-meta">{t('security.schedUx.templates.label')}</span>
                <Space size={6} wrap>
                  {(['ssh', 'exposure', 'baseline'] as const).map((tplKey) => (
                    <Button
                      key={tplKey}
                      size="small"
                      onClick={() => {
                        const prompt = t(`security.schedUx.templates.${tplKey}.prompt`);
                        const cur = (form.getFieldValue('securityObjective') as string | undefined)?.trim();
                        form.setFieldsValue({
                          securityObjective: cur ? `${cur}\n${prompt}` : prompt,
                        });
                        editDraft();
                      }}
                    >
                      {t(`security.schedUx.templates.${tplKey}.label`)}
                    </Button>
                  ))}
                </Space>
              </div>

              <Form.Item
                name="securityObjective"
                label={t('security.policy.objective')}
                rules={[
                  { required: true, whitespace: true, message: t('security.policy.objectiveRequired') },
                  { max: 2000, message: t('security.policy.tooLong') },
                ]}
              >
                <TextArea
                  rows={3}
                  aria-label={t('security.policy.objective')}
                  placeholder={t('security.policy.objectivePlaceholder')}
                />
              </Form.Item>

              <Form.Item
                name="securityScope"
                label={t('security.policy.scope')}
                rules={[{ max: 2000, message: t('security.policy.tooLong') }]}
              >
                <TextArea
                  rows={2}
                  aria-label={t('security.policy.scope')}
                  placeholder={t('security.policy.scopePlaceholder')}
                />
              </Form.Item>

              <Form.Item name="securitySettings" noStyle>
                <ModelSettingsField disabled={submitting} />
              </Form.Item>

              <h4 className="ops-notification-heading">{t('nav.taskCenter.notifications')}</h4>
              <Form.Item
                name="securityNotifyMode"
                label={t('security.schedUx.routing.modeLabel')}
              >
                <Segmented
                  name="securityNotifyMode"
                  options={[
                    { value: 'threshold', label: t('security.schedUx.routing.modeThreshold') },
                    { value: 'bySeverity', label: t('security.schedUx.routing.modeBySeverity') },
                  ]}
                />
              </Form.Item>

              <Form.Item
                name="securityEvents"
                label={t('security.policy.events')}
              >
                <Select
                  mode="multiple"
                  aria-label={t('security.policy.events')}
                  placeholder={t('security.policy.eventsPlaceholder')}
                  options={SECURITY_POLICY_EVENTS.map((event) => ({
                    value: event,
                    label: t(`security.policy.event.${event}`),
                  }))}
                />
              </Form.Item>

              {securityNotifyMode === 'bySeverity' ? (
                <>
                  <Form.Item
                    name="securityHighChannels"
                    label={t('security.schedUx.routing.highChannels')}
                  >
                    <Select
                      mode="multiple"
                      aria-label={t('security.schedUx.routing.highChannels')}
                      placeholder={t('security.schedUx.routing.boardOnlyPlaceholder')}
                      options={securityChannelOptions}
                    />
                  </Form.Item>
                  <Form.Item
                    name="securityMediumChannels"
                    label={t('security.schedUx.routing.mediumChannels')}
                  >
                    <Select
                      mode="multiple"
                      aria-label={t('security.schedUx.routing.mediumChannels')}
                      placeholder={t('security.schedUx.routing.boardOnlyPlaceholder')}
                      options={securityChannelOptions}
                    />
                  </Form.Item>
                  <Form.Item
                    name="securityLowChannels"
                    label={t('security.schedUx.routing.lowChannels')}
                  >
                    <Select
                      mode="multiple"
                      aria-label={t('security.schedUx.routing.lowChannels')}
                      placeholder={t('security.schedUx.routing.boardOnlyPlaceholder')}
                      options={securityChannelOptions}
                    />
                  </Form.Item>
                </>
              ) : (
                <>
                  <Form.Item
                    name="securityMinimumSeverity"
                    label={t('security.policy.minimumSeverity')}
                    rules={[{ required: true, message: t('security.policy.minimumSeverityRequired') }]}
                  >
                    <Select
                      aria-label={t('security.policy.minimumSeverity')}
                      options={SECURITY_SEVERITIES.map((severity) => ({
                        value: severity,
                        label: t(`security.severity.${severity}`),
                      }))}
                    />
                  </Form.Item>

                  <Form.Item
                    name="securityChannels"
                    label={t('security.policy.channels')}
                    extra={t('security.policy.dashboardOnlyHint')}
                  >
                    <Select
                      mode="multiple"
                      aria-label={t('security.policy.channels')}
                      placeholder={t('security.policy.channelsPlaceholder')}
                      options={securityChannelOptions}
                    />
                  </Form.Item>
                </>
              )}

              {securityChannelOptions.length === 1 && (
                <Alert
                  type="info"
                  showIcon
                  title={t('security.policy.noChannels')}
                  description={t('security.policy.noChannelsHint')}
                  style={{ marginBottom: 16 }}
                />
              )}

              <span className="ops-record-meta">{t('security.schedUx.routing.healthSeparationNote')}</span>
            </section>
          ) : (
            <section>
              <h4 className="ops-notification-heading">{t('nav.taskCenter.notifications')}</h4>
              <Form.Item name="notifyStrategy" label={t('scheduled.field.notifyStrategy')} dependencies={['analysisEnabled']}
                rules={[{ validator: (_, strategy: string) => usesAiNotification(strategy) && !form.getFieldValue('analysisEnabled')
                  ? Promise.reject(t('scheduled.analysisRequiredForNotification')) : Promise.resolve() }]}>
                <Select virtual={false} aria-label={t('scheduled.field.notifyStrategy')} placeholder={t('scheduled.field.notifyStrategyPlaceholder')}>
                  {Object.entries(notificationLabels).map(([value, label]) =>
                    <Select.Option key={value} value={value} disabled={usesAiNotification(value) && !analysisEnabled}>{label}</Select.Option>)}
                </Select>
              </Form.Item>

              {notifyStrategy === 'ai_decide' && (
                <Form.Item name="notifyAiPrompt" label={t('scheduled.field.notifyAiPrompt')}>
                  <TextArea rows={3} placeholder={t('scheduled.field.notifyAiPromptPlaceholder')} />
                </Form.Item>
              )}

              {notifyStrategy && notifyStrategy !== 'none' && <Form.Item name="notifyChannels" label={t('scheduled.field.notifyChannels')}
                rules={[{ required: true, message: t('scheduled.field.notifyChannelsPlaceholder') }]}>
                <Select
                  aria-label={t('scheduled.field.notifyChannels')}
                  mode="multiple"
                  placeholder={t('scheduled.field.notifyChannelsPlaceholder')}
                  options={scriptChannelOptions}
                />
              </Form.Item>}
            </section>
          )}
        </Form>
      </Modal>

      <DetailDrawer title={t('scheduled.occurrence.title')} open={!!occurrenceTask || historyId != null} onClose={closeHistory}>
        {occurrenceTask ? <ScheduledHistory key={occurrenceTask.id} task={occurrenceTask} source={historyId ? source : undefined} />
          : historyId == null ? null : loading ? <Spin /> : <Alert type="warning" showIcon title={listError || t('reports.postprocessStates.schedule_missing')}
            action={listError && <Button onClick={fetchTasks}>{t('common.retry')}</Button>} />}
      </DetailDrawer>
    </div>
  );
}

export default AiScheduled;
