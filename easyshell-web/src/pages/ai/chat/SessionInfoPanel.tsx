import { useEffect, useState } from 'react';
import { Alert, Button, Collapse, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageReport } from '../../../api/usage';
import type { SessionApproval } from '../../../api/ai';
import type { AiChatSession, AiToolCall } from '../../../types';
import { ToolCallView } from './components';
import { maskChatSecrets } from '../../../utils/chatDisplay';

const DAY_MS = 86_400_000;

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
      {usageError ? <Alert type="warning" showIcon title={t('workspace.usageUnavailable', { defaultValue: '用量暂不可用' })} />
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
      <Typography.Text strong>{t('workspace.liveTools', { defaultValue: '执行中的工具' })}</Typography.Text>
      {toolCalls.length === 0 ? <Typography.Text type="secondary">{t('workspace.noLiveTools', { defaultValue: '暂无执行中的工具' })}</Typography.Text>
        : <Collapse size="small" items={[{
          key: 'live-tools',
          label: `${t('workspace.toolExecutions', { defaultValue: '工具执行' })} · ${toolCalls.length}`,
          children: <div style={{ maxHeight: 260, overflowY: 'auto' }}>
            {toolCalls.slice(-10).map((call, index) => <ToolCallView key={`${call.toolCallId || index}`} active={call.toolResult === undefined}
              toolName={call.toolName} toolArgs={maskChatSecrets(call.toolArgs)}
              toolResult={call.toolResult === undefined ? undefined : maskChatSecrets(call.toolResult)} />)}
          </div>,
        }]} />}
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
