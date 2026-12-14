import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import {
  Card,
  Button,
  Table,
  Tag,
  Switch,
  Modal,
  Form,
  Input,
  Select,
  Space,
  Typography,
  Dropdown,
  message,
  theme,
  Segmented,
  Alert,
} from 'antd';
import {
  PlusOutlined,
  EditOutlined,
  DeleteOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
  HistoryOutlined,
  MoreOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { useTheme } from '../../contexts/themeContext';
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
  getScheduledOccurrences,
  getScheduledTask,
} from '../../api/ai';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { getScriptList } from '../../api/script';
import { getUserDirectory } from '../../api/system';
import { getMe } from '../../api/auth';
import type { UserDirectoryVO } from '../../types';
import type { AiScheduledTask, AiScheduledTaskRequest, AiScheduleOccurrence, BuiltInTemplate, Agent, ClusterVO, TagVO, Script } from '../../types';
import {
  SECURITY_POLICY_EVENTS,
  buildSecurityPolicyJson,
  parseSecurityPolicy,
  type SecurityPolicyEvent,
  type SecurityPolicySeverity,
} from '../security/securityPolicy';
import FrequencyPicker from '../../components/schedule/FrequencyPicker';
import {
  classifyScheduleReason,
  describeCronSchedule,
} from '../../components/schedule/cronSchedule';
import { taskTypeMap } from '../../utils/status';
import { formatTime } from '../../utils/format';
import { maskChatSecrets } from '../../utils/chatDisplay';
import CodeMirror from '@uiw/react-codemirror';
import { StreamLanguage } from '@codemirror/language';
import { shell } from '@codemirror/legacy-modes/mode/shell';
import { Cron } from 'react-js-cron';
import type { CronError } from 'react-js-cron';
import 'react-js-cron/dist/styles.css';

const { Title, Text } = Typography;
const { TextArea } = Input;

const SECURITY_TASK_TYPE = 'SECURITY_SCAN';
const IN_APP_CHANNEL = 'inapp';
const SECURITY_SEVERITIES: SecurityPolicySeverity[] = ['HIGH', 'MEDIUM', 'LOW'];
const DEFAULT_SECURITY_EVENTS: SecurityPolicyEvent[] = [...SECURITY_POLICY_EVENTS];
const usesAiNotification = (strategy?: string) => strategy === 'on_alert' || strategy === 'ai_decide';

type ScheduledTaskWithPolicy = AiScheduledTask & {
  securityPolicyJson?: string | null;
  definitionVersion?: number | null;
};

