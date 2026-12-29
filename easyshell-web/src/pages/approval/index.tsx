import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react';
import { Spin, Tabs } from 'antd';
import { CheckCircleOutlined, CheckSquareOutlined, ClockCircleOutlined, CloseCircleOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { getPendingApprovals, type ApprovalTask } from '../../api/ai';
import { getWorkflowApprovals } from '../workflow/api';
import type { WorkflowApproval } from '../workflow/types';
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
  const taskIds = active === 'task' ? params.getAll('taskId') : [];
  // Empty or ambiguous IDs are an unavailable request, never the global inbox.
  const scope = taskIds.length ? {
    id: taskIds.length === 1 ? taskIds[0] : '',
    clear: () => {
      const next = new URLSearchParams(params);
      next.delete('taskId');
      setParams(next, { replace: true });
    },
  } : undefined;
  const scoped = scope !== undefined;
  const [stats, setStats] = useState<ApprovalStats | null>(null);
  const generation = useRef(0);

  // The visible list owns refreshes. Reuse its unfiltered result and fetch only missing totals.
  const loadStats = useCallback((tasks?: ApprovalTask[], workflows?: WorkflowApproval[]) => {
    const current = ++generation.current;
    Promise.all([
      tasks ?? getPendingApprovals('all').then(r => r.code === 200 ? r.data : null),
      workflows ?? getWorkflowApprovals('all').then(r => r.code === 200 ? r.data : null),
    ]).then(([ai, workflow]) => {
      if (generation.current !== current || !Array.isArray(ai) || !Array.isArray(workflow)) return;
      const states = [...ai.map(item => item.approvalStatus), ...workflow.map(item => item.status)]
        .map(status => status?.toLowerCase());
      setStats({
        total: states.length,
        pending: states.filter(status => status === 'pending').length,
        approved: states.filter(status => status === 'approved').length,
        rejected: states.filter(status => status && ['rejected', 'cancelled', 'timeout', 'expired'].includes(status)).length,
      });
    }).catch(() => { /* Keep the last complete snapshot. */ });
  }, []);
  const workflowLoaded = useCallback((items?: WorkflowApproval[]) => loadStats(undefined, items), [loadStats]);

  useEffect(() => () => { ++generation.current; }, [active, scoped]);

  return (
    <PageShell
      title={t('nav.approval_center')}
      icon={<CheckSquareOutlined />}
    >
      {!scoped && <PageStats items={[
        { key: 'total', label: t('approval.stats.total'), value: stats?.total ?? '—', icon: <CheckSquareOutlined />, hint: t('approval.stats.totalHint') },
        { key: 'pending', label: t('approval.stats.pending'), value: stats?.pending ?? '—', tone: 'warning', icon: <ClockCircleOutlined />, hint: t('approval.stats.pendingHint') },
        { key: 'approved', label: t('approval.stats.approved'), value: stats?.approved ?? '—', tone: 'success', icon: <CheckCircleOutlined />, hint: t('approval.stats.approvedHint') },
        { key: 'rejected', label: t('approval.stats.rejected'), value: stats?.rejected ?? '—', tone: 'error', icon: <CloseCircleOutlined />, hint: t('approval.stats.rejectedHint') },
      ]} />}
      <Tabs
        className="approval-inbox-tabs"
        key={scope?.id}
        activeKey={active}
        onChange={key => setParams({ kind: key })}
        items={[
          { key: 'task', label: t('nav.task_confirmations'), children: <Suspense fallback={<LazyFallback />}>
            <AiApproval embedded active={active === 'task'} scope={scope} onListLoaded={scoped ? undefined : loadStats} />
          </Suspense> },
          { key: 'workflow', label: t('nav.workflow_confirmations'), children: <Suspense fallback={<LazyFallback />}>
            <WorkflowApprovals embedded active={active === 'workflow'} onListLoaded={workflowLoaded} />
          </Suspense> },
        ]}
      />
    </PageShell>
  );
}
