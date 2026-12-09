import { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Card, Collapse, Descriptions, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { detectHostFacts, getHostFacts } from '../../api/host';
import type { HostFactsRun, HostFactsView } from '../../api/host';

const pollInterval = 2_000;
const trackingWindow = 135_000;

function awaitingResult(run: HostFactsRun | null) {
  return run?.status === 'PENDING' || (run?.status === 'UNKNOWN' && run.reason !== 'DEADLINE_EXPIRED');
}

type Status = 'loading' | 'ready' | 'starting' | 'watching' | 'readFailed' | 'startUnknown' | 'runUnavailable' | 'paused';

function HostFactsPanel({ agentId, generation, canDetect }: {
  agentId: string;
  generation?: number | null;
  canDetect: boolean;
}) {
  const { t } = useTranslation();
  const [view, setView] = useState<HostFactsView | null>(null);
  const [run, setRun] = useState<HostFactsRun | null>(null);
  const [status, setStatus] = useState<Status>('loading');
  const active = useRef<AbortController | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const cancel = useCallback(() => {
    active.current?.abort();
    active.current = null;
    clearTimeout(timer.current);
  }, []);

  const newRequest = useCallback(() => {
    cancel();
    const controller = new AbortController();
    active.current = controller;
    return controller.signal;
  }, [cancel]);

  const read = useCallback(async (signal: AbortSignal, runId?: number) => {
    const response = await getHostFacts(agentId, signal, runId);
    const data = response.data;
    if (signal.aborted) return;
    if (response.code !== 200 || data?.agentId !== agentId || (generation != null && data.generation !== generation)) {
      throw new Error('facts');
    }
    if (runId !== undefined && data.latestRun?.runId !== runId) throw new Error('run');
    setView(data);
    setRun(data.latestRun);
    return data;
  }, [agentId, generation]);

  const watch = (signal: AbortSignal, runId: number) => {
    const deadline = Date.now() + trackingWindow;
    const poll = async () => {
      try {
        const data = await read(signal, runId);
        if (!data || signal.aborted) return;
        if (!awaitingResult(data.latestRun)) {
          setStatus('ready');
          return;
        }
        setStatus('watching');
      } catch {
        if (signal.aborted) return;
        setStatus('runUnavailable');
      }
      if (Date.now() + pollInterval < deadline) {
        timer.current = setTimeout(() => void poll(), pollInterval);
      } else {
        setStatus('paused');
      }
    };
    timer.current = setTimeout(() => void poll(), pollInterval);
  };

  const loadLatest = useCallback(() => {
    const signal = newRequest();
    void read(signal).then(data => {
      if (data && !signal.aborted) setStatus('ready');
    }, () => {
      if (!signal.aborted) setStatus('readFailed');
    });
  }, [newRequest, read]);

  useEffect(() => {
    loadLatest();
    return cancel;
  }, [cancel, loadLatest]);

  const start = async () => {
    const signal = newRequest();
    setStatus('starting');
    setRun(null);
    try {
      const response = await detectHostFacts(agentId, signal);
      if (signal.aborted) return;
      if (response.code !== 200 || !response.data?.runId) throw new Error('detect');
      const nextRun = response.data;
      setRun(nextRun);
      setStatus('watching');
      // A terminal POST response still needs one read of the authoritative sections.
      watch(signal, nextRun.runId);
    } catch {
      if (!signal.aborted) setStatus('startUnknown');
    }
  };

  const check = () => {
    if (!run || (status !== 'paused' && !awaitingResult(run))) {
      setStatus('loading');
      loadLatest();
      return;
    }
    const signal = newRequest();
    setStatus('watching');
    watch(signal, run.runId);
  };

  const watching = status === 'watching' || status === 'runUnavailable';
  const busy = status === 'loading' || status === 'starting' || watching;
  const expired = run?.status === 'UNKNOWN' && run.reason === 'DEADLINE_EXPIRED';
  const statusText = status === 'ready' || status === 'watching'
    ? t(expired ? 'hostFacts.runExpired' : run ? `hostFacts.run.${run.status}` : 'hostFacts.noRun')
    : t(`hostFacts.status.${status}`);
  const formatTime = (value: string) => dayjs(value).format('YYYY-MM-DD HH:mm:ss');

  return <Space orientation="vertical" size={12} style={{ width: '100%' }}>
    <Typography.Text type="secondary">{t('hostFacts.hint')}</Typography.Text>
    <Space wrap>
      <Button type="primary" onClick={() => void start()}
        disabled={!canDetect || busy || status === 'startUnknown' || awaitingResult(run)}>
        {t('hostFacts.detect')}
      </Button>
      {watching
        ? <Button onClick={() => { cancel(); setStatus('paused'); }}>{t('hostFacts.stopChecking')}</Button>
        : <Button onClick={check} disabled={busy}>{t('hostFacts.checkStatus')}</Button>}
    </Space>
    <div role="status">{statusText}</div>
    {run?.reason && !expired && <Typography.Text type="secondary">{t('hostFacts.reasonCode', { reason: run.reason })}</Typography.Text>}
    {view && status !== 'ready' && status !== 'watching' && (
      <Typography.Text type="secondary">{t('hostFacts.lastRead')}</Typography.Text>
    )}
    {view?.sections.length ? <Collapse size="small" items={view.sections.map(section => ({
      key: section.code,
      label: <Space wrap>
        {t(`hostFacts.section.${section.code}`)}
        <Tag color={section.state === 'COMPLETE' ? 'success' : 'default'}>{t(`hostFacts.state.${section.state}`)}</Tag>
      </Space>,
      children: <Descriptions size="small" column={1} style={{ overflowWrap: 'anywhere' }}>
        <Descriptions.Item label={t('hostFacts.observed')}>{section.observedAt ? formatTime(section.observedAt) : '—'}</Descriptions.Item>
        <Descriptions.Item label={t('hostFacts.attempted')}>{section.lastAttemptAt ? formatTime(section.lastAttemptAt) : '—'}</Descriptions.Item>
        {section.reason && <Descriptions.Item>{t('hostFacts.reasonCode', { reason: section.reason })}</Descriptions.Item>}
        {section.state !== 'COMPLETE' && section.observedAt && (
          <Descriptions.Item>{t('hostFacts.historical')}</Descriptions.Item>
        )}
        {Object.entries(section.facts).map(([name, value]) => (
          <Descriptions.Item key={name} label={t(`hostFacts.fact.${name}`, { defaultValue: name })}>
            {name === 'mysqlServerInstalled' && value === 'true' ? t('hostFacts.installed')
              : name === 'mysqlServerInstalled' && value === 'false' ? t('hostFacts.packageNotFound') : value}
          </Descriptions.Item>
        ))}
      </Descriptions>,
    }))} /> : view && <Typography.Text type="secondary">{t('hostFacts.state.UNOBSERVED')}</Typography.Text>}
  </Space>;
}

export function HostFactsCard(props: Parameters<typeof HostFactsPanel>[0]) {
  const { t } = useTranslation();
  return <Card size="small" style={{ marginBottom: 16 }} styles={{ body: { padding: 0 } }}>
    <Collapse ghost destroyOnHidden items={[{
      key: 'facts',
      label: <Typography.Text strong>{t('hostFacts.title')}</Typography.Text>,
      children: <HostFactsPanel {...props} />,
    }]} />
  </Card>;
}
