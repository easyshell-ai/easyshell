import { getOpsPlanSubmission, type OpsPlan } from '../../../api/aiOps';
import type { BusinessDraft } from '../../../api/businessDrafts';
import { getSecurityScan } from '../../../api/security';
import type { VerifiedSession } from '../../../contexts/verifiedSession';
import type { ApiResponse } from '../../../types';
import { resolveScanStatusPresentation } from '../../security/scanStatus';

export type ReceiptIdentity = { id: number; draftId: string; type: BusinessDraft['type']; actor: VerifiedSession };
export type Receipt = {
  status?: string;
  enabled?: boolean;
  version?: number | null;
  submittedVersion?: number;
  setupPending?: boolean;
  setupIssue?: boolean;
  monitoring?: OpsPlan['monitoring'];
  live: boolean;
  waiting: boolean;
  uncertain?: boolean;
  session?: string;
  runId?: string | null;
  cancelled?: boolean;
};

const setupStates = new Set(['PENDING', 'QUEUED', 'INITIALIZING', 'STARTING', 'RUNNING', 'WAITING']);
const setupOutcomes = new Set(['COMPLETED', 'CANCELLED', 'FAILED', 'INTERRUPTED', 'UNKNOWN']);
const scanStates = new Set(['PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED']);
const launchStates = new Set(['NOT_STARTED', 'SUBMITTED', 'UNKNOWN', 'STARTED']);

function verified<T extends { id: number; version?: number | null }>(response: ApiResponse<T>, id: number, newest: number | null) {
  // Keep the original API failure intact for the same classifier as strict HTTP failures.
  if (!Number.isSafeInteger(response?.code)) throw new Error('Invalid receipt envelope');
  if (response.code !== 200 || response.errorCode != null) throw response;
  const { data } = response;
  if (data?.id !== id || ('deleted' in data && data.deleted !== false)
    || (data.version != null && (!Number.isSafeInteger(data.version) || data.version < 0))
    || (newest != null && (data.version == null || data.version < newest))) throw new Error('Invalid receipt');
  return data;
}

function sessionId(value?: string | null) {
  if (value == null) return undefined;
  if (typeof value !== 'string' || !/^[\w-]{1,64}$/.test(value)) throw new Error('Invalid receipt session');
  return value;
}

function planReceipt(data: OpsPlan, userId: number): Receipt {
  const { enabled, version, submittedVersion, configuration, monitoring } = data;
  if (data.actorId !== userId || typeof enabled !== 'boolean') throw new Error('Plan unavailable');
  if (monitoring != null && (!Number.isSafeInteger(monitoring.activeRules) || !Number.isSafeInteger(monitoring.sampledRules)
    || monitoring.sampledRules < 0 || monitoring.activeRules < monitoring.sampledRules)) {
    throw new Error('Invalid monitoring counts');
  }
  // Older responses could contain a later setup, even for the same plan version.
  if (submittedVersion == null) return { enabled, version, monitoring, live: false, waiting: false };
  const session = sessionId(configuration?.sessionId);
  const state = configuration?.status;
  if (!Number.isSafeInteger(submittedVersion) || submittedVersion < 1 || version == null || submittedVersion > version
    || (data.initializationSessionId != null && data.initializationSessionId !== session)
    || (configuration != null && (!state || (!setupStates.has(state) && !setupOutcomes.has(state))))
    || (configuration?.runId != null && typeof configuration.runId !== 'string')) throw new Error('Plan receipt mismatch');
  return {
    enabled, version, submittedVersion, session, monitoring, runId: configuration?.runId,
    setupPending: enabled && !session && data.autoConfigure !== false && (!state || setupStates.has(state)),
    setupIssue: !!state && state !== 'COMPLETED' && setupOutcomes.has(state),
    status: state && `aiOps.status.${state}`, live: enabled && !!session && setupStates.has(state ?? ''), waiting: state === 'WAITING',
  };
}

/** Read the bound submission or manual investigation only. Never infer a session from a plan ID. */
export async function readReceipt({ id, draftId, type, actor: { userId } }: ReceiptIdentity,
                                  newest: number | null, signal: AbortSignal): Promise<Receipt> {
  if (type === 'OPS_PLAN') {
    return planReceipt(verified(await getOpsPlanSubmission(draftId, signal), id, newest), userId);
  }
  if (type !== 'SECURITY_SCAN') throw new Error('Invalid receipt type');
  const data = verified(await getSecurityScan(id, signal), id, newest);
  if (data.actorUserId !== userId || data.scanType !== 'MANUAL' || !scanStates.has(data.status)
    || (data.launchState != null && !launchStates.has(data.launchState))
    || (data.aiRunId != null && typeof data.aiRunId !== 'string')) throw new Error('Investigation unavailable');
  const session = sessionId(data.aiSessionId);
  const state = resolveScanStatusPresentation(data);
  if (state.key === 'UNKNOWN') {
    return { status: state.labelKey, version: data.version, live: true, waiting: false, uncertain: true };
  }
  return {
    status: state.labelKey, version: data.version, live: !state.isTerminal, waiting: data.status === 'WAITING', runId: data.aiRunId,
    session: data.status !== 'PENDING' ? session : undefined,
  };
}
