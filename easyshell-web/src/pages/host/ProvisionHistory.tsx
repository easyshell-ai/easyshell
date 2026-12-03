import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { DownOutlined, ReloadOutlined, UpOutlined } from '@ant-design/icons';
import { Alert, Button, Checkbox, Descriptions, Drawer, Empty, Flex, Progress, Spin, Tag, Timeline, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getProvisionAttempt, getProvisionAttempts } from '../../api/provision';
import type { HostProvisionAttemptVO } from '../../types';
import {
  attemptFinalization, attemptOperationKey, attemptProgress, attemptResult,
  isRoutineInspection, localHistoryDate, mergeAttemptPages, shouldPollAttempt,
} from './provisionHistoryPresentation';

const PAGE_SIZE = 20;
const POLL_DELAY = 2_000;

type HistoryProps = { credentialId: number; onClose: () => void; initialAttemptId?: string | null };

function HistoryTime({ at, format }: { at?: string | null; format: ReturnType<typeof localHistoryDate> }) {
  const formatted = format(at);
  return formatted && at ? <time dateTime={at}>{formatted}</time> : null;
}

function AttemptDetail({ attempt, format }: { attempt: HostProvisionAttemptVO; format: ReturnType<typeof localHistoryDate> }) {
  const { t } = useTranslation();
  const progress = attemptProgress(attempt);
  const finalization = attemptFinalization(attempt);
  const result = attemptResult(attempt);
  const finished = format(attempt.finishedAt);
  const uninstallNeedsReview = attempt.operation === 'UNINSTALL'
    && ['FAILED', 'INTERRUPTED_UNKNOWN', 'CANCELLED'].includes(attempt.status);

  return <Flex vertical gap="small" className="host-attempt-detail">
    {uninstallNeedsReview && <Alert type="warning" showIcon title={t('hostLifecycle.delete.uninstallFailedTitle')}
      description={t('hostLifecycle.delete.uninstallNeedsReview')} />}
    {progress.summaryKey && progress.summaryKey !== result.key && progress.summaryKey !== finalization?.key &&
      <Typography.Text>{t(progress.summaryKey)}</Typography.Text>}
    {finalization && <Typography.Text type={finalization.tone === 'warning' ? 'warning' : undefined}>
      {t(finalization.key)}
    </Typography.Text>}
    {!uninstallNeedsReview && <Flex vertical gap={2}>
      <Typography.Text strong>{t('host.history.progress')}</Typography.Text>
      {progress.currentKey && <Typography.Text type="secondary">{t(progress.currentKey)}</Typography.Text>}
      <Progress aria-label={t('host.history.progress')} status={progress.status} percent={progress.percent} showInfo={false} />
    </Flex>}
    {(progress.events.length > 0 || finished) && <Timeline items={[
      ...progress.events.map(event => ({
        key: event.code,
        content: <Flex gap={8} wrap>
          <span>{t(event.key)}</span>
          <Typography.Text type="secondary"><HistoryTime at={event.at} format={format} /></Typography.Text>
        </Flex>,
      })),
      ...(finished ? [{
        key: 'finished',
        content: <Flex gap={8} wrap>
          <span>{t('host.attemptFinished')}</span>
          <Typography.Text type="secondary"><HistoryTime at={attempt.finishedAt} format={format} /></Typography.Text>
        </Flex>,
      }] : []),
    ]} />}
    <details className="host-attempt-technical">
      <summary style={{ cursor: 'pointer' }}>{t('host.history.technicalDetails')}</summary>
        <Descriptions size="small" column={1} style={{ marginTop: 8 }} styles={{ content: { overflowWrap: 'anywhere' } }} items={[
        { key: 'id', label: t('host.history.attemptId'), children: attempt.id },
        { key: 'actor', label: t('host.attemptActor'), children: `${attempt.actorName} (#${attempt.initiatedBy})` },
        { key: 'revision', label: t('host.targetRevision'), children: attempt.targetRevision },
        ...(format(attempt.deadlineAt) ? [{ key: 'deadline', label: t('host.attemptDeadline'), children: <HistoryTime at={attempt.deadlineAt} format={format} /> }] : []),
        ...(attempt.finalizeAttempts ? [{ key: 'finalizeAttempts', label: t('host.history.finalizeRetries'), children: attempt.finalizeAttempts }] : []),
      ]} />
    </details>
  </Flex>;
}

