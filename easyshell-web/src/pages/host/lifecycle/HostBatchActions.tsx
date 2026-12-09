import { useState } from 'react';
import { Button, Dropdown, Space, type MenuProps } from 'antd';
import { EllipsisOutlined, SettingOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { HostBatchAction, HostBatchPreview, HostBatchReceipt } from '../../../api/hostBatchOperations';
import type { HostCredentialVO } from '../../../types';
import HostBatchActionModal from './HostBatchActionModal';
import { HostBatchHistoryModal, HostBatchReceiptModal } from './HostBatchHistory';
import { batchActionLabels } from './hostBatchTargets';

interface Props {
  /** All selected rows, including rows hidden by filters. */
  selected: readonly HostCredentialVO[];
  /** The selected rows across every page of the active filter results. */
  selectedMatching: readonly HostCredentialVO[];
  ready: boolean;
  onChanged?: () => void;
  onOpenProvisionHistory?: (credentialId: number, attemptId: string) => void;
  inventoryActions?: MenuProps['items'];
  onInventoryAction?: (key: string) => void;
}

type Dialog =
  | { kind: 'action'; action: HostBatchAction }
  | { kind: 'retry'; preview: HostBatchPreview; receipt: HostBatchReceipt }
  | { kind: 'receipt'; receipt: HostBatchReceipt }
  | { kind: 'history' };

export function useHostBatchActions({
  selected, selectedMatching, ready, onChanged, onOpenProvisionHistory, inventoryActions, onInventoryAction,
}: Props) {
  const { t } = useTranslation();
  const [dialog, setDialog] = useState<Dialog | null>(null);
  const history = () => setDialog({ kind: 'history' });
  const close = () => setDialog(null);
  const viewReceipt = (receipt: HostBatchReceipt) => setDialog({ kind: 'receipt', receipt });
  const startAction = (action: HostBatchAction) => setDialog({ kind: 'action', action });
  const menuItem = (key: HostBatchAction, danger = false) => ({
    key, danger, disabled: !ready, label: t(`inventoryBatchExperience.${batchActionLabels[key]}`),
  });

  const controls = selected.length > 0 && (
    <Space wrap size={[8, 8]}>
        <Button type="primary" icon={<SettingOutlined aria-hidden="true" />} disabled={!ready} onClick={() => startAction('UPDATE_CONFIG')}>
          {t('inventoryBatchExperience.configure')}
        </Button>
        <Dropdown trigger={['click']} menu={{
          items: [
            ...(inventoryActions ?? []),
            ...(inventoryActions?.length ? [{ type: 'divider' as const }] : []),
            menuItem('REINSTALL'),
            menuItem('RESTART_AGENT'),
            { type: 'divider' },
            menuItem('REMOVE_RECORD', true),
            menuItem('UNINSTALL', true),
            menuItem('ARCHIVE', true),
          ],
          onClick: ({ key }) => {
            if (Object.hasOwn(batchActionLabels, key)) startAction(key as HostBatchAction);
            else onInventoryAction?.(key);
          },
        }}>
          <Button icon={<EllipsisOutlined aria-hidden="true" />} aria-haspopup="menu">
            {t(inventoryActions ? 'inventoryTable.batchActions' : 'inventoryBatchExperience.batchActions')}
          </Button>
        </Dropdown>
    </Space>
  );

  const dialogs = <>
    {dialog?.kind === 'history' && <HostBatchHistoryModal onClose={close} onView={viewReceipt} />}
    {dialog?.kind === 'receipt' && <HostBatchReceiptModal
      key={dialog.receipt.id}
      initialReceipt={dialog.receipt}
      onClose={close}
      onHistory={history}
      onRetry={(preview, receipt) => setDialog({ kind: 'retry', preview, receipt })}
      onChanged={onChanged}
      onOpenProvisionHistory={onOpenProvisionHistory}
    />}
    {(dialog?.kind === 'action' || dialog?.kind === 'retry') && <HostBatchActionModal
      key={dialog.kind === 'retry' ? dialog.preview.id : dialog.action}
      action={dialog.kind === 'retry' ? dialog.preview.action : dialog.action}
      retryPreview={dialog.kind === 'retry' ? dialog.preview : undefined}
      selected={selected}
      selectedMatching={selectedMatching}
      ready={ready}
      onClose={() => dialog.kind === 'retry' ? viewReceipt(dialog.receipt) : close()}
      onHistory={history}
      onReceipt={receipt => {
        viewReceipt(receipt);
        onChanged?.();
      }}
    />}
  </>;
  return { controls, dialogs, openHistory: history };
}
