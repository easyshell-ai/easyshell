import { Activity, lazy, Suspense } from 'react';
import { RadarChartOutlined } from '@ant-design/icons';
import { ConfigProvider, Spin, Tabs } from 'antd';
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

  return <ConfigProvider button={{ autoInsertSpace: false }}>
    <PageShell title={t('nav.ai_ops')} icon={<RadarChartOutlined />}>
      <Tabs
        className="ops-workspace"
        activeKey={active}
        onChange={key => {
          const next = new URLSearchParams(params);
          next.set('tab', key);
          if (key === 'plans') next.delete('incident');
          setParams(next, { replace: true });
        }}
        items={[
          { key: 'plans', label: t('aiOps.plans'), children: <Activity mode={active === 'plans' ? 'visible' : 'hidden'}>
            <Suspense fallback={<LazyFallback />}><OpsPlans /></Suspense>
          </Activity> },
          { key: 'operations', label: t('aiOps.incidents'), children: <Activity mode={active === 'operations' ? 'visible' : 'hidden'}>
            <Suspense fallback={<LazyFallback />}><OpsIncidents /></Suspense>
          </Activity> },
        ]}
      />
    </PageShell>
  </ConfigProvider>;
}
