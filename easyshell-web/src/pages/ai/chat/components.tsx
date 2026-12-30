import { useRef, useEffect, useState } from 'react';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { riskLevelMap } from '../../../utils/status';
import { getTaskDetail } from '../../../api/task';
import { useSessionEpoch } from '../../../hooks/useSessionOwner';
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
import { formatTime } from '../../../utils/format';
import { isShellTool, shellApprovalStatus, shellExecutionStatus } from './shellInvocations';
import type { ShellInvocation } from '../../../api/shellInvocations';
import { isCollectorApproval, isOpsApproval } from '../../../api/aiOps';
import OpsApprovalExtras, { RepairReuseReason } from './OpsApprovalExtras';
import CollectorApprovalReview from './CollectorApprovalReview';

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

type ScriptDetailsProps = {
  taskId: string;
  review?: { confirmationId?: string | null; onReady: (ready: boolean) => void };
};

export function ApprovalScriptDetails(props: ScriptDetailsProps) {
  const epoch = useSessionEpoch();
  return <ScriptDisclosure key={`${epoch}:${props.taskId}`} {...props} />;
}

/** Keep a successful read for this disclosure only. A grant always opens a fresh review. */
function ScriptDisclosure({ taskId, review }: ScriptDetailsProps) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [open, setOpen] = useState(!!review);
  const [detail, setDetail] = useState<TaskDetail | null>();
  const onReady = review?.onReady;
  const confirmationId = review?.confirmationId;

  useEffect(() => {
    if (!open || detail !== undefined) return;
    let active = true;
    void getTaskDetail(taskId).then(({ code, data }) => {
      if (!active) return;
      const signed = data?.confirmation;
      const valid = code === 200 && data?.task?.id === taskId && (!onReady ||
        (confirmationId && signed?.id === confirmationId && signed.confirmable && signed.status === 'pending'
          && signed.scriptPreview?.trim() && signed.targets?.length));
      setDetail(valid ? data : null);
    }).catch(() => { if (active) setDetail(null); });
    return () => { active = false; };
  }, [open, detail, taskId, confirmationId, onReady]);

  const toggle = () => {
    if (detail === null) setDetail(undefined);
    setOpen(!open);
  };

  const scriptText = detail?.confirmation?.scriptPreview || detail?.task?.scriptContent || '';
  const targets = detail?.confirmation?.targets?.length
    ? detail.confirmation.targets.map(item => item.agentId)
    : detail?.jobs?.length
      ? detail.jobs.map(job => job.agentId)
      : parseTargetIds(detail?.task?.targetAgentIds);
  const timeoutSeconds = detail?.confirmation?.timeoutSeconds ?? detail?.task?.timeoutSeconds;
  useEffect(() => { onReady?.(!!detail); }, [onReady, detail]);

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
          {detail === undefined ? (
            <div style={{ padding: '4px 0' }}><Spin size="small" /></div>
          ) : detail === null ? (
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
}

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

export function ApprovalStatusTag({ status }: { status: ApprovalRequest['status'] }) {
  const { t } = useTranslation();
  const label = status === 'pending' ? t('components.approval.needConfirm')
    : status === 'expired' ? t('components.approval.expired') : t(`approval.filter.${status}`);
  const color = status === 'approved' ? 'green' : status === 'rejected' ? 'red' : 'orange';
  return <Tag color={color} style={{ margin: 0, fontSize: 12 }}>{label}</Tag>;
}

export const ApprovalInlineRow: React.FC<{ approval: ApprovalRequest }> = ({ approval }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [open, setOpen] = useState(false);
  const collector = isCollectorApproval(approval);
  const execution = !collector && approval.status === 'approved' && approval.dispatchedTaskId
    ? shellExecutionStatus({ approvalStatus: approval.status, dispatchedTaskId: approval.dispatchedTaskId,
      executionStatus: approval.taskState || 'DISPATCHED' }) : null;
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
        <ApprovalStatusTag status={approval.status} />
        {approval.riskLevel && (
          <Tag color={riskLevelMap[approval.riskLevel]?.color || 'warning'} style={{ margin: 0, fontSize: 12 }}>
            {t(riskLevelMap[approval.riskLevel]?.text || approval.riskLevel)}
          </Tag>
        )}
        <span className="workspace-disclosure-summary">
          {maskChatSecrets(approval.description || approval.taskId)}
        </span>
        {execution && (
          <span className="tool-call-status" data-approval-task-state={execution}>{formatShellStatus(execution, t)}</span>
        )}
      </button>
      {approval.status !== 'pending' && <RepairReuseReason approval={approval} />}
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
            {approval.expiresAt && (
              <span>{t('workspace.confirmationExpiry')}: <time dateTime={approval.expiresAt}>{formatTime(approval.expiresAt)}</time></span>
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

interface ApprovalActions {
  onApprove: (taskId: string) => void;
  onAlwaysApprove?: (taskId: string) => void;
  onReject: (taskId: string) => void;
  loading: boolean;
}

export function ScriptApprovalActions({ approval, taskId, compact, onApprove, onAlwaysApprove, onReject, loading }: ApprovalActions & {
  approval: Pick<ApprovalRequest, 'source' | 'opsSession' | 'sessionId' | 'riskLevel' | 'canConfirm'
    | 'confirmationId' | 'eligible' | 'repairReuseBlock'>;
  taskId: string;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { isDark } = useTheme();
  const ops = isOpsApproval(approval);
  const epoch = useSessionEpoch();
  const confirmable = approval.canConfirm === true;
  const size = compact ? 'small' : 'middle';
  return <div className={ops ? 'workspace-script-actions ops-chat-actions' : 'workspace-script-actions'}>
    <Button size={size} type="primary" icon={!compact && <CheckCircleOutlined />}
      onClick={() => onApprove(taskId)} loading={loading} disabled={!confirmable}
      title={!confirmable ? t('task.confirmation.unavailable') : undefined}
      style={compact || !confirmable ? undefined : isDark
        ? { background: token.colorSuccessBg, borderColor: token.colorSuccessBorder, color: token.colorSuccessText }
        : { background: token.colorSuccess, borderColor: token.colorSuccess, color: token.colorTextLightSolid }}>
      {t(ops ? 'aiOps.allowOnce' : compact ? 'workspace.approveAndContinue' : 'components.approval.confirmExecute')}
    </Button>
    {ops && (confirmable ? <OpsApprovalExtras key={JSON.stringify([epoch, approval.sessionId, taskId, approval.confirmationId])}
      approval={approval} loading={loading}
      reviewScript={onReady => <ApprovalScriptDetails taskId={taskId} review={{ confirmationId: approval.confirmationId, onReady }} />}
      onAlwaysApprove={onAlwaysApprove && (() => onAlwaysApprove(taskId))} />
      : <RepairReuseReason pending approval={approval} />)}
    <Button size={size} danger icon={!compact && <StopOutlined />} onClick={() => onReject(taskId)} loading={loading}>
      {t(compact ? 'workspace.reject' : 'components.approval.cancelExecute')}
    </Button>
  </div>;
}

export const ApprovalCard: React.FC<ApprovalActions & { approval: ApprovalRequest }> = ({ approval, ...actions }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  if (approval.status !== 'pending') {
    return <ApprovalInlineRow approval={approval} />;
  }
  // Recurring collection loads the signed scope independently of the script preview.
  const confirmable = approval.canConfirm === true;
  const collectorApproval = isCollectorApproval(approval);
  const opsApproval = isOpsApproval(approval);
  const confirmationStatus = approval.confirmationStatus?.toLowerCase();
  const showConfirmationStatus = !!confirmationStatus
    && ['pending', 'approved', 'rejected', 'expired', 'cancelled'].includes(confirmationStatus)
    && confirmationStatus !== approval.status;
  const risk = (approval.riskLevel || '').toUpperCase();
  const riskMeta = risk ? riskLevelMap[risk] : undefined;
  if (collectorApproval) return <div className="ops-approval-card ops-collector-card">
    <CollectorApprovalReview taskId={approval.taskId} sessionId={approval.sessionId}
      confirmationId={approval.confirmationId} canConfirm={confirmable}
      expiresAt={approval.expiresAt} riskLevel={risk} loading={actions.loading} onApprove={actions.onApprove} onReject={actions.onReject} />
  </div>;
  return (
    <div className={opsApproval ? 'ops-approval-card workspace-script-approval' : 'workspace-script-approval'} style={{
      border: `1px solid ${token.colorWarningBorder}`,
      borderRadius: 8,
      background: token.colorWarningBg,
    }}>
      <div className="workspace-script-approval-body">
      <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
        <ExclamationCircleOutlined style={{ color: token.colorWarning, fontSize: 18 }} />
        <span style={{ fontWeight: 600, fontSize: 15, color: token.colorText }}>
          {t(approval.source === 'ai_auto' && approval.opsSession === 'INCIDENT'
            ? 'aiOps.incidentScript' : 'components.approval.needConfirm')}
        </span>
        {riskMeta && (
          <Tag color={riskMeta.color} style={{ margin: 0, marginInlineStart: 'auto', fontSize: 12 }}>
            {t(riskMeta.text)}
          </Tag>
        )}
      </div>
      <div style={{ color: token.colorTextSecondary }}>
        {maskChatSecrets(approval.description || '')}
      </div>
      <div style={{ color: token.colorTextSecondary, display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 6 }}>
        <span>
          {t('components.approval.taskId')} <code style={{ background: token.colorFillTertiary, color: token.colorText, padding: '1px 4px', borderRadius: 2 }}>{approval.taskId}</code>
        </span>
        {showConfirmationStatus && (
          <Tag style={{ margin: 0 }}>{t(`approval.filter.${confirmationStatus}`)}</Tag>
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
            {formatShellStatus(approval.taskState, t)}
          </Tag>
        )}
        {approval.expiresAt && <span>{t('workspace.confirmationExpiry')}: <time dateTime={approval.expiresAt}>
          {formatTime(approval.expiresAt)}</time></span>}
      </div>
      <ApprovalScriptDetails taskId={approval.taskId} />
      </div>
      <ScriptApprovalActions taskId={approval.taskId} approval={approval} {...actions} />
    </div>
  );
};
