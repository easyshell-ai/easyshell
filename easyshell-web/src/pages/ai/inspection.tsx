import { lazy, Suspense } from 'react';
import { Spin, Tabs } from 'antd';
import { FileProtectOutlined } from '@ant-design/icons';
import { Navigate, useLocation, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import { OPS_PLANS_PATH } from '../../router/paths';

const AiReports = lazy(() => import('./reports'));
const AiScheduled = lazy(() => import('./scheduled'));

export default function AiInspection({ defaultTab = 'schedules' }: { defaultTab?: 'reports' | 'schedules' }) {
  const { t } = useTranslation();
  const { search, hash } = useLocation();
  const [params, setParams] = useSearchParams();
  const requested = params.get('tab');
  if (requested === 'plans' || requested === 'operations' || (!requested && params.has('plansPage'))) {
    return <Navigate to={{ pathname: OPS_PLANS_PATH, search, hash }} replace />;
  }
  const active = requested === 'schedules' || requested === 'reports' ? requested : defaultTab;
  return (
    <PageShell title={t('scheduled.title')} icon={<FileProtectOutlined />}>
      <Tabs
        activeKey={active}
        destroyOnHidden
        onChange={key => {
          const next = new URLSearchParams(params);
          next.set('tab', key);
          setParams(next, { replace: true });
        }}
        items={[
          { key: 'schedules', label: t('scheduled.title'), children: <Suspense fallback={<Spin size="small" />}><AiScheduled embedded /></Suspense> },
          { key: 'reports', label: t('reports.title'), children: <Suspense fallback={<Spin size="small" />}><AiReports embedded /></Suspense> },
        ]}
      />
    </PageShell>
  );
}
