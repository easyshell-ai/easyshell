import { useCallback, useRef, useState } from 'react';
import { Alert, Button, Modal, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { getMonitorImpact, retireMonitorProbe, type ProbeSummary } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';

export default function RetireProbe({ probe, close, saved }: { probe: ProbeSummary; close: () => void; saved: () => void }) {
  const { t } = useTranslation();
  const [preview, setPreview] = useState({ id: probe.id });
  const impact = useOpsResource(useCallback(() => getMonitorImpact(preview.id), [preview]));
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const submit = async () => {
    if (pending.current || !impact.data?.canRetire || !impact.data.token || impact.stale || error) return;
    pending.current = true;
    setSaving(true);
    try {
      const response = await retireMonitorProbe(probe.id, impact.data.token);
      if (response.code === 200) saved();
      else setError(monitorError(t, response, 'common.operationFailed'));
    } catch {
      setError(t('common.operationFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  return <Modal open title={`${t('monitorRules.retire')} · ${maskChatSecrets(probe.name)}`}
    onCancel={() => { if (!pending.current) close(); }} okText={t('monitorRules.retire')} confirmLoading={saving}
    cancelButtonProps={{ disabled: saving, autoFocus: true }} onOk={submit}
    okButtonProps={{ danger: true, disabled: !!error || !impact.data?.canRetire || !impact.data.token || impact.stale }}>
    {impact.loading && <Spin />}
    {impact.data && !impact.stale && <Alert showIcon type={impact.data.canRetire ? 'warning' : 'info'}
      title={t(impact.data.canRetire ? 'monitorRules.retireHint' : 'monitorRules.retireBlocked')}
      description={t('monitorRules.counts', { rules: impact.data.ruleCount, plans: impact.data.planCount })} />}
    {(impact.error || error) && <Alert showIcon type="error" title={error || t('monitor.loadFailed')}
      action={<Button size="small" onClick={() => { setError(''); setPreview({ id: probe.id }); }}>{t('common.retry')}</Button>} />}
  </Modal>;
}
