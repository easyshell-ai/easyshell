import { Descriptions, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { LifecycleHost } from './actionAvailability';
import { agentServiceOrigin } from './agentServiceOrigin';

export default function AgentConnectionAddresses({ host, recommendedUrl }: {
  host: LifecycleHost;
  recommendedUrl?: string | null;
}) {
  const { t } = useTranslation();
  const reported = agentServiceOrigin(host.runtime?.serverUrl);
  const recommended = agentServiceOrigin(recommendedUrl);
  const address = (value: string) => <Typography.Text code style={{ overflowWrap: 'anywhere' }}>{value}</Typography.Text>;
  return <Descriptions size="small" column={1} items={[
    {
      key: 'current',
      label: t('inventoryBatchExperience.verifiedAddress'),
      // A configuration report is not evidence that the Agent actually returned through this origin.
      children: t('inventoryBatchExperience.unverified'),
    },
    ...(reported ? [{
      key: 'reported',
      label: t('inventoryBatchExperience.reportedAddress'),
      children: address(reported),
    }] : []),
    {
      key: 'recommended',
      label: t('inventoryBatchExperience.recommendedAddress'),
      children: recommended ? address(recommended) : t('inventoryBatchExperience.unavailable'),
    },
  ]} />;
}