function HistoryDrawer({ credentialId, onClose, initialAttemptId }: HistoryProps) {
  const { t, i18n } = useTranslation();
  const detailRegion = useId();
  const format = localHistoryDate(i18n.resolvedLanguage ?? i18n.language);
  const listRequest = useRef({ generation: 0 });
  const pendingReads = useRef(new Map<string, ReturnType<typeof getProvisionAttempt>>());
  const [attempts, setAttempts] = useState<HostProvisionAttemptVO[]>([]);
  const [cursor, setCursor] = useState<string>();
  const [loading, setLoading] = useState(true);
  const [listError, setListError] = useState(false);
  const [showInspections, setShowInspections] = useState(false);
  const [selectedId, setSelectedId] = useState<string | undefined>(initialAttemptId || undefined);
  const [detail, setDetail] = useState<HostProvisionAttemptVO>();
  const [detailError, setDetailError] = useState(false);
  const [detailRequest, setDetailRequest] = useState(0);

  const load = useCallback(async (before?: string) => {
    const state = listRequest.current;
    const request = ++state.generation;
    const isCurrent = () => request === state.generation;
    try {
      const { code, data } = await getProvisionAttempts(credentialId, { limit: PAGE_SIZE, before });
      if (!isCurrent()) return;
      if (code !== 200 || !Array.isArray(data) || data.some(item => item.credentialId !== credentialId)) throw new Error('history');
      setAttempts(previous => mergeAttemptPages(before ? previous : [], data));
      // Pagination follows the unfiltered server page, including hidden inspections.
      const lastId = data.at(-1)?.id;
      setCursor(data.length === PAGE_SIZE && lastId !== before ? lastId : undefined);
    } catch {
      if (isCurrent()) setListError(true);
    } finally {
      if (isCurrent()) setLoading(false);
    }
  }, [credentialId]);

  useEffect(() => {
    const state = listRequest.current;
    let cancelled = false;
    void Promise.resolve().then(() => { if (!cancelled) return load(); });
    return () => { cancelled = true; ++state.generation; };
  }, [load]);

  useEffect(() => {
    if (!selectedId) return;
    const attemptId = selectedId;
    const inFlight = pendingReads.current;
    let cancelled = false;
    let timer: number | undefined;

    async function read(isPoll: boolean) {
      let retry = isPoll;
      try {
        let request = inFlight.get(attemptId);
        if (!request) {
          request = getProvisionAttempt(credentialId, attemptId).finally(() => inFlight.delete(attemptId));
          inFlight.set(attemptId, request);
        }
        const { code, data } = await request;
        if (cancelled) return;
        if (code !== 200 || data?.credentialId !== credentialId || data.id !== attemptId) throw new Error('detail');
        setDetail(data);
        setAttempts(previous => previous.map(item => item.id === attemptId ? data : item));
        retry = shouldPollAttempt(data);
      } catch {
        if (!cancelled && !isPoll) setDetailError(true);
      }
      // Schedule after the previous request settles, keeping slow reads from overlapping.
      if (!cancelled && retry) timer = window.setTimeout(() => { void read(true); }, POLL_DELAY);
    }

    void read(false);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [credentialId, selectedId, detailRequest]);

  function select(id?: string) {
    setSelectedId(id);
    setDetail(undefined);
    setDetailError(false);
  }

  function loadPage(before?: string) {
    setLoading(true);
    setListError(false);
    void load(before);
  }

  function refresh() {
    loadPage();
    if (selectedId) {
      setDetailError(false);
      setDetailRequest(request => request + 1);
    }
  }

  const listedSelection = attempts.find(item => item.id === selectedId);
  const selection = detail ?? listedSelection;
  const visible = showInspections ? attempts : attempts.filter(item => item.id === selectedId || !isRoutineInspection(item));
  const rows = selection && (!listedSelection || selectedId === initialAttemptId)
    ? [selection, ...visible.filter(item => item.id !== selectedId)]
    : visible;
  const detachedDetail = selectedId && !selection;
  const detailBody = <>
    {detailError && <Alert type="error" title={t('host.attemptHistoryFailed')} />}
    {detail ? <AttemptDetail attempt={detail} format={format} /> : !detailError && <Spin aria-label={t('common.loading')} />}
  </>;
  return <Drawer open size={640} styles={{ wrapper: { maxWidth: '100vw' } }} title={t('host.attemptHistory')} onClose={onClose}
    extra={<Button icon={<ReloadOutlined />} loading={loading} onClick={refresh}>{t('common.refresh')}</Button>}>
    <Flex vertical gap="middle">
      <Checkbox checked={showInspections} onChange={event => {
        setShowInspections(event.target.checked);
        if (!event.target.checked && selection && isRoutineInspection(selection)) select();
      }}>{t('host.history.showInspections')}</Checkbox>
      {listError && <Alert type="error" title={t('host.attemptHistoryFailed')} />}
      {detachedDetail && detailBody}
      {loading && !rows.length && !detachedDetail && <Spin aria-label={t('common.loading')} />}
      {!loading && !rows.length && !detachedDetail && !listError && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={t(attempts.length ? 'host.history.filteredEmpty' : 'host.history.empty')} />}
      {rows.length > 0 && <ul style={{ display: 'grid', gap: 8, listStyle: 'none', margin: 0, padding: 0 }}>
        {rows.map(item => {
          const expanded = item.id === selectedId;
          const current = expanded && detail ? detail : item;
          const result = attemptResult(current);
          const finalization = attemptFinalization(current);
          return <li key={item.id}>
            <Button block aria-expanded={expanded} aria-controls={expanded ? detailRegion : undefined}
              onClick={() => select(expanded ? undefined : item.id)}
              icon={expanded ? <UpOutlined /> : <DownOutlined />} iconPlacement="end"
              style={{ height: 'auto', justifyContent: 'space-between', paddingBlock: 8, textAlign: 'start', whiteSpace: 'normal' }}>
              <span style={{ display: 'grid', gap: 2, minWidth: 0, overflowWrap: 'anywhere' }}>
                <Flex component="span" wrap gap="4px 8px" align="center">
                  <Typography.Text strong>{t(attemptOperationKey(current.operation))}</Typography.Text>
                  <Tag color={result.tone} style={{ marginInlineEnd: 0, whiteSpace: 'normal' }}>{t(result.key)}</Tag>
                </Flex>
                <Typography.Text type="secondary" style={{ fontSize: '0.875em' }}>
                  <HistoryTime at={current.createdAt} format={format} />
                  {format(current.createdAt) && current.actorName ? ' · ' : ''}{current.actorName}
                </Typography.Text>
                {finalization && finalization.tone !== 'success' && !expanded &&
                  <Typography.Text type="secondary" style={{ fontSize: '0.875em' }}>{t(finalization.key)}</Typography.Text>}
              </span>
            </Button>
            {expanded && <div id={detailRegion} style={{ padding: '12px 12px 16px' }}>
              {detailBody}
            </div>}
          </li>;
        })}
      </ul>}
      {cursor && <Button loading={loading} onClick={() => loadPage(cursor)} style={{ alignSelf: 'start' }}>{t('host.olderAttempts')}</Button>}
    </Flex>
  </Drawer>;
}

export default function ProvisionHistory(props: HistoryProps) {
  return <HistoryDrawer key={`${props.credentialId}:${props.initialAttemptId ?? ''}`} {...props} />;
}
