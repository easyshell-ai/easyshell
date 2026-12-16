import { Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import type { ExperienceFacts } from '../../api/knowledge';
import { opsIncidentPath } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsScriptVersion from '../ai/OpsScriptVersion';
import { useDocumentLabels } from './documentTools';

export default function ExperienceDetails({ facts }: { facts: ExperienceFacts }) {
  const { t, i18n } = useTranslation();
  const labels = useDocumentLabels();
  const verified = facts.experienceKind === 'repair' && facts.repairStatus === 'VERIFIED'
    && facts.verification === 'ORIGINAL_HOST_ONLY';
  const incident = /^ops:([1-9]\d{0,18})$/.exec(facts.eventRef ?? '')?.[1];
  const hosts = facts.verifiedHostIds?.length ? facts.verifiedHostIds : facts.hostId ? [facts.hostId] : [];
  const time = (value?: string) => value && Number.isFinite(Date.parse(value))
    ? <time dateTime={value}>{new Date(value).toLocaleString(i18n?.language)}</time> : t('common.unknown');

  return <div className="knowledge-facts">
    <div className="knowledge-document-context">
      <Tag>{t(facts.experienceKind === 'repair' ? 'knowledge.repairExperience' : 'knowledge.sessionSummary')}</Tag>
      <Tag color={verified ? 'success' : 'default'}>{verified ? labels.verified : labels.unverified}</Tag>
      {incident && <Link to={opsIncidentPath(incident)}>{t('aiOps.incidentTitle', { id: incident })}</Link>}
    </div>
    <dl>
      <dt>{t(verified ? 'aiOps.verifiedHosts' : 'aiOps.observedTarget')}</dt>
      <dd>{hosts.length ? maskChatSecrets(hosts.join(', ')) : t('common.unknown')}
        {facts.generation != null && ` · ${labels.generation} ${facts.generation}`}</dd>
      {!!facts.recommendationScopes?.length && <>
        <dt>{labels.scope}</dt>
        <dd>{facts.recommendationScopes.map(scope => t(`aiOps.scope.${scope}`)).join(' · ')}
          {facts.clusterIds?.map(id => <Tag key={id}>{t('aiOps.clusterRef', { id })}</Tag>)}</dd>
      </>}
      {(facts.startedAt || facts.occurredAt) && <><dt>{t('aiOps.startedAt')}</dt><dd>{time(facts.startedAt ?? facts.occurredAt)}</dd></>}
      {facts.recoveredAt && <><dt>{t('aiOps.recoveredAt')}</dt><dd>{time(facts.recoveredAt)}</dd></>}
      {facts.investigationStatus && <><dt>{t('aiOps.investigation')}</dt><dd>{t(`aiOps.status.${facts.investigationStatus}`, facts.investigationStatus)}</dd></>}
      {facts.repairStatus && <><dt>{t('aiOps.repairStatus')}</dt><dd>{t(`aiOps.status.${facts.repairStatus}`, facts.repairStatus)}</dd></>}
      {facts.createdAt && <><dt>{t('common.createdAt')}</dt><dd>{time(facts.createdAt)}</dd></>}
      {facts.receiptAt && <><dt>{t('aiOps.receiptTime')}</dt><dd>{time(facts.receiptAt)}</dd></>}
      <dt>{labels.verifiedAt}</dt><dd>{time(facts.verifiedAt)}</dd>
      <dt>{labels.operator}</dt><dd>{facts.operatedBy != null ? `#${facts.operatedBy}` : t('common.unknown')}</dd>
      {!!facts.sampleRunIds?.length && <><dt>{t('aiOps.evidence')}</dt><dd>#{facts.sampleRunIds.join(', #')}</dd></>}
      {facts.scriptVersion != null && <><dt>{labels.historical}</dt><dd><OpsScriptVersion version={facts.scriptVersion} /></dd></>}
      {facts.invalidationReason && <><dt>{labels.invalidated}</dt><dd>{maskChatSecrets(facts.invalidationReason)}</dd></>}
    </dl>
  </div>;
}
