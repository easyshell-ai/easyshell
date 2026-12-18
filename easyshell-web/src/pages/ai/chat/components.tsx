import { useCallback, useRef, useEffect, useState } from 'react';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { riskLevelMap } from '../../../utils/status';
import { getTaskDetail } from '../../../api/task';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../../contexts/themeContext';
import { Button, Spin, Tag, Tooltip, theme } from 'antd';
import {
  CheckCircleOutlined,
  ClockCircleOutlined,
  SyncOutlined,
  ThunderboltOutlined,
  StopOutlined,
  ExclamationCircleOutlined,
  RobotOutlined,
  MinusCircleOutlined,
  DesktopOutlined,
  AuditOutlined,
  ReloadOutlined,
  CaretRightOutlined,
} from '@ant-design/icons';
import type { ApprovalRequest } from './types';
import type { ExecutionPlan, TaskDetail } from '../../../types';
import { THINKING_MARKERS, reviewPhase, thinkingDisplayText } from './thinkingMarkers';
import { normalizeLanguage } from '../../../i18n/localeResources';
import reviewHistory from '../../../i18n/reviewHistory.json';
import toolOutcomeLabels from '../../../i18n/toolOutcome.json';
import { matchingToolOutcome, type ToolOutcome } from './toolOutcome';
import { formatShellStatus } from './shellStatus';
import { isShellTool, shellApprovalStatus, shellExecutionStatus } from './shellInvocations';
import type { ShellInvocation } from '../../../api/shellInvocations';
import { isCollectorApproval, isOpsApproval } from '../../../api/aiOps';
import OpsApprovalExtras from './OpsApprovalExtras';
import CollectorApprovalReview from './CollectorApprovalReview';

const TASK_DETAIL_CACHE_MAX = 64;
const taskDetailCache = new Map<string, TaskDetail>();

function parseTargetIds(raw?: string): string[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed)) return parsed.filter((item): item is string => typeof item === 'string' && item.length > 0);
  } catch {
    return raw.split(',').map(item => item.trim()).filter(Boolean);
  }
  return [];
}

