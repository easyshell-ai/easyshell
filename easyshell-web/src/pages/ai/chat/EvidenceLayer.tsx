import { useCallback, useEffect, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { Button } from 'antd';
import { useTranslation } from 'react-i18next';
import DetailDrawer from '../../../components/common/DetailDrawer';
import { getEvidenceBlock, getSiteRecord, StaleBlockError, type BlockReference } from '../../../api/chatEvidence';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { useEvidenceLabels } from '../../../i18n/chatEvidence';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { EvidenceError, RecordFacts } from './EvidenceCards';
import { OpenEvidence, useEvidenceRead, type EvidenceSource } from './evidenceSource';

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

export function SharedIncident({ source }: {
  source: Extract<EvidenceSource, { incidentRef: string }>;
}) {
  const { t } = useTranslation();
  const load = useCallback((signal: AbortSignal) => getSiteRecord(source.incidentRef, signal), [source.incidentRef]);
  const { data, loading, reload } = useEvidenceRead(load);
  if (loading) return <span role="status">{t('common.loading')}</span>;
  if (!data) return <EvidenceError retry={reload} />;
  return <RecordFacts record={data} zone={source.zone} />;
}

// Keep the drawer above the transcript: a live row may be replaced by its persisted message while reading.
export default function EvidenceLayer({ children, view }: {
  children: ReactNode; view?: number;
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
        : <SharedIncident source={current} />)}
    </DetailDrawer>
  </OpenEvidence.Provider>;
}
