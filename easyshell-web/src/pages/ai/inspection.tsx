import { Activity, lazy, Suspense } from 'react';
import { ConfigProvider, Spin, Tabs } from 'antd';
import { FileProtectOutlined } from '@ant-design/icons';
import { Navigate, useLocation, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../layouts/PageShell';
import { OPS_PLANS_PATH } from '../../router/paths';
import './ai-ops.css';

const AiReports = lazy(() => import('./reports'));
const AiScheduled = lazy(() => import('./scheduled'));

function readId(params: URLSearchParams, key: string) {
  const values = params.getAll(key);
  const value = Number(values[0]);
  return values.length === 1 && /^[1-9]\d*$/.test(values[0]) && Number.isSafeInteger(value) ? value : undefined;
}

function withoutHistory(params: URLSearchParams) {
  const next = new URLSearchParams(params);
  for (const key of ['history', 'scanId', 'reportId']) next.delete(key);
  return next;
}

export default function AiInspection({ defaultTab = 'schedules' }: { defaultTab?: 'reports' | 'schedules' }) {
  const { t } = useTranslation();
  const { search, hash } = useLocation();
  const [params, setParams] = useSearchParams();
  const requested = params.get('tab');
  if (requested === 'plans' || requested === 'operations' || (!requested && params.has('plansPage'))) {
    return <Navigate to={{ pathname: OPS_PLANS_PATH, search, hash }} replace />;
  }
  const active = requested === 'schedules' || requested === 'reports' ? requested : defaultTab;
  const scanId = readId(params, 'scanId');
  const reportId = readId(params, 'reportId');
  const source = scanId && !params.has('reportId') ? { scanId } : reportId && !params.has('scanId') ? { reportId } : undefined;
  const validFilter = source || (!params.has('scanId') && !params.has('reportId'));
  const historyId = active === 'schedules' && !params.has('edit') && !params.has('create') && validFilter
    ? readId(params, 'history') : undefined;
  return <ConfigProvider button={{ autoInsertSpace: false }}>
    <PageShell title={t('nav.ai_scheduled')} icon={<FileProtectOutlined />}>
      <Tabs
        className="ops-workspace"
        activeKey={active}
        onChange={key => {
          const next = withoutHistory(params);
          next.set('tab', key);
          setParams(next, { replace: true });
        }}
        items={[
          { key: 'schedules', label: t('scheduled.title'), children: <Activity mode={active === 'schedules' ? 'visible' : 'hidden'}>
            <Suspense fallback={<Spin size="small" />}>
              <AiScheduled embedded historyId={historyId} source={source}
                clearHistory={() => setParams(withoutHistory(params), { replace: true })} />
            </Suspense>
          </Activity> },
          { key: 'reports', label: t('reports.title'), children: <Activity mode={active === 'reports' ? 'visible' : 'hidden'}>
            <Suspense fallback={<Spin size="small" />}><AiReports embedded /></Suspense>
          </Activity> },
        ]}
      />
    </PageShell>
  </ConfigProvider>;
}