type ScheduledTaskRequestWithPolicy = AiScheduledTaskRequest & {
  securityPolicyJson?: string;
};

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
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [mode, setMode] = useState<'visual' | 'raw'>('visual');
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
    prefixPeriod: t('cron.prefixPeriod'),
    prefixMonths: t('cron.prefixMonths'),
    prefixMonthDays: t('cron.prefixMonthDays'),
    prefixWeekDays: t('cron.prefixWeekDays'),
    prefixWeekDaysForMonthAndYearPeriod: t('cron.prefixWeekDaysForMonthAndYearPeriod'),
    prefixHours: t('cron.prefixHours'),
    prefixMinutes: t('cron.prefixMinutes'),
    prefixMinutesForHourPeriod: t('cron.prefixMinutesForHourPeriod'),
    suffixMinutesForHourPeriod: t('cron.suffixMinutesForHourPeriod'),
    errorInvalidCron: t('cron.errorInvalidCron'),
    clearButtonText: t('cron.clearButtonText'),
    weekDays: t('cron.weekDays', { returnObjects: true }) as unknown as string[],
    months: t('cron.months', { returnObjects: true }) as unknown as string[],
    altWeekDays: t('cron.altWeekDays', { returnObjects: true }) as unknown as string[],
    altMonths: t('cron.altMonths', { returnObjects: true }) as unknown as string[],
  }), [t]);

  if (mode === 'raw') {
    return (
      <div>
        <div style={{ marginBottom: 8 }}>
          <Segmented size="small" value={mode} onChange={(v) => setMode(v as 'visual' | 'raw')} options={[{ label: t('scheduled.cron.visual'), value: 'visual' }, { label: t('scheduled.cron.raw'), value: 'raw' }]} />
        </div>
        <Input
          value={value}
          onChange={(e) => onChange?.(e.target.value)}
          placeholder="0 0 2 * * ?"
          style={{ fontFamily: 'monospace' }}
        />
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 4 }}>
          {t('scheduled.cron.hint')}
        </Text>
      </div>
    );
  }

  return (
    <div>
      <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Segmented size="small" value={mode} onChange={(v) => setMode(v as 'visual' | 'raw')} options={[{ label: t('scheduled.cron.visual'), value: 'visual' }, { label: t('scheduled.cron.raw'), value: 'raw' }]} />
        <code style={{ fontSize: 12, padding: '2px 8px', borderRadius: 4, background: token.colorFillTertiary }}>{value || '0 0 2 * * ?'}</code>
      </div>

      <div style={{ marginBottom: 8 }}>
        <Space size={4} wrap>
          {CRON_PRESETS_LABELS.map(p => (
            <Button key={p.value} size="small" type={value === p.value ? 'primary' : 'default'} onClick={() => onChange?.(p.value)}>
              {p.label}
            </Button>
          ))}
        </Space>
      </div>

      <Cron
        value={fiveFieldValue}
        setValue={handleCronChange}
        onError={setCronError}
        clearButton={false}
        allowEmpty="never"
        humanizeLabels
        locale={cronLocale}
        allowedPeriods={['year', 'month', 'week', 'day', 'hour', 'minute']}
      />
      {cronError && (
        <Text type="danger" style={{ fontSize: 12, display: 'block', marginTop: 4 }}>
          {t('cron.errorInvalidCron')}
        </Text>
      )}
    </div>
  );
};

// --- Main Component ---

