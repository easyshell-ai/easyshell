import { useEffect } from 'react';
import { Button, Result } from 'antd';
import { useTranslation } from 'react-i18next';
import { useRouteError } from 'react-router-dom';

/**
 * Route-level fallback: a page render error replaces only the content area, while the
 * surrounding MainLayout navigation stays usable. Error details stay in the console;
 * user input and service payloads are never rendered back to the page.
 */
export default function RouteErrorPage() {
  const { t } = useTranslation();
  const error = useRouteError();

  useEffect(() => {
    console.error('Route error boundary caught an error:', error);
  }, [error]);

  return (
    <Result
      status="error"
      title={t('error.pageError')}
      subTitle={t('error.unknownError')}
      extra={[
        <Button key="retry" type="primary" onClick={() => window.location.reload()}>
          {t('common.retry')}
        </Button>,
        <Button key="home" onClick={() => { window.location.href = '/'; }}>
          {t('error.backHome')}
        </Button>,
      ]}
    />
  );
}
