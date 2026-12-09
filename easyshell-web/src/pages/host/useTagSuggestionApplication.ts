import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { isAxiosError } from 'axios';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { getMe } from '../../api/auth';
import {
  applyTagSuggestions, readTagApplication, retryTagApplication,
  type TagApplication, type TagApplicationConfirmation, type TagApplicationItem, type TagSuggestionSelection,
} from '../../api/tagSuggestions';
import type { ApiResponse } from '../../types';
import { newIdempotencyKey } from '../../utils/idempotencyKey';

interface ConfirmedApplication extends TagApplicationConfirmation {
  proposalId: string;
  accountId: string;
}

type Outcome =
  | { kind: 'unknown' | 'missing' | 'error'; code?: string }
  | { kind: 'receipt'; receipt: TagApplication };

type Operation =
  | { kind: 'confirm'; proposalId: string; selections: TagSuggestionSelection[] }
  | { kind: 'read' | 'resume'; target: ConfirmedApplication }
  | { kind: 'retry'; target: ConfirmedApplication; itemId: string };

const recoveryKey = 'easyshell-host-tag-confirmation';
const uuid = /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i;

function saveConfirmation(confirmation: ConfirmedApplication | null) {
  try {
    if (confirmation) sessionStorage.setItem(recoveryKey, JSON.stringify(confirmation));
    else sessionStorage.removeItem(recoveryKey);
  } catch { /* In-memory recovery still works when browser storage is unavailable. */ }
}

// Clear on warm session changes. Cold navigation still has to verify the account before exposing a marker.
subscribeSessionEpoch(() => saveConfirmation(null));

function loadConfirmation(): ConfirmedApplication | null {
  try {
    const value = JSON.parse(sessionStorage.getItem(recoveryKey) ?? 'null') as ConfirmedApplication | null;
    if (value && typeof value.accountId === 'string' && value.accountId.trim() && uuid.test(value.proposalId) && uuid.test(value.applicationId)
      && Array.isArray(value.selections) && value.selections.length > 0
      && value.selections.every(selection => uuid.test(selection.candidateId) && typeof selection.tagName === 'string'
        && Array.isArray(selection.agentIds) && selection.agentIds.length > 0
        && selection.agentIds.every(id => typeof id === 'string' && id))) return value;
  } catch { /* Corrupt storage cannot become a confirmation request. */ }
  return null;
}

async function currentAccount(): Promise<string> {
  const response = await getMe();
  const id: unknown = response.code === 200 ? response.data?.id : null;
  if (typeof id === 'number' && Number.isSafeInteger(id)) return String(id);
  if (typeof id === 'string' && id.trim()) return id;
  throw new Error('Account unavailable');
}

function clearConfirmation(target: ConfirmedApplication) {
  const stored = loadConfirmation();
  if (stored?.applicationId === target.applicationId && stored.accountId === target.accountId) saveConfirmation(null);
}

export function suggestionError(error?: unknown): { code?: string; status?: number } {
  const response = isAxiosError<ApiResponse<unknown>>(error) ? error.response : undefined;
  return { code: response?.data?.errorCode ?? undefined, status: response?.status };
}

export const canRetryTagItem = (item: TagApplicationItem) => item.status === 'FAILED' && item.retryable;
const terminalErrors = new Set([
  'TAG_SUGGESTIONS_HOST_CHANGED', 'TAG_SUGGESTIONS_PROPOSAL_EXPIRED', 'TAG_SUGGESTIONS_PROPOSAL_NOT_FOUND',
  'TAG_SUGGESTIONS_APPLICATION_EXPIRED', 'TAG_SUGGESTIONS_APPLICATION_CONFLICT', 'TAG_SUGGESTIONS_INVALID_SELECTION',
  'TAG_SUGGESTIONS_ACCESS_DENIED',
]);

