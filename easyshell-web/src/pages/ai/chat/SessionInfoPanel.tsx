import { useEffect, useState } from 'react';
import { Alert, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageReport } from '../../../api/usage';
import { getTurnStats, type TurnStats } from '../../../api/turnStats';
import type { AiChatSession } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

const DAY_MS = 86_400_000;

function duration(ms?: number | null): string {
  if (ms == null || ms < 0) return '—';
  const seconds = ms / 1000;
  if (seconds < 1) return `${Math.round(ms)}ms`;
  if (seconds < 60) return `${seconds.toFixed(seconds < 10 ? 1 : 0)}s`;
  const minutes = Math.floor(seconds / 60);
  const rest = Math.round(seconds % 60);
  if (minutes < 60) return `${minutes}m ${rest}s`;
  return `${Math.floor(minutes / 60)}h ${minutes % 60}m`;
}

function tokens(value?: number | null): string {
  if (value == null) return '—';
  if (value < 1000) return String(value);
  if (value < 1_000_000) return `${(value / 1000).toFixed(1)}K`;
  return `${(value / 1_000_000).toFixed(2)}M`;
}

function speed(value?: number | null): string {
  return value == null || !Number.isFinite(value) || value <= 0 ? '—'
    : `~${value < 10 ? value.toFixed(1) : Math.round(value)} tok/s`;
}

