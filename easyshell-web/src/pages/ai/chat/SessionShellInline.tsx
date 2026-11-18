import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Spin, Tag, Typography } from 'antd';
import { CaretRightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getChatTrace, getChildChatSessions } from '../../../api/ai';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { getSessionEpoch } from '../../../api/request';
import type { SessionApproval } from '../../../api/ai';
import type { ChatTraceEntry } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

interface ShellRow { id: number; command: string; status: string; taskId?: string; source?: string; }
interface ToolRow { id: number; name: string; source?: string; }
interface ChildRow { id: string; title: string; agentName?: string; }

function parseCommand(value?: string): string {
  if (!value) return '';
  try {
    const parsed = JSON.parse(value);
    const command = parsed?.scriptContent ?? parsed?.command ?? parsed?.cmd;
    return typeof command === 'string' ? command : '';
  } catch { return ''; }
}

function parseStatus(value?: string): { status: string; taskId?: string } {
  if (!value) return { status: 'unknown' };
  try {
    const parsed = JSON.parse(value);
    const taskId = typeof parsed?.taskId === 'string' ? parsed.taskId : undefined;
    if (typeof parsed?.status === 'string') return { status: parsed.status, taskId };
    if (typeof parsed?.status === 'number') {
      return { status: parsed.status === 2 ? 'SUCCESS' : [3, 4].includes(parsed.status) ? 'FAILED' : 'RUNNING', taskId };
    }
    return { status: 'RECORDED', taskId };
  } catch { return { status: 'RECORDED' }; }
}

function ShellSection({ title, count, open, onToggle, children }: {
  title: string; count: number; open: boolean; onToggle: () => void; children: React.ReactNode;
}) {
  return <section className="workspace-shell-section">
    <button type="button" className="workspace-shell-section-toggle" aria-expanded={open} onClick={onToggle}>
      <CaretRightOutlined className="workspace-shell-section-caret" rotate={open ? 90 : 0} />
      <span className="workspace-shell-section-title">{title}</span>
      <span className="workspace-shell-section-count">{count}</span>
    </button>
    {open && <div className="workspace-shell-section-body">{children}</div>}
  </section>;
}

function stateTone(state?: string | null) {
  if (state === 'SUCCESS' || state === 'approved' || state === 'COMPLETED') return 'green';
  if (state === 'FAILED' || state === 'rejected') return 'red';
  if (state === 'PENDING_CONFIRMATION' || state === 'pending' || state === 'expired' || state === 'PARTIAL') return 'orange';
  return 'default';
}

