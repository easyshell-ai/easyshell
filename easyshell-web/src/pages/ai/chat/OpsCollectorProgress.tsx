import { useCallback } from 'react';
import { Alert, Button, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { listOpsRules } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useOpsResource } from '../../../hooks/useOpsResource';
import { operationError } from '../../../i18n/visibleError';
import { maskChatSecrets } from '../../../utils/chatDisplay';

export default function OpsCollectorProgress({ planId, rulesPath, sessionId, epoch }: {
  planId: number; rulesPath: string; sessionId: string; epoch: number;
}) {
  const { t } = useTranslation();
  const load = useCallback(async () => {
    if (epoch !== getSessionEpoch()) throw new Error('Configuration session is no longer selected');
    const response = await listOpsRules(planId);
    if (epoch !== getSessionEpoch() || !Array.isArray(response.data)) throw new Error('Rules unavailable');
    return {
      ...response,
      data: response.data.filter(rule => !rule.deleted && rule.collector === 'CUSTOM_SHELL'
        && rule.changes?.some(change => change.sourceSessionId === sessionId)),
    };
  }, [epoch, planId, sessionId]);
  // Collection is independent of the chat turn; a finished configuration can still have a trial running.
  const rules = useOpsResource(load, 4000);
  if (rules.stale) return <Alert type="warning" showIcon title={t('aiOps.rulesUnavailable')}
    action={<Button size="small" onClick={rules.reload} loading={!rules.error}>{t('common.retry')}</Button>} />;
  if (!rules.data?.length) return null;

  return <section className="workspace-collector-progress" aria-label={t('aiOps.trialRun')} aria-live="polite">
    <h2>{t('aiOps.trialRun')}</h2>
    <ul>
      {rules.data.map(rule => {
        const activeCount = rule.activeInstanceCount ?? 0;
        const trial = rule.collectorTrial;
        const status = trial?.status ?? 'UNKNOWN';
        const pendingApproval = !trial && rule.approvalStatus === 'pending';
        const needsReview = status === 'TRIAL_REQUIRED' || status === 'FAILED' || status === 'UNKNOWN' || status === 'SCOPE_CHANGED';
        const error = trial?.errorCode && operationError(t, trial, 'aiOps.feedback.trialDetail');
        return <li key={rule.id}>
          <strong>{maskChatSecrets(rule.name)}</strong>
          <Tag color={activeCount > 0 ? 'success' : undefined}>
            {activeCount > 0 ? t('aiOps.activeInstances', { count: activeCount })
              : pendingApproval ? t('approval.filter.pending') : t(`aiOps.collectorTrial.${status}`)}
          </Tag>
          {activeCount <= 0 && !pendingApproval && needsReview && <>
            {error && <span title={maskChatSecrets(trial.errorCode ?? '')}>{error}</span>}
            <Link to={rulesPath}>{t('aiOps.setupReturnToRules')}</Link>
          </>}
        </li>;
      })}
    </ul>
  </section>;
}
