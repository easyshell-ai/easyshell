import { useEffect, useId, useRef, useState, useSyncExternalStore } from 'react';
import { ReloadOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getOpsPlanSubmission } from '../../../api/aiOps';
import { getBusinessDraftReply, type BusinessDraft, type DraftReply } from '../../../api/businessDrafts';
import { getSessionEpoch } from '../../../api/request';
import { getSecurityScan } from '../../../api/security';
import type { VerifiedSession } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import investigations from '../../../i18n/investigationReceipt.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { opsPlanPath, opsSetupChatPath, scanEvidencePath } from '../../../router/paths';
import { resolveScanStatusPresentation } from '../../security/scanStatus';
import { securityScanChatPath } from '../../security/securityNavigation';

type Receipt = {
  status?: string;
  enabled?: boolean;
  version?: number | null;
  live: boolean;
  waiting: boolean;
  uncertain?: boolean;
  session?: string;
  runId?: string | null;
  cancelled?: boolean;
};
type Props = { id: number; draftId: string; type: BusinessDraft['type']; actor: VerifiedSession };
const setupStates = new Set(['PENDING', 'QUEUED', 'INITIALIZING', 'STARTING', 'RUNNING', 'WAITING']);
const scanStates = new Set(['PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED']);

/** Project only status and the exact domain-owned session. No chat, policy, approval or launch hooks here. */
async function readReceipt(type: Props['type'], id: number, draftId: string, userId: number): Promise<Receipt> {
  if (type === 'OPS_PLAN') {
    const { code, data } = await getOpsPlanSubmission(draftId);
    if (code !== 200 || data?.id !== id || data.actorId !== userId || typeof data.enabled !== 'boolean') {
      throw new Error('Plan unavailable');
    }
    // Older responses could contain a later setup, even for the same plan version.
    if (data.submittedVersion == null) return { enabled: data.enabled, version: data.version, live: false, waiting: false };
    const session = data.configuration?.sessionId;
    if (!Number.isSafeInteger(data.submittedVersion) || data.submittedVersion < 1
      || data.version == null || data.submittedVersion > data.version
      || (data.initializationSessionId != null && data.initializationSessionId !== session)) {
      throw new Error('Plan receipt mismatch');
    }
    const state = data.configuration?.status;
    const status = state && (setupStates.has(state) || ['COMPLETED', 'CANCELLED', 'FAILED', 'INTERRUPTED', 'UNKNOWN'].includes(state))
      ? `aiOps.status.${state}` : undefined;
    return {
      status, version: data.version, enabled: data.enabled, runId: data.configuration?.runId,
      live: data.enabled && setupStates.has(state ?? ''), waiting: state === 'WAITING',
      session: typeof session === 'string' && /^[\w-]{1,64}$/.test(session)
        ? opsSetupChatPath(session, id) : undefined,
    };
  }
  if (type !== 'SECURITY_SCAN') throw new Error('Invalid receipt type');
  const { code, data } = await getSecurityScan(id);
  if (code !== 200 || data?.id !== id || data.actorUserId !== userId || data.scanType !== 'MANUAL'
    || !scanStates.has(data.status)) throw new Error('Investigation unavailable');
  const state = resolveScanStatusPresentation(data);
  if (state.key === 'UNKNOWN') {
    return { status: state.labelKey, version: data.version, live: true, waiting: false, uncertain: true };
  }
  return {
    status: state.labelKey, version: data.version, live: !state.isTerminal, waiting: data.status === 'WAITING', runId: data.aiRunId,
    session: data.status !== 'PENDING' && typeof data.aiSessionId === 'string' && /^[\w-]{1,64}$/.test(data.aiSessionId)
      ? securityScanChatPath(data.aiSessionId) : undefined,
  };
}

function watchVisibility(listener: () => void) {
  document.addEventListener('visibilitychange', listener);
  return () => document.removeEventListener('visibilitychange', listener);
}

function pageVisible() {
  return !document.hidden && document.visibilityState !== 'hidden';
}

const retryDelays = [2000, 4000, 8000, 15000, 30000];

function pending({ status }: Pick<DraftReply, 'status'>) {
  return status === 'PENDING' || status === 'RUNNING';
}

/** A live watch uses only successful domain reads as its clock. Other reads have a finite retry budget. */
function replyReader(draftId: string, epoch: number, publish: (reply?: DraftReply) => void) {
  let last: Receipt | undefined;
  let attempts = 0;
  let mode: 'retry' | 'watch' | 'done' = 'retry';
  let active: AbortController | undefined;
  let timer: number | undefined;
  const pause = () => {
    active?.abort();
    active = undefined;
    window.clearTimeout(timer);
    timer = undefined;
  };
  const check = async () => {
    timer = undefined;
    if (!pageVisible() || getSessionEpoch() !== epoch || active || mode === 'done') return;
    if (mode === 'retry') {
      if (attempts > retryDelays.length) return;
      attempts++;
    }
    const controller = new AbortController();
    active = controller;
    const current = () => !controller.signal.aborted && pageVisible() && getSessionEpoch() === epoch;
    try {
      const result = await getBusinessDraftReply(draftId, controller.signal);
      if (!current()) return;
      const reply: DraftReply = last?.cancelled ? { status: result.status, content: result.content } : result;
      publish(reply);
      if (reply.watching && last?.live) {
        mode = 'watch';
      } else if (pending(reply) || reply.updates?.some(pending) || reply.watching) {
        if (mode === 'watch') attempts = 1;
        mode = 'retry';
        const delay = retryDelays[attempts - 1];
        if (delay != null) timer = window.setTimeout(check, delay);
      } else {
        mode = 'done';
      }
    } catch {
      if (current()) {
        publish();
        mode = 'done';
      }
    } finally {
      if (active === controller) active = undefined;
    }
  };
  const observe = (next: Receipt) => {
    if (!last || last.status !== next.status || last.live !== next.live || last.version !== next.version
      || last.runId !== next.runId || last.enabled !== next.enabled || last.session !== next.session) {
      pause();
      attempts = 0;
      mode = 'retry';
    }
    last = next;
    if (timer == null) void check();
  };
  return { observe, pause };
}

