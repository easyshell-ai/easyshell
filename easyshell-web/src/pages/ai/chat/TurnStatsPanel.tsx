import { useCallback, useEffect, useState } from 'react';
import { Button, Drawer, Empty, Spin, Tag } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getTurnStats, type TurnStats } from '../../../api/turnStats';

function duration(ms?: number | null): string {
  if (ms == null || ms < 0) return '—';
  const seconds = ms / 1000;
  if (seconds < 1) return `${Math.round(ms)}ms`;
  if (seconds < 60) return `${seconds.toFixed(seconds < 10 ? 1 : 0)}s`;
  const minutes = Math.floor(seconds / 60);
  const rest = Math.round(seconds % 60);
  if (minutes < 60) return `${minutes}m ${rest}s`;
  const hours = Math.floor(minutes / 60);
  return `${hours}h ${minutes % 60}m`;
}

function tokens(value?: number | null): string {
  if (value == null) return '—';
  if (value < 1000) return String(value);
  if (value < 1_000_000) return `${(value / 1000).toFixed(1)}K`;
  return `${(value / 1_000_000).toFixed(2)}M`;
}

function speed(value?: number | null): string {
  return value == null || !Number.isFinite(value) || value <= 0 ? '—' : `~${value < 10 ? value.toFixed(1) : Math.round(value)} tok/s`;
}

function Row({ label, value }: { label: string; value: string }) {
  return <div className="turn-stat-row"><span>{label}</span><strong>{value}</strong></div>;
}

export default function TurnStatsPanel({ open, onClose, sessionId }: {
  open: boolean;
  onClose: () => void;
  sessionId?: string | null;
}) {
  const { t } = useTranslation();
  const [stats, setStats] = useState<TurnStats | null>(null);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setStats(null); return; }
    setLoading(true);
    try {
      const response = await getTurnStats(sessionId);
      if (response.code !== 200) throw new Error('stats unavailable');
      setStats(response.data || null);
      setFailed(false);
    } catch {
      setStats(null);
      setFailed(true);
    } finally { setLoading(false); }
  }, [sessionId]);

  useEffect(() => { if (open) void refresh(); }, [open, refresh]);

  const input = stats?.inputTokens ?? null;
  const output = stats?.outputTokens ?? null;
  const total = input != null && output != null ? input + output : null;
  const answerSpeed = output != null && stats?.modelTimeMs ? output / (stats.modelTimeMs / 1000) : null;
  const requestSpeed = total != null && stats?.elapsedMs ? total / (stats.elapsedMs / 1000) : null;
  const cacheRate = stats?.cachedTokens != null && input ? stats.cachedTokens * 100 / input : null;

  return <Drawer title={t('workspace.turnStats.title', { defaultValue: '轮次统计' })} open={open}
    onClose={onClose} width="min(420px, 100vw)" destroyOnClose={false}
    extra={<Button size="small" icon={<ReloadOutlined />} onClick={() => void refresh()}
      aria-label={t('common.refresh')} />}>
    <p className="knowledge-intro">{t('workspace.turnStats.hint', {
      defaultValue: '最近一轮对话的速度、耗时和 Token。缓存与费用只有供应商返回时才显示。',
    })}</p>
    <Spin spinning={loading}>
      {failed && <div className="knowledge-item-meta">{t('workspace.turnStats.failed', { defaultValue: '统计暂不可用' })}</div>}
      {!loading && !failed && !stats && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t('workspace.turnStats.empty', { defaultValue: '还没有可统计的轮次' })} />}
      {stats && <>
        <div className="turn-stats-head"><Tag color={stats.status === 'COMPLETED' ? 'green' : stats.status === 'FAILED' ? 'red' : 'blue'}>{stats.status}</Tag>
          <span>{stats.runId.slice(0, 12)}…</span></div>
        <div className="turn-stats-grid">
          <Row label={t('workspace.turnStats.answerSpeed', { defaultValue: '回答速度' })} value={speed(answerSpeed)} />
          <Row label={t('workspace.turnStats.requestSpeed', { defaultValue: '整个请求' })} value={speed(requestSpeed)} />
          <Row label={t('workspace.turnStats.elapsed', { defaultValue: '已用时间' })} value={duration(stats.elapsedMs)} />
          <Row label={t('workspace.turnStats.modelTime', { defaultValue: '模型耗时' })} value={duration(stats.modelTimeMs)} />
          <Row label={t('workspace.turnStats.toolTime', { defaultValue: '工具耗时' })} value={duration(stats.toolTimeMs)} />
          <Row label={t('workspace.turnStats.firstToken', { defaultValue: '平均首字延迟' })} value={duration(stats.firstTokenMs)} />
          <Row label={t('workspace.turnStats.steps', { defaultValue: '步骤' })} value={String(stats.steps)} />
          <Row label={t('workspace.turnStats.tokens', { defaultValue: 'Token' })} value={`${tokens(input)} ↑ · ${tokens(output)} ↓`} />
          <Row label={t('workspace.turnStats.cache', { defaultValue: '缓存命中率' })} value={cacheRate == null ? '—' : `${cacheRate.toFixed(0)}%`} />
          <Row label={t('workspace.turnStats.cost', { defaultValue: '费用' })} value={stats.costMicrousd == null ? '—' : `$${(stats.costMicrousd / 1_000_000).toFixed(4)}`} />
        </div>
      </>}
    </Spin>
  </Drawer>;
}
