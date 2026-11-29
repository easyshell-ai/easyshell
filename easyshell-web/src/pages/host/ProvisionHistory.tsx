import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Drawer, Empty, Space, Timeline, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getProvisionAttempt, getProvisionAttempts } from '../../api/provision';
import type { HostProvisionAttemptVO } from '../../types';

export default function ProvisionHistory({ credentialId, onClose }: { credentialId: number; onClose: () => void }) {
  const { t } = useTranslation();
  const generation = useRef(0);
  const detailGeneration = useRef(0);
  const [attempts, setAttempts] = useState<HostProvisionAttemptVO[]>([]);
  const [detail, setDetail] = useState<HostProvisionAttemptVO | null>(null);
  const [error, setError] = useState(false);
  const [loading, setLoading] = useState(false);
  const [more, setMore] = useState(true);
  const load = useCallback(async (before?: string) => {
    const request = ++generation.current;
    setLoading(true); setError(false);
    try {
      const response = await getProvisionAttempts(credentialId, { limit: 20, before });
      if (request !== generation.current) return;
      if (response.code !== 200 || !Array.isArray(response.data) || response.data.some(item => item.credentialId !== credentialId)) throw new Error('history');
      setAttempts(previous => before ? [...new Map([...previous, ...response.data].map(item => [item.id, item])).values()] : response.data);
      setMore(response.data.length === 20);
    } catch { if (request === generation.current) setError(true); }
    finally { if (request === generation.current) setLoading(false); }
  }, [credentialId]);
  useEffect(() => { setDetail(null); setAttempts([]); void load(); return () => { ++generation.current; ++detailGeneration.current; }; }, [load]);
  const open = async (attemptId: string) => {
    const request = ++detailGeneration.current;
    setDetail(null); setError(false);
    try {
      const response = await getProvisionAttempt(credentialId, attemptId);
      if (request !== detailGeneration.current) return;
      if (response.code !== 200 || response.data?.credentialId !== credentialId || response.data.id !== attemptId) throw new Error('detail');
      setDetail(response.data);
    } catch { if (request === detailGeneration.current) setError(true); }
  };
  return <Drawer open width="min(680px, 100vw)" title={t('host.attemptHistory')} onClose={onClose} extra={<Button loading={loading} onClick={() => void load()}>{t('common.refresh')}</Button>}>
    {error && <Alert type="error" title={t('host.attemptHistoryFailed')} />}
    {!loading && !attempts.length && !error && <Empty />}
    <Space orientation="vertical" style={{ width: '100%' }}>{attempts.map(item => <Button key={item.id} block onClick={() => void open(item.id)} style={{ height: 'auto', whiteSpace: 'normal', textAlign: 'start' }}>{item.operation} · {item.status} · {item.actorName} · {item.createdAt}</Button>)}</Space>
    {more && attempts.length > 0 && <Button loading={loading} onClick={() => void load(attempts.at(-1)!.id)}>{t('host.olderAttempts')}</Button>}
    {detail && <>
      <Descriptions column={1} style={{ marginTop: 24 }} items={[
        { key: 'id', label: t('host.attempt'), children: detail.id }, { key: 'actor', label: t('host.attemptActor'), children: `${detail.actorName} (#${detail.initiatedBy})` },
        { key: 'revision', label: t('host.targetRevision'), children: detail.targetRevision }, { key: 'operation', label: t('host.operation'), children: detail.operation },
        { key: 'result', label: t('host.attemptSummary'), children: detail.summary || '—' }, { key: 'deadline', label: t('host.attemptDeadline'), children: detail.deadlineAt },
        { key: 'finished', label: t('host.attemptFinished'), children: detail.finishedAt || '—' },
      ]} />
      <Typography.Title level={5}>{t('host.stageHistory')}</Typography.Title>
      <Timeline items={detail.stages.map((stage, index) => ({ key: index, content: <span>{stage.at} · {stage.code}</span> }))} />
    </>}
  </Drawer>;
}