export default function SessionInfoPanel({ session, sessionId, isStreaming }: {
  session?: AiChatSession;
  sessionId: string | null;
  isStreaming: boolean;
}) {
  const { t } = useTranslation();
  const [report, setReport] = useState<UsageReport | null>(null);
  const [usageError, setUsageError] = useState(false);
  const [stats, setStats] = useState<TurnStats | null>(null);
  const [statsLoading, setStatsLoading] = useState(false);
  const [statsError, setStatsError] = useState(false);
  const [usageLoading, setUsageLoading] = useState(false);

  useEffect(() => {
    if (!sessionId) { setReport(null); setUsageError(false); setUsageLoading(false); return; }
    let disposed = false;
    let busy = false;
    let loaded = false;
    setUsageLoading(true);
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
          loaded = true;
        }
      } catch {
        if (!disposed && !loaded) { setReport(null); setUsageError(true); }
      } finally { busy = false; if (!disposed) setUsageLoading(false); }
    };
    void load();
    const timer = setInterval(() => { void load(); }, isStreaming ? 5000 : 15000);
    return () => { disposed = true; clearInterval(timer); };
  }, [sessionId, isStreaming]);

  useEffect(() => {
    if (!sessionId) { setStats(null); setStatsError(false); setStatsLoading(false); return; }
    let disposed = false;
    let busy = false;
    let loaded = false;
    setStatsLoading(true);
    const load = async () => {
      if (busy || disposed) return;
      busy = true;
      try {
        const response = await getTurnStats(sessionId);
        if (disposed) return;
        if (response.code === 200) { setStats(response.data || null); setStatsError(false); loaded = true; }
        else if (!loaded) setStatsError(true);
      } catch {
        if (!disposed && !loaded) { setStats(null); setStatsError(true); }
      } finally { busy = false; if (!disposed) setStatsLoading(false); }
    };
    void load();
    const timer = setInterval(() => { void load(); }, isStreaming ? 4000 : 12000);
    return () => { disposed = true; clearInterval(timer); };
  }, [sessionId, isStreaming]);

  const number = (value: number | null | undefined) => value == null ? '—' : value.toLocaleString();
  const known = report?.totals.complete ? report.totals.inputTokens : report?.totals.knownInputTokens;
  const knownOut = report?.totals.complete ? report.totals.outputTokens : report?.totals.knownOutputTokens;
  const answerSpeed = stats?.outputTokens != null && stats?.modelTimeMs
    ? stats.outputTokens / (stats.modelTimeMs / 1000) : null;
  const requestSpeed = stats?.outputTokens != null && stats?.elapsedMs
    ? stats.outputTokens / (stats.elapsedMs / 1000) : null;
  const cacheRate = stats?.cachedTokens != null && stats?.inputTokens
    ? stats.cachedTokens * 100 / stats.inputTokens : null;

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
      <Typography.Text strong>{t('workspace.turnStats.title', { defaultValue: '轮次统计' })}</Typography.Text>
      {!sessionId ? <Typography.Text type="secondary">{t('workspace.turnStats.empty', { defaultValue: '还没有可统计的轮次' })}</Typography.Text>
        : stats ? <>
          <div className="workspace-info-grid workspace-turn-stats">
            <div><span>{t('workspace.turnStats.answerSpeed', { defaultValue: '回答速度' })}</span><strong>{speed(answerSpeed)}</strong></div>
            <div><span>{t('workspace.turnStats.requestSpeed', { defaultValue: '整个请求' })}</span><strong>{speed(requestSpeed)}</strong></div>
            <div><span>{t('workspace.turnStats.elapsed', { defaultValue: '已用时间' })}</span><strong>{duration(stats.elapsedMs)}</strong></div>
            <div><span>{t('workspace.turnStats.modelTime', { defaultValue: '模型耗时' })}</span><strong>{duration(stats.modelTimeMs)}</strong></div>
            <div><span>{t('workspace.turnStats.toolTime', { defaultValue: '工具耗时' })}</span><strong>{duration(stats.toolTimeMs)}</strong></div>
            <div><span>{t('workspace.turnStats.firstToken', { defaultValue: '平均首字延迟' })}</span><strong>{duration(stats.firstTokenMs)}</strong></div>
            <div><span>{t('workspace.turnStats.steps', { defaultValue: '步骤' })}</span><strong>{stats.steps}</strong></div>
            <div><span>{t('workspace.turnStats.tokens', { defaultValue: 'Token' })}</span><strong>{tokens(stats.inputTokens)} ↑ · {tokens(stats.outputTokens)} ↓</strong></div>
            <div><span>{t('workspace.turnStats.cache', { defaultValue: '缓存命中率' })}</span><strong>{cacheRate == null ? '—' : `${cacheRate.toFixed(0)}%`}</strong></div>
            <div><span>{t('workspace.turnStats.cost', { defaultValue: '费用' })}</span><strong>{stats.costMicrousd == null ? '—' : `$${(stats.costMicrousd / 1_000_000).toFixed(4)}`}</strong></div>
          </div>
          <Typography.Text type="secondary" className="workspace-info-note">
            {t('workspace.turnStats.hint', { defaultValue: '最近一轮对话；缓存与费用仅在供应商返回时显示。' })}
          </Typography.Text>
        </>
        : statsLoading ? <Spin size="small" />
        : statsError ? <Alert type="warning" showIcon title={t('workspace.turnStats.failed', { defaultValue: '统计暂不可用' })} />
        : <Typography.Text type="secondary">{t('workspace.turnStats.empty', { defaultValue: '还没有可统计的轮次' })}</Typography.Text>}
    </div>

    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.usage', { defaultValue: '用量' })}</Typography.Text>
      {!sessionId ? <Typography.Text type="secondary">{t('workspace.usageNoSession', { defaultValue: '发送消息后显示用量' })}</Typography.Text>
        : report ? <>
          <div className="workspace-info-grid">
            <div><span>{t('workspace.usageCalls', { defaultValue: '调用' })}</span><strong>{number(report.totals.calls)}</strong></div>
            <div><span>{t('workspace.usageInput', { defaultValue: '输入' })}</span><strong>{number(known)}</strong></div>
            <div><span>{t('workspace.usageOutput', { defaultValue: '输出' })}</span><strong>{number(knownOut)}</strong></div>
            <div><span>{t('workspace.usageChildren', { defaultValue: '子会话' })}</span><strong>{number(report.descendantSessionCount)}</strong></div>
          </div>
          {!report.totals.complete && <Typography.Text type="secondary">{t('workspace.usageIncomplete', { defaultValue: '部分调用缺少用量，显示已知小计。' })}</Typography.Text>}
        </>
        : usageLoading ? <Spin size="small" />
        : usageError ? <Alert type="warning" showIcon title={t('workspace.usageUnavailable', { defaultValue: '用量暂不可用' })} />
        : <Typography.Text type="secondary">{t('workspace.usageNoSession', { defaultValue: '发送消息后显示用量' })}</Typography.Text>}
    </div>
  </aside>;
}
