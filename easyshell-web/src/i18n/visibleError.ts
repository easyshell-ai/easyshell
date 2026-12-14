import { operationErrorLabels } from './operationErrorLabels';

const CODE_PREFIX = /^([A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+)(?=$|[:\s])/;
const BARE_CODE = /^[A-Z][A-Z0-9_]{2,}$/;
const TRANSLATION_KEY = /^[a-z][\w-]*(?:\.[\w-]+)+$/;
const MODEL_STREAM_TIMEOUT = 'The model response timed out. Saved messages and tool results remain available.';

const errorLabels: Record<string, string> = {
  AGENT_MIGRATION_TARGET_UNVERIFIED: 'hostLifecycle.migration.targetUnverified',
  AGENT_NOT_REGISTERED: 'hostLifecycle.reasons.pending',
  AGENT_OFFLINE: 'hostLifecycle.reasons.offline',
  AGENT_UPGRADE_REQUIRED: 'hostLifecycle.reasons.upgrade',
  BOOTSTRAP_SESSION_NOT_CANCELLABLE: 'hostLifecycle.manualInstall.cancelFailed',
  BOOTSTRAP_TOKEN_INVALID_OR_EXPIRED: 'hostLifecycle.common.expired',
  LIFECYCLE_SESSION_ACTIVE: 'host.lifecycleInProgress',
  MODE_SWITCH_METHOD_CHANGED: 'hostLifecycle.mode.methodChanged',
  PROVISION_ACTIVE: 'host.provisionMessages.provisionAlreadyActive',
  PROVISION_ALREADY_ACTIVE: 'host.provisionMessages.provisionAlreadyActive',
  SERVER_URL_NOT_CONFIGURED: 'host.provisionMessages.serverUrlNotConfigured',
  TARGET_ALREADY_SAVED: 'host.provisionMessages.targetAlreadySaved',
  TARGET_ARCHIVED: 'host.provisionMessages.targetArchived',
  TARGET_NOT_FOUND: 'host.provisionMessages.targetNotFound',
  TARGET_RECONCILIATION_REQUIRED: 'host.provisionMessages.targetReconciliationRequired',
  UNINSTALL_NOT_MANAGED: 'hostLifecycle.delete.uninstallNotManaged',
};

export function businessErrorCode(response: { errorCode?: unknown; message?: unknown }): string | undefined {
  if (typeof response.errorCode === 'string' && response.errorCode) return response.errorCode;
  if (typeof response.message !== 'string') return undefined;
  const text = response.message.trim();
  return CODE_PREFIX.exec(text)?.[1] ?? (BARE_CODE.test(text) ? text : undefined);
}

type TranslateError = (key: string, options?: { defaultValue: string }) => string;

/** Translate known codes and show an actionable fallback for unknown technical values. */
export function visibleError(t: TranslateError,
  message: unknown, fallback: string, errorCode?: unknown): string {
  const text = typeof message === 'string' ? message.trim() : '';
  if (text === MODEL_STREAM_TIMEOUT) return t('errors.MODEL_STREAM_TIMEOUT', { defaultValue: text });
  const code = businessErrorCode({ errorCode, message: text });
  const machineText = CODE_PREFIX.test(text) || BARE_CODE.test(text);
  if (!machineText && TRANSLATION_KEY.test(text)) return t(text, { defaultValue: fallback });

  const messageOrFallback = !text || machineText ? fallback : text;
  if (!code) return messageOrFallback;
  const labels = Object.hasOwn(operationErrorLabels, code) ? operationErrorLabels : errorLabels;
  const label = Object.hasOwn(labels, code) ? labels[code] : undefined;
  return t(`errors.${code}`, { defaultValue: label ? t(label) : messageOrFallback });
}

/** Use the action-specific fallback for untranslated server prose or technical codes. */
export function operationError(t: TranslateError, response: { code?: number; message?: unknown; errorCode?: unknown },
  fallbackKey: string): string {
  const stableCode = businessErrorCode(response);
  const fallback = t(response.code === 401 || response.code === 403 ? 'errors.ACCESS_DENIED' : fallbackKey);
  return visibleError(t, '', fallback, stableCode);
}