export default function SessionShellInline({ sessionId, approvals, approvalLoading, onApprove, onReject }: {
  sessionId: string | null;
  approvals: SessionApproval[];
  approvalLoading: boolean;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
}) {
  const { t } = useTranslation();
  const [rows, setRows] = useState<ShellRow[]>([]);
  const [history, setHistory] = useState<ApprovalHistoryItem[]>([]);
  const [toolRows, setToolRows] = useState<ToolRow[]>([]);
  const [childRows, setChildRows] = useState<ChildRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [failed, setFailed] = useState(false);
  const [openSections, setOpenSections] = useState({
    pending: true, approved: false, tools: false, children: false, commands: false,
  });
  const toggleSection = (key: keyof typeof openSections) =>
    setOpenSections(previous => ({ ...previous, [key]: !previous[key] }));

  const load = useCallback(async () => {
    if (!sessionId) { setRows([]); setHistory([]); setToolRows([]); setChildRows([]); setLoading(false); return; }
    const epoch = getSessionEpoch();
    try {
      const [children, approvalHistory] = await Promise.all([
        getChildChatSessions(sessionId), getSessionApprovalHistory(sessionId),
      ]);
      if (epoch !== getSessionEpoch()) return;
      const childSessions = children.code === 200 ? (children.data || []) : [];
      const traces = await Promise.all([
        { sessionId, label: '' },
        ...childSessions.map(child => ({ sessionId: child.id, label: child.agentName || child.title || child.id })),
      ].map(async source => ({ ...source, response: await getChatTrace(source.sessionId) })));
      if (epoch !== getSessionEpoch()) return;
      const allRows: ShellRow[] = [];
      const allTools: ToolRow[] = [];
      for (const trace of traces) {
        const entries: ChatTraceEntry[] = trace.response.code === 200 ? (trace.response.data || []) : [];
        const results = new Map<string, string>();
        for (const entry of entries) {
          if (entry.toolResult && entry.iteration != null) results.set(`${entry.iteration}:${entry.toolName}`, entry.toolResult);
        }
        const source = trace.label || entries.find(entry => entry.agentName)?.agentName || '';
        allTools.push(...entries.flatMap(entry => entry.role === 'tool_call' && entry.toolName
          ? [{ id: entry.id, name: entry.toolName, source }] : []));
        allRows.push(...entries.flatMap(entry => {
          if (entry.role !== 'tool_call' || entry.toolName !== 'executeScript') return [];
          const command = parseCommand(entry.toolArgs);
          if (!command) return [];
          const parsed = parseStatus(results.get(`${entry.iteration}:${entry.toolName}`));
          return [{ id: entry.id, command, status: parsed.status, taskId: parsed.taskId, source }];
        }));
      }
      setRows(allRows.sort((a, b) => a.id - b.id).slice(-100).reverse());
      setToolRows(allTools.sort((a, b) => a.id - b.id).slice(-100).reverse());
      setChildRows(childSessions.map(child => ({ id: child.id, title: child.title || child.id, agentName: child.agentName || undefined })));
      setHistory(approvalHistory.code === 200 ? (approvalHistory.data || []) : []);
      setFailed(children.code !== 200 || approvalHistory.code !== 200 || traces.some(trace => trace.response.code !== 200));
    } catch {
      if (epoch === getSessionEpoch()) setFailed(true);
    } finally { if (epoch === getSessionEpoch()) setLoading(false); }
  }, [sessionId]);

  useEffect(() => {
    setLoading(true);
    setRows([]);
    setHistory([]);
    void load();
    const timer = window.setInterval(() => { void load(); }, 8000);
    return () => window.clearInterval(timer);
  }, [load]);

  const approved = history.filter(item => {
    const status = (item.approvalStatus || '').toLowerCase();
    if (status) return status !== 'pending';
    return !['PENDING', 'PENDING_CONFIRMATION', 'UNKNOWN'].includes(item.state);
  });
  return <aside className="workspace-info-panel workspace-shell-column" aria-label={t('workspace.shellExecution', { defaultValue: 'Shell 执行记录' })}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.shellExecution', { defaultValue: 'Shell 执行记录' })}</Typography.Text>
      <Tag>{rows.length + approvals.length}</Tag>
    </div>
    <Spin spinning={loading}>
      {failed && <Alert type="warning" showIcon title={t('workspace.shellHistoryFailed', { defaultValue: 'Shell 记录加载失败' })} />}
      <ShellSection title={t('workspace.pendingApprovalsTitle', { defaultValue: '待审批' })}
        count={approvals.length} open={openSections.pending} onToggle={() => toggleSection('pending')}>
        {!approvals.length ? <Typography.Text type="secondary">{t('workspace.noPendingApprovals', { defaultValue: '暂无待审批事项' })}</Typography.Text>
          : <div className="workspace-approval-list workspace-shell-scroll">{approvals.map(approval => <div key={approval.id} className="workspace-approval-card">
            <div style={{ fontWeight: 600, overflowWrap: 'anywhere' }}>{maskChatSecrets(approval.name)}</div>
            <div className="workspace-shell-meta" style={{ marginTop: 4 }}>
              {approval.riskLevel && <Tag color={approval.riskLevel === 'HIGH' ? 'error' : 'warning'}>{approval.riskLevel}</Tag>}
              <span className="workspace-shell-status" data-state="pending" />
            </div>
            <div style={{ display: 'flex', gap: 6, marginTop: 6 }}>
              <Button size="small" type="primary" loading={approvalLoading} onClick={() => onApprove(approval.id)}>
                {t('workspace.approveAndContinue', { defaultValue: '批准并继续' })}
              </Button>
              <Button size="small" danger loading={approvalLoading} onClick={() => onReject(approval.id)}>
                {t('workspace.reject', { defaultValue: '拒绝' })}
              </Button>
            </div>
          </div>)}</div>}
      </ShellSection>
      <ShellSection title={t('workspace.approved', { defaultValue: '已审批' })}
        count={approved.length} open={openSections.approved} onToggle={() => toggleSection('approved')}>
        {!approved.length ? <Typography.Text type="secondary">{t('workspace.noApproved', { defaultValue: '暂无已审批记录' })}</Typography.Text>
          : <div className="workspace-approval-list workspace-shell-scroll">{approved.map(item => <div key={item.taskId} className="workspace-shell-item">
            <div className="workspace-shell-meta">
              <Tag color={stateTone(item.approvalStatus || item.state)}>{item.approvalStatus || item.state}</Tag>
              {item.riskLevel && <Tag>{item.riskLevel}</Tag>}
            </div>
            <div style={{ marginTop: 3, overflowWrap: 'anywhere' }}>{maskChatSecrets(item.name || item.taskId)}</div>
          </div>)}</div>}
      </ShellSection>
      <ShellSection title={t('workspace.toolCalls', { defaultValue: '工具调用' })}
        count={toolRows.length} open={openSections.tools} onToggle={() => toggleSection('tools')}>
        {!toolRows.length ? <Typography.Text type="secondary">{t('workspace.noToolCalls', { defaultValue: '暂无工具调用' })}</Typography.Text>
          : <div className="workspace-shell-tool-list workspace-shell-scroll">{toolRows.map(row => <div className="workspace-shell-tool" key={`${row.id}-${row.name}`}>
            <code>{maskChatSecrets(row.name)}</code>
            {row.source && <span className="workspace-shell-source">{maskChatSecrets(row.source)}</span>}
          </div>)}</div>}
      </ShellSection>
      <ShellSection title={t('workspace.childAgents', { defaultValue: '子 Agent' })}
        count={childRows.length} open={openSections.children} onToggle={() => toggleSection('children')}>
        {!childRows.length ? <Typography.Text type="secondary">{t('workspace.noChildAgents', { defaultValue: '暂无子 Agent' })}</Typography.Text>
          : <div className="workspace-shell-tool-list workspace-shell-scroll">{childRows.map(row => <div className="workspace-shell-tool" key={row.id}>
            <span className="workspace-shell-status" data-state="done" />
            <span>{maskChatSecrets(row.title)}</span>
            {row.agentName && <span className="workspace-shell-source">{maskChatSecrets(row.agentName)}</span>}
          </div>)}</div>}
      </ShellSection>
      <ShellSection title={t('workspace.shellCommands', { defaultValue: '执行过的命令' })}
        count={rows.length} open={openSections.commands} onToggle={() => toggleSection('commands')}>
        {!rows.length ? <Typography.Text type="secondary">{t('workspace.noShellHistory', { defaultValue: '暂无 Shell 记录' })}</Typography.Text>
          : <div className="workspace-shell-list workspace-shell-scroll">{rows.map(row => <div className="workspace-shell-item" key={`${row.id}-${row.command}`}>
            <div className="workspace-shell-meta">
              <span className="workspace-shell-status" data-state={row.status === 'SUCCESS' ? 'done' : row.status === 'FAILED' ? 'failed' : 'pending'} />
              <span>{row.status}</span>
              {row.source && <span className="workspace-shell-source">{maskChatSecrets(row.source)}</span>}
            </div>
            <pre className="workspace-shell-command">{maskChatSecrets(row.command)}</pre>
          </div>)}</div>}
      </ShellSection>
    </Spin>
  </aside>;
}
