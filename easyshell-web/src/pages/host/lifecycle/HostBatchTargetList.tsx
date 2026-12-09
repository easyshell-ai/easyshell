import type { ReactNode } from 'react';
import { Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBatchPreviewTarget } from '../../../api/hostBatchOperations';
import { publicId } from './hostBatchTargets';
import './hostBatchActions.css';

type TargetIdentity = Pick<HostBatchPreviewTarget, 'agentId' | 'credentialId' | 'label' | 'ip'>;

export function TargetIdentityText({ target, extra }: { target: TargetIdentity; extra?: ReactNode }) {
  const { t } = useTranslation();
  const agentId = publicId(target.agentId);
  return <div className="host-batch-target-identity">
    <Typography.Text strong>{target.label}</Typography.Text>
    {extra}
    <Space wrap size={[8, 2]} className="host-batch-target-ids">
      <Typography.Text type="secondary">{t('inventoryBatchExperience.ipAddress', { ip: target.ip || '—' })}</Typography.Text>
      {agentId && <Typography.Text type="secondary">{t('inventoryBatchExperience.agentId', { id: agentId })}</Typography.Text>}
      {target.credentialId != null && <Typography.Text type="secondary">
        {t('inventoryBatchExperience.credentialId', { id: target.credentialId })}
      </Typography.Text>}
    </Space>
  </div>;
}

export function BatchTargetTag({ code, color }: { code: string; color: string }) {
  const { t } = useTranslation();
  return <Tag color={color} className="host-batch-tag">{t(`inventoryBatchExperience.status.${code}`)}</Tag>;
}

export default function HostBatchTargetList<T extends TargetIdentity>({ targets, renderDetails }: {
  targets: readonly T[];
  renderDetails?: (target: T) => ReactNode;
}) {
  return <ul className="host-batch-targets">
    {targets.map((target, index) => <li key={`${target.agentId || ''}:${target.credentialId ?? ''}:${index}`}>
      <TargetIdentityText target={target} />
      {renderDetails && <div className="host-batch-target-detail">{renderDetails(target)}</div>}
    </li>)}
  </ul>;
}
