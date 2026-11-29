import { useTranslation } from 'react-i18next';
import { theme } from 'antd';
import type { ChatTargetRef } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';

/** Render stored snapshots without looking up current resources or deriving targets from text. */
export default function MessageTargetRefs({ refs }: { refs?: ChatTargetRef[] | null }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  if (refs == null) return null;
  return (
    <details style={{ marginTop: 8, color: token.colorTextSecondary, overflowWrap: 'anywhere' }}>
      <summary>{t('workspace.targetRefs.title', { count: refs.length })}</summary>
      <p>{t('workspace.targetRefs.description')}</p>
      <ul>
        {refs.map((ref, index) => (
          <li key={`${ref.type}:${ref.id}:${ref.generation}:${index}`}>
            {t(`workspace.targetRefs.${ref.type === 'HOST' ? 'host' : 'cluster'}`)}: {maskChatSecrets(ref.name || ref.id)}
            {ref.name && <> · {ref.id}</>}
            {ref.generation != null && <> · {t('workspace.targetRefs.generation', { value: ref.generation })}</>}
            {ref.sourceClusterId && <> · {t('workspace.targetRefs.sourceCluster')}: {maskChatSecrets(ref.sourceClusterName || ref.sourceClusterId)}
              {ref.sourceClusterName && <> ({ref.sourceClusterId})</>}</>}
            {ref.membershipRevision != null && <> · {t('workspace.targetRefs.revision', { value: ref.membershipRevision })}</>}
          </li>
        ))}
      </ul>
    </details>
  );
}
