import { lazy, Suspense } from 'react';
import { RadarChartOutlined } from '@ant-design/icons';
import { Spin, Tabs } from 'antd';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router-dom';
import PageShell from '../../layouts/PageShell';
import './ai-ops.css';

const OpsPlans = lazy(() => import('./OpsPlans'));
const OpsIncidents = lazy(() => import('./OpsIncidents'));
const LazyFallback = () => <div className="ops-inline-loading" role="status"><Spin size="small" /></div>;

export default function OpsWorkspace() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const active = params.get('tab') === 'operations' ? 'operations' : 'plans';

  return <PageShell title={t('nav.ai_ops')} icon={<RadarChartOutlined />}>
    <Tabs
      className="ops-workspace"
      activeKey={active}
      destroyOnHidden
      onChange={key => {
        const next = new URLSearchParams(params);
        next.set('tab', key);
        if (key === 'plans') {
          ['planId', 'hostId', 'repairStatus', 'incident', 'section'].forEach(name => next.delete(name));
        }
        setParams(next, { replace: true });
      }}
      items={[
        { key: 'plans', label: t('aiOps.plans'), children: <Suspense fallback={<LazyFallback />}><OpsPlans /></Suspense> },
        { key: 'operations', label: t('aiOps.incidents'), children: <Suspense fallback={<LazyFallback />}><OpsIncidents /></Suspense> },
      ]}
    />
  </PageShell>;
}