/** Lazy, one-shot Shell script detail disclosure for confirmation cards (never polls). */
export const ApprovalScriptDetails: React.FC<{
  taskId: string; initiallyOpen?: boolean; onReady?: (ready: boolean) => void;
}> = ({ taskId, initiallyOpen = false, onReady }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [open, setOpen] = useState(initiallyOpen);
  const [fetchState, setFetchState] = useState<{
    taskId: string;
    detail: TaskDetail | null;
    loading: boolean;
    failed: boolean;
  }>(() => ({ taskId, detail: taskDetailCache.get(taskId) ?? null, loading: initiallyOpen && !taskDetailCache.has(taskId), failed: false }));

  const current = fetchState.taskId === taskId
    ? fetchState
    : { taskId, detail: taskDetailCache.get(taskId) ?? null, loading: false, failed: false };
  const detail = current.detail ?? taskDetailCache.get(taskId) ?? null;

  const fetchDetail = useCallback(() => {
    void getTaskDetail(taskId).then(res => {
      if (res.code === 200 && res.data) {
        if (taskDetailCache.size >= TASK_DETAIL_CACHE_MAX) {
          const firstKey = taskDetailCache.keys().next().value;
          if (firstKey) taskDetailCache.delete(firstKey);
        }
        taskDetailCache.set(taskId, res.data);
        setFetchState({ taskId, detail: res.data, loading: false, failed: false });
      } else {
        setFetchState({ taskId, detail: null, loading: false, failed: true });
      }
    }).catch(() => {
      setFetchState({ taskId, detail: null, loading: false, failed: true });
    });
  }, [taskId]);

  useEffect(() => {
    if (initiallyOpen && !taskDetailCache.has(taskId)) fetchDetail();
  }, [fetchDetail, initiallyOpen, taskId]);

  const toggle = () => {
    setOpen(!open);
    if (open || detail || current.loading) return;
    setFetchState({ taskId, detail: null, loading: true, failed: false });
    fetchDetail();
  };

  const scriptText = detail?.confirmation?.scriptPreview || detail?.task?.scriptContent || '';
  const targets = detail?.confirmation?.targets?.length
    ? detail.confirmation.targets.map(item => item.agentId)
    : detail?.jobs?.length
      ? detail.jobs.map(job => job.agentId)
      : parseTargetIds(detail?.task?.targetAgentIds);
  const timeoutSeconds = detail?.confirmation?.timeoutSeconds ?? detail?.task?.timeoutSeconds;
  const ready = !!scriptText && targets.length > 0;
  useEffect(() => { onReady?.(ready); }, [onReady, ready]);

  return (
    <div className="workspace-approval-script-details" data-approval-details-task-id={taskId}>
      <button
        type="button"
        className="workspace-disclosure workspace-approval-details-toggle"
        aria-expanded={open}
        onClick={toggle}
      >
        <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
        <span>{t('approval.col.scriptContent')}</span>
      </button>
      {open && (
        <div className="workspace-approval-details-body">
          {current.loading ? (
            <div style={{ padding: '4px 0' }}><Spin size="small" /></div>
          ) : current.failed ? (
            <div style={{ fontSize: 12, color: token.colorError }}>{t('task.detailLoadFailed')}</div>
          ) : (
            <>
              {(targets.length > 0 || timeoutSeconds != null) && (
                <div className="workspace-approval-details-meta">
                  {targets.length > 0 && targets.map(host => (
                    <Tag key={host} icon={<DesktopOutlined />} style={{ margin: 0, fontSize: 12 }}>{host}</Tag>
                  ))}
                  {timeoutSeconds != null && (
                    <span style={{ fontSize: 12, color: token.colorTextTertiary }}>
                      {t('approval.timeout')}: {timeoutSeconds}s
                    </span>
                  )}
                </div>
              )}
              <pre className="workspace-approval-script-pre">
                {scriptText ? maskChatSecrets(scriptText) : '—'}
              </pre>
            </>
          )}
        </div>
      )}
    </div>
  );
};

export const StepStatusIcon: React.FC<{ status: string }> = ({ status }) => {
  const { token } = theme.useToken();
  switch (status) {
    case 'completed': return <CheckCircleOutlined style={{ color: token.colorSuccess }} />;
    case 'running': return <SyncOutlined spin style={{ color: token.colorPrimary }} />;
    case 'failed': return <StopOutlined style={{ color: token.colorError }} />;
    case 'skipped': return <MinusCircleOutlined style={{ color: token.colorTextTertiary }} />;
    default: return <ClockCircleOutlined style={{ color: token.colorTextQuaternary }} />;
  }
};

