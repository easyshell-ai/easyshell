import { businessErrorCode, operationError } from '../../i18n/visibleError';

const reasons: Record<string, string> = {
  PROBE_DISABLED: 'monitorRules.probePaused',
  PROBE_PAUSED: 'monitorRules.probePaused',
  SOURCE_SWITCH_REQUIRED: 'errors.VERSION_CONFLICT',
  PROBE_CHANGED: 'errors.VERSION_CONFLICT',
  REFERENCES_CHANGED: 'errors.VERSION_CONFLICT',
  TRIGGER_CHANGED: 'errors.VERSION_CONFLICT',
  SUBSCRIPTION_CHANGED: 'errors.VERSION_CONFLICT',
  PLAN_CHANGED: 'errors.VERSION_CONFLICT',
  WAKE_CHANGED: 'errors.VERSION_CONFLICT',
  REQUEST_KEY_CONFLICT: 'errors.VERSION_CONFLICT',
  PASSIVE_SLOT_CHANGED: 'errors.VERSION_CONFLICT',
  DELIVERY_CHANGED: 'errors.VERSION_CONFLICT',
  DELIVERY_NOT_FOUND: 'aiOps.referenceUnavailable',
  ADOPTION_CHANGED: 'errors.VERSION_CONFLICT',
  IMPACT_CHANGED: 'errors.VERSION_CONFLICT',
  RUN_KEY_CONFLICT: 'errors.VERSION_CONFLICT',
  SOURCE_SHARED: 'monitorRules.sharedLocked',
  CUTOVER_ACTIVE: 'monitorRules.sharedLocked',
  ADOPTION_UNSUPPORTED: 'monitorRules.adoptionUnavailable',
  ADOPTION_NOT_REVERSIBLE: 'monitorRules.adoptionUnavailable',
  SHADOW_READING_REQUIRED: 'monitorRules.shadowReading',
  ALERT_ACTIVE: 'monitorRules.alertActive',
  APPROVAL_PENDING: 'monitorRules.approvalRequired',
  EVALUATION_PENDING: 'monitorRules.pending',
  DISPATCH_PENDING: 'monitorRules.pending',
  DELIVERY_PENDING: 'monitorRules.pending',
  LEGACY_DESTINATION: 'monitorRules.legacyDestination',
  DESTINATIONS_INVALID: 'monitorRules.chooseDestination',
  CONDITION_INVALID: 'aiOps.feedback.invalidSettings',
  ALERT_INVALID: 'aiOps.planView.conditionUnavailable',
  METRIC_INVALID: 'aiOps.feedback.invalidSettings',
  CONTRACT_INVALID: 'aiOps.feedback.invalidSettings',
  TARGET_CHANGED: 'aiOps.feedback.targetUnavailable',
  TARGET_OUT_OF_SCOPE: 'aiOps.feedback.scopeChanged',
  PLAN_SCOPE_CHANGED: 'aiOps.feedback.scopeChanged',
  SHADOW: 'monitorRules.shadow',
  SHELL_NOT_AUTHORIZED: 'monitorRules.shellRequired',
  PROBE_BUSY: 'aiOps.feedback.busy',
  HTTP_BUSY: 'aiOps.feedback.busy',
  MISSED_SLOTS: 'monitorRules.missingSample',
  PASSIVE_OWNER_INACTIVE: 'errors.ACCESS_DENIED',
  PASSIVE_MISSING: 'monitorRules.missingSample',
  PASSIVE_INSUFFICIENT_COVERAGE: 'monitorRules.partialCoverage',
  PASSIVE_TARGET_LIMIT: 'aiOps.feedback.limitReached',
};

export function monitorError(...[t, response, fallback]: Parameters<typeof operationError>) {
  const code = businessErrorCode(response)?.replace(/^MONITOR_/, '');
  if (response.code !== 401 && response.code !== 403 && code && Object.hasOwn(reasons, code)) return t(reasons[code]);
  return operationError(t, response, fallback);
}
