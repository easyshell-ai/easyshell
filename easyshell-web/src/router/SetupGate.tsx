import { useEffect, useState } from 'react';
import { Button, Spin } from 'antd';
import { isAxiosError } from 'axios';
import { Navigate, Outlet, useLocation } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getSetupStatus } from '../api/setup';
import { AuthBrand } from '../components/common/AuthPreferences';
import '../pages/login/auth.css';

const retryInterval = 3000;
const startupTimeout = 5 * 60 * 1000;
const unavailableStatuses = new Set([502, 503, 504]);

type SetupState = 'checking' | 'starting' | 'ready' | 'setup' | 'error' | 'timedOut';

/** A failed status request never implies either initialized or uninitialized. */
export default function SetupGate() {
  const { pathname } = useLocation();
  const onSetupPage = pathname === '/setup';
  return <SetupStatusGate key={onSetupPage ? 'setup' : 'application'} onSetupPage={onSetupPage} />;
}

function SetupStatusGate({ onSetupPage }: { onSetupPage: boolean }) {
  const { t } = useTranslation();
  const [state, setState] = useState<SetupState>('checking');
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const deadline = Date.now() + startupTimeout;
    let retryTimer: ReturnType<typeof setTimeout> | undefined;

    async function check() {
      try {
        const response = await getSetupStatus(controller.signal);
        if (controller.signal.aborted) return;
        if (response?.code === 200 && typeof response.data?.initialized === 'boolean') {
          setState(response.data.initialized ? 'ready' : 'setup');
          return;
        }
        if (!unavailableStatuses.has(response?.code)) {
          setState('error');
          return;
        }
      } catch (error) {
        if (controller.signal.aborted) return;
        const unavailable = isAxiosError(error) && (
          unavailableStatuses.has(error.response?.status ?? 0) ||
          error.code === 'ECONNABORTED' || error.code === 'ETIMEDOUT'
        );
        if (!unavailable) {
          setState('error');
          return;
        }
      }

      const remaining = deadline - Date.now();
      if (remaining <= 0) {
        setState('timedOut');
        return;
      }
      setState('starting');
      retryTimer = setTimeout(check, Math.min(retryInterval, remaining));
    }

    void check();
    return () => {
      controller.abort();
      clearTimeout(retryTimer);
    };
  }, [attempt]);

  if (state === 'setup') return onSetupPage ? <Outlet /> : <Navigate to="/setup" replace />;
  if (state === 'ready') return onSetupPage ? <Navigate to="/login" replace /> : <Outlet />;

  const waiting = state === 'checking' || state === 'starting';
  const title = {
    checking: 'setup.checkingStatus',
    starting: 'setup.startingTitle',
    error: 'setup.statusFailed',
    timedOut: 'setup.startingTimeout',
  }[state];

  return <main className="auth-screen">
    <div className="auth-card auth-setup-card auth-startup-card">
      <AuthBrand />
      <div role={waiting ? 'status' : 'alert'}>
        {waiting && <Spin size="small" aria-hidden />}
        <h2>{t(title)}</h2>
        {state === 'starting' && <p>{t('setup.startingDescription')}</p>}
      </div>
      {!waiting && <Button onClick={() => {
        setState('checking');
        setAttempt(value => value + 1);
      }}>{t('common.retry')}</Button>}
    </div>
  </main>;
}