export const ExecutionPlanView: React.FC<{ plan: ExecutionPlan; currentStepIndex: number }> = ({ plan, currentStepIndex }) => {
  const { token } = theme.useToken();
  return (
  <div style={{ marginBottom: 12 }}>
    <div style={{ fontWeight: 600, fontSize: 13, marginBottom: 8 }}>{maskChatSecrets(plan.summary)}</div>
    <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
      {plan.steps.map((step) => {
        const status = step.status || (step.index < currentStepIndex ? 'completed' : step.index === currentStepIndex ? 'running' : 'pending');
        const stepContent = (
          <div
            key={step.index}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              padding: '4px 8px',
              borderLeft: status === 'running' ? `3px solid ${token.colorPrimary}` : '3px solid transparent',
              borderRadius: 2,
              background: status === 'running' ? token.colorPrimaryBg : 'transparent',
              fontSize: 13,
              flexWrap: 'wrap',
            }}
          >
            <StepStatusIcon status={status} />
            <span style={{ color: token.colorTextTertiary, fontSize: 12, minWidth: 16 }}>#{step.index + 1}</span>
            <span style={{ flex: 1, minWidth: 0 }}>{maskChatSecrets(step.description)}</span>
            {step.parallelGroup != null && (
              <Tag color="blue" style={{ fontSize: 12, lineHeight: '16px', padding: '0 4px', margin: 0 }}>
                <ThunderboltOutlined /> P{step.parallelGroup}
              </Tag>
            )}
            {step.agent && (
              <span style={{
                fontSize: 12,
                padding: '1px 6px',
                borderRadius: 4,
                background: token.colorPrimaryBg,
                color: token.colorPrimary,
              }}>
                {step.agent}
              </span>
            )}
            {step.hosts && step.hosts.length > 0 && step.hosts.map(host => (
              <Tag key={host} style={{ fontSize: 12, lineHeight: '16px', padding: '0 4px', margin: 0 }} icon={<DesktopOutlined />}>
                {host}
              </Tag>
            ))}
            {step.error && (
              <span style={{ fontSize: 12, color: token.colorError, maxWidth: 150, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {step.error}
              </span>
            )}
            {step.result && !step.error && (
              <span style={{ fontSize: 12, color: token.colorTextTertiary, maxWidth: 120, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {step.result}
              </span>
            )}
          </div>
        );

        if (step.rollbackHint) {
          return (
            <Tooltip key={step.index} title={step.rollbackHint} placement="right">
              {stepContent}
            </Tooltip>
          );
        }
        return <div key={step.index}>{stepContent}</div>;
      })}
    </div>
  </div>
  );
};

export const ApprovalInlineRow: React.FC<{ approval: ApprovalRequest }> = ({ approval }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [open, setOpen] = useState(false);
  const collector = isCollectorApproval(approval);
  const approvalOnly = collector || (!approval.source && !approval.dispatchedTaskId);
  const label = approval.status === 'approved' ? t(approvalOnly ? 'approval.filter.approved' : 'components.approval.approved')
    : approval.status === 'rejected' ? t('components.approval.rejected')
      : approval.status === 'expired' ? t('components.approval.expired')
        : t('components.approval.needConfirm');
  const tone = approval.status === 'approved' ? 'green'
    : approval.status === 'rejected' ? 'red' : 'orange';
  const StatusIcon = approval.status === 'approved' ? CheckCircleOutlined
    : approval.status === 'rejected' ? StopOutlined
      : approval.status === 'expired' ? ClockCircleOutlined : ExclamationCircleOutlined;
  const iconColor = approval.status === 'approved' ? token.colorSuccess
    : approval.status === 'rejected' ? token.colorError : token.colorWarning;
  return (
    <div className="tool-call workspace-approval-inline" data-approval-inline-task-id={approval.taskId}>
      <button
        type="button"
        className="workspace-disclosure tool-call-header"
        aria-expanded={open}
        onClick={() => setOpen(value => !value)}
      >
        <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
        <StatusIcon style={{ color: iconColor, flexShrink: 0 }} />
        <Tag color={tone} style={{ margin: 0, fontSize: 12 }}>{label}</Tag>
        {approval.riskLevel && (
          <Tag color={riskLevelMap[approval.riskLevel]?.color || 'warning'} style={{ margin: 0, fontSize: 12 }}>
            {t(riskLevelMap[approval.riskLevel]?.text || approval.riskLevel)}
          </Tag>
        )}
        <span className="workspace-disclosure-summary">
          {maskChatSecrets(approval.description || approval.taskId)}
        </span>
        {!approvalOnly && approval.taskState && approval.status !== 'pending' && (
          <span className="tool-call-status" data-approval-task-state={approval.taskState}>{formatShellStatus(approval.taskState, t)}</span>
        )}
      </button>
      {open && (
        <div className="tool-call-body workspace-approval-inline-body">
          {approval.description && (
            <div style={{ marginBottom: 6, fontSize: 12, color: token.colorText }}>
              {maskChatSecrets(approval.description)}
            </div>
          )}
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, fontSize: 12, color: token.colorTextSecondary }}>
            <span>{t('components.approval.taskId')} <code>{approval.taskId}</code></span>
            {approval.dispatchedTaskId && (
              <a href={`/task?taskId=${encodeURIComponent(approval.dispatchedTaskId)}`} data-dispatched-task-id={approval.dispatchedTaskId}>
                <code>{approval.dispatchedTaskId}</code>
              </a>
            )}
            {!approvalOnly && approval.taskState && (
              <Tag
                color={approval.taskState === 'SUCCESS' || approval.taskState === 'COMPLETED' ? 'green'
                  : approval.taskState === 'FAILED' ? 'red' : 'default'}
                style={{ margin: 0, fontSize: 12 }}
                data-approval-task-state={approval.taskState}
              >
                {formatShellStatus(approval.taskState, t)}
              </Tag>
            )}
            {approval.expiresAt && (
              <span>{t('workspace.confirmationExpiry')}: {approval.expiresAt}</span>
            )}
          </div>
          {!collector && <ApprovalScriptDetails taskId={approval.taskId} />}
        </div>
      )}
    </div>
  );
};

