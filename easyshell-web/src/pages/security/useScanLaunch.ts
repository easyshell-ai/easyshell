import { useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { BusinessFormProps } from '../../api/businessDrafts';
import { getSessionEpoch } from '../../api/request';
import {
  createSecurityScan,
  getSecurityScan,
  getSecurityScanBySubmission,
  startSecurityScan,
  type SecurityScan,
  type SecurityScanFields,
} from '../../api/security';
import type { VerifiedSession } from '../../contexts/verifiedSession';
import { normalizeLanguage } from '../../i18n/localeResources';
import translations from '../../i18n/scanLaunch.json';
import { businessErrorCode } from '../../i18n/visibleError';
import { useSubmissionKey } from '../../hooks/useSubmissionKey';

interface LaunchOptions {
  session: VerifiedSession;
  card?: BusinessFormProps;
  onLaunched?: (scan: SecurityScan) => void;
}

type Outcome =
  | { kind: 'unconfirmed' }
  | { kind: 'accepted' }
  | { kind: 'recovery'; scan: SecurityScan; unknown: boolean; error?: string };

function started(scan: SecurityScan) {
  if (scan.launchState) return scan.launchState === 'STARTED' || scan.launchState === 'SUBMITTED';
  return ['RUNNING', 'WAITING', 'COMPLETED'].includes(scan.status);
}

export function useScanLaunch({ session, card, onLaunched }: LaunchOptions) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const submission = useSubmissionKey('scan', session.userId, card?.draft.id);
  const { key } = submission;
  const [result, setOutcome] = useState<Outcome | null>(null);
  const outcome: Outcome | null = result ?? (submission.pending ? { kind: 'unconfirmed' } : null);
  const [error, setError] = useState<{ title: string; detail?: string; field?: string } | null>(null);
  const [stage, setStage] = useState<string>();
  const open = useRef(true);
  const busy = useRef(false);
  const isCurrent = () => open.current && getSessionEpoch() === session.epoch;

  useLayoutEffect(() => {
    open.current = true;
    return () => { open.current = false; };
  }, []);

  function failure(message: string) {
    if (message.includes('SESSION_ALREADY_SCANNING')) return t('security.scan.errors.sessionAlreadyScanning');
    if (message.includes('IDEMPOTENCY_CONFLICT')) return t('security.scan.errors.idempotencyConflict');
    const target = /TARGET_NOT_(ACTIVE|CONNECTED):?\s*(\S*)/.exec(message);
    if (!target) return message;
    const agentId = target[2];
    if (!agentId) return t('security.scan.errors.targetNotActiveGeneric');
    return target[1] === 'ACTIVE'
      ? t('security.scan.errors.targetNotActive', { agentId })
      : t('security.scan.errors.targetNotConnected', { agentId });
  }

  function finish(scan: SecurityScan, unknown = false, detail?: string) {
    if (!isCurrent()) return;
    const uncertain = scan.launchState === 'UNKNOWN' || unknown && !started(scan);
    if (card || !uncertain) submission.clear();
    if (card) {
      setOutcome({ kind: 'accepted' });
      card.onAccepted(scan.id);
    } else if (started(scan) && owned(scan)) {
      setOutcome({ kind: 'accepted' });
      onLaunched?.(scan);
    } else {
      setOutcome({ kind: 'recovery', scan, unknown: uncertain, error: detail });
    }
  }

  function owned(scan: SecurityScan) {
    return scan.scanType === 'MANUAL' && scan.actorUserId === session.userId
      && typeof scan.aiSessionId === 'string' && /^[\w-]{1,64}$/.test(scan.aiSessionId)
      && Number.isSafeInteger(scan.id) && scan.id > 0;
  }

  async function lookup() {
    setStage(t('security.invest.launch.recovery.recheckStatus'));
    const response = await getSecurityScanBySubmission(key).catch(() => null);
    if (!isCurrent()) return;
    if (response?.code === 200 && response.data && owned(response.data)) {
      // Even a recovered NOT_STARTED record is a receipt, not a start request.
      finish(response.data);
    } else if (!submission.pending) {
      setOutcome({ kind: 'unconfirmed' });
    }
  }

  async function refresh(scan: SecurityScan, unknown: boolean, detail?: string) {
    const response = await getSecurityScan(scan.id).catch(() => null);
    if (!isCurrent()) return;
    const current = response?.code === 200 && response.data?.id === scan.id
      && response.data.aiSessionId === scan.aiSessionId && owned(response.data)
      ? response.data : scan;
    finish(current, unknown, detail);
  }

  async function start(scan: SecurityScan) {
    setStage(t('security.invest.launch.stageStart'));
    const response = await startSecurityScan(scan.id).catch(() => null);
    if (!isCurrent()) return;
    if (response?.code === 200 && response.data?.id === scan.id
      && response.data.aiSessionId === scan.aiSessionId && owned(response.data)) {
      finish(response.data);
    } else if (card) {
      // The receipt reloads the original scan, including after an uncertain start.
      finish(scan);
    } else {
      const detail = failure(response?.message || t('security.invest.detail.startFailed'));
      const uncertain = !response || response.code === 408 || response.code >= 500 || /UNKNOWN/i.test(detail);
      await refresh(scan, uncertain, detail);
    }
  }

  async function submit(values: SecurityScanFields) {
    if (!isCurrent() || busy.current || outcome) return;
    busy.current = true;
    setError(null);
    try {
      let version: number | undefined;
      if (card) {
        setStage(t('common.loading'));
        const saved = await card.beforeSubmit().catch(() => null);
        if (!isCurrent()) return;
        if (!saved || saved.id !== key || !Number.isSafeInteger(saved.version) || saved.version < card.draft.version) {
          setError({ title: copy.draft });
          return;
        }
        version = saved.version;
      }

      if (!submission.reserve()) {
        setError({ title: submission.copy.storage });
        return;
      }

      setStage(t('security.invest.launch.stageAdmit'));
      const title = `${t('security.scan.sessionTitle')} · ${values.objective.replace(/\s+/g, ' ')}`;
      const request = { ...values, createSession: true as const, sessionTitle: title.slice(0, 128).replace(/[\uD800-\uDBFF]$/, '') };
      const response = await (version == null
        ? createSecurityScan(request, key)
        : createSecurityScan(request, key, version)).catch(() => null);
      const code = response && businessErrorCode(response);
      const rejected = response && response.code >= 400 && response.code < 500 && response.code !== 408
        && !(response.code === 409 && code?.includes('IDEMPOTENCY_CONFLICT'));
      if (rejected) submission.clear();
      if (!isCurrent()) return;
      if (rejected) {
        if (response.code === 409 && card && code === 'CHAT_DRAFT_CHANGED') {
          // The transaction rolled back. A newer draft is not an unknown submission.
          card.onConflict?.();
          setError({ title: copy.draft });
          return;
        }
        setError({ title: code === 'SCAN_MODEL_UNAVAILABLE'
          ? copy.selection : failure(response.message || t('security.scan.errors.failed')) });
        return;
      }
      const scan = response?.code === 200 && response.data;
      if (!scan || !owned(scan)) {
        await lookup();
        return;
      }
      if (scan.status === 'PENDING' && !scan.aiRunId && !scan.startedAt && !scan.finishedAt
        && scan.canStart !== false && (!scan.launchState || scan.launchState === 'NOT_STARTED')) {
        await start(scan);
      } else {
        finish(scan);
      }
    } finally {
      busy.current = false;
      if (isCurrent()) setStage(undefined);
    }
  }

  async function recheck() {
    if (!isCurrent() || busy.current || !outcome || outcome.kind === 'accepted') return;
    busy.current = true;
    try {
      setStage(t('security.invest.launch.recovery.recheckStatus'));
      if (outcome.kind === 'unconfirmed') await lookup();
      else await refresh(outcome.scan, outcome.unknown);
    } finally {
      busy.current = false;
      if (isCurrent()) setStage(undefined);
    }
  }

  function startNew() {
    if (card || !isCurrent() || busy.current) return;
    submission.startNew();
    setOutcome(null);
    setError(null);
  }

  return { isCurrent, outcome, error, setError, stage, submit, recheck, copy, startNew,
    submissionKey: key, newRequest: submission.copy.newRequest };
}
