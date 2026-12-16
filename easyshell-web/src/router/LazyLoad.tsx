import { Suspense } from 'react';
import { useTranslation } from 'react-i18next';
import { Spin } from 'antd';

export function RouteLoading() {
  const { t } = useTranslation();
  return <div className="es-route-loading" role="status" aria-busy="true">
    <Spin size="small" aria-hidden />
    <span>{t('common.loading')}</span>
  </div>;
}

const LazyLoad = ({ children }: { children: React.ReactNode }) => (
  <Suspense fallback={<RouteLoading />}>{children}</Suspense>
);

export default LazyLoad;
