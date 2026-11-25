import { Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ResolvedHostIdentity } from './hostIdentity';

export interface HostIdentityProps {
  identity: ResolvedHostIdentity;
  /** Compact inline rendering for dense summary strips. */
  compact?: boolean;
  /** Whether to show online/offline badge when online !== null. Defaults to true. */
  showOnline?: boolean;
}

export default function HostIdentity({
  identity,
  compact = false,
  showOnline = true,
}: HostIdentityProps) {
  const { t } = useTranslation();

  if (identity.identityUnknown) {
    return (
      <span className="security-host-identity" data-compact={compact || undefined}>
        <strong className="security-host-code">{identity.agentId}</strong>
        <Tag>{t('security.invest.host.unknownIdentity')}</Tag>
        {identity.generationCurrent === false && (
          <Tag color="orange">{t('security.invest.host.historicalGeneration')}</Tag>
        )}
      </span>
    );
  }

  return (
    <span className="security-host-identity" data-compact={compact || undefined}>
      <span className="security-host-primary">
        {identity.hostname && (
          <strong className="security-host-name">{identity.hostname}</strong>
        )}
        {identity.ip && <span className="security-host-ip">{identity.ip}</span>}
        {identity.needsShortId && (
          <Tag className="security-host-short-id">
            {t('security.invest.host.shortId', { id: identity.shortId })}
          </Tag>
        )}
      </span>
      <span className="security-host-badges">
        {showOnline && identity.online !== null && (
          <span
            className="security-host-online"
            data-online={identity.online ? 'true' : 'false'}
          >
            <i aria-hidden="true" />
            {identity.online
              ? t('security.invest.host.online')
              : t('security.invest.host.offline')}
          </span>
        )}
        {identity.generationCurrent === false && (
          <Tag color="orange">{t('security.invest.host.historicalGeneration')}</Tag>
        )}
      </span>
    </span>
  );
}