export function useTagSuggestionApplication(onChanged: () => void) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const [state, setState] = useState<{
    epoch: number;
    confirmation: ConfirmedApplication | null;
    outcome: Outcome;
    busy: boolean;
    checking: boolean;
  }>(() => ({ epoch, confirmation: null, outcome: { kind: 'unknown' }, busy: false, checking: !!loadConfirmation() }));
  const active = useRef<{ epoch: number } | null>(null);
  const confirmation = state.epoch === epoch ? state.confirmation : null;
  const outcome: Outcome = state.epoch === epoch ? state.outcome : { kind: 'unknown' };
  const busy = state.epoch === epoch && state.busy;
  const checking = state.epoch === epoch && state.checking;

  useEffect(() => {
    const target = loadConfirmation();
    if (!target) return;
    let cancelled = false;
    const showRecovery = (accountId?: string) => {
      if (cancelled || epoch !== getSessionEpoch()) return;
      const stored = loadConfirmation();
      const ownerMatches = accountId === target.accountId;
      if (accountId && !ownerMatches) clearConfirmation(target);
      const verified = ownerMatches && stored?.applicationId === target.applicationId && stored.accountId === accountId;
      setState({ epoch, confirmation: verified ? target : null, outcome: { kind: 'unknown' }, busy: false, checking: false });
    };
    void currentAccount().then(showRecovery, () => showRecovery());
    return () => { cancelled = true; };
  }, [epoch]);

  async function run(operation: Operation) {
    if (active.current?.epoch === epoch || epoch !== getSessionEpoch()) return;
    const request = { epoch };
    active.current = request;
    let target = operation.kind === 'confirm' ? null : operation.target;
    setState({ epoch, confirmation: target, outcome: { kind: 'unknown' }, busy: true, checking: false });

    function settle(result: Outcome, remember: boolean) {
      if (epoch !== getSessionEpoch()) return;
      if (!remember && target) clearConfirmation(target);
      setState({ epoch, confirmation: remember ? target : null, outcome: result, busy: false, checking: false });
    }

    function failed(code?: string, status?: number) {
      if (!target) settle({ kind: 'error', code }, false);
      else if (operation.kind === 'read' && status === 404 && code === 'TAG_SUGGESTIONS_APPLICATION_NOT_FOUND') settle({ kind: 'missing' }, true);
      else if (code && terminalErrors.has(code)) settle({ kind: 'error', code }, false);
      else settle({ kind: 'unknown', code }, true);
    }

    try {
      if (operation.kind === 'confirm') {
        const accountId = await currentAccount();
        if (epoch !== getSessionEpoch()) return;
        const stored = loadConfirmation();
        if (stored?.accountId === accountId) {
          target = stored;
          settle({ kind: 'unknown' }, true);
          return;
        }
        target = { accountId, proposalId: operation.proposalId, selections: operation.selections, applicationId: newIdempotencyKey() };
        saveConfirmation(target);
      }
      if (!target) return;
      const { proposalId, applicationId, selections } = target;
      const res = operation.kind === 'read' ? await readTagApplication(proposalId, applicationId)
        : operation.kind === 'retry' ? await retryTagApplication(proposalId, applicationId, [operation.itemId])
          : await applyTagSuggestions(proposalId, { applicationId, selections });
      if (res.code !== 200 || res.data?.applicationId !== applicationId || res.data.proposalId !== proposalId) {
        failed(res.errorCode ?? undefined, res.code);
        return;
      }
      const receipt = res.data;
      settle({ kind: 'receipt', receipt }, true);
      if (epoch === getSessionEpoch() && (receipt.counts.applied || receipt.counts.alreadyPresent)) onChanged();
    } catch (error) {
      const { code, status } = suggestionError(error);
      failed(code, status);
    } finally {
      if (active.current === request) active.current = null;
    }
  }

  return {
    busy,
    checking,
    outcome,
    recoverable: !!confirmation,
    confirm: (proposalId: string, selections: TagSuggestionSelection[]) => {
      if (!confirmation && !checking) void run({ kind: 'confirm', proposalId, selections });
    },
    read: () => { if (confirmation) void run({ kind: 'read', target: confirmation }); },
    resume: () => {
      if (confirmation && (outcome.kind === 'missing' || (outcome.kind === 'receipt' && outcome.receipt.counts.pending > 0))) {
        void run({ kind: 'resume', target: confirmation });
      }
    },
    retry: (item: TagApplicationItem) => {
      if (confirmation && outcome.kind === 'receipt' && outcome.receipt.items.some(row => row === item && canRetryTagItem(row))) {
        void run({ kind: 'retry', target: confirmation, itemId: item.itemId });
      }
    },
    finish: () => {
      if (active.current?.epoch === epoch || epoch !== getSessionEpoch() || outcome.kind !== 'receipt' || outcome.receipt.counts.pending) return;
      if (confirmation) clearConfirmation(confirmation);
      setState({ epoch, confirmation: null, outcome, busy: false, checking: false });
    },
  };
}
