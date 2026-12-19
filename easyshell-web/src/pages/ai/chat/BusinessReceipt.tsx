import { useContext, useEffect, useId, useRef, useState, useSyncExternalStore } from 'react';
import { ReloadOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getBusinessDraftReply, type DraftReply } from '../../../api/businessDrafts';
import { readFailure, type ReadFailure } from '../../../api/readFailure';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import translations from '../../../i18n/businessDrafts.json';
import investigations from '../../../i18n/investigationReceipt.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { opsPlanPath, opsSetupChatPath, scanEvidencePath } from '../../../router/paths';
import { securityScanChatPath } from '../../security/securityNavigation';
import { readReceipt, type Receipt, type ReceiptIdentity as Props } from './businessReceiptRead';
import { PlanMonitoring } from './PlanMonitoring';
import { ReceiptGuards, receiptGuards, retryDelays } from './receiptGuards';
import { SetupDiscovery } from './setupDiscovery';

function watchVisibility(listener: () => void) {
  document.addEventListener('visibilitychange', listener);
  return () => document.removeEventListener('visibilitychange', listener);
}

function pageVisible() {
  return !document.hidden && document.visibilityState !== 'hidden';
}

function pending({ status }: Pick<DraftReply, 'status'>) {
  return status === 'PENDING' || status === 'RUNNING';
}

/** A live watch uses only successful domain reads as its clock. Other reads have a finite retry budget. */
function replyReader(draftId: string, epoch: number, acceptanceOnly: boolean, publish: (reply?: DraftReply) => void) {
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
      const reply: DraftReply = acceptanceOnly ? { status: result.status, content: result.content } : result;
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

function PrivateReplies({ draftId, epoch, visible, label, receipt, acceptanceOnly = false }: {
  draftId: string; epoch: number; visible: boolean; label: string; receipt: Receipt; acceptanceOnly?: boolean;
}) {
  const [reply, setReply] = useState<DraftReply>();
  const [reader] = useState(() => replyReader(draftId, epoch, acceptanceOnly, setReply));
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
    const observer = new IntersectionObserver(entries => setInView(entries.at(-1)?.isIntersecting === true));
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
    <PrivateReplies acceptanceOnly receipt={receipt} draftId={draftId} epoch={actor.epoch} visible={visible} label={copy.privateReply} />
  </div>;
}

type Result = {
  revision: number;
  data?: Receipt;
  failure?: ReadFailure;
  links?: { session?: string; verifiedAt: Date };
};

type BoundProps = Props & { identity: string; visit: ReturnType<typeof receiptGuards> | null };

function useReceipt({ id, draftId, type, actor: { epoch, userId }, identity, visit }: BoundProps, visible: boolean) {
  const [guards] = useState(() => visit ?? receiptGuards(''));
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<Result | undefined>(() => {
    const stopped = guards.stopped(identity);
    return stopped && { revision: 0, failure: stopped };
  });
  const [reading, setReading] = useState(false);

  useEffect(() => {
    if (!visible) return;
    const guard = guards.forReceipt(identity);
    if (guard.stopped) return;
    let active: AbortController | undefined;
    let timer: number | undefined;
    const check = async () => {
      if (!pageVisible() || getSessionEpoch() !== epoch || active) return;
      const request = new AbortController();
      active = request;
      setReading(true);
      const current = () => !request.signal.aborted && getSessionEpoch() === epoch && pageVisible();
      try {
        const next = await readReceipt({ id, draftId, type, actor: { epoch, userId } }, guard.newest, request.signal);
        if (!current()) return;
        const delay = guard.accept(next);
        setResult({ revision, data: next, links: { session: next.session, verifiedAt: new Date() } });
        if (delay != null) timer = window.setTimeout(check, delay);
      } catch (error) {
        if (!current()) return;
        const failure = readFailure(error);
        const temporary = failure === 'temporary';
        setResult(previous => ({ revision, failure, links: temporary ? previous?.links : undefined }));
        const delay = guard.fail(failure);
        if (delay != null) timer = window.setTimeout(check, delay);
      } finally {
        active = undefined;
        if (current()) setReading(false);
      }
    };
    void check();
    return () => {
      active?.abort();
      window.clearTimeout(timer);
    };
  }, [id, draftId, type, userId, epoch, revision, visible, guards, identity]);

  const loading = result?.revision !== revision;
  const refresh = () => {
    guards.forReceipt(identity).refresh();
    setRevision(previous => previous + 1);
  };
  return { result, loading, busy: loading || reading, refresh };
}

export default function BusinessReceipt(props: Props) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const visit = useContext(ReceiptGuards);
  const { actor, type, draftId, id } = props;
  if (epoch !== actor.epoch) return null;
  const identity = JSON.stringify([epoch, actor.userId, type, draftId, id]);
  return <BoundReceipt key={`${visit?.scope}:${identity}`} {...props} identity={identity} visit={visit} />;
}

