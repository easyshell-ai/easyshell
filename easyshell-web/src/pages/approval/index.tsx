import { lazy, Suspense, useCallback, useEffect, useState } from 'react';
import { Button, Space, Spin, Tabs } from 'antd';
import { CheckCircleOutlined, CheckSquareOutlined, ClockCircleOutlined, CloseCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { getPendingApprovals } from '../../api/ai';
import { getWorkflowApprovals } from '../workflow/api';
import '../../styles/ops-table.css';

const AiApproval = lazy(() => import('../ai/approval'));
const WorkflowApprovals = lazy(() => import('../workflow/approvals'));

const LazyFallback = () => <div className="ops-inline-loading" role="status"><Spin size="small" /></div>;

type ApprovalStats = { total: number; pending: number; approved: number; rejected: number };

/** Keeps the existing intent review and confirmation controls in one place. */
export default function ApprovalCenter() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const active = params.get('kind') === 'workflow' ? 'workflow' : 'task';
  const [stats, setStats] = useState<ApprovalStats | null>(null);
  const [statsLoading, setStatsLoading] = useState(true);

  const loadStats = useCallback(() => {
    setStatsLoading(true);
    Promise.all([getPendingApprovals('all'), getWorkflowApprovals('all')])
      .then(([ai, workflow]) => {
        const items = [
          ...(ai.code === 200 ? ai.data || [] : []),
          ...(workflow.code === 200 ? workflow.data || [] : []),
        ] as Array<{ approvalStatus?: string | null; status?: string | null }>;
        const statusOf = (item: { approvalStatus?: string | null; status?: string | null }) =>
          (item.approvalStatus || item.status || '').toLowerCase();
        setStats({
          total: items.length,
          pending: items.filter(item => statusOf(item) === 'pending').length,
          approved: items.filter(item => statusOf(item) === 'approved').length,
          rejected: items.filter(item => ['rejected', 'cancelled', 'timeout', 'expired'].includes(statusOf(item))).length,
        });
      })
      .catch(() => { /* keep the last known stats */ })
      .finally(() => setStatsLoading(false));
  }, []);

  useEffect(() => {
    loadStats();
    const timer = window.setInterval(loadStats, 15000);
    return () => window.clearInterval(timer);
  }, [loadStats]);

  return (
    <PageShell
      title={t('nav.approval_center')}
      icon={<CheckSquareOutlined />}
      extra={<Space wrap>
        <Button icon={<ReloadOutlined />} loading={statsLoading} onClick={loadStats}>{t('common.refresh')}</Button>
      </Space>}
    >
      <PageStats items={[
        { key: 'total', label: t('approval.stats.total'), value: stats?.total ?? '—', icon: <CheckSquareOutlined />, hint: t('approval.stats.totalHint') },
        { key: 'pending', label: t('approval.stats.pending'), value: stats?.pending ?? '—', tone: 'warning', icon: <ClockCircleOutlined />, hint: t('approval.stats.pendingHint') },
        { key: 'approved', label: t('approval.stats.approved'), value: stats?.approved ?? '—', tone: 'success', icon: <CheckCircleOutlined />, hint: t('approval.stats.approvedHint') },
        { key: 'rejected', label: t('approval.stats.rejected'), value: stats?.rejected ?? '—', tone: 'error', icon: <CloseCircleOutlined />, hint: t('approval.stats.rejectedHint') },
      ]} />
      <Tabs
        activeKey={active}
        onChange={key => setParams({ kind: key })}
        items={[
          { key: 'task', label: t('nav.task_confirmations'), children: <Suspense fallback={<LazyFallback />}><AiApproval embedded /></Suspense> },
          { key: 'workflow', label: t('nav.workflow_confirmations'), children: <Suspense fallback={<LazyFallback />}><WorkflowApprovals embedded /></Suspense> },
        ]}
      />
    </PageShell>
  );
}
