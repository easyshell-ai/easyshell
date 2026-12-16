import { useEffect, useId, useRef, useState } from 'react';
import { ReloadOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getOpsPlan } from '../../../api/aiOps';
import type { BusinessDraft } from '../../../api/businessDrafts';
import { scanEvidencePath } from '../../../api/chatEvidence';
import { getSessionEpoch } from '../../../api/request';
import { getSecurityScan } from '../../../api/security';
import type { VerifiedSession } from '../../../contexts/verifiedSession';
import translations from '../../../i18n/businessDrafts.json';
import investigations from '../../../i18n/investigationReceipt.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { opsPlanPath, opsSetupChatPath } from '../../../router/paths';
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
};
type Props = { id: number; type: BusinessDraft['type']; actor: VerifiedSession };
const setupStates = new Set(['PENDING', 'QUEUED', 'INITIALIZING', 'STARTING', 'RUNNING', 'WAITING']);
const scanStates = new Set(['PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED']);

/** Project only status and the exact domain-owned session. No chat, policy, approval or launch hooks here. */
async function readReceipt(type: Props['type'], id: number, userId: number): Promise<Receipt> {
  if (type === 'OPS_PLAN') {
    const { code, data } = await getOpsPlan(id);
    if (code !== 200 || data?.id !== id || data.actorId !== userId || typeof data.enabled !== 'boolean') {
      throw new Error('Plan unavailable');
    }
    const state = data.configuration?.status ?? data.status;
    const session = data.configuration?.sessionId || data.initializationSessionId;
    const status = state && (setupStates.has(state) || ['COMPLETED', 'CANCELLED', 'FAILED', 'INTERRUPTED'].includes(state))
      ? `aiOps.status.${state}` : undefined;
    return {
      status, version: data.version, enabled: data.enabled,
      live: data.enabled && setupStates.has(state ?? ''), waiting: state === 'WAITING',
      session: typeof session === 'string' && /^ops_config_[\w-]{1,64}$/.test(session)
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
    status: state.labelKey, version: data.version, live: !state.isTerminal, waiting: data.status === 'WAITING',
    session: data.status !== 'PENDING' && typeof data.aiSessionId === 'string' && /^[\w-]{1,64}$/.test(data.aiSessionId)
      ? securityScanChatPath(data.aiSessionId) : undefined,
  };
}

export default function BusinessReceipt({ id, type, actor: { epoch, userId } }: Props) {
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n.resolvedLanguage || i18n.language);
  const copy = translations[locale];
  const scan = type === 'SECURITY_SCAN';
  const hintId = useId();
  const root = useRef<HTMLDivElement>(null);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<{ revision: number; data?: Receipt }>();
  const newest = useRef<number | null>(null);
  const data = result?.data;
  const loading = result?.revision !== revision;

  useEffect(() => {
    let disposed = false;
    let pending = false;
    let timer: number | undefined;
    let visible = true;
    const current = () => !disposed && getSessionEpoch() === epoch;
    const check = async () => {
      if (!current() || pending || document.hidden || !visible) return;
      window.clearTimeout(timer);
      pending = true;
      try {
        const next = await readReceipt(type, id, userId);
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
      } finally {
        pending = false;
      }
    };
    const resume = () => { if (!document.hidden) void check(); };
    const observer = typeof IntersectionObserver === 'undefined' ? null : new IntersectionObserver(([entry]) => {
      const resumed = !visible && entry.isIntersecting;
      visible = entry.isIntersecting;
      if (resumed) void check();
    });
    if (root.current) observer?.observe(root.current);
    document.addEventListener('visibilitychange', resume);
    void check();
    return () => {
      disposed = true;
      observer?.disconnect();
      document.removeEventListener('visibilitychange', resume);
      window.clearTimeout(timer);
    };
  }, [id, type, userId, epoch, revision]);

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
  </div>;
}
