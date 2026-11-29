import { useEffect, useState } from 'react';
import { Alert, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage, type UsageReport } from '../../../api/usage';
import { getTurnStats, type TurnStats } from '../../../api/turnStats';
import type { AiChatSession } from '../../../types';
import type { AiChatCompaction } from './types';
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

export default function SessionInfoPanel({ session, sessionId, isStreaming, compaction }: {
  session?: AiChatSession;
  sessionId: string | null;
  isStreaming: boolean;
  compaction?: AiChatCompaction | null;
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

  return <aside className="workspace-info-panel" aria-label={t('workspace.sessionInfo')}>
    <div className="workspace-info-heading">
      <Typography.Text strong>{t('workspace.sessionInfo')}</Typography.Text>
      <Tag color={isStreaming ? 'processing' : 'default'}>{isStreaming ? t('workspace.childRunning') : t('workspace.idle')}</Tag>
    </div>
    <div className="workspace-info-block">
      <Typography.Text type="secondary">{t('workspace.currentAgent')}</Typography.Text>
      <div>{maskChatSecrets(session?.agentName || t('workspace.defaultAgent'))}</div>
      <Typography.Text type="secondary">{t('workspace.provider')}</Typography.Text>
      <div>{maskChatSecrets(session?.provider || 'default')}</div>
    </div>

    {compaction && (
      <div className="workspace-info-block workspace-compaction-info">
        <Typography.Text strong>{t('workspace.compaction.title')}</Typography.Text>
        <Typography.Text type="secondary">{t('workspace.compaction.description')}</Typography.Text>
        {compaction.status === 'RUNNING' && (
          <span className="workspace-compaction-state" data-status="running" role="status">
            <Spin size="small" aria-hidden="true" />
            <span>{t('workspace.compaction.running')}</span>
          </span>
        )}
        {compaction.status === 'COMPLETED' && (
          <span className="workspace-compaction-state" data-status="completed">
            <span>{t('workspace.compaction.completedTitle')}</span>
            <span className="workspace-compaction-tokens">
              {t('workspace.compaction.tokens', {
                before: tokens(compaction.tokensBefore),
                after: tokens(compaction.tokensAfter),
              })}
            </span>
          </span>
        )}
        {compaction.status === 'FAILED' && (
          <Alert type="warning" showIcon title={t('workspace.compaction.failed')}
            description={compaction.error ? maskChatSecrets(compaction.error) : undefined} />
        )}
      </div>
    )}

    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.turnStats.title')}</Typography.Text>
      {!sessionId ? <Typography.Text type="secondary">{t('workspace.turnStats.empty')}</Typography.Text>
        : stats ? <>
          <div className="workspace-info-grid workspace-turn-stats">
            <div><span>{t('workspace.turnStats.answerSpeed')}</span><strong>{speed(answerSpeed)}</strong></div>
            <div><span>{t('workspace.turnStats.requestSpeed')}</span><strong>{speed(requestSpeed)}</strong></div>
            <div><span>{t('workspace.turnStats.elapsed')}</span><strong>{duration(stats.elapsedMs)}</strong></div>
            <div><span>{t('workspace.turnStats.modelTime')}</span><strong>{duration(stats.modelTimeMs)}</strong></div>
            <div><span>{t('workspace.turnStats.toolTime')}</span><strong>{duration(stats.toolTimeMs)}</strong></div>
            <div><span>{t('workspace.turnStats.firstToken')}</span><strong>{duration(stats.firstTokenMs)}</strong></div>
            <div><span>{t('workspace.turnStats.steps')}</span><strong>{stats.steps}</strong></div>
            <div><span>{t('workspace.turnStats.tokens')}</span><strong>{tokens(stats.inputTokens)} ↑ · {tokens(stats.outputTokens)} ↓</strong></div>
            <div><span>{t('workspace.turnStats.cache')}</span><strong>{cacheRate == null ? '—' : `${cacheRate.toFixed(0)}%`}</strong></div>
            <div><span>{t('workspace.turnStats.cost')}</span><strong>{stats.costMicrousd == null ? '—' : `$${(stats.costMicrousd / 1_000_000).toFixed(4)}`}</strong></div>
          </div>
          <Typography.Text type="secondary" className="workspace-info-note">
            {t('workspace.turnStats.hint')}
          </Typography.Text>
        </>
        : statsLoading ? <Spin size="small" />
        : statsError ? <Alert type="warning" showIcon title={t('workspace.turnStats.failed')} />
        : <Typography.Text type="secondary">{t('workspace.turnStats.empty')}</Typography.Text>}
    </div>

    <div className="workspace-info-block">
      <Typography.Text strong>{t('workspace.usage')}</Typography.Text>
      {!sessionId ? <Typography.Text type="secondary">{t('workspace.usageNoSession')}</Typography.Text>
        : report ? <>
          <div className="workspace-info-grid">
            <div><span>{t('workspace.usageCalls')}</span><strong>{number(report.totals.calls)}</strong></div>
            <div><span>{t('workspace.usageInput')}</span><strong>{number(known)}</strong></div>
            <div><span>{t('workspace.usageOutput')}</span><strong>{number(knownOut)}</strong></div>
            <div><span>{t('workspace.usageChildren')}</span><strong>{number(report.descendantSessionCount)}</strong></div>
          </div>
          {!report.totals.complete && <Typography.Text type="secondary">{t('workspace.usageIncomplete')}</Typography.Text>}
        </>
        : usageLoading ? <Spin size="small" />
        : usageError ? <Alert type="warning" showIcon title={t('workspace.usageUnavailable')} />
        : <Typography.Text type="secondary">{t('workspace.usageNoSession')}</Typography.Text>}
    </div>
  </aside>;
}