function PrivateReplies({ draftId, epoch, visible, label, receipt }: {
  draftId: string; epoch: number; visible: boolean; label: string; receipt: Receipt;
}) {
  const [reply, setReply] = useState<DraftReply>();
  const [reader] = useState(() => replyReader(draftId, epoch, setReply));
  useEffect(() => {
    if (visible) return reader.pause;
  }, [reader, visible]);
  // A discarded draft is terminal. Live receipts resume only on a fresh domain snapshot.
  const snapshot = receipt.cancelled && !visible ? undefined : receipt;
  useEffect(() => { if (snapshot) reader.observe(snapshot); }, [reader, snapshot]);

  if (!reply) return null;
  const entries = [{ id: 'acceptance', content: reply.content }, ...(reply.updates ?? [])];
  return entries.map(({ id, content }) => content && <div key={id}>
    <span className="chat-evidence-meta">{label}</span>
    <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{content}</div>
  </div>);
}

function useReceiptVisibility() {
  const root = useRef<HTMLDivElement>(null);
  const [inView, setInView] = useState(() => typeof IntersectionObserver === 'undefined');
  const visible = useSyncExternalStore(watchVisibility, pageVisible) && inView;
  useEffect(() => {
    if (!root.current || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(([entry]) => setInView(entry.isIntersecting));
    observer.observe(root.current);
    return () => observer.disconnect();
  }, []);
  return { root, visible };
}

export function CancelledReceipt({ draftId, actor, refresh }: Pick<Props, 'draftId' | 'actor'> & { refresh: () => void }) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
  const { root, visible } = useReceiptVisibility();
  const [receipt] = useState<Receipt>({ live: false, waiting: false, cancelled: true });
  return <div className="business-receipt" ref={root}>
    <div className="business-draft-actions">
      <span role="status">{copy.discarded}</span>
      <button type="button" onClick={refresh}><ReloadOutlined aria-hidden /> {t('common.refresh')}</button>
    </div>
    <PrivateReplies receipt={receipt} draftId={draftId} epoch={actor.epoch} visible={visible} label={copy.privateReply} />
  </div>;
}

export default function BusinessReceipt({ id, draftId, type, actor: { epoch, userId } }: Props) {
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n.resolvedLanguage || i18n.language);
  const copy = translations[locale];
  const scan = type === 'SECURITY_SCAN';
  const hintId = useId();
  const { root, visible } = useReceiptVisibility();
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<{ revision: number; data?: Receipt }>();
  const newest = useRef<number | null>(null);
  const data = result?.data;
  const loading = result?.revision !== revision;

  useEffect(() => {
    if (!visible) return;
    let disposed = false;
    let timer: number | undefined;
    const current = () => !disposed && pageVisible() && getSessionEpoch() === epoch;
    const check = async () => {
      if (!current()) return;
      try {
        const next = await readReceipt(type, id, draftId, userId);
        if (!current()) return;
        if ((next.version != null && (!Number.isSafeInteger(next.version) || next.version < 0))
          || (newest.current != null && (next.version == null || next.version < newest.current))) {
          throw new Error('Stale receipt');
        }
        newest.current = next.version ?? null;
        setResult({ revision, data: next });
        if (next.live) timer = window.setTimeout(check, 5000);
      } catch {
        if (current()) setResult({ revision });
      }
    };
    void check();
    return () => {
      disposed = true;
      window.clearTimeout(timer);
    };
  }, [id, draftId, type, userId, epoch, revision, visible]);

  return <div className="business-receipt" ref={root}>
    <div role="status" aria-atomic="true">
      <strong>#{id}</strong>
      {data && !scan && <> · {t(data.enabled ? 'common.enabled' : 'aiOps.paused')}</>}
      {data?.status && <> · {!scan && `${t('aiOps.setupProgress')}: `}{t(data.status)}</>}
      {!data && (loading ? ` · ${copy.checking}` : <span className="chat-evidence-warning">
        <WarningOutlined aria-hidden /> {copy.receiptFailed}
      </span>)}
    </div>
    {scan && data?.live && !data.uncertain && <span className="chat-evidence-meta">{investigations[locale].independent}</span>}
    <div className="business-draft-actions">
      {data && <a href={scan ? scanEvidencePath(id) : opsPlanPath(id)}>
        {scan ? investigations[locale].view : t('aiOps.openPlan')}<RightOutlined aria-hidden />
      </a>}
      {data?.session && <a href={data.session} aria-describedby={hintId}>
        {scan ? t(data.waiting ? 'security.invest.detail.handleWaitingCta' : 'security.invest.detail.openChat')
          : t(data.waiting ? 'aiOps.continueSetup' : 'aiOps.initializationSession')}<RightOutlined aria-hidden />
      </a>}
      <button type="button" aria-busy={loading} aria-disabled={loading}
        onClick={() => { if (!loading) setRevision(previous => previous + 1); }}>
        <ReloadOutlined aria-hidden /> {t(loading ? 'common.loading' : 'common.refresh')}
      </button>
    </div>
    {data?.session && <span className="chat-evidence-meta" id={hintId}>{copy.sessionHint}</span>}
    {data && !loading && <PrivateReplies key={revision} receipt={data} draftId={draftId} epoch={epoch}
      visible={visible} label={copy.privateReply} />}
  </div>;
}
