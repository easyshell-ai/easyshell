import { useRef, useEffect, useState } from 'react';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { getTaskDetail } from '../../../api/task';
import type { TaskDetail } from '../../../types';
import { useTranslation } from 'react-i18next';
import { Button, Collapse, Tag, Tooltip, theme } from 'antd';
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
} from '@ant-design/icons';
import type { ApprovalRequest } from './types';
import type { ExecutionPlan } from '../../../types';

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
              <Tag color="blue" style={{ fontSize: 10, lineHeight: '16px', padding: '0 4px', margin: 0 }}>
                <ThunderboltOutlined /> P{step.parallelGroup}
              </Tag>
            )}
            {step.agent && (
              <span style={{
                fontSize: 11,
                padding: '1px 6px',
                borderRadius: 4,
                background: token.colorPrimaryBg,
                color: token.colorPrimary,
              }}>
                {step.agent}
              </span>
            )}
            {step.hosts && step.hosts.length > 0 && step.hosts.map(host => (
              <Tag key={host} style={{ fontSize: 10, lineHeight: '16px', padding: '0 4px', margin: 0 }} icon={<DesktopOutlined />}>
                {host}
              </Tag>
            ))}
            {step.error && (
              <span style={{ fontSize: 11, color: token.colorError, maxWidth: 150, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                {step.error}
              </span>
            )}
            {step.result && !step.error && (
              <span style={{ fontSize: 11, color: token.colorTextTertiary, maxWidth: 120, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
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

export const ToolCallView: React.FC<{ toolName: string; toolArgs: string; toolResult?: string; active?: boolean; trustedWorkflowDraftResult?: unknown }> = ({ toolName, toolArgs, toolResult, active = false, trustedWorkflowDraftResult }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const isComplete = toolResult !== undefined;
  return (
    <>
    {trustedWorkflowDraftResult !== undefined && <WorkflowDraftResultCard trustedWorkflowDraftResult={trustedWorkflowDraftResult} />}
    <Collapse
      size="small"
      style={{ marginBottom: 6, border: `1px solid ${token.colorBorder}`, overflow: 'hidden', width: '100%' }}
      items={[{
        key: '1',
        label: (
          <span style={{ fontSize: 12, display: 'flex', alignItems: 'center', gap: 6 }}>
            <ThunderboltOutlined style={{ color: token.colorTextSecondary }} />
            <span style={{ fontFamily: "'SFMono-Regular', Consolas, monospace", fontWeight: 500 }}>{toolName}</span>
            {isComplete ? (
              <span style={{ color: token.colorTextSecondary, marginLeft: 'auto' }}>{t('components.toolCall.received')}</span>
            ) : active ? (
              <SyncOutlined spin style={{ color: token.colorPrimary, marginLeft: 'auto' }} />
            ) : <span style={{ color: token.colorTextSecondary, marginLeft: 'auto' }}>{t('components.toolCall.noResult')}</span>}
          </span>
        ),
        children: (
          <div style={{ fontSize: 12 }}>
            {toolArgs && (
              <div style={{ marginBottom: toolResult ? 8 : 0 }}>
                <div style={{ color: token.colorTextTertiary, marginBottom: 2 }}>{t('components.toolCall.params')}</div>
                <pre style={{
                  background: token.colorFillTertiary,
                  color: token.colorText,
                  padding: 8,
                  borderRadius: 4,
                  fontSize: 11,
                  fontFamily: 'monospace',
                  margin: 0,
                  overflowX: 'auto',
                  maxHeight: 120,
                  whiteSpace: 'pre-wrap',
                  wordBreak: 'break-all',
                }}>{maskChatSecrets(toolArgs)}</pre>
              </div>
            )}
            {toolResult !== undefined && (
              <div>
                <div style={{ color: token.colorTextTertiary, marginBottom: 2 }}>{t('components.toolCall.result')}</div>
                <pre style={{
                  background: token.colorFillTertiary,
                  color: token.colorText,
                  padding: 8,
                  borderRadius: 4,
                  fontSize: 11,
                  fontFamily: 'monospace',
                  margin: 0,
                  overflowX: 'auto',
                  maxHeight: 200,
                  whiteSpace: 'pre-wrap',
                  wordBreak: 'break-all',
                }}>{maskChatSecrets(toolResult)}</pre>
              </div>
            )}
          </div>
        ),
      }]}
    />
    </>
  );
};

export const ThinkingLog: React.FC<{ messages: string[] }> = ({ messages }) => {
  const containerRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (containerRef.current) {
      containerRef.current.scrollTop = containerRef.current.scrollHeight;
    }
  }, [messages]);

  const { token } = theme.useToken();
  if (messages.length === 0) return null;

  // Helper: check if msg starts with any of the given bracketed keywords
  const bracketMatch = (msg: string, ...keywords: string[]): boolean =>
    keywords.some(k => msg.startsWith(`[${k}]`) || msg.startsWith(`[${k}:`));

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
    // [反思] / [Reflection]
    if (bracketMatch(msg, '反思', 'Reflection')) {
      return {
        icon: <ExclamationCircleOutlined style={{ color: token.colorWarning, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorWarning,
      };
    }
    // [子任务完成] / [Subtask completed] — must check before subtask started
    if (bracketMatch(msg, '子任务完成', 'Subtask completed')) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    // [子任务进度] / [Subtask progress]
    if (bracketMatch(msg, '子任务进度', 'Subtask progress')) {
      return {
        icon: <SyncOutlined spin={isLatest} style={{ color: token.colorTextTertiary, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorTextTertiary,
      };
    }
    // [子任务: ...] / [Subtask: ...]
    if (bracketMatch(msg, '子任务', 'Subtask')) {
      return {
        icon: <RobotOutlined style={{ color: token.colorPrimary, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorPrimary,
      };
    }
    // Phase 2: [计划已确认] / [Plan confirmed]
    if (bracketMatch(msg, '计划已确认', 'Plan confirmed')) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    // Phase 2: [计划已拒绝] / [Plan rejected]
    if (bracketMatch(msg, '计划已拒绝', 'Plan rejected')) {
      return {
        icon: <StopOutlined style={{ color: token.colorError, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorError,
      };
    }
    // Phase 2: [步骤重试] / [Step retry]
    if (bracketMatch(msg, '步骤重试', 'Step retry')) {
      return {
        icon: <ReloadOutlined style={{ color: token.colorWarning, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorWarning,
      };
    }
    // Phase 2: [开始审查] / [Review started]
    if (bracketMatch(msg, '开始审查', 'Review started')) {
      return {
        icon: <AuditOutlined style={{ color: token.colorPrimary, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorPrimary,
      };
    }
    // Phase 2: [审查完成] / [Review complete]
    if (bracketMatch(msg, '审查完成', 'Review complete')) {
      const pass = msg.includes('PASS') || msg.includes('通过');
      return {
        icon: <AuditOutlined style={{ color: pass ? token.colorSuccess : token.colorError, fontSize: 10, flexShrink: 0 }} />,
        color: pass ? token.colorSuccess : token.colorError,
      };
    }
    // Phase 2: [并行任务开始] / [Parallel tasks started]
    if (bracketMatch(msg, '并行任务开始', 'Parallel tasks started')) {
      return {
        icon: <ThunderboltOutlined style={{ color: token.colorPrimary, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorPrimary,
      };
    }
    // Phase 2: [并行任务完成] / [Parallel tasks complete]
    if (bracketMatch(msg, '并行任务完成', 'Parallel tasks complete')) {
      return {
        icon: <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 10, flexShrink: 0 }} />,
        color: token.colorSuccess,
      };
    }
    // Default
    return {
      icon: isLatest
        ? <SyncOutlined spin style={{ color: token.colorPrimary, fontSize: 10, flexShrink: 0 }} />
        : <CheckCircleOutlined style={{ color: token.colorTextQuaternary, fontSize: 10, flexShrink: 0 }} />,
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
            }}>{maskChatSecrets(msg)}</span>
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
      <SyncOutlined spin style={{ color: token.colorTextTertiary, fontSize: 11, marginLeft: 'auto' }} />
    </div>
  );
};

export const ApprovalCard: React.FC<{
  approval: ApprovalRequest;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
  loading: boolean;
}> = ({ approval, onApprove, onReject, loading }) => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [confirmable, setConfirmable] = useState(false);
  const [intent, setIntent] = useState<TaskDetail['confirmation']>(null);
  useEffect(() => {
    let active = true;
    // Reset immediately when the card switches to another confirmation request.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    setConfirmable(false);
    setIntent(null);
    if (approval.status !== 'pending') return;
    const refresh = () => getTaskDetail(approval.taskId).then((res) => {
      if (active) {
        setConfirmable(res.code === 200 && res.data?.confirmation?.confirmable === true && res.data.task.riskLevel !== 'BANNED');
        setIntent(res.code === 200 ? res.data?.confirmation : null);
      }
    }).catch(() => { if (active) setConfirmable(false); });
    void refresh();
    const timer = window.setInterval(refresh, 10000);
    return () => { active = false; window.clearInterval(timer); };
  }, [approval.taskId, approval.status]);
  return (
    <div style={{
      border: `1px solid ${token.colorWarningBorder}`,
      borderRadius: 8,
      padding: 12,
      marginBottom: 12,
      background: token.colorWarningBg,
    }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 12 }}>
        <ExclamationCircleOutlined style={{ color: token.colorWarning, fontSize: 18 }} />
        <span style={{ fontWeight: 600, fontSize: 14, color: token.colorText }}>{t('components.approval.needConfirm')}</span>
      </div>
      <div style={{ fontSize: 13, color: token.colorTextSecondary, marginBottom: 12 }}>
        {maskChatSecrets(approval.description)}
      </div>
      <div style={{ fontSize: 12, color: token.colorTextTertiary, marginBottom: 12 }}>
        {t('components.approval.taskId')} <code style={{ background: token.colorFillTertiary, color: token.colorText, padding: '1px 4px', borderRadius: 2 }}>{approval.taskId}</code>
      </div>
      {intent && <div style={{ marginBottom: 12, fontSize: 13 }}>
        <strong>{t('workspace.frozenIntent')}</strong>
        <div style={{ margin: '8px 0', color: token.colorTextSecondary }}>
          {t('workspace.confirmationTargets')}: {intent.targets?.map(target => `${target.agentId} · ${target.generation}`).join(', ') || '—'}
        </div>
        <div style={{ color: token.colorTextSecondary }}>{t('workspace.confirmationExpiry')}: {intent.expiresAt} · {t('workspace.confirmationTimeout')}: {intent.timeoutSeconds ?? '—'}s</div>
        {intent.scriptPreview && <pre style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 220, overflow: 'auto', padding: 12, background: token.colorBgContainer, borderRadius: 6 }}>{maskChatSecrets(intent.scriptPreview)}</pre>}
      </div>}
      {approval.status === 'pending' ? (
        <div style={{ display: 'flex', gap: 8 }}>
          <Button
            type="primary"
            icon={<CheckCircleOutlined />}
            onClick={() => onApprove(approval.taskId)}
            loading={loading}
            disabled={!confirmable}
            title={!confirmable ? t('task.confirmation.unavailable') : undefined}
            style={{ background: token.colorSuccess, borderColor: token.colorSuccess }}
          >
            {t('components.approval.confirmExecute')}
          </Button>
          <Button
            danger
            icon={<StopOutlined />}
            onClick={() => onReject(approval.taskId)}
            loading={loading}
          >
            {t('components.approval.cancelExecute')}
          </Button>
        </div>
      ) : (
        <div style={{
          fontSize: 13,
          fontWeight: 500,
          color: approval.status === 'approved' ? token.colorSuccess : token.colorError,
        }}>
          {approval.status === 'approved' ? `✅ ${t('components.approval.approved')}` : `❌ ${t('components.approval.rejected')}`}
        </div>
      )}
    </div>
  );
};