function BoundReceipt(props: BoundProps) {
  const { id, draftId, type, actor: { epoch } } = props;
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n.resolvedLanguage || i18n.language);
  const copy = translations[locale];
  const scan = type === 'SECURITY_SCAN';
  const hintId = useId();
  const { root, visible } = useReceiptVisibility();
  const { result, loading, busy, refresh } = useReceipt(props, visible);
  const data = result?.data;
  const links = result?.links;
  const session = links?.session;
  const setup = !scan && !loading && data?.session;
  const replies = data && !loading && <PrivateReplies key={result?.revision} receipt={data} draftId={draftId}
    epoch={epoch} visible={visible} label={copy.privateReply} acceptanceOnly={!scan} />;
  const discover = useContext(SetupDiscovery);
  const discovered = useRef(false);
  useEffect(() => {
    if (!setup || !discover || discovered.current || getSessionEpoch() !== epoch) return;
    discovered.current = true;
    discover(setup, epoch);
  }, [setup, discover, epoch]);

  return <div className="business-receipt" ref={root}>
    <div role="status" aria-atomic="true">
      <strong>#{id}</strong>
      {data && !scan && <> · {copy.planCreated}{!data.enabled && ` · ${t('aiOps.paused')}`}</>}
      {data?.status && (scan || data.setupIssue) && <> · {!scan && `${copy.originalSetup}: `}{t(data.status)}</>}
      {data?.enabled && !session && !data.setupIssue && <span className="chat-evidence-meta">{copy.noSetup}</span>}
      {!data && (result?.failure === 'temporary' ? <div className="chat-evidence-warning">
        <WarningOutlined aria-hidden /> {copy.receiptTemporary}
        {links && <div>{copy.lastVerified} <time dateTime={links.verifiedAt.toISOString()}>
          {links.verifiedAt.toLocaleString(locale)}
        </time></div>}
      </div> : loading ? ` · ${copy.checking}` : <div className="chat-evidence-warning">
        <WarningOutlined aria-hidden /> {result?.failure === 'denied' ? copy.receiptDenied
          : result?.failure === 'missing' ? copy.receiptMissing : copy.receiptFailed}
      </div>)}
    </div>
    {!scan && replies}
    {scan && data?.live && !data.uncertain && <span className="chat-evidence-meta">{investigations[locale].independent}</span>}
    <div className="business-draft-actions">
      {!scan && session && <a className="business-setup-link" href={opsSetupChatPath(session, id)}>
        {data?.enabled && !data.setupIssue ? copy.continueInChat : t('aiOps.initializationSession')}<RightOutlined aria-hidden />
      </a>}
      {links && <a href={scan ? scanEvidencePath(id) : opsPlanPath(id)}>
        {scan ? investigations[locale].view : t('aiOps.openPlan')}<RightOutlined aria-hidden />
      </a>}
      {scan && session && <a href={securityScanChatPath(session)} aria-describedby={data ? hintId : undefined}>
        {t(data?.waiting ? 'security.invest.detail.handleWaitingCta' : 'security.invest.detail.openChat')}<RightOutlined aria-hidden />
      </a>}
      {(scan || result?.failure) && <button type="button" aria-busy={busy} aria-disabled={busy} onClick={() => { if (!busy) refresh(); }}>
        <ReloadOutlined aria-hidden /> {t(busy ? 'common.loading' : scan ? 'common.refresh' : 'common.retry')}
      </button>}
    </div>
    {data && !scan && <PlanMonitoring monitoring={data.monitoring} />}
    {scan && data?.session && <span className="chat-evidence-meta" id={hintId}>{copy.sessionHint}</span>}
    {scan && replies}
  </div>;
}
