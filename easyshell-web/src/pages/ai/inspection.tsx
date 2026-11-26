import { lazy, Suspense } from 'react';
import { Spin, Tabs } from 'antd';
import { FileProtectOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';

const AiReports = lazy(() => import('./reports'));
const AiScheduled = lazy(() => import('./scheduled'));

const LazyFallback = () => <div className="ops-inline-loading" role="status"><Spin size="small" /></div>;

/** One inspection destination: report history and scheduled inspections are tabs of the same page. */
export default function AiInspection({ defaultTab = 'reports' }: { defaultTab?: 'reports' | 'schedules' }) {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const requested = params.get('tab');
  const active = requested === 'schedules' || requested === 'reports' ? requested : defaultTab;
  return (
    <PageShell title={t('nav.ai_inspection')} icon={<FileProtectOutlined />}>
      <Tabs
        activeKey={active}
        destroyOnHidden
        onChange={key => {
          const next = new URLSearchParams(params);
          next.set('tab', key);
          setParams(next, { replace: true });
        }}
        items={[
          { key: 'reports', label: t('reports.title'), children: <Suspense fallback={<LazyFallback />}><AiReports embedded /></Suspense> },
          { key: 'schedules', label: t('scheduled.title'), children: <Suspense fallback={<LazyFallback />}><AiScheduled embedded /></Suspense> },
        ]}
      />
    </PageShell>
  );
}
