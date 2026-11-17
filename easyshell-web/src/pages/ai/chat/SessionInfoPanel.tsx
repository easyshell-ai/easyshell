import { useEffect, useState } from 'react';
import { Alert, Button, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageReport } from '../../../api/usage';
import { getChatTrace } from '../../../api/ai';
import type { SessionApproval } from '../../../api/ai';
import type { ChatTraceEntry } from '../../../types';
import type { AiChatSession, AiToolCall } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

const DAY_MS = 86_400_000;
interface ShellRow { command: string; status: string; toolName: string; }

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
  const [traceShells, setTraceShells] = useState<ShellRow[]>([]);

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

  useEffect(() => {
    if (!sessionId) { setTraceShells([]); return; }
    let disposed = false;
    let busy = false;
    const load = async () => {
      if (busy || disposed) return;
      busy = true;
      try {
        const response = await getChatTrace(sessionId);
        if (disposed || response.code !== 200) return;
        const entries = response.data || [];
        const results = new Map<string, string>();
        const taskStates = new Map<string, string>();
        for (const entry of entries) {
          if (!entry.toolResult) continue;
          try {
            const parsed = JSON.parse(entry.toolResult);
            if (typeof parsed?.taskId === 'string') {
              if (typeof parsed.status === 'number') {
                taskStates.set(parsed.taskId, parsed.status === 2 ? 'done' : [3, 4].includes(parsed.status) ? 'failed' : 'pending');
              } else if (typeof parsed.status === 'string' && parsed.status === 'DISPATCHED') {
                taskStates.set(parsed.taskId, 'pending');
              }
            }
            if (entry.toolName && entry.iteration != null) results.set(`${entry.iteration}:${entry.toolName}`, entry.toolResult);
          } catch { /* Non-JSON tool results are not shell task facts. */ }
        }
        const rows = entries.flatMap((entry: ChatTraceEntry) => {
          if (entry.toolName !== 'executeScript' || entry.role !== 'tool_call') return [];
          const command = shellCommand(entry.toolArgs || '');
          if (!command) return [];
          const result = results.get(`${entry.iteration}:${entry.toolName}`) || '';
          let taskId = '';
          try { taskId = JSON.parse(result)?.taskId || ''; } catch { /* optional */ }
          const raw = taskStates.get(taskId) || toolResultStatus(result);
          return [{ command, status: raw, toolName: entry.toolName }];
        });
        setTraceShells(rows.slice(-8));
      } catch {
        // Shell history is supplementary; keep the live rows visible.
      } finally { busy = false; }
    };
    void load();
    const timer = setInterval(() => { void load(); }, isStreaming ? 5000 : 15000);
    return () => { disposed = true; clearInterval(timer); };
  }, [sessionId, isStreaming]);

  const liveShells = toolCalls
    .map(call => ({ command: shellCommand(call.toolArgs), status: toolResultStatus(call.toolResult), toolName: call.toolName }))
    .filter((row): row is ShellRow => !!row.command);
  const shellRows = [...new Map([...traceShells, ...liveShells].map(row => [row.command, row])).values()].slice(-8);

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
      <Typography.Text strong>{t('workspace.shellHistory', { defaultValue: 'Shell 历史' })}</Typography.Text>
      {shellRows.length === 0 ? <Typography.Text type="secondary">{t('workspace.noShellHistory', { defaultValue: '暂无 Shell 记录' })}</Typography.Text>
        : <div className="workspace-shell-list">
          {shellRows.map((row, index) => <div key={`${row.command}-${index}`} className="workspace-shell-item">
            <div className="workspace-shell-meta">
              <span className="workspace-shell-status" data-state={row.status === 'running' ? 'running'
                : row.status === 'pending' || row.status === 'DISPATCHED' ? 'pending'
                  : row.status === 'failed' ? 'failed' : 'done'} />
              <span>{row.status === 'running' ? t('workspace.toolRunning', { defaultValue: '执行中' })
                : row.status === 'pending' || row.status === 'DISPATCHED' ? t('workspace.dispatched', { defaultValue: '已派发' })
                  : row.status === 'failed' ? t('workspace.failed', { defaultValue: '失败' })
                    : t('workspace.done', { defaultValue: '完成' })}</span>
            </div>
            <pre className="workspace-shell-command">{maskChatSecrets(row.command)}</pre>
          </div>)}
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
