import { useRef, useState } from 'react';
import { Switch, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { monitorError } from './monitorError';
import type { ApiResponse } from '../../types';

export default function MonitorSwitch({ label, enabled, disabled, change, saved }: {
  label: string; enabled: boolean; disabled: boolean; change: (next: boolean) => Promise<ApiResponse<void>>; saved: () => void;
}) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const update = async (next: boolean) => {
    if (pending.current) return;
    pending.current = true;
    setSaving(true);
    try {
      const response = await change(next);
      if (response.code !== 200) message.error(monitorError(t, response, 'common.operationFailed'));
      else saved();
    } catch {
      message.error(t('common.operationFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  return <Switch className="monitor-switch" aria-label={label} title={label} checked={enabled} disabled={disabled} loading={saving} onChange={update} />;
}