const AiScheduled: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  const { t, i18n } = useTranslation();
  const [loading, setLoading] = useState(false);
  const [tasks, setTasks] = useState<AiScheduledTask[]>([]);
  const [templates, setTemplates] = useState<BuiltInTemplate[]>([]);
  const [modalVisible, setModalVisible] = useState(false);
  const [editingTask, setEditingTask] = useState<AiScheduledTask | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [runningIds, setRunningIds] = useState<Set<number>>(new Set());
  const [occurrenceTask, setOccurrenceTask] = useState<AiScheduledTask | null>(null);
  const [occurrences, setOccurrences] = useState<AiScheduleOccurrence[]>([]);
  const [occurrencesLoading, setOccurrencesLoading] = useState(false);
  const occurrenceRequest = useRef(0);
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
  const [loadingTargets, setLoadingTargets] = useState(false);
  const [scripts, setScripts] = useState<Script[]>([]);

  const shellExtensions = useMemo(() => [StreamLanguage.define(shell)], []);
  const scriptContent = Form.useWatch('scriptTemplate', form);

  const targetType = Form.useWatch('targetType', form);
  const notifyStrategy = Form.useWatch('notifyStrategy', form);
  const analysisEnabled = Form.useWatch('analysisEnabled', form);
  const taskType = Form.useWatch('taskType', form);
  const watchedTimeZone = Form.useWatch('timeZone', form);
  const securityNotifyMode = Form.useWatch('securityNotifyMode', form);
  const isSecurityScan = taskType === SECURITY_TASK_TYPE;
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

  const fetchTasks = useCallback(() => {
    setLoading(true);
    getScheduledTasks()
      .then((res) => {
        if (res.code === 200 && res.data) {
          setTasks(res.data);
        } else message.error(operationError(t, res, 'scheduled.fetchError'));
      })
      .catch(() => message.error(t('scheduled.fetchError')))
      .finally(() => setLoading(false));
  }, [t]);

  const fetchTemplates = useCallback(() => {
    getTemplates()
      .then((res) => {
        if (res.code === 200 && res.data) {
          setTemplates(res.data);
        }
      })
      .catch(() => {});
  }, []);

  const fetchTargets = useCallback(() => {
    setLoadingTargets(true);
    Promise.all([
      getHostList().then(r => { if (r.code === 200) setHosts(r.data || []); }),
      getClusterList().then(r => { if (r.code === 200) setClusters(r.data || []); }),
      getTagList().then(r => { if (r.code === 200) setTags(r.data || []); }),
    ]).catch(() => {}).finally(() => setLoadingTargets(false));
  }, []);

  const fetchScripts = useCallback(() => {
    getScriptList()
      .then((res) => {
        if (res.code === 200 && res.data) {
          setScripts(res.data);
        }
      })
      .catch(() => {});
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
    fetchTasks();
    fetchTemplates();
    fetchTargets();
    fetchScripts();
  }, [fetchTasks, fetchTemplates, fetchTargets, fetchScripts]);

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

  const openOccurrences = (task: AiScheduledTask) => {
    const request = ++occurrenceRequest.current;
    setOccurrenceTask(task);
    setOccurrences([]);
    setOccurrencesLoading(true);
    getScheduledOccurrences(task.id, 30)
      .then(response => {
        if (request !== occurrenceRequest.current) return;
        if (response.code === 200) setOccurrences(response.data || []);
        else message.error(operationError(t, response, 'scheduled.occurrence.loadFailed'));
      })
      .catch(() => {
        if (request === occurrenceRequest.current) message.error(t('scheduled.occurrence.loadFailed'));
      })
      .finally(() => { if (request === occurrenceRequest.current) setOccurrencesLoading(false); });
  };

  const handleCreate = (initialTaskType = 'inspect') => {
    setEditingTask(null);
    setPolicyBase({});
    setPolicyNotifyBase({});
    setPolicyProblem(null);
    form.resetFields();
    form.setFieldsValue({
      taskType: initialTaskType,
      analysisEnabled: false,
      targetType: 'agent',
      enabled: true,
      cronExpression: '0 0 2 * * ?',
      timeZone: 'Asia/Shanghai',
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
    setEditingTask(task);
    const securityTask = task as ScheduledTaskWithPolicy;
    const parsed = parseSecurityPolicy(
      securityTask.taskType === SECURITY_TASK_TYPE ? securityTask.securityPolicyJson : null,
    );
    setPolicyBase(parsed.base);
    setPolicyNotifyBase(parsed.notifyBase);
    setPolicyProblem(
      securityTask.taskType === SECURITY_TASK_TYPE
        ? parsed.invalid
          ? 'invalid'
          : parsed.missing
            ? 'missing'
            : parsed.values.minimumSeverity == null ||
                parsed.values.channels == null ||
                parsed.values.events == null
              ? 'notificationMissing'
              : null
        : null,
    );
    form.setFieldsValue({
      name: task.name,
      description: task.description,
      taskType: task.taskType,
      cronExpression: task.cronExpression,
      timeZone: task.timeZone || 'Asia/Shanghai',
      targetType: task.targetType,
      targetIds: task.targetIds ? task.targetIds.split(',').map(s => s.trim()).filter(Boolean) : [],
      scriptTemplate: task.scriptTemplate,
      aiPrompt: task.aiPrompt,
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
      securityEvents: parsed.values.events?.length
        ? parsed.values.events
        : DEFAULT_SECURITY_EVENTS,
    });
    setModalVisible(true);
  };

  const handleSubmit = async () => {
    try {
      const values = await form.validateFields();
      const isSecurity = values.taskType === SECURITY_TASK_TYPE;
      const objective = (values.securityObjective ?? '').trim();
      if (isSecurity && !objective) {
        message.warning(t('security.policy.objectiveRequired'));
        return;
      }
      setSubmitting(true);
      const data: ScheduledTaskRequestWithPolicy = {
        name: values.name,
        description: values.description,
        taskType: values.taskType,
        cronExpression: values.cronExpression,
        timeZone: values.timeZone,
        targetType: values.targetType,
        targetIds: Array.isArray(values.targetIds) ? values.targetIds.join(',') : (values.targetIds || ''),
        enabled: values.enabled,
      };
      if (isSecurity) {
        const useBySeverity = values.securityNotifyMode === 'bySeverity';
        data.securityPolicyJson = buildSecurityPolicyJson({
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
            : undefined,
          events: Array.isArray(values.securityEvents) ? values.securityEvents : [],
          base: policyBase,
          notifyBase: policyNotifyBase,
        });
      } else {
        data.scriptTemplate = values.scriptTemplate;
        data.aiPrompt = values.analysisEnabled
          ? values.aiPrompt?.trim() || t('scheduled.defaultAnalysisPrompt')
          : '';
        data.notifyStrategy = values.notifyStrategy || 'none';
        data.notifyChannels = data.notifyStrategy !== 'none' ? (values.notifyChannels ?? []).join(',') : '';
        data.notifyAiPrompt = data.notifyStrategy === 'ai_decide' ? values.notifyAiPrompt || '' : '';
      }

      const res = editingTask ? await updateScheduledTask(editingTask.id, data) : await createScheduledTask(data);

      if (res.code === 200) {
        message.success(editingTask ? t('scheduled.updateSuccess') : t('scheduled.createSuccess'));
        setModalVisible(false);
        fetchTasks();
      } else {
        message.error(operationError(t, res, 'scheduled.saveError'));
      }
    } catch {
      message.error(t('scheduled.saveError'));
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

  const handleRun = async (id: number) => {
    setRunningIds(prev => new Set(prev).add(id));
    try {
      const res = await runScheduledTask(id);
      if (res.code === 200) {
        message.success(t('scheduled.runSuccess'));
        fetchTasks();
      } else {
        message.error(operationError(t, res, 'scheduled.runError'));
      }
    } catch {
      message.error(t('scheduled.runError'));
    } finally {
      setRunningIds(prev => {
        const next = new Set(prev);
        next.delete(id);
        return next;
      });
    }
  };

  const handleTaskTypeChange = (nextTaskType: string) => {
    if (nextTaskType === SECURITY_TASK_TYPE) {
      setPolicyProblem(null);
      form.setFieldsValue({
        scriptTemplate: '',
        aiPrompt: '',
        analysisEnabled: false,
        notifyStrategy: 'none',
        securityMinimumSeverity: form.getFieldValue('securityMinimumSeverity') ?? 'MEDIUM',
        securityChannels: form.getFieldValue('securityChannels') ?? [],
        securityEvents: form.getFieldValue('securityEvents')?.length
          ? form.getFieldValue('securityEvents')
          : DEFAULT_SECURITY_EVENTS,
      });
      return;
    }

    setPolicyBase({});
    setPolicyNotifyBase({});
    setPolicyProblem(null);
    const tpl = templates.find((t) => t.type === nextTaskType);
    if (tpl) {
      form.setFieldsValue({
        scriptTemplate: tpl.script,
        aiPrompt: t(`scheduled.templatePrompt.${tpl.type}`, { defaultValue: tpl.aiPrompt }),
        description: t(`scheduled.templateDescription.${tpl.type}`, { defaultValue: tpl.description }),
      });
    } else {
      form.setFieldsValue({ scriptTemplate: '', aiPrompt: '' });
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
        else handleEdit(res.data as ScheduledTaskWithPolicy);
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

  const columns = [
    { title: t('scheduled.creator'), dataIndex: 'createdBy', key: 'createdBy',
      render: (id: number | null) => id == null ? '—' : accounts.find(account => account.id === id)?.username || `#${id}` },
    {
      title: t('scheduled.col.name'),
      dataIndex: 'name',
      key: 'name',
      width: 200,
      ellipsis: true,
      render: (text: string) => (
        <span title={text} style={{ fontWeight: 500 }}>{text}</span>
      ),
    },
    {
      title: t('scheduled.col.taskType'),
      dataIndex: 'taskType',
      key: 'taskType',
      width: 120,
      render: (type: string) => {
        const info = type === SECURITY_TASK_TYPE
          ? { color: 'magenta', label: 'scheduled.taskType.securityScan' }
          : taskTypeMap[type] || { color: 'default', label: type };
        return <Tag color={info.color}>{t(info.label)}</Tag>;
      },
    },
    {
      title: t('scheduled.col.cronExpression'),
      dataIndex: 'cronExpression',
      key: 'cronExpression',
      width: 190,
      render: (text: string, record: AiScheduledTask) => (
        <Space orientation="vertical" size={2}>
          {record.taskType === SECURITY_TASK_TYPE && (
            <span style={{ fontSize: 12, fontWeight: 500 }}>
              {describeCronSchedule(text, t, i18n.language)}
            </span>
          )}
          <code style={{ padding: '2px 6px', borderRadius: 4, background: token.colorFillTertiary, fontSize: 12 }}>
            {text}
          </code>
        </Space>
      ),
    },
    {
      title: t('scheduled.col.timeZone'),
      dataIndex: 'timeZone',
      key: 'timeZone',
      width: 130,
      render: (zone: string | undefined) => <span style={{ color: token.colorTextSecondary, fontSize: 12 }}>{zone || 'Asia/Shanghai'}</span>,
    },
    {
      title: t('scheduled.col.targetType'),
      dataIndex: 'targetType',
      key: 'targetType',
      width: 80,
      render: (type: string) => t(`scheduled.targetType.${type}`, { defaultValue: t('common.unknown') }),
    },
    {
      title: t('scheduled.col.status'),
      dataIndex: 'enabled',
      key: 'enabled',
      width: 80,
      render: (enabled: boolean, record: AiScheduledTask) => record.creatorReviewRequired
        ? <Tag color="warning">{t('scheduled.creatorReview')}</Tag> : (
        <Switch
          checked={enabled}
          size="small"
          disabled={!enabled && currentAccountId !== record.createdBy}
          onChange={(checked) => handleToggleEnabled(record, checked)}
        />
      ),
    },
    {
      title: t('scheduled.col.lastRun'),
      dataIndex: 'lastRunAt',
      key: 'lastRunAt',
      width: 170,
      render: (time: string | null, task: AiScheduledTask) => (
        <Space orientation="vertical" size={0}>
          <span style={{ color: token.colorTextSecondary, fontSize: 13 }}>{formatTime(time)}</span>
          {task.taskType === SECURITY_TASK_TYPE && task.nextRunAt && (
            <span style={{ color: token.colorTextSecondary, fontSize: 12 }}>
              {t('security.schedUx.freq.nextRunCol')}{' '}{task.nextRunAt.slice(0, 16).replace('T', ' ')}
            </span>
          )}
        </Space>
      ),
    },
    {
      title: t('scheduled.col.actions'),
      key: 'action',
      width: 206,
      fixed: 'right' as const,
      align: 'right' as const,
      render: (_: unknown, record: AiScheduledTask) => (
        <Space size={4} wrap={false} className="es-row-actions">
          <Button type="link" size="small" icon={<PlayCircleOutlined />} loading={runningIds.has(record.id)}
            disabled={currentAccountId !== record.createdBy || record.creatorReviewRequired}
            onClick={() => void handleRun(record.id)}>
            {t('scheduled.runNow')}
          </Button>
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'edit', icon: <EditOutlined />, label: t('common.edit'),
              disabled: currentAccountId !== record.createdBy, onClick: () => handleEdit(record) },
            { key: 'history', icon: <HistoryOutlined />, label: t('scheduled.occurrence.title'), onClick: () => openOccurrences(record) },
            { type: 'divider' as const },
            { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'), onClick: () => handleDelete(record.id) },
          ] }}>
            <Button type="text" size="small" icon={<MoreOutlined />} aria-label={t('common.actions')} />
          </Dropdown>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: embedded ? 12 : 16, display: 'flex', justifyContent: embedded ? 'flex-end' : 'space-between', alignItems: 'center' }}>
        {!embedded && <Title level={4} style={{ margin: 0, color: token.colorText }}>
          {t('scheduled.title')}
        </Title>}
        <Space>
          <Button icon={<ReloadOutlined />} onClick={fetchTasks}>
            {t('common.refresh')}
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => handleCreate()}>
            {t('scheduled.createTask')}
          </Button>
        </Space>
      </div>

      <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table
          className="ops-table"
          dataSource={tasks}
          columns={columns}
          rowKey="id"
          loading={loading}
          scroll={{ x: 1080 }}
          pagination={{ pageSize: 20, showSizeChanger: true }}
          locale={{ emptyText: t('scheduled.noTasks') }}
        />
      </Card>

      <Modal
        title={editingTask ? t('scheduled.editTask') : t('scheduled.createTask')}
        open={modalVisible}
        onCancel={() => setModalVisible(false)}
        onOk={handleSubmit}
        confirmLoading={submitting}
        okText={editingTask ? t('common.save') : t('common.create')}
        cancelText={t('common.cancel')}
        width="min(680px, calc(100vw - 24px))"
        destroyOnClose
        styles={{ body: { maxHeight: '70vh', overflowY: 'auto' } }}
      >
        <Form form={form} layout="vertical" style={{ marginTop: 16 }}>
          {editingTask?.creatorReviewRequired && <Alert showIcon type="warning" message={t('scheduled.creatorReviewHint')} />}
          <Form.Item name="name" label={t('scheduled.field.name')} rules={[{ required: true, message: t('scheduled.field.nameRequired') }]}>
            <Input aria-label={t('scheduled.field.name')} placeholder={t('scheduled.field.namePlaceholder')} />
          </Form.Item>

          <Form.Item name="description" label={t('scheduled.field.description')}>
            <TextArea rows={2} placeholder={t('scheduled.field.descriptionPlaceholder')} />
          </Form.Item>

          <Form.Item name="taskType" label={t('scheduled.field.taskType')} rules={[{ required: true, message: t('scheduled.field.taskTypeRequired') }]}>
            <Select aria-label={t('scheduled.field.taskType')} onChange={handleTaskTypeChange}>
              <Select.Option value="inspect">{t('scheduled.taskType.inspect')}</Select.Option>
              <Select.Option value="detect">{t('scheduled.taskType.detect')}</Select.Option>
              <Select.Option value="security">{t('scheduled.taskType.security')}</Select.Option>
              <Select.Option value="disk">{t('scheduled.taskType.disk')}</Select.Option>
              <Select.Option value="docker_health">{t('scheduled.taskType.docker_health')}</Select.Option>
              <Select.Option value="custom">{t('scheduled.taskType.custom')}</Select.Option>
              <Select.Option value={SECURITY_TASK_TYPE}>{t('scheduled.taskType.securityScan')}</Select.Option>
            </Select>
          </Form.Item>

          <Form.Item name="cronExpression" label={t('scheduled.field.cronExpression')} rules={[{ required: true, message: t('scheduled.field.cronRequired') }]}>
            {isSecurityScan ? (
              <FrequencyPicker timeZone={watchedTimeZone || 'Asia/Shanghai'} />
            ) : (
              <CronBuilder />
            )}
          </Form.Item>

          <Form.Item name="timeZone" label={t('scheduled.field.timeZone')}
            rules={[{ required: true }]}>
            <Select showSearch options={[
              { value: 'Asia/Shanghai', label: 'Asia/Shanghai (UTC+8)' },
              { value: 'UTC', label: 'UTC' },
              { value: 'Asia/Tokyo', label: 'Asia/Tokyo (UTC+9)' },
              { value: 'Europe/London', label: 'Europe/London' },
              { value: 'America/New_York', label: 'America/New_York' },
            ]} />
          </Form.Item>

          <div style={{ display: 'flex', gap: 16, flexWrap: 'wrap' }}>
            <Form.Item name="targetType" label={t('scheduled.field.targetType')} rules={[{ required: true, message: t('scheduled.field.targetTypeRequired') }]} style={{ flex: '1 1 160px', minWidth: 140 }}>
              <Select onChange={() => form.setFieldsValue({ targetIds: [] })}>
                <Select.Option value="agent">{t('scheduled.targetType.agent')}</Select.Option>
                <Select.Option value="cluster">{t('scheduled.targetType.cluster')}</Select.Option>
                <Select.Option value="tag">{t('scheduled.targetType.tag')}</Select.Option>
              </Select>
            </Form.Item>

            <Form.Item name="targetIds" label={t('scheduled.field.targetIds')} rules={[{ required: true, message: t('scheduled.field.targetIdsRequired') }]} style={{ flex: '2 1 240px', minWidth: 200 }}>
              <Select
                aria-label={t('scheduled.field.targetIds')}
                mode="multiple"
                placeholder={t('scheduled.field.targetIdsPlaceholder')}
                loading={loadingTargets}
                options={targetOptions}
                showSearch
                filterOption={(input, option) =>
                  (option?.label as string)?.toLowerCase().includes(input.toLowerCase()) ?? false
                }
              />
            </Form.Item>
          </div>

          <Form.Item label={t('scheduled.field.scriptTemplate')} hidden={isSecurityScan}>
            <Select
              aria-label={t('scheduled.field.scriptTemplate')}
              placeholder={t('scheduled.field.scriptFromLibraryPlaceholder')}
              allowClear
              showSearch
              filterOption={(input, option) =>
                (option?.label as string)?.toLowerCase().includes(input.toLowerCase()) ?? false
              }
              options={scripts.map((s) => ({
                label: `${s.name}${s.description ? ` - ${s.description}` : ''}`,
                value: s.id,
              }))}
              onChange={(scriptId: number | undefined) => {
                if (scriptId != null) {
                  const selected = scripts.find((s) => s.id === scriptId);
                  if (selected) {
                    form.setFieldsValue({ scriptTemplate: selected.content });
                  }
                }
              }}
              style={{ marginBottom: 8 }}
            />
            <Form.Item name="scriptTemplate" noStyle>
              <Input type="hidden" />
            </Form.Item>
            <div style={{
              border: `1px solid ${token.colorBorder}`,
              borderRadius: token.borderRadius,
              overflow: 'hidden',
            }}>
              <CodeMirror
                value={scriptContent || ''}
                height="200px"
                extensions={shellExtensions}
                onChange={(val) => form.setFieldsValue({ scriptTemplate: val })}
                theme={isDark ? 'dark' : 'light'}
                style={{ overflow: 'auto' }}
                basicSetup={{
                  lineNumbers: true,
                  foldGutter: true,
                  highlightActiveLine: true,
                  autocompletion: false,
                }}
              />
            </div>
          </Form.Item>

          <Form.Item name="analysisEnabled" label={t('reports.detail.aiAnalysis')} valuePropName="checked" hidden={isSecurityScan}>
            <Switch aria-label={t('reports.detail.aiAnalysis')} onChange={checked => {
              if (!checked && usesAiNotification(notifyStrategy)) form.setFieldValue('notifyStrategy', 'none');
            }} />
          </Form.Item>

          <Form.Item name="aiPrompt" label={t('scheduled.field.aiPrompt')} hidden={isSecurityScan || !analysisEnabled}>
            <TextArea
              aria-label={t('scheduled.field.aiPrompt')}
              rows={3}
              placeholder={t('scheduled.field.aiPromptPlaceholder')}
            />
          </Form.Item>

          <Form.Item name="enabled" label={t('scheduled.field.enabled')} valuePropName="checked">
            <Switch />
          </Form.Item>

          {isSecurityScan ? (
            <Card
              size="small"
              title={t('security.policy.title')}
              data-testid="security-policy-section"
              style={{ marginBottom: 16 }}
            >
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

              <div style={{ marginBottom: 8 }}>
                <Typography.Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>
                  {t('security.schedUx.templates.label')}
                </Typography.Text>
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
                      + {t(`security.schedUx.templates.${tplKey}.label`)}
                    </Button>
                  ))}
                </Space>
              </div>

              <Form.Item
                name="securityObjective"
                label={t('security.policy.objective')}
                rules={[
                  { required: true, message: t('security.policy.objectiveRequired') },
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
                    extra={securityChannelOptions.length === 1 ? t('security.policy.dashboardOnlyHint') : undefined}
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

              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                {t('security.policy.hint')} {t('security.schedUx.routing.healthSeparationNote')}
              </Typography.Text>
            </Card>
          ) : (
            <>
              <Form.Item name="notifyStrategy" label={t('scheduled.field.notifyStrategy')}
                rules={[{ validator: (_, strategy: string) => usesAiNotification(strategy) && !analysisEnabled
                  ? Promise.reject(t('scheduled.analysisRequiredForNotification')) : Promise.resolve() }]}>
                <Select virtual={false} aria-label={t('scheduled.field.notifyStrategy')} placeholder={t('scheduled.field.notifyStrategyPlaceholder')}>
                  <Select.Option value="none">{t('scheduled.field.notifyStrategyNone')}</Select.Option>
                  <Select.Option value="always">{t('scheduled.field.notifyStrategyAlways')}</Select.Option>
                  <Select.Option value="on_alert" disabled={!analysisEnabled}>{t('scheduled.field.notifyStrategyOnAlert')}</Select.Option>
                  <Select.Option value="on_failure">{t('scheduled.field.notifyStrategyOnFailure')}</Select.Option>
                  <Select.Option value="ai_decide" disabled={!analysisEnabled}>{t('scheduled.field.notifyStrategyAiDecide')}</Select.Option>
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

      <Modal title={`${t('scheduled.occurrence.title')} · ${occurrenceTask?.name || ''}`}
        open={!!occurrenceTask} onCancel={() => { ++occurrenceRequest.current; setOccurrenceTask(null); }}
        footer={null} width={760} destroyOnClose>
        <Table size="small" rowKey="id" loading={occurrencesLoading} dataSource={occurrences} pagination={false}
          scroll={{ x: 680 }}
          expandable={{
            rowExpandable: record => Boolean(record.skipReason || record.error),
            expandedRowRender: record => <pre className="es-detail-code">{maskChatSecrets(record.skipReason || record.error || '')}</pre>,
          }}
          columns={[
            { title: t('scheduled.occurrence.time'), dataIndex: 'createdAt', width: 170,
              render: (value: string, record: AiScheduleOccurrence) => formatTime(record.createdAtEpochMs ? new Date(record.createdAtEpochMs).toISOString() : value) },
            { title: t('scheduled.occurrence.state'), dataIndex: 'state', width: 110,
              render: (state: string) => <Tag color={state === 'SENT' || state === 'COMPLETED' ? 'green' : state === 'FAILED' ? 'red' : state === 'UNKNOWN' ? 'orange' : 'blue'}>
                {t(`security.occurrenceState.${state}`, { defaultValue: t('common.unknown') })}</Tag> },
            { title: t('hostDetail.taskId'), dataIndex: 'taskId', width: 156,
              render: (value: string | null) => value ? <Typography.Text copyable={{ text: value }} style={{ fontSize: 12 }}>{value.slice(0, 16)}</Typography.Text> : '-' },
            { title: t('reports.title'), dataIndex: 'reportId', width: 90, render: (value: number | null) => value ?? '-' },
            { title: t('security.scans.scanId'), key: 'scanId', width: 90,
              render: (_: unknown, record: AiScheduleOccurrence) =>
                record.scanId ? <a href={`/security/scans/${record.scanId}`}>#{record.scanId}</a> : '-' },
            { title: t('scheduled.occurrence.error'), key: 'error', ellipsis: true,
              render: (_: unknown, record: AiScheduleOccurrence) => {
                const raw = record.skipReason || record.error;
                if (!raw) return '-';
                const classified = classifyScheduleReason(raw);
                if (!classified || classified.codeKey === 'OTHER') {
                  return operationError(t, { message: raw }, 'aiOps.feedback.diagnostic');
                }
                return t(`security.schedUx.reasons.${classified.codeKey}`, {
                  detail: classified.detail ?? '',
                });
              } },
          ]} />
        <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
          {t('scheduled.occurrence.hint')}
        </Typography.Paragraph>
      </Modal>
    </div>
  );
};

export default AiScheduled;
