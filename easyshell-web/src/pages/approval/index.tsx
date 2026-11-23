import { lazy, Suspense } from 'react';
import { Spin, Tabs } from 'antd';
import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import '../../styles/ops-table.css';
const AiApproval = lazy(() => import('../ai/approval'));
const WorkflowApprovals = lazy(() => import('../workflow/approvals'));

const LazyFallback = () => <div className="ops-inline-loading" role="status"><Spin size="small" /></div>;

/** Keeps the existing intent review and confirmation controls in one place. */
export default function ApprovalCenter() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const active = params.get('kind') === 'workflow' ? 'workflow' : 'task';
  return <Tabs activeKey={active} onChange={key => setParams({ kind: key })} destroyOnHidden items={[
    { key: 'task', label: t('nav.task_confirmations'), children: <Suspense fallback={<LazyFallback />}><AiApproval /></Suspense> },
    { key: 'workflow', label: t('nav.workflow_confirmations'), children: <Suspense fallback={<LazyFallback />}><WorkflowApprovals /></Suspense> },
  ]} />;
}
