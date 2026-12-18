import { useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { BusinessFormProps } from '../../api/businessDrafts';
import { getSessionEpoch } from '../../api/request';
import {
  createSecurityScan,
  getSecurityScan,
  getSecurityScanBySubmission,
  startSecurityScan,
  type SecurityLaunchState,
  type SecurityScan,
  type SecurityScanFields,
} from '../../api/security';
import type { VerifiedSession } from '../../contexts/verifiedSession';
import { normalizeLanguage } from '../../i18n/localeResources';
import translations from '../../i18n/scanLaunch.json';
import { useSubmissionKey } from '../../hooks/useSubmissionKey';
import type { ApiResponse } from '../../types';

interface LaunchOptions {
  session: VerifiedSession;
  card?: BusinessFormProps;
  onLaunched?: (scan: SecurityScan) => void;
}

type Admission = Pick<SecurityScan, 'id' | 'aiSessionId'>;
type ScanResponse = ApiResponse<SecurityScan> | null;

type Outcome =
  | { kind: 'unconfirmed'; admitted?: Admission }
  | { kind: 'accepted' }
  | { kind: 'recovery'; scan: SecurityScan; unknown: boolean; error?: string };

function launchState(scan: SecurityScan): SecurityLaunchState {
  if (scan.launchState === undefined) {
    // Legacy receipts predate launchState.
    return ['RUNNING', 'WAITING', 'COMPLETED'].includes(scan.status) ? 'STARTED' : 'NOT_STARTED';
  }
  switch (scan.launchState) {
    case 'STARTED':
    case 'SUBMITTED':
    case 'NOT_STARTED':
      return scan.launchState;
    default:
      return 'UNKNOWN';
  }
}

// Old envelopes carried the exact machine token in message. Never extract a prefix from prose.
function errorCode(response: ScanResponse) {
  return response?.errorCode ?? response?.message;
}

function uncertainStart(response: ScanResponse) {
  const code = errorCode(response);
  return !response || response.code === 408 || response.code >= 500
    || code === 'SCAN_SUBMISSION_NOT_BOUND' || code === 'SECURITY_SCAN_START_UNKNOWN'
    || code === 'SCAN_RESUME_OUTCOME_UNKNOWN' || code === 'UNKNOWN';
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
  const active = useRef<VerifiedSession | null>(null);
  const busy = useRef(false);
  const isCurrent = () => active.current !== null && active.current.userId === session.userId
    && active.current.epoch === session.epoch && getSessionEpoch() === session.epoch
    && Number.isSafeInteger(session.userId) && session.userId > 0;

  useLayoutEffect(() => {
    active.current = session;
    return () => { active.current = null; };
  }, [session]);

  function failure(response: ScanResponse, targets: string[], fallback: string) {
    const code = errorCode(response);
    if (code === 'SESSION_ALREADY_SCANNING') return t('security.scan.errors.sessionAlreadyScanning');
    if (code === 'IDEMPOTENCY_CONFLICT') return t('security.scan.errors.idempotencyConflict');
    // Legacy target errors include one of the submitted IDs in the token.
    for (const agentId of targets) {
      if (code === `TARGET_NOT_ACTIVE: ${agentId}`) return t('security.scan.errors.targetNotActive', { agentId });
      if (code === `TARGET_NOT_CONNECTED: ${agentId}`) return t('security.scan.errors.targetNotConnected', { agentId });
    }
    if (code === 'TARGET_NOT_ACTIVE' || code === 'TARGET_NOT_CONNECTED') return t('security.scan.errors.targetNotActiveGeneric');
    return fallback;
  }

  function verified(response: ScanResponse, admitted?: Admission) {
    const scan = response?.code === 200 && !response.errorCode && response.data;
    if (!scan || scan.scanType !== 'MANUAL' || scan.actorUserId !== session.userId
      || typeof scan.aiSessionId !== 'string' || !/^[\w-]{1,64}$/.test(scan.aiSessionId)
      || !Number.isSafeInteger(scan.id) || scan.id <= 0 || !Array.isArray(scan.targets)) return null;
    if (admitted && (scan.id !== admitted.id || scan.aiSessionId !== admitted.aiSessionId)) return null;
    return scan;
  }

  function finish(response: ScanResponse, admitted?: Admission, unknown = false, detail?: string) {
    if (!isCurrent()) return;
    const scan = verified(response, admitted);
    if (!scan) {
      // Withdraw the previous details. Only the original lookup identity survives a failed read.
      if (admitted || !submission.pending) setOutcome({ kind: 'unconfirmed', admitted });
      return;
    }
    const state = launchState(scan);
    const started = state === 'STARTED' || state === 'SUBMITTED';
    const uncertain = state === 'UNKNOWN' || (unknown && !started);
    if (card || !uncertain) submission.clear();
    if (card) {
      setOutcome({ kind: 'accepted' });
      card.onAccepted(scan.id);
    } else if (started) {
      setOutcome({ kind: 'accepted' });
      onLaunched?.(scan);
    } else {
      setOutcome({ kind: 'recovery', scan, unknown: uncertain, error: detail });
    }
  }

  async function lookup() {
    setStage(t('security.invest.launch.recovery.recheckStatus'));
    const response = await getSecurityScanBySubmission(key).catch(() => null);
    // Even a recovered NOT_STARTED record is a receipt, not a start request.
    finish(response);
  }

  async function refresh({ id, aiSessionId }: Admission, unknown: boolean, detail?: string) {
    const response = await getSecurityScan(id).catch(() => null);
    finish(response, { id, aiSessionId }, unknown, detail);
  }

  async function start(scan: SecurityScan) {
    setStage(t('security.invest.launch.stageStart'));
    const admitted = { id: scan.id, aiSessionId: scan.aiSessionId };
    const response = await startSecurityScan(admitted.id).catch(() => null);
    if (!isCurrent()) return;
    if (response?.code === 200 || response?.code === 401 || response?.code === 403 || response?.code === 404) {
      finish(response, admitted);
      return;
    }
    const detail = failure(response, scan.targets.map(target => target.agentId), t('security.invest.detail.startFailed'));
    await refresh(admitted, uncertainStart(response), detail);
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
      if (getSessionEpoch() !== session.epoch) return;
      const code = errorCode(response);
      const rejected = response && response.code >= 400 && response.code < 500 && response.code !== 408
        && !(response.code === 409 && code === 'IDEMPOTENCY_CONFLICT');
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
          ? copy.selection : failure(response, values.targetAgentIds, t('security.scan.errors.failed')) });
        return;
      }
      const scan = verified(response);
      if (!scan) {
        await lookup();
        return;
      }
      const mayStart = scan.canStart === true || (scan.canStart === undefined && scan.launchState === undefined);
      if (mayStart && scan.status === 'PENDING' && !scan.aiRunId && !scan.aiTurnId && !scan.firstAiRunId && !scan.firstAiTurnId
        && !scan.startedAt && !scan.finishedAt && launchState(scan) === 'NOT_STARTED') {
        await start(scan);
      } else {
        finish(response);
      }
    } finally {
      busy.current = false;
      if (isCurrent()) setStage(undefined);
    }
  }

  async function recheck() {
    if (!isCurrent() || busy.current || !outcome || outcome.kind === 'accepted'
      || (outcome.kind === 'recovery' && !outcome.unknown)) return;
    busy.current = true;
    try {
      setStage(t('security.invest.launch.recovery.recheckStatus'));
      const admitted = outcome.kind === 'unconfirmed' ? outcome.admitted : outcome.scan;
      if (admitted) await refresh(admitted, true);
      else await lookup();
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
