import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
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
import type { ScheduleHistorySource } from '../../router/paths';
import OpsListToolbar from './OpsListToolbar';
import OpsStats from './OpsStats';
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
import { getMe } from '../../api/auth';
import type { AiScheduledTask, AiScheduledTaskRequest, ApiResponse, Agent, ClusterVO, TagVO, Script, UserDirectoryVO } from '../../types';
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
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { Cron } from 'react-js-cron';
import type { CronError } from 'react-js-cron';
import 'react-js-cron/dist/styles.css';

const { Title, Text } = Typography;
const { TextArea } = Input;

const SECURITY_TASK_TYPE = 'SECURITY_SCAN';
const isSecurityType = (type: string) => type.toUpperCase() === SECURITY_TASK_TYPE;
const IN_APP_CHANNEL = 'inapp';
const SECURITY_SEVERITIES: SecurityPolicySeverity[] = ['HIGH', 'MEDIUM', 'LOW'];
const DEFAULT_SECURITY_EVENTS: SecurityPolicyEvent[] = [...SECURITY_POLICY_EVENTS];
const usesAiNotification = (strategy?: string) => strategy === 'on_alert' || strategy === 'ai_decide';

type ScriptSource = 'library' | 'manual';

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

const CronBuilder: React.FC<CronBuilderProps> = ({ value, onChange }) => {
  const { t, i18n } = useTranslation();
  const chinese = i18n.language.startsWith('zh');
  const [mode, setMode] = useState<'visual' | 'raw'>(() =>
    value && (!/^0\s/.test(value) || /[LW#]/.test(value)) ? 'raw' : 'visual');
  const [cronError, setCronError] = useState<CronError>();

  const fiveFieldValue = useMemo(() => springTo5Field(value), [value]);

  const handleCronChange = useCallback((newFiveField: string) => {
    onChange?.(toSpring6Field(newFiveField));
  }, [onChange]);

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
        <Segmented<'visual' | 'raw'> value={mode} onChange={setMode} options={[
          { label: t('scheduled.cron.visual'), value: 'visual' }, { label: t('scheduled.cron.raw'), value: 'raw' },
        ]} />
        {mode === 'visual' && <Dropdown trigger={['click']} menu={{
          items: CRON_PRESETS_LABELS.map(({ label, value }) => ({ key: value, label })),
          onClick: ({ key }) => onChange?.(key),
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

function RunButton({ task, blocked, openHistory, refresh }: {
  task: AiScheduledTask; blocked?: string; openHistory: () => void; refresh: () => void;
}) {
  const { t } = useTranslation();
  const definitionVersion = task.definitionVersion ?? 0;
  const disabledReason = blocked || (!validVersion(definitionVersion) ? t('errors.VERSION_CONFLICT') : undefined);
  const scope = `easyshell-schedule-run:${task.createdBy}:${task.id}:${definitionVersion}`;
  const [retry, setRetry] = useState(() => !disabledReason && !!sessionStorage.getItem(scope));
  const [running, setRunning] = useState(false);
  const pending = useRef(false);

  const handleRun = async () => {
    if (disabledReason || pending.current) return;
    pending.current = true;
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
      const rejected = res.code >= 400 && res.code < 500 && ![408, 425, 429].includes(res.code);
      if (res.code !== 200 && !rejected) {
        uncertain();
        return;
      }
      if (sessionStorage.getItem(scope) === key) sessionStorage.removeItem(scope);
      setRetry(false);
      if (res.code === 200) {
        message.info(<>{t('scheduledRuns.submitted')} {history}</>);
        refresh();
      } else {
        message.error(operationError(t, res, 'scheduled.runError'));
      }
    } catch {
      if (key) uncertain();
      else message.error(t('scheduled.runError'));
    } finally {
      pending.current = false;
      setRunning(false);
    }
  };
  const label = retry ? t('scheduledRuns.retry') : t('scheduled.runNow');
  return <Tooltip title={disabledReason || (retry ? t('scheduledRuns.unconfirmed') : undefined)}>
    <Button type="text" size="small" icon={running ? <LoadingOutlined aria-hidden /> : undefined}
      aria-label={label} aria-busy={running} disabled={!!disabledReason || running}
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

const AiScheduled: React.FC<ScheduleProps> = ({ embedded = false, historyId, source, clearHistory }) => {
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  const { t, i18n } = useTranslation();
  const compact = useMediaQuery('(max-width: 1119px)');
  const [modal, contextHolder] = Modal.useModal();
  const [loading, setLoading] = useState(true);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<ApiResponse<AiScheduledTask[]> | null>();
  const tasks = result?.code === 200 && result.data ? result.data : [];
  const listError = result === null ? t('scheduled.fetchError')
    : result && (result.code !== 200 || !result.data) ? operationError(t, result, 'scheduled.fetchError') : '';
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState(0);
  const [saveError, setSaveError] = useState('');
  const [replaceOriginal, setReplaceOriginal] = useState(false);
  const [modalVisible, setModalVisible] = useState(false);
  const [editingTask, setEditingTask] = useState<AiScheduledTask | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [selectedTask, setOccurrenceTask] = useState<AiScheduledTask | null>(null);
  const occurrenceTask = historyId == null ? selectedTask : tasks.find(task => task.id === historyId);
  const closeHistory = () => {
    setOccurrenceTask(null);
    if (historyId != null) clearHistory?.();
  };
  const [form] = Form.useForm();
  const [accounts, setAccounts] = useState<UserDirectoryVO[]>([]);
  const [currentAccountId, setCurrentAccountId] = useState<number>();
  const [configuredChannels, setConfiguredChannels] = useState<{ key: string; label: string }[]>([]);
  const [policyBase, setPolicyBase] = useState<Record<string, unknown>>({});
  const [policyNotifyBase, setPolicyNotifyBase] = useState<Record<string, unknown>>({});
  const [policyProblem, setPolicyProblem] = useState<
    'missing' | 'invalid' | 'notificationMissing' | null
  >(null);
  const autoOpenRef = useRef(false);
  useEffect(() => {
    let active = true;
    getUserDirectory().then((res) => { if (active && res.code === 200) setAccounts(res.data || []); }).catch(() => {});
    getMe().then((res) => { if (active && res.code === 200) setCurrentAccountId(res.data.id); }).catch(() => {});
    return () => { active = false; };
  }, []);

  const [hosts, setHosts] = useState<Agent[]>([]);
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [tags, setTags] = useState<TagVO[]>([]);
  const [loadingTargets, setLoadingTargets] = useState(true);
  const shellExtensions = useMemo(() => [StreamLanguage.define(shell)], []);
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
  const [enabledChannels, setEnabledChannels] = useState<{ key: string; label: string }[]>([]);

  const CHANNEL_LABELS: Record<string, string> = useMemo(() => ({
    telegram: t('scheduled.channel.telegram'),
    discord: t('scheduled.channel.discord'),
    dingtalk: t('scheduled.channel.dingtalk'),
    feishu: t('scheduled.channel.feishu'),
    slack: t('scheduled.channel.slack'),
    'wechat-work': t('scheduled.channel.wechatWork'),
  }), [t]);

  // In-app delivery is always available to SECURITY_SCAN plans; external channels are
  // added only when the existing AI configuration reports them as enabled.
  const securityChannelOptions = useMemo(() => [
    { key: IN_APP_CHANNEL, label: t('scheduled.channel.inapp') },
    ...configuredChannels.filter((channel) => channel.key !== IN_APP_CHANNEL),
  ], [configuredChannels, t]);

  const fetchTasks = () => {
    setLoading(true);
    setRevision(value => value + 1);
  };
  useEffect(() => {
    let active = true;
    getScheduledTasks()
      .then(response => { if (active) setResult(response); })
      .catch(() => { if (active) setResult(null); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [revision]);

  const fetchTargets = useCallback(() => {
    Promise.all([
      getHostList().then(r => { if (r.code === 200) setHosts(r.data || []); }),
      getClusterList().then(r => { if (r.code === 200) setClusters(r.data || []); }),
      getTagList().then(r => { if (r.code === 200) setTags(r.data || []); }),
    ]).catch(() => {}).finally(() => setLoadingTargets(false));
  }, []);

  const targetOptions = useMemo(() => {
    switch (targetType) {
      case 'agent':
        return hosts.map(h => ({ label: `${h.hostname} (${h.ip})`, value: h.id }));
      case 'cluster':
        return clusters.map(c => ({ label: c.name, value: String(c.id) }));
      case 'tag':
        return tags.map(t => ({ label: t.name, value: String(t.id) }));
      default:
        return [];
    }
  }, [targetType, hosts, clusters, tags]);

  useEffect(() => {
    fetchTargets();
  }, [fetchTargets]);

  useEffect(() => {
    getAiConfig()
      .then((res) => {
        if (res.code === 200 && res.data) {
          const channels = Object.entries(res.data.channels || {})
            .filter(([, ch]) => ch.enabled)
            .map(([key]) => ({ key, label: CHANNEL_LABELS[key] || key }));
          // The legacy SCRIPT form keeps its historical option list unchanged. The typed
          // SECURITY_SCAN form only offers channels that are actually enabled.
          const allChannels = Object.keys(CHANNEL_LABELS).map((key) => ({
            key,
            label: CHANNEL_LABELS[key],
          }));
          setEnabledChannels(allChannels.length > 0 ? allChannels : channels);
          setConfiguredChannels(channels);
        }
      })
      .catch(() => {});
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const handleCreate = (initialTaskType = 'custom') => {
    setReplaceOriginal(false);
    setSaveError('');
    setEditingTask(null);
    setPolicyBase({});
    setPolicyNotifyBase({});
    setPolicyProblem(null);
    form.resetFields();
    form.setFieldsValue({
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
    setModalVisible(true);
  };

  const handleEdit = (task: AiScheduledTask) => {
    setReplaceOriginal(false);
    form.resetFields();
    setSaveError('');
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
    form.setFieldsValue({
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
    setModalVisible(true);
  };

  const handleSubmit = async () => {
    setSaveError('');
    try {
      const values = await form.validateFields();
      if (editingTask && !validVersion(editingTask.definitionVersion)) {
        setSaveError(t('errors.VERSION_CONFLICT'));
        return;
      }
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

      setSubmitting(true);
      const res = editingTask ? await updateScheduledTask(editingTask.id, data) : await createScheduledTask(data);

      if (res.code === 200) {
        message.success(editingTask ? t('scheduled.updateSuccess') : t('scheduled.createSuccess'));
        setModalVisible(false);
        fetchTasks();
      } else {
        setSaveError(operationError(t, res, 'scheduled.saveError'));
      }
    } catch (error) {
      const first = (error as { errorFields?: { name: string[] }[] })?.errorFields?.[0];
      if (first) form.scrollToField(first.name, { focus: true });
      else setSaveError(t('scheduled.saveError'));
    } finally {
      setSubmitting(false);
    }
  };

  const handleDelete = async (id: number) => {
    try {
      const res = await deleteScheduledTask(id);
      if (res.code === 200) {
        message.success(t('scheduled.deleteSuccess'));
        fetchTasks();
      } else {
        message.error(operationError(t, res, 'scheduled.deleteError'));
      }
    } catch {
      message.error(t('scheduled.deleteError'));
    }
  };

  const handleToggleEnabled = async (task: AiScheduledTask, checked: boolean) => {
    try {
      const res = checked ? await enableScheduledTask(task.id) : await disableScheduledTask(task.id);
      if (res.code === 200) {
        message.success(checked ? t('scheduled.enableSuccess') : t('scheduled.disableSuccess'));
        fetchTasks();
      } else {
        message.error(operationError(t, res, 'scheduled.toggleError'));
      }
    } catch {
      message.error(t('scheduled.toggleError'));
    }
  };

  // The security page links here with the existing task page query, so "new" and "edit"
  // both stay in this single plan-management surface instead of creating a second one.
  useEffect(() => {
    if (currentAccountId == null) return;
    const params = new URLSearchParams(window.location.search);
    if (params.get('taskType') !== SECURITY_TASK_TYPE) return;
    const rawId = params.get('edit');
    if (!rawId) return;
    const id = Number(rawId);
    if (!Number.isInteger(id) || id <= 0) return;
    if (autoOpenRef.current) return;
    autoOpenRef.current = true;
    getScheduledTask(id)
      .then((res) => {
        if (res.code !== 200 || !res.data) message.error(operationError(t, res, 'scheduled.fetchError'));
        else if (res.data.createdBy !== currentAccountId) message.warning(t('scheduled.creatorOnly'));
        else handleEdit(res.data);
      })
      .catch(() => message.error(t('scheduled.fetchError')));
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [currentAccountId]);

  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    if (params.get('taskType') !== SECURITY_TASK_TYPE || params.get('create') !== '1') return;
    if (autoOpenRef.current) return;
    autoOpenRef.current = true;
    handleCreate(SECURITY_TASK_TYPE);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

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
  const term = query.trim().toLowerCase();
  const groups = [tasks, tasks.filter(task => task.enabled && !task.creatorReviewRequired),
    tasks.filter(task => !task.enabled && !task.creatorReviewRequired), tasks.filter(task => task.creatorReviewRequired)];
  const visibleTasks = groups[filter].filter(task => !term || [task.name, typeLabel(task.taskType)].some(text => text.toLowerCase().includes(term)));
  const taskInfo = (task: AiScheduledTask) => {
    const creator = accounts.find(account => account.id === task.createdBy)?.username;
    const otherOwner = currentAccountId != null && task.createdBy != null && task.createdBy !== currentAccountId;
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
        disabled={!task.enabled && currentAccountId !== task.createdBy}
        onChange={checked => handleToggleEnabled(task, checked)} />
    </Tooltip>;
  const actions = (task: AiScheduledTask) => {
    const blocked = currentAccountId == null || currentAccountId !== task.createdBy ? t('scheduled.creatorOnly')
      : task.creatorReviewRequired ? t('scheduled.creatorReview') : undefined;
    return <div className="ops-row-actions">
      <Button type="text" className="ops-row-action" size="small" onClick={() => setOccurrenceTask(task)}>{t('scheduled.occurrence.title')}</Button>
      <RunButton key={`${task.createdBy}:${task.id}:${task.definitionVersion}:${!!blocked}`} task={task} blocked={blocked}
        openHistory={() => setOccurrenceTask(task)} refresh={fetchTasks} />
      <Dropdown trigger={['click']} menu={{ items: [
        { key: 'edit', icon: <EditOutlined />, label: t('common.edit'),
          disabled: currentAccountId !== task.createdBy, onClick: () => handleEdit(task) },
        { type: 'divider' },
        { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'), onClick: () => {
          modal.confirm({ title: t('scheduled.confirmDelete'), content: task.name, okText: t('common.delete'),
            cancelText: t('common.cancel'), okButtonProps: { danger: true }, focusable: { autoFocusButton: 'cancel' },
            onOk: () => handleDelete(task.id) });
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
      <OpsListToolbar search={t('scheduled.searchTasks')} query={query} onSearch={setQuery} refresh={fetchTasks}
        create={() => handleCreate()} label={t('scheduled.createTask')} />
      {listError ? <Alert showIcon type="error" title={listError} action={<Button onClick={fetchTasks}>{t('common.retry')}</Button>} />
        : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<AiScheduledTask>
          className="ops-table"
          dataSource={visibleTasks}
          columns={columns}
          rowKey="id"
          loading={loading}
          tableLayout="fixed"
          showHeader={!compact}
          pagination={{ defaultPageSize: 20, showSizeChanger: !compact, hideOnSinglePage: visibleTasks.length <= 10 }}
          locale={{ emptyText: t(term || filter ? 'host.noMatchingRecords' : 'scheduled.noTasks') }}
        />
      </Card>}

      <Modal
        className="ops-editor ops-schedule-editor"
        title={editingTask ? t('scheduled.editTask') : t('scheduled.createTask')}
        open={modalVisible}
        onCancel={() => { if (!submitting) setModalVisible(false); }}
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
        <Form form={form} layout="vertical" className="ops-form" disabled={submitting} onValuesChange={() => setSaveError('')}>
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

          {!isSecurityScan && <Form.Item label={t('scheduled.field.scriptTemplate')} required className="ops-script-source">
            {keepOriginal ? <OriginalScript type={original.taskType} onReplace={() => setReplaceOriginal(true)} /> : <>
              <Form.Item name="scriptSource" noStyle>
                <Segmented<ScriptSource> block aria-label={t('task.scriptSource')} options={[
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
                  }}>{t('task.manualInput')}</Button>} />}
                {libraryScript && <details key={libraryScript.id} className="ops-raw">
                  <summary>{t('scheduled.scriptSnapshot')}</summary>
                  <pre>{libraryScript.content}</pre>
                </details>}
              </>}
              {scriptSource === 'manual' && <div style={{
                border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, overflow: 'hidden',
              }}>
                <Form.Item name="scriptTemplate" noStyle getValueProps={value => ({ value: value ?? '' })}
                  rules={[{ required: true, whitespace: true, message: t('scheduled.scriptRequired') }]}>
                  <CodeMirror height="160px" extensions={shellExtensions} theme={isDark ? 'dark' : 'light'}
                    placeholder={t('task.pleaseInputScript')} readOnly={submitting}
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
              <Select onChange={() => form.setFieldsValue({ targetIds: [] })}>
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

          <div className="ops-form-section">
            <Form.Item name="cronExpression" label={t('scheduled.field.cronExpression')} rules={[{ required: true, message: t('scheduled.field.cronRequired') }]}>
              {isSecurityScan ? <FrequencyPicker /> : <CronBuilder />}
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
          </div>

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

              <Form.Item
                name="securityNotifyMode"
                label={t('security.schedUx.routing.modeLabel')}
              >
                <Segmented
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
                      options={securityChannelOptions.map((channel) => ({
                        value: channel.key,
                        label: channel.label,
                      }))}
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
                      options={securityChannelOptions.map((channel) => ({
                        value: channel.key,
                        label: channel.label,
                      }))}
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
                      options={securityChannelOptions.map((channel) => ({
                        value: channel.key,
                        label: channel.label,
                      }))}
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
                      options={securityChannelOptions.map((channel) => ({
                        value: channel.key,
                        label: channel.label,
                      }))}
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
            <>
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
                >
                  {enabledChannels.map((ch) => (
                    <Select.Option key={ch.key} value={ch.key}>{ch.label}</Select.Option>
                  ))}
                </Select>
              </Form.Item>}
            </>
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
};

export default AiScheduled;
