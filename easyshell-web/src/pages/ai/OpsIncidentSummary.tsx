import { MessageOutlined, RightOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import type { OpsIncidentSummary as Summary } from '../../api/aiOps';
import { chatSessionPath, opsIncidentPath, opsPlanPath } from '../../router/paths';
import { opsComparator } from './opsPresentation';
import './ops-incident-summary.css';

export function IncidentStatus({ status }: { status: string }) {
  const { t } = useTranslation();
  const key = status === 'UNVERIFIED' ? 'NOT_VERIFIED' : status.toUpperCase();
  return <span className="ops-plan-state" data-tone={['RECOVERED', 'VERIFIED', 'ACTIVE', 'APPROVED'].includes(key) ? 'active'
    : ['FIRING', 'UNKNOWN', 'NOT_VERIFIED', 'PENDING_VERIFICATION'].includes(key) ? 'warning'
      : key === 'FAILED' ? 'error' : ['VERIFYING', 'DISPATCHED', 'RUNNING', 'STARTING'].includes(key) ? 'processing' : undefined}>
    {t(`aiOps.status.${key}`, { defaultValue: status })}
  </span>;
}

function time(value: string) {
  const date = dayjs(value);
  return date.isValid() ? date.format('MM-DD HH:mm:ss') : '—';
}

export default function OpsIncidentSummary({ incident, inChat = false, planDeleted = false }: {
  incident: Summary; inChat?: boolean; planDeleted?: boolean;
}) {
  const { t } = useTranslation();
  const unit = incident.unit === 'code' ? '' : incident.unit || '';
  const { sessionId, verificationDeadline, investigationStatus, repairStatus, followUpStatus } = incident;
  const investigation = followUpStatus || investigationStatus;
  const reading = incident.observedAt && Number.isFinite(incident.value);
  return <section className={`ops-incident-summary ${inChat ? 'in-chat' : 'ops-plan-sheet'}`}>
    <header>
      <h3>
        <Link to={opsIncidentPath(incident.id)}>
          {inChat ? t('aiOps.incidentTitle', { id: incident.id }) : `${t('aiOps.planView.latestIncident')} #${incident.id}`}
          <RightOutlined aria-hidden />
        </Link>
      </h3>
      {inChat && !planDeleted && <Link to={opsPlanPath(incident.planId)}>{t('aiOps.planView.title')}</Link>}
      {!inChat && !sessionId && incident.sessionDeleted && <span>{t('aiOps.planView.sessionDeleted')}</span>}
    </header>
    <dl>
      {reading && <div className="ops-incident-reading">
        <dt>{t('aiOps.latestEvidence')} <time dateTime={incident.observedAt}>{time(incident.observedAt)}</time></dt>
        <dd><strong>{incident.value}{unit}</strong>
          {incident.comparator && Number.isFinite(incident.threshold) && <span>{t('aiOps.thresholdCondition', {
            comparator: opsComparator(incident.comparator), threshold: incident.threshold, unit,
          })}</span>}
        </dd>
      </div>}
      <div><dt>{t('aiOps.eventStatus')}</dt><dd><IncidentStatus status={incident.status} /></dd></div>
      {repairStatus && <div>
        <dt>{t('aiOps.repairStatus')}</dt>
        <dd><IncidentStatus status={repairStatus} /></dd>
        {repairStatus === 'VERIFYING' && verificationDeadline &&
          <dd>{t('aiOps.planView.verifyUntil', { time: time(verificationDeadline) })}</dd>}
      </div>}
      {investigation && <div>
        <dt>{t(followUpStatus ? 'aiOps.planView.followUp' : 'aiOps.investigation')}</dt>
        <dd>{t(`aiOps.status.${investigation}`, { defaultValue: investigation })}</dd>
      </div>}
    </dl>
    {!inChat && sessionId && <Link className="ops-incident-chat" to={chatSessionPath(sessionId)}>
      <MessageOutlined aria-hidden />{t('aiOps.sourceSession')}
    </Link>}
  </section>;
}
