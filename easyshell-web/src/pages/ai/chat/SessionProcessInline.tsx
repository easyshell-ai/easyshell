import { useCallback, useEffect, useState } from 'react';
import { Button, Empty, Spin, Tabs, Typography } from 'antd';
import { EyeOutlined, InfoCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getChatTrace } from '../../../api/ai';
import type { ChatTraceEntry } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ExecutionPlanView } from './components';
import type { ProcessData } from './types';

function fromTrace(entries: ChatTraceEntry[]): ProcessData {
  return {
    plan: null,
    thinkingLog: entries.filter(entry => !entry.toolName && entry.content)
      .map(entry => `[${entry.agentName || entry.role || 'agent'} #${entry.iteration ?? '?'}] ${entry.content}`),
    toolCalls: entries.filter(entry => entry.toolName).map(entry => ({
      toolCallId: `trace-${entry.id}`, toolName: entry.toolName!, toolArgs: entry.toolArgs || '',
      toolResult: entry.toolResult,
    })),
  };
}

export default function SessionProcessInline({ active, sessionId, isStreaming }: {
  active: boolean;
  sessionId: string | null;
  isStreaming: boolean;
}) {
  const { t } = useTranslation();
  const [data, setData] = useState<ProcessData | null>(null);
  const [loading, setLoading] = useState(true);

  const refresh = useCallback(async () => {
    if (!sessionId) { setData(null); setLoading(false); return; }
    try {
      const response = await getChatTrace(sessionId);
      setData(response.code === 200 ? fromTrace(response.data || []) : null);
    } catch {
      setData(null);
    } finally { setLoading(false); }
  }, [sessionId]);

  useEffect(() => {
    setData(null);
    setLoading(!!sessionId);
  }, [sessionId]);

  useEffect(() => {
    if (!active || !sessionId) return;
    void refresh();
    const timer = window.setInterval(() => { void refresh(); }, isStreaming ? 4000 : 8000);
    return () => window.clearInterval(timer);
  }, [active, sessionId, isStreaming, refresh]);

  // Tool calls live in the transcript and shell history; this panel is the plan/reasoning trace.
  const empty = !!data && !data.plan && data.thinkingLog.length === 0;
  const tabs = data ? [
    ...(data.plan ? [{ key: 'plan', label: t('process.executionPlan'), children:
      <div className="workspace-process-tab-body"><ExecutionPlanView plan={data.plan} currentStepIndex={-1} /></div> }] : []),
    ...(data.thinkingLog.length ? [{ key: 'thinking',
      label: `${t('process.thinkingProcess', { count: data.thinkingLog.length })}`,
      children: <div className="workspace-process-tab-body workspace-process-thinking">{data.thinkingLog.map((line, index) =>
        <div key={index}><InfoCircleOutlined /> <span>{maskChatSecrets(line)}</span></div>)}</div> }] : []),
  ] : [];
  return <aside className="workspace-info-panel workspace-process-column"
    aria-label={t('workspace.viewSessionProcess', { defaultValue: '执行过程' })}>
    <div className="workspace-info-heading">
      <Typography.Text strong><EyeOutlined /> {t('workspace.viewSessionProcess', { defaultValue: '执行过程' })}</Typography.Text>
      <Button type="text" size="small" icon={<ReloadOutlined />} aria-label={t('common.refresh', { defaultValue: '刷新' })}
        onClick={() => void refresh()} />
    </div>
    <Spin spinning={loading}>
      {!sessionId ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.processNoSession', { defaultValue: '选择会话后查看执行过程' })} />
        : empty ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={t('process.noData', { defaultValue: '暂无过程数据' })} />
        : <Tabs size="small" className="workspace-process-tabs" items={tabs} />}
    </Spin>
  </aside>;
}
