import { useEffect, useId, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import { ReloadOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSiteRecord, scanEvidencePath, type SiteRecord } from '../../../api/chatEvidence';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import { stopSecurityScan, type SecurityScanStatus } from '../../../api/security';
import { useEvidenceLabels } from '../../../i18n/chatEvidence';
import translations from '../../../i18n/investigationReceipt.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { occurrenceInstant, viewerZone, zoneTime } from '../../../utils/timeZone';
import { isTerminalScanStatus } from '../../security/scanStatus';
import './chat-evidence.css';
import './investigation-receipt.css';

type Action = { domain?: string; status?: string; ref?: string; canStop?: boolean; coverage?: string };
type Status = SecurityScanStatus | 'UNKNOWN';
type Copy = typeof translations['en-US'];
type Progress = {
  status: Status;
  coverage: 'COMPLETE' | 'PARTIAL';
  targets?: number | null;
  receipts?: string;
  version?: number;
  asOf?: string;
};
type StopState = 'idle' | 'sending' | 'requested' | 'uncertain' | 'denied';
export type InvestigationProgress = Progress & {
  ref: string;
  epoch: number;
  stale: boolean;
  stop: Exclude<StopState, 'sending'>;
};
type ReceiptUpdates = {
  progress?: InvestigationProgress;
  onProgress?: (next: InvestigationProgress) => void;
};

const lifecycle: ReadonlySet<string> = new Set<SecurityScanStatus>([
  'PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED',
]);

function isStatus(status: unknown): status is Status {
  return status === 'UNKNOWN' || (typeof status === 'string' && lifecycle.has(status));
}

function active(status: Status) {
  return status === 'RUNNING' || status === 'WAITING' || status === 'PENDING';
}

function terminal(status: Status) {
  return status !== 'UNKNOWN' && isTerminalScanStatus(status);
}

function readProgress(record: SiteRecord, ref: string): Progress {
  const { status, coverage, targetCount: targets, targetsWithSuccessfulReceipt: exact,
    minimumTargetsWithSuccessfulReceipt: minimum, version, asOf } = record;
  if (record.ref !== ref || record.domain !== 'SECURITY_SCAN' || !isStatus(status)
    || (coverage !== 'COMPLETE' && coverage !== 'PARTIAL')
    || typeof version === 'string' || [targets, exact, minimum, version].some(n => n != null && (!Number.isSafeInteger(n) || n < 0))
    || (minimum != null && (exact != null || coverage !== 'PARTIAL'))
    || (targets != null && (exact ?? minimum ?? 0) > targets)
    || (asOf != null && (typeof asOf !== 'string' || !occurrenceInstant(asOf)))) {
    throw new Error('Invalid investigation record');
  }
  return {
    status, coverage, targets, version, asOf,
    receipts: exact != null ? String(exact) : minimum != null ? `≥ ${minimum}` : undefined,
  };
}

function watchVisibility(listener: () => void) {
  document.addEventListener('visibilitychange', listener);
  return () => document.removeEventListener('visibilitychange', listener);
}

function pageVisible() {
  return !document.hidden && document.visibilityState !== 'hidden';
}

function StopControl({ id, titleId, copy, onConfirm }: {
  id: number; titleId: string; copy: Copy; onConfirm: () => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const panel = useId();
  const cancel = () => {
    setOpen(false);
    trigger.current?.focus({ preventScroll: true });
  };
  return <>
    <button className="investigation-stop" type="button" ref={trigger} aria-expanded={open}
      aria-controls={panel} aria-describedby={titleId} onClick={() => setOpen(!open)}>{copy.stop}</button>
    <div id={panel} hidden={!open} className="investigation-confirm" role="group"
      aria-labelledby={`${panel}-title`} aria-describedby={`${panel}-impact`}
      onKeyDown={event => {
        if (event.key === 'Escape') {
          event.stopPropagation();
          cancel();
        }
      }}>
      {open && <>
        <strong id={`${panel}-title`}>{copy.confirm.replace('{id}', String(id))}</strong>
        <div id={`${panel}-impact`}>{copy.impact}</div>
        <div className="investigation-actions">
          <button type="button" autoFocus onClick={cancel}>{t('common.cancel')}</button>
          <button type="button" className="investigation-stop" onClick={onConfirm}>{copy.confirmStop}</button>
        </div>
      </>}
    </div>
  </>;
}

function ScanReceipt({ initial, id, href, canStop, epoch, copy, progress: saved, onProgress }: ReceiptUpdates & {
  initial: Progress; id: number; href: string; canStop: boolean; epoch: number; copy: Copy;
}) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const ref = `security_scan:${id}`;
  const titleId = useId();
  const card = useRef<HTMLElement>(null);
  const refreshButton = useRef<HTMLButtonElement>(null);
  const stopping = useRef(false);
  const [inView, setInView] = useState(() => typeof IntersectionObserver === 'undefined');
  const visible = useSyncExternalStore(watchVisibility, pageVisible);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState(() => {
    const prior = saved?.ref === ref && saved.epoch === epoch && (!terminal(initial.status) || terminal(saved.status))
      ? saved : undefined;
    return { progress: prior ?? initial, revision: 0, stale: prior?.stale ?? false, stop: (prior?.stop ?? 'idle') as StopState };
  });
  const published = useRef(result);
  const { progress, stale, stop } = result;
  const { status, coverage, targets, receipts, asOf } = progress;
  const manual = revision !== result.revision;
  const live = !terminal(status);
  const poll = live && !stale && stop !== 'uncertain';
  const enabled = visible && stop !== 'sending' && (manual || (inView && poll));
  const waitForStop = stop === 'requested' && !manual;

  // Publish only committed facts. Restoring a collapsed receipt must not replay an in-flight stop.
  useLayoutEffect(() => {
    if (published.current === result || epoch !== getSessionEpoch()) return;
    published.current = result;
    onProgress?.({ ...progress, ref, epoch, stale, stop: stop === 'sending' ? 'uncertain' : stop });
  }, [epoch, onProgress, progress, ref, result, stale, stop]);

  // EvidenceCards mounts receipts only inside its expanded disclosure.
  useEffect(() => {
    if (!card.current || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(([entry]) => setInView(entry.isIntersecting));
    observer.observe(card.current);
    return () => observer.disconnect();
  }, []);

  useEffect(() => () => { stopping.current = false; }, []);

  useEffect(() => {
    if (!enabled) return;
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && !stopping.current && pageVisible() && getSessionEpoch() === epoch;
    let timer: number;
    const check = async () => {
      if (!current()) return;
      try {
        const next = readProgress(await getSiteRecord(ref, controller.signal), ref);
        if (!current()) return;
        setResult(previous => {
          const last = previous.progress;
          if ((terminal(last.status) && !terminal(next.status))
            || (last.version != null && (next.version == null || next.version < last.version))
            || (last.asOf && next.asOf && Date.parse(next.asOf) < Date.parse(last.asOf))) {
            return { ...previous, revision, stale: true };
          }
          const stop = terminal(next.status) || previous.stop === 'uncertain' ? 'idle' : previous.stop;
          return { progress: next, revision, stale: false, stop };
        });
        if (!terminal(next.status)) timer = window.setTimeout(check, 5000);
      } catch {
        if (current()) setResult(previous => ({ ...previous, revision, stale: true }));
      }
    };
    if (waitForStop) timer = window.setTimeout(check, 5000);
    else void check();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [enabled, epoch, ref, revision, waitForStop]);

  // A shared record can retire a stop control, never grant one to another viewer.
  const eligible = canStop && active(status) && !stale && !manual && stop === 'idle';
  const confirmStop = async () => {
    if (!eligible || stopping.current || !pageVisible() || getSessionEpoch() !== epoch) return;
    stopping.current = true;
    refreshButton.current?.focus({ preventScroll: true });
    setResult(previous => ({ ...previous, stop: 'sending' }));
    try {
      const { code, data } = await stopSecurityScan(id);
      if (!stopping.current || getSessionEpoch() !== epoch) return;
      if (code === 401 || code === 403) {
        setResult(previous => ({ ...previous, stop: 'denied' }));
        return;
      }
      if (code !== 200 || data?.id !== id || !lifecycle.has(data.status)
        || (data.version != null && (!Number.isSafeInteger(data.version) || data.version < (progress.version ?? 0)))) {
        throw new Error('Unconfirmed investigation stop');
      }
      setResult(previous => ({
        ...previous, stop: terminal(data.status) ? 'idle' : 'requested',
        progress: { status: data.status, coverage, version: data.version ?? progress.version },
      }));
    } catch {
      if (stopping.current && getSessionEpoch() === epoch) setResult(previous => ({ ...previous, stop: 'uncertain' }));
    } finally {
      stopping.current = false;
    }
  };

  return <section className="chat-evidence-card investigation-receipt" ref={card}>
    <div role="status" aria-atomic="true">
      <strong id={titleId}>{copy.title} <bdi>#{id}</bdi></strong> · {copy.states[status]}
      {(targets != null || receipts != null) && <dl className="chat-evidence-scope">
        {targets != null && <div><dt>{labels.targets}</dt><dd>{targets}</dd></div>}
        {receipts != null && <div><dt>{labels.receipts}</dt><dd>{receipts}</dd></div>}
      </dl>}
      {coverage === 'PARTIAL' && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {labels.partial}</div>}
      {stop !== 'idle' && <div>{copy[stop]}</div>}
      {stale && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {copy.stale}</div>}
    </div>
    {asOf && <span className="chat-evidence-meta">{labels.asOf} <time dateTime={asOf}>{zoneTime(asOf, viewerZone())}</time></span>}
    {live && <span className="chat-evidence-meta">{status === 'UNKNOWN' ? copy.verify : copy.independent}</span>}
    <div className="investigation-actions">
      <a href={href} aria-describedby={titleId}>{copy.view}<RightOutlined aria-hidden /></a>
      <button ref={refreshButton} type="button" aria-describedby={titleId} aria-busy={manual} aria-disabled={manual || stop === 'sending'}
        onClick={() => { if (!manual && !stopping.current) setRevision(n => n + 1); }}>
        <ReloadOutlined aria-hidden />{manual ? t('common.loading') : t('common.refresh')}
      </button>
      {eligible && <StopControl id={id} titleId={titleId} copy={copy} onConfirm={confirmStop} />}
    </div>
  </section>;
}

export default function InvestigationReceipt({ value, progress, onProgress }: { value: Action } & ReceiptUpdates) {
  const { t, i18n } = useTranslation();
  const labels = useEvidenceLabels();
  const copy: Copy = translations[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const [epoch] = useState(getSessionEpoch);
  const currentEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  if (currentEpoch !== epoch || value?.domain !== 'SECURITY_SCAN') return <span>{labels.unavailable}</span>;
  const { ref, status, coverage } = value;
  if (status === 'UNKNOWN' && ref == null) return <section className="chat-evidence-card investigation-receipt">
    <div role="status" aria-atomic="true"><strong>{copy.title}</strong> · {copy.states.UNKNOWN}
      <div>{copy.verify}</div>
      {coverage === 'PARTIAL' && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {labels.partial}</div>}
    </div>
    <div className="investigation-actions"><a href="/security">{t('security.title')}<RightOutlined aria-hidden /></a></div>
  </section>;
  const scanId = typeof ref === 'string' && ref.startsWith('security_scan:') ? ref.slice('security_scan:'.length) : undefined;
  const href = scanEvidencePath(scanId);
  if (!href || !isStatus(status) || (coverage !== 'COMPLETE' && coverage !== 'PARTIAL')) return <span>{labels.unavailable}</span>;
  const canStop = value.canStop === true && active(status);
  return <ScanReceipt key={`${ref}:${status}:${coverage}:${canStop}`} initial={{ status, coverage }}
    id={Number(scanId)} href={href} canStop={canStop} epoch={epoch} copy={copy} progress={progress} onProgress={onProgress} />;
}
