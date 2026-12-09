import { useTranslation } from 'react-i18next';
import type { ClusterCustomField, ClusterFieldValue } from '../../types';

export default function ClusterMemberFields({ fields, values }: {
  fields?: ClusterCustomField[];
  values?: Record<string, ClusterFieldValue>;
}) {
  const { t } = useTranslation();
  if (!fields?.length) return null;
  return <details className="cluster-workspace-fields">
    <summary>{t('cluster.customFields.title')}</summary>
    <dl>{fields.map(field => {
      const value = values?.[String(field.id)];
      return <div key={field.id}><dt>{field.label}</dt><dd>{(Array.isArray(value) ? value.join(', ') : value) || '—'}</dd></div>;
    })}</dl>
  </details>;
}
