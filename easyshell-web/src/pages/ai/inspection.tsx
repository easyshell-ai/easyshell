import { lazy, Suspense } from 'react';
import { Button, Dropdown, Spin, Tabs } from 'antd';
import { EllipsisOutlined, FileProtectOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import './ai-ops.css';

const AiReports = lazy(() => import('./reports'));
const AiScheduled = lazy(() => import('./scheduled'));
const OpsPlans = lazy(() => import('./OpsPlans'));
const OpsIncidents = lazy(() => import('./OpsIncidents'));

const LazyFallback = () => <div className="ops-inline-loading" role="status"><Spin size="small" /></div>;

export default function AiInspection({ defaultTab = 'plans' }: { defaultTab?: 'plans' | 'reports' | 'schedules' }) {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const requested = params.get('tab');
  const active = requested === 'plans' || requested === 'operations' || requested === 'schedules' || requested === 'reports'
    ? requested : defaultTab;
  const selectTab = (key: string) => {
    const next = new URLSearchParams(params);
    next.set('tab', key);
    if (key !== 'operations' && active === 'operations') {
      ['planId', 'hostId', 'repairStatus', 'incident', 'section'].forEach(name => next.delete(name));
    }
    setParams(next, { replace: true });
  };
  return (
    <PageShell title={t('nav.ai_inspection')} icon={<FileProtectOutlined />}>
      <Tabs
        className="ops-workspace"
        activeKey={active}
        destroyOnHidden
        onChange={selectTab}
        tabBarExtraContent={<Dropdown trigger={['click']} menu={{ onClick: ({ key }) => selectTab(key), items: [
          { key: 'reports', label: t('reports.title') },
          { key: 'schedules', label: t('scheduled.title') },
        ] }}>
          <Button type="text" icon={<EllipsisOutlined />} aria-label={t('workspace.moreActions')} />
        </Dropdown>}
        items={[
          { key: 'plans', label: t('aiOps.plans'), children: <Suspense fallback={<LazyFallback />}><OpsPlans /></Suspense> },
          { key: 'operations', label: t('aiOps.incidents'), children: <Suspense fallback={<LazyFallback />}><OpsIncidents /></Suspense> },
          ...(active === 'reports' ? [{ key: 'reports', label: t('reports.title'),
            children: <Suspense fallback={<LazyFallback />}><AiReports embedded /></Suspense> }] : []),
          ...(active === 'schedules' ? [{ key: 'schedules', label: t('scheduled.title'),
            children: <Suspense fallback={<LazyFallback />}><AiScheduled embedded /></Suspense> }] : []),
        ]}
      />
    </PageShell>
  );
}