export const ToolCallView: React.FC<{
  toolCallId?: string;
  toolOutcome?: ToolOutcome;
  toolName: string;
  toolArgs: string;
  toolResult?: string;
  active?: boolean;
  trustedWorkflowDraftResult?: unknown;
  approval?: ApprovalRequest;
  shellInvocation?: ShellInvocation;
  shellHistory?: boolean;
}> = ({ toolCallId, toolOutcome, toolName, toolArgs, toolResult, active = false, trustedWorkflowDraftResult, approval, shellInvocation, shellHistory }) => {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const [open, setOpen] = useState(false);
  const outcome = matchingToolOutcome(toolOutcome, toolCallId, toolName);
  const approvalStatus = approval?.status && approval.status !== 'pending'
    ? approval.status : shellApprovalStatus(shellInvocation?.approvalStatus) ?? approval?.status;
  const waitingForDecision = !!approval && approvalStatus === 'pending';
  const executionId = shellInvocation?.dispatchedTaskId ?? approval?.dispatchedTaskId;
  const decided = approval && !waitingForDecision;
  const historicalShell = shellHistory && isShellTool(toolName) && (!outcome || !!approval);
  const shellStatus = shellInvocation ? shellExecutionStatus({
    ...shellInvocation, dispatchedTaskId: executionId, approvalStatus,
  }) : historicalShell ? shellExecutionStatus({
    executionStatus: executionId && approval?.taskState ? approval.taskState : 'UNKNOWN',
    dispatchedTaskId: executionId, approvalStatus,
  }) : undefined;
  const runningWithoutResult = active && !outcome && toolResult === undefined && !decided
    && !historicalShell && (!shellStatus || (shellStatus === 'UNKNOWN' && !executionId));
  const approvalOnly = approvalStatus === 'approved' && approval
    && (isCollectorApproval(approval) || (!approval.source && !executionId && !shellInvocation));
  const status = approvalOnly ? t('approval.filter.approved')
    : shellStatus && !runningWithoutResult ? formatShellStatus(shellStatus, t)
    : executionId && approval?.taskState ? formatShellStatus(approval.taskState, t)
    : decided ? t(`components.approval.${approval.status}`)
    : outcome ? toolOutcomeLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)][outcome.status]
    : toolResult !== undefined ? t('components.toolCall.received')
    : runningWithoutResult ? t('workspace.toolRunning') : t('components.toolCall.noResult');
  return <>
    {trustedWorkflowDraftResult !== undefined && <WorkflowDraftResultCard trustedWorkflowDraftResult={trustedWorkflowDraftResult} />}
    <div className="tool-call" data-shell-receipt-available={shellInvocation?.receiptAvailable}>
      <button type="button" className="workspace-disclosure tool-call-header" aria-expanded={open} onClick={() => setOpen(value => !value)}>
        <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
        <ThunderboltOutlined style={{ color: token.colorTextTertiary }} />
        <code>{toolName}</code>
        {!waitingForDecision && (
          <span className="tool-call-status">{runningWithoutResult ? <SyncOutlined spin style={{ color: token.colorPrimary }} /> : status}</span>
        )}
      </button>
      {open && <div className="tool-call-body">
        {toolArgs && <div style={{ marginBottom: toolResult ? 8 : 0 }}>
          <div className="tool-call-label">{t('components.toolCall.params')}</div>
          <pre>{maskChatSecrets(toolArgs)}</pre>
        </div>}
        {toolResult !== undefined && <div>
          <div className="tool-call-label">{t('components.toolCall.result')}</div>
          <pre>{maskChatSecrets(toolResult)}</pre>
        </div>}
        {executionId && <a href={`/task?taskId=${encodeURIComponent(executionId)}`}>
          {t('task.confirmation.openDispatched')} <code>{executionId}</code>
        </a>}
      </div>}
    </div>
    {approval && <ApprovalInlineRow approval={approval} />}
  </>;
};

