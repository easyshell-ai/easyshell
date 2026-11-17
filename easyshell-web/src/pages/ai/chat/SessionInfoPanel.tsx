import { useEffect, useState } from 'react';
import { Alert, Button, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageReport } from '../../../api/usage';
import type { SessionApproval } from '../../../api/ai';
import type { AiChatSession, AiToolCall } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

const DAY_MS = 86_400_000;

function shellCommand(toolArgs: string): string {
  try {
    const parsed = JSON.parse(toolArgs);
    const command = parsed?.scriptContent ?? parsed?.command ?? parsed?.cmd;
    return typeof command === 'string' ? command : '';
  } catch {
    return '';
  }
}

function toolResultStatus(result?: string): string {
  if (!result) return 'running';
  try {
    const parsed = JSON.parse(result);
    return typeof parsed?.status === 'string' ? parsed.status : 'done';
  } catch {
    return 'done';
  }
}

export default function SessionInfoPanel({ session, sessionId, isStreaming, toolCalls = [], approvals = [], approvalLoading,
  onApprove, onReject }: {
  session?: AiChatSession;
  sessionId: string | null;
  isStreaming: boolean;
  toolCalls: AiToolCall[];
  approvals: SessionApproval[];
  approvalLoading: boolean;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
}) {
  const { t } = useTranslation();
  const [report, setReport] = useState<UsageReport | null>(null);
  const [usageError, setUsageError] = useState(false);

  useEffect(() => {
    if (!sessionId) { setReport(null); setUsageError(false); return; }
    let disposed = false;
    let busy = false;
    const load = async () => {
      if (busy || disposed) return;
      busy = true;
      const to = new Date();
      const from = new Date(to.getTime() - 31 * DAY_MS);
      try {
        const response = await getActualUsage({
          from: from.toISOString(), to: to.toISOString(), groupBy: 'SESSION', page: 0, size: 1,
          sessionId, includeDescendants: true,
        });
        if (!disposed) {
          setReport(response.code === 200 ? response.data : null);
          setUsageError(response.code !== 200);
        }
      } catch {
        if (!disposed) { setReport(null); setUsageError(true); }
      } finally { busy = false; }
    };
    void load();
    const timer = setInterval(() => { void load(); }, isStreaming ? 5000 : 15000);
    return () => { disposed = true; clearInterval(timer); };
  }, [sessionId, isStreaming]);

  const number = (value: number | null | undefined) => value == null ? '—' : value.toLocaleString();
  const known = report?.totals.complete ? report.totals.inputTokens : report?.totals.knownInputTokens;
  const knownOut = report?.totals.complete ? report.totals.outputTokens : report?.totals.knownOutputTokens;
  return <aside className="workspace-info-panel" aria-label={t('workspace.sessionInfo', { defaultValue: '会话信息' })}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.sessionInfo', { defaultValue: '会话信息' })}</Typography.Text>
      <Tag color={isStreaming ? 'processing' : 'default'}>{isStreaming ? t('workspace.childRunning', { defaultValue: 'Working' }) : t('workspace.idle', { defaultValue: 'Idle' })}</Tag>
    </div>
    <div className="workspace-info-block">
      <Typography.Text type="secondary">{t('workspace.currentAgent', { defaultValue: 'Agent' })}</Typography.Text>
      <div>{maskChatSecrets(session?.agentName || t('workspace.defaultAgent', { defaultValue: '默认' }))}</div>
      <Typography.Text type="secondary">{t('workspace.provider', { defaultValue: '供应商' })}</Typography.Text>
      <div>{maskChatSecrets(session?.provider || 'default')}</div>
    </div>
    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.usage', { defaultValue: '用量' })}</Typography.Text>
      {!sessionId ? <Typography.Text type="secondary">{t('workspace.usageNoSession', { defaultValue: '发送消息后显示用量' })}</Typography.Text>
        : usageError ? <Alert type="warning" showIcon title={t('workspace.usageUnavailable', { defaultValue: '用量暂不可用' })} />
        : !report ? <Spin size="small" /> : <>
          <div className="workspace-info-grid">
            <div><span>{t('workspace.usageCalls', { defaultValue: '调用' })}</span><strong>{number(report.totals.calls)}</strong></div>
            <div><span>{t('workspace.usageInput', { defaultValue: '输入' })}</span><strong>{number(known)}</strong></div>
            <div><span>{t('workspace.usageOutput', { defaultValue: '输出' })}</span><strong>{number(knownOut)}</strong></div>
            <div><span>{t('workspace.usageChildren', { defaultValue: '子会话' })}</span><strong>{number(report.descendantSessionCount)}</strong></div>
          </div>
          {!report.totals.complete && <Typography.Text type="secondary">{t('workspace.usageIncomplete', { defaultValue: '部分调用缺少用量，显示已知小计。' })}</Typography.Text>}
        </>}
    </div>
    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.liveShell', { defaultValue: '执行中的 Shell' })}</Typography.Text>
      {toolCalls.filter(call => shellCommand(call.toolArgs)).length === 0 ? <Typography.Text type="secondary">{t('workspace.noLiveShell', { defaultValue: '暂无执行中的 Shell' })}</Typography.Text>
        : <div className="workspace-shell-list">
          {toolCalls.filter(call => shellCommand(call.toolArgs)).slice(-8).map((call, index) => {
            const command = shellCommand(call.toolArgs);
            const status = toolResultStatus(call.toolResult);
            return <div key={`${call.toolCallId || index}`} className="workspace-shell-item">
              <div className="workspace-shell-meta">
                <span>{call.toolName}</span>
                <Tag color={status === 'running' ? 'processing' : status === 'DISPATCHED' ? 'warning' : 'default'}>
                  {status === 'running' ? t('workspace.toolRunning', { defaultValue: '执行中' }) : status}
                </Tag>
              </div>
              {command ? <pre className="workspace-shell-command">{maskChatSecrets(command)}</pre>
                : <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('workspace.shellNoCommand', { defaultValue: '该工具没有可展示的 shell 命令' })}</Typography.Text>}
            </div>;
          })}
        </div>}
    </div>
    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.pendingApprovals', { defaultValue: '待审批' })}</Typography.Text>
      {approvals.length === 0 ? <Typography.Text type="secondary">{t('workspace.noPendingApprovals', { defaultValue: '暂无待审批事项' })}</Typography.Text>
        : <Space orientation="vertical" size={8} style={{ width: '100%' }}>
          {approvals.map(approval => <div key={approval.id} className="workspace-approval-card">
            <div style={{ fontWeight: 600, overflowWrap: 'anywhere' }}>{maskChatSecrets(approval.name)}</div>
            <Space wrap size={6} style={{ marginTop: 6 }}>
              {approval.riskLevel && <Tag color={approval.riskLevel === 'HIGH' ? 'error' : 'warning'}>{approval.riskLevel}</Tag>}
              <Button size="small" type="primary" loading={approvalLoading} onClick={() => onApprove(approval.id)}>
                {t('workspace.approveAndContinue', { defaultValue: '批准并继续' })}
              </Button>
              <Button size="small" danger loading={approvalLoading} onClick={() => onReject(approval.id)}>
                {t('workspace.reject', { defaultValue: '拒绝' })}
              </Button>
            </Space>
          </div>)}
        </Space>}
    </div>
  </aside>;
}
