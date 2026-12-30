import { useCallback, useState } from 'react';
import { Alert, Button, Modal, Spin } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
import { getMonitorProbe, type MonitorProbe, type MonitorRow, type ProbeSummary } from '../../api/monitor';
import DetailDrawer from '../../components/common/DetailDrawer';
import { useOpsResource } from '../../hooks/useOpsResource';
import { maskChatSecrets } from '../../utils/chatDisplay';
import MonitorDetails from './MonitorDetails';
import MonitorProbeEditor from './MonitorProbeEditor';
import { ProbeRetentionSettings } from './RetentionSettings';
import ShellAlertAdoption from './ShellAlertAdoption';

export default function ProbePanel({ id, mode, probes, close, saved, returnPath, row }: {
  id?: number; mode: 'detail' | 'edit' | 'create' | 'network'; probes: ProbeSummary[];
  close: () => void; saved: () => void; returnPath?: string; row?: MonitorRow;
}) {
  const { t } = useTranslation();
  const [retention, setRetention] = useState(false);
  const load = useCallback(async () => {
    const result = await getMonitorProbe(id!);
    const denied = result.code === 401 || result.code === 403;
    if (denied || result.code === 404 || result.code === 410) {
      return { code: 200, message: '', data: { issue: denied ? 'errors.ACCESS_DENIED' : 'aiOps.triggerProbeUnavailable' } };
    }
    if (result.data?.id !== id) throw new Error();
    return { ...result, data: { probe: result.data } };
  }, [id]);
  const detail = useOpsResource<{ issue?: string; probe?: MonitorProbe }>(load, undefined, id != null);
  const hosts = useOpsResource(getHostList, undefined, mode !== 'detail');
  const probe = detail.data?.probe;
  const issue = detail.data?.issue;
  const unavailable = detail.loading ? <Spin /> : <Alert showIcon type={issue ? 'warning' : 'error'}
    title={t(issue ?? 'monitor.loadFailed')} action={!issue && <Button onClick={detail.reload}>{t('common.retry')}</Button>} />;
  if (mode === 'detail') {
    return <DetailDrawer open title={probe ? maskChatSecrets(probe.name) : t('monitor.title')} onClose={close}>
      {probe ? <MonitorDetails probe={probe} monitorStatus={row?.status} returnPath={returnPath} onRetention={() => setRetention(true)}>
        {row && !detail.stale && <ShellAlertAdoption probe={probe} row={row}
          refresh={() => { detail.reload(); saved(); }} />}
      </MonitorDetails> : <>
        {unavailable}
        {returnPath && <Link to={returnPath}>{t('aiOps.openPlan')}</Link>}
      </>}
      {probe && retention && <ProbeRetentionSettings probe={probe} close={() => setRetention(false)}
        saved={() => { setRetention(false); detail.reload(); saved(); }} />}
    </DetailDrawer>;
  }
  if (mode === 'edit' && !probe) {
    return <Modal open title={t('monitor.edit')} footer={null} onCancel={close}>{unavailable}</Modal>;
  }
  return <MonitorProbeEditor probe={probe} networkOnly={mode === 'network'} hosts={hosts.data} probes={probes}
    onClose={close} onSaved={saved} />;
}
