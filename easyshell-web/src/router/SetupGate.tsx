import { useEffect, useState } from 'react';
import { Alert, Button, Spin } from 'antd';
import { Navigate, Outlet, useLocation } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getSetupStatus } from '../api/setup';

/** A failed status request never implies either initialized or uninitialized. */
export default function SetupGate() {
  const { t } = useTranslation();
  const { pathname } = useLocation();
  const checkKey = pathname === '/setup' ? 'setup' : 'application';
  const [state, setState] = useState<'loading' | 'ready' | 'setup' | 'error'>('loading');
  const [attempt, setAttempt] = useState(0);
  const [checkedPath, setCheckedPath] = useState<string | null>(null);
  useEffect(() => {
    let active = true;
    getSetupStatus().then((response) => {
      if (!active) return;
      if (response.code !== 200 || typeof response.data?.initialized !== 'boolean') throw new Error('setup status');
      setCheckedPath(checkKey);
      setState(response.data.initialized ? 'ready' : 'setup');
    }).catch(() => { if (active) { setCheckedPath(checkKey); setState('error'); } });
    return () => { active = false; };
  }, [attempt, checkKey]);
  if (state === 'loading' || checkedPath !== checkKey) return <Spin style={{ display: 'block', margin: 48 }} />;
  if (state === 'error') return <Alert type="error" title={t('setup.statusFailed')} action={<Button onClick={() => { setState('loading'); setAttempt((value) => value + 1); }}>{t('common.retry')}</Button>} />;
  if (state === 'setup' && pathname !== '/setup') return <Navigate to="/setup" replace />;
  if (state === 'ready' && pathname === '/setup') return <Navigate to="/login" replace />;
  return <Outlet />;
}