export function ReviewHistoryEntry({ phase, message }: { phase: 'started' | 'completed'; message: string }) {
  const { i18n } = useTranslation();
  const { token } = theme.useToken();
  const copy = reviewHistory[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const text = maskChatSecrets(thinkingDisplayText(message));
  return <div style={{ display: 'flex', alignItems: 'baseline', gap: 6, padding: '3px 0', fontSize: 13, color: token.colorTextSecondary }}>
    <AuditOutlined aria-hidden />
    <span style={{ overflowWrap: 'anywhere' }}>
      <span>{copy[phase]}</span> · <span>{copy.unknown}</span>
      {text && <bdi style={{ display: 'block', whiteSpace: 'pre-wrap' }}>{text}</bdi>}
    </span>
  </div>;
}

export const ThinkingLog: React.FC<{ messages: string[] }> = ({ messages }) => {
  const containerRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (containerRef.current) {
      containerRef.current.scrollTop = containerRef.current.scrollHeight;
    }
  }, [messages]);

  const { token } = theme.useToken();
  if (messages.length === 0) return null;

  const getEntryStyle = (msg: string, isLatest: boolean): {
    icon: React.ReactNode;
    color: string;
    fontWeight?: number;
    borderBottom?: string;
  } => {
    // --- Iteration divider ---
    if (msg.startsWith('---') && msg.endsWith('---')) {
      return {
        icon: null,
        color: token.colorPrimary,
        fontWeight: 600,
        borderBottom: `1px solid ${token.colorPrimaryBorder}`,
      };
    }
    // Stable markers are locale-independent and take precedence over legacy prose.
    if (msg.startsWith(THINKING_MARKERS.reflection)) {
      return {
        icon: <ExclamationCircleOutlined style={{ color: token.colorWarning, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorWarning,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.subtaskCompleted)) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.subtaskProgress)) {
      return {
        icon: <SyncOutlined spin={isLatest} style={{ color: token.colorTextTertiary, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorTextTertiary,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.subtaskStarted)) {
      return {
        icon: <RobotOutlined style={{ color: token.colorPrimary, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorPrimary,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.planConfirmed)) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.planRejected)) {
      return {
        icon: <StopOutlined style={{ color: token.colorError, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorError,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.stepRetry)) {
      return {
        icon: <ReloadOutlined style={{ color: token.colorWarning, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorWarning,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.parallelStart)) {
      return {
        icon: <ThunderboltOutlined style={{ color: token.colorPrimary, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorPrimary,
      };
    }
    if (msg.startsWith(THINKING_MARKERS.parallelComplete)) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 12, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    // Default
    return {
      icon: isLatest
        ? <SyncOutlined spin style={{ color: token.colorPrimary, fontSize: 12, flexShrink: 0 }} />
        : <CheckCircleOutlined style={{ color: token.colorTextQuaternary, fontSize: 12, flexShrink: 0 }} />,
      color: isLatest ? token.colorTextSecondary : token.colorTextTertiary,
    };
  };

  return (
    <div
      ref={containerRef}
      style={{
        maxHeight: 160,
        overflowY: 'auto',
        marginBottom: 10,
        padding: '6px 8px',
        background: token.colorFillTertiary,
        borderRadius: 6,
        borderLeft: `3px solid ${token.colorBorder}`,
      }}
    >
      {messages.map((msg, i) => {
        const phase = reviewPhase(msg);
        if (phase) return <ReviewHistoryEntry key={i} phase={phase} message={msg} />;
        const isLatest = i === messages.length - 1;
        const style = getEntryStyle(msg, isLatest);
        return (
          <div key={i} style={{
            display: 'flex',
            alignItems: 'center',
            gap: 6,
            padding: '2px 0',
            fontSize: 12,
            borderBottom: style.borderBottom || 'none',
            marginBottom: style.borderBottom ? 4 : 0,
            paddingBottom: style.borderBottom ? 4 : 2,
          }}>
            {style.icon}
            <span style={{
              color: style.color,
              fontStyle: style.fontWeight ? 'normal' : 'italic',
              fontWeight: style.fontWeight || 'normal',
            }}>{maskChatSecrets(thinkingDisplayText(msg))}</span>
          </div>
        );
      })}
    </div>
  );
};

export const AgentStatusHeader: React.FC<{ agent: string; stepDescription: string }> = ({ agent, stepDescription }) => {
  const { token } = theme.useToken();
  if (!agent) return null;
  const isExecutor = agent === 'executor';
  return (
    <div style={{
      display: 'flex',
      alignItems: 'center',
      gap: 8,
      marginBottom: 10,
      padding: '6px 10px',
      background: isExecutor ? token.colorWarningBg : token.colorPrimaryBg,
      borderRadius: 6,
      border: `1px solid ${isExecutor ? token.colorWarningBorder : token.colorPrimaryBorder}`,
    }}>
      {isExecutor ? (
        <ThunderboltOutlined style={{ color: token.colorWarning, fontSize: 14 }} />
      ) : (
        <RobotOutlined style={{ color: token.colorPrimary, fontSize: 14 }} />
      )}
      <span style={{
        fontSize: 12,
        fontFamily: "'SFMono-Regular', Consolas, monospace",
        fontWeight: 600,
        color: isExecutor ? token.colorWarning : token.colorPrimary,
      }}>
        {agent}
      </span>
      {stepDescription && (
        <>
          <span style={{ color: token.colorTextQuaternary }}>|</span>
          <span style={{ fontSize: 12, color: token.colorTextSecondary }}>{stepDescription}</span>
        </>
      )}
      <SyncOutlined spin style={{ color: token.colorTextTertiary, fontSize: 12, marginLeft: 'auto' }} />
    </div>
  );
};

export const ApprovalCard: React.FC<{
  approval: ApprovalRequest;
  onApprove: (taskId: string) => void;
  onAlwaysApprove?: (taskId: string) => void;
  onReject: (taskId: string) => void;
  loading: boolean;
}> = ({ approval, onApprove, onAlwaysApprove, onReject, loading }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  if (approval.status !== 'pending') {
    return <ApprovalInlineRow approval={approval} />;
  }
  // Recurring collection loads the signed scope independently of the script preview.
  const confirmable = approval.canConfirm === true;
  const collectorApproval = isCollectorApproval(approval);
  const opsApproval = isOpsApproval(approval);
  const canAlwaysApprove = confirmable && approval.eligible === true && onAlwaysApprove;
  const confirmationStatus = approval.confirmationStatus?.toLowerCase();
  const showConfirmationStatus = !!confirmationStatus
    && ['pending', 'approved', 'rejected', 'expired', 'cancelled'].includes(confirmationStatus)
    && confirmationStatus !== approval.status;
  const risk = (approval.riskLevel || '').toUpperCase();
  const riskMeta = risk ? riskLevelMap[risk] : undefined;
  if (collectorApproval) return <div className="ops-approval-card ops-collector-card">
    <CollectorApprovalReview taskId={approval.taskId} sessionId={approval.sessionId}
      confirmationId={approval.confirmationId} canConfirm={confirmable}
      expiresAt={approval.expiresAt} riskLevel={risk} loading={loading} onApprove={onApprove} onReject={onReject} />
  </div>;
  return (
    <div className={opsApproval ? 'ops-approval-card' : undefined} style={{
      border: `1px solid ${token.colorWarningBorder}`,
      borderRadius: 8,
      padding: 12,
      marginBottom: 12,
      background: token.colorWarningBg,
    }}>
      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 8, marginBottom: 12 }}>
        <ExclamationCircleOutlined style={{ color: token.colorWarning, fontSize: 18 }} />
        <span style={{ fontWeight: 600, fontSize: 14, color: token.colorText }}>{t('components.approval.needConfirm')}</span>
        {riskMeta && (
          <Tag color={riskMeta.color} style={{ margin: 0, marginInlineStart: 'auto', fontSize: 12 }}>
            {t(riskMeta.text)}
          </Tag>
        )}
      </div>
      <div style={{ fontSize: 13, color: token.colorTextSecondary, marginBottom: 12 }}>
        {maskChatSecrets(approval.description || '')}
      </div>
      <div style={{ fontSize: 12, color: token.colorTextTertiary, marginBottom: 12, display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 6 }}>
        <span>
          {t('components.approval.taskId')} <code style={{ background: token.colorFillTertiary, color: token.colorText, padding: '1px 4px', borderRadius: 2 }}>{approval.taskId}</code>
        </span>
        {showConfirmationStatus && (
          <Tag style={{ margin: 0 }}>{approval.confirmationStatus}</Tag>
        )}
        {approval.dispatchedTaskId && (
          <Tag color="blue" style={{ margin: 0 }} data-dispatched-task-id={approval.dispatchedTaskId}>
            {approval.dispatchedTaskId}
          </Tag>
        )}
        {approval.taskState && approval.taskState.toLowerCase() !== approval.status && (
          <Tag
            color={approval.taskState === 'SUCCESS' || approval.taskState === 'COMPLETED' ? 'green'
              : approval.taskState === 'FAILED' ? 'red' : 'default'}
            style={{ margin: 0 }}
            data-approval-task-state={approval.taskState}
          >
            {approval.taskState}
          </Tag>
        )}
      </div>
      {approval.expiresAt && <div style={{ marginBottom: 8, fontSize: 13 }}>
        <div style={{ color: token.colorTextSecondary }}>{t('workspace.confirmationExpiry')}: {approval.expiresAt}</div>
      </div>}
      <div style={{ marginBottom: 10 }}>
        <ApprovalScriptDetails taskId={approval.taskId} />
      </div>
      <div className={opsApproval ? 'ops-chat-actions' : undefined} style={opsApproval ? undefined : { display: 'flex', flexWrap: 'wrap', gap: 8 }}>
        <Button
          type="primary"
          icon={<CheckCircleOutlined />}
          onClick={() => onApprove(approval.taskId)}
          loading={loading}
          disabled={!confirmable}
          title={!confirmable ? t('task.confirmation.unavailable') : undefined}
          style={isDark
            ? { background: token.colorSuccessBg, borderColor: token.colorSuccessBorder, color: token.colorSuccessText }
            : { background: token.colorSuccess, borderColor: token.colorSuccess, color: token.colorTextLightSolid }}
        >
          {t(opsApproval ? 'aiOps.allowOnce' : 'components.approval.confirmExecute')}
        </Button>
        {opsApproval && <OpsApprovalExtras loading={loading} taskId={approval.taskId}
          inquirySession={approval.opsSession === 'INCIDENT' ? approval.sessionId : null}
          reviewScript={onReady => <ApprovalScriptDetails taskId={approval.taskId} initiallyOpen onReady={onReady} />}
          onAlwaysApprove={canAlwaysApprove ? () => canAlwaysApprove(approval.taskId) : undefined} />}
        <Button
          danger
          icon={<StopOutlined />}
          onClick={() => onReject(approval.taskId)}
          loading={loading}
        >
          {t('components.approval.cancelExecute')}
        </Button>
      </div>
      {canAlwaysApprove && <div style={{ marginTop: 8, fontSize: 12, color: token.colorTextSecondary }}>{t('aiOps.alwaysAllowHint')}</div>}
    </div>
  );
};
