import { useCallback, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { Alert, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getActualUsage } from '../../../api/usage';
import { getTurnStats } from '../../../api/turnStats';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from '../../../hooks/chatRead';
import type { AiChatSession, ApiResponse } from '../../../types';
import type { AiChatCompaction } from './types';
import { maskChatSecrets } from '../../../utils/chatDisplay';

const DAY_MS = 86_400_000;

function usageFor(sessionId: string, signal: AbortSignal) {
  const to = new Date();
  const from = new Date(to.getTime() - 31 * DAY_MS);
  return getActualUsage({
    from: from.toISOString(), to: to.toISOString(), groupBy: 'SESSION', page: 0, size: 1,
    sessionId, includeDescendants: true,
  }, signal);
}

function usePanelRead<T>(scope: { epoch: number; sessionId: string | null }, interval: number,
  fetch: (sessionId: string, signal: AbortSignal) => Promise<ApiResponse<T>>) {
  const [result, setResult] = useState<{ scope: typeof scope; data: T | null; error: boolean }>();
  const read = useChatRead(scope);
  const pending = useRef<AbortController | null>(null);
  useLayoutEffect(() => () => pending.current?.abort(), [scope]);
  const refresh = useCallback((reason: ChatReadReason) => read(async current => {
    if (!scope.sessionId) return;
    const request = new AbortController();
    pending.current = request;
    try {
      const response = await fetch(scope.sessionId, request.signal);
      if (current()) setResult({ scope, data: response.code === 200 ? response.data : null, error: response.code !== 200 });
    } catch {
      if (current()) setResult({ scope, data: null, error: true });
    } finally {
      if (pending.current === request) pending.current = null;
    }
  }, reason), [fetch, read, scope]);
  useVisibleChatPoll(refresh, scope.sessionId ? interval : null);
  return result?.scope === scope ? result : undefined;
}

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

export default function SessionInfoPanel({ session: metadata, sessionId, isStreaming, compaction: checkpoint }: {
  session?: AiChatSession;
  sessionId: string | null;
  isStreaming: boolean;
  compaction?: AiChatCompaction | null;
}) {
  const { t } = useTranslation();
  const session = metadata?.id === sessionId ? metadata : undefined;
  const compaction = checkpoint?.sessionId === sessionId ? checkpoint : null;
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const scope = useMemo(() => ({ epoch, sessionId }), [epoch, sessionId]);
  const usage = usePanelRead(scope, isStreaming ? 5000 : 15000, usageFor);
  const turn = usePanelRead(scope, isStreaming ? 4000 : 12000, getTurnStats);
  const report = usage?.data;
  const stats = turn?.data?.sessionId === sessionId ? turn.data : null;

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
        : !turn ? <Spin size="small" />
        : turn.error || turn.data ? <Alert type="warning" showIcon title={t('workspace.turnStats.failed')} />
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
        : !usage ? <Spin size="small" />
        : usage.error ? <Alert type="warning" showIcon title={t('workspace.usageUnavailable')} />
        : <Typography.Text type="secondary">{t('workspace.usageNoSession')}</Typography.Text>}
    </div>
  </aside>;
}
