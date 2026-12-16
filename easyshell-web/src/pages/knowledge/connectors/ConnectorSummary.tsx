import { Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { Connector } from '../../../api/connectorManagement';
import { useDocumentLabels } from '../documentTools';
import { explain, useConnectorLabels } from './labels';

export default function ConnectorSummary({ source }: { source: Connector }) {
  const { t, i18n } = useTranslation();
  const l = useConnectorLabels();
  const doc = useDocumentLabels();
  const time = source.lastTrialAt && Number.isFinite(Date.parse(source.lastTrialAt))
    ? <time dateTime={source.lastTrialAt}>{new Date(source.lastTrialAt).toLocaleString(i18n.language)}</time> : '—';
  return <span className="kc-summary-text">
    <span className="kc-row">
      <strong><bdi>{source.name}</bdi></strong>
      <Tag color={source.enabled ? 'success' : undefined}>{t(source.enabled ? 'common.enabled' : 'common.disabled')}</Tag>
      {source.enabled && <Tag>{source.automatic ? l.automatic : l.manual}</Tag>}
    </span>
    {source.description && <span>{source.description}</span>}
    <span className="knowledge-document-context">
      <span>{source.type === 'DIFY' ? 'Dify Classic' : 'HTTP JSON'}</span>
      <span>{doc.version} {source.version}</span>
      <span>{l.lastTrial}: {time}</span>
      {source.latencyMs != null && <span>{source.latencyMs} ms</span>}
    </span>
    {source.failure && <span className="kc-error">{explain(l, source.failure)}</span>}
  </span>;
}
