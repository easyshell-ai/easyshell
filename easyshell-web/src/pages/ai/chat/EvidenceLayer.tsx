import { useCallback, useContext, useEffect, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { Button } from 'antd';
import { CommentOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import DetailDrawer from '../../../components/common/DetailDrawer';
import { getEvidenceBlock, getSiteRecord, incidentForSession, StaleBlockError, type BlockReference } from '../../../api/chatEvidence';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useEvidenceLabels } from '../../../i18n/chatEvidence';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { EvidenceError, RecordFacts } from './EvidenceCards';
import { OpenEvidence, useEvidenceRead, type EvidenceSource } from './evidenceSource';
import IncidentReview, { type ReviewOptions } from './IncidentReview';

function BlockReader({ block }: { block: BlockReference }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const [cursor, setCursor] = useState<string>();
  const load = useCallback((signal: AbortSignal) => getEvidenceBlock(block, cursor, signal), [block, cursor]);
  const { data, loading, reload, cause } = useEvidenceRead(load);
  if (loading) return <span role="status">{t('common.loading')}</span>;
  if (!data) return <EvidenceError retry={reload} stale={cause instanceof StaleBlockError} />;
  return <section className="es-detail-section">
    <h3 className="es-detail-heading">{typeof data.title === 'string' && maskChatSecrets(data.title)}</h3>
    <div className="es-detail-meta">
      {typeof data.source === 'string' && <span>{maskChatSecrets(data.source)}</span>}
      <span>{labels.version} {maskChatSecrets(String(data.revision ?? labels.unknown))}</span>
      {!data.complete && <span>{labels.excerpt}</span>}
    </div>
    <pre className="es-detail-code" tabIndex={0}>{maskChatSecrets(data.content)}</pre>
    {data.nextCursor && data.nextCursor !== cursor && <Button onClick={() => setCursor(data.nextCursor || undefined)}>
      {labels.continue}
    </Button>}
  </section>;
}

function OriginalIncident({ sessionId, review }: { sessionId: string; review?: ReviewOptions }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const [page, setPage] = useState(1);
  const load = useCallback((signal: AbortSignal) => incidentForSession(sessionId, page, signal), [sessionId, page]);
  const { data, loading, reload } = useEvidenceRead(load);
  if (loading) return <span role="status">{t('common.loading')}</span>;
  if (data?.next) return <Button onClick={() => setPage(page + 1)}>{labels.older}</Button>;
  if (!data?.incidentRef) return <EvidenceError retry={reload} />;
  return <SharedIncident source={{ incidentRef: data.incidentRef, reviewSessionId: sessionId }} review={review} />;
}

export function SharedIncident({ source, review }: {
  source: Extract<EvidenceSource, { incidentRef: string }>;
  review?: ReviewOptions;
}) {
  const { t } = useTranslation();
  const load = useCallback((signal: AbortSignal) => getSiteRecord(source.incidentRef, signal), [source.incidentRef]);
  const { data, loading, reload } = useEvidenceRead(load);
  if (loading) return <span role="status">{t('common.loading')}</span>;
  if (!data) return <EvidenceError retry={reload} />;
  return <>
    <RecordFacts record={data} zone={source.zone} />
    {review && <EvidenceLayer>
      <IncidentReview key={data.ref} {...review} incidentRef={data.ref} sessionId={source.reviewSessionId} />
    </EvidenceLayer>}
  </>;
}

export function ReviewButton({ source }: { source: Exclude<EvidenceSource, { block: BlockReference }> }) {
  const open = useContext(OpenEvidence);
  const labels = useEvidenceLabels();
  return <Button icon={<CommentOutlined aria-hidden />} aria-haspopup="dialog" className="chat-review-trigger"
    onClick={event => open?.(source, event.currentTarget)}>{labels.ask}</Button>;
}

// Keep the drawer above the transcript: a live row may be replaced by its persisted message while reading.
export default function EvidenceLayer({ children, review, view }: {
  children: ReactNode; review?: ReviewOptions; view?: number;
}) {
  const labels = useEvidenceLabels();
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const opener = useRef<HTMLElement | null>(null);
  const [selection, setSelection] = useState<{ epoch: number; view?: number; source: EvidenceSource }>();
  const open = useCallback((source: EvidenceSource, trigger: HTMLElement) => {
    opener.current = trigger;
    setSelection({ epoch, view, source });
  }, [epoch, view]);
  const current = selection?.epoch === epoch && selection.view === view ? selection.source : null;
  useEffect(() => {
    if (current) return;
    const trigger = opener.current;
    opener.current = null;
    // Escape during entry can destroy the portal before Ant runs its focus-return callback.
    if (!selection && trigger?.isConnected && document.activeElement === document.body) {
      trigger.focus({ preventScroll: true });
    }
  }, [current, selection]);
  return <OpenEvidence.Provider value={open}>
    {children}
    <DetailDrawer open={!!current} title={labels.sources} onClose={() => setSelection(undefined)}>
      {current && ('block' in current ? <BlockReader block={current.block} />
        : 'originalSession' in current ? <OriginalIncident sessionId={current.originalSession} review={review} />
          : <SharedIncident source={current} review={review} />)}
    </DetailDrawer>
  </OpenEvidence.Provider>;
}
