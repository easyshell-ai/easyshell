import { useLayoutEffect, useRef, useState } from 'react';
import { useHostKey, useHostOwner } from './useHostOwner';
import { Alert, Button, Descriptions, Dropdown, Input, Modal, Space, Tooltip, message } from 'antd';
import type { MenuProps } from 'antd';
import { EllipsisOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { HostCredentialVO, HostManagedConfirmation } from '../../types';
import { isActiveProvision, canDeployProvision } from './provisionState';
import { takeoverBlockers } from './provisionHistoryPresentation';
import { executeManagedOperation, prepareManagedOperation, reconcileProvision, takeoverProvision } from '../../api/provision';
import ProvisionHistory from './ProvisionHistory';

interface Props {
  record: HostCredentialVO;
  onDeploy: (id: number) => void;
  onArchive: (id: number) => void;
  onUpdated?: (record: HostCredentialVO) => void;
  onHistory?: (id: number, attemptId?: string) => void;
  onEditAppearance?: () => void;
  tableLayout?: 'wide' | 'compact';
  triggerLabel?: string;
}

export default function ConnectionActions(props: Props) {
  const { record } = props;
  const key = useHostKey(record.id, record.targetRevision, record.ip, record.agentId, record.generation,
    record.hostKeySha256, record.archived, record.latestAttemptId, record.managedInstallAvailable,
    record.eligibleRevision, record.provisionStatus);
  return <TargetActions key={key} {...props} />;
}

function TargetActions({
  record, onDeploy, onArchive, onUpdated, onHistory, onEditAppearance, tableLayout, triggerLabel,
}: Props) {
  const { t } = useTranslation();
  const [history, setHistory] = useState(false);
  const [confirmation, setConfirmation] = useState<HostManagedConfirmation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [takeoverOpen, setTakeoverOpen] = useState(false);
  const [takeoverIp, setTakeoverIp] = useState('');
  const [takeoverError, setTakeoverError] = useState<string | null>(null);
  const [takeoverBusy, setTakeoverBusy] = useState(false);
  const lock = useRef(false);
  const current = useHostOwner();
  const archiveDialog = useRef<ReturnType<typeof Modal.confirm> | null>(null);
  useLayoutEffect(() => () => { archiveDialog.current?.destroy(); }, []);
  const available = !record.archived && !record.agentId && !isActiveProvision(record)
    && typeof record.targetRevision === 'number' && record.targetRevision > 0;
  const managedReviewAvailable = available && Boolean(record.managedInstallAvailable);
  const action = async (operation: 'INSPECT' | 'REINSTALL' | 'UNINSTALL' | 'EXECUTE') => {
    if (!current() || !record.id || lock.current || !available || (operation !== 'INSPECT' && !managedReviewAvailable)) return;
    lock.current = true; setBusy(true); setError(null);
    const id = record.id;
    try {
      if (operation === 'REINSTALL' || operation === 'UNINSTALL') {
        const response = await prepareManagedOperation(id, operation);
        if (!current()) return;
        if (response.code !== 200 || !response.data?.id || !response.data.installId || !Number.isSafeInteger(response.data.installRevision) || response.data.installRevision < 1 || !Number.isFinite(Date.parse(response.data.expiresAt)) || response.data.operation !== operation || response.data.targetRevision !== record.targetRevision) throw new Error('prepare');
        setConfirmation(response.data);
      } else {
        if (operation === 'EXECUTE' && (!confirmation || confirmation.targetRevision !== record.targetRevision || Date.parse(confirmation.expiresAt) <= Date.now())) throw new Error('expired');
        const response = operation === 'INSPECT' ? await reconcileProvision(id) : await executeManagedOperation(id, confirmation!.id);
        if (!current()) return;
        if (response.code !== 200 || response.data?.id !== id || response.data.targetRevision !== record.targetRevision) throw new Error('write');
        onUpdated?.(response.data); setConfirmation(null);
      }
    } catch {
      if (current()) {
        if (tableLayout) message.warning(t('host.managedUnavailable'));
        else setError(t('host.managedUnavailable'));
        setConfirmation(null);
      }
    }
    finally { if (current()) { lock.current = false; setBusy(false); } }
  };
  const takeoverAvailable = available && !takeoverBlockers.has(record.attemptSummary ?? '')
    && ['EXISTING_INSTALLATION', 'BLOCKED_EXISTING_INSTALLATION', 'FAILED', 'INTERRUPTED_UNKNOWN'].includes(record.provisionStatus);
  const takeoverPrimary = takeoverAvailable && ['EXISTING_INSTALLATION', 'BLOCKED_EXISTING_INSTALLATION'].includes(record.provisionStatus);
  const deployAvailable = canDeployProvision(record);
  const takeoverConfirmed = Boolean(record.ip) && takeoverIp.trim().toLowerCase() === record.ip.toLowerCase();
  const openTakeover = () => { setTakeoverError(null); setTakeoverIp(''); setTakeoverOpen(true); };
  const submitTakeover = async () => {
    if (!current() || !record.id || lock.current || !takeoverAvailable || !takeoverConfirmed) return;
    lock.current = true;
    setTakeoverBusy(true); setTakeoverError(null);
    try {
      const response = await takeoverProvision(record.id, takeoverIp.trim());
      if (!current()) return;
      if (response.code !== 200 || response.data?.id !== record.id || response.data.targetRevision !== record.targetRevision) throw new Error('takeover');
      onUpdated?.(response.data);
      setTakeoverOpen(false); setTakeoverIp('');
      message.success(t('host.takeoverQueued'));
      if (response.data.latestAttemptId) onHistory?.(record.id, response.data.latestAttemptId);
    } catch {
      if (current()) setTakeoverError(t('host.takeoverFailed'));
    } finally {
      if (current()) { lock.current = false; setTakeoverBusy(false); }
    }
  };
  const confirmArchive = () => {
    if (!record.id || !current() || lock.current) return;
    archiveDialog.current = Modal.confirm({
      title: t('host.archiveRecord'),
      okText: t('common.confirm'),
      cancelText: t('common.cancel'),
      onOk: () => { if (current() && !lock.current) return onArchive(record.id!); },
    });
  };
  const openHistory = () => {
    if (record.id == null) return;
    if (onHistory) onHistory(record.id);
    else setHistory(true);
  };
  const historyItem = { key: 'history', label: t('host.attemptHistory'), onClick: openHistory };
  const rowTrigger = <Button type="text" size="small" aria-haspopup="menu" aria-label={triggerLabel}
    icon={<EllipsisOutlined aria-hidden />} disabled={!record.id} />;
  if (record.archived || record.agentId) {
    if (tableLayout) return <div className="inventory-row-actions">
      <Dropdown menu={{ items: [historyItem] }} trigger={['click']} autoFocus disabled={!record.id}>
        {rowTrigger}
      </Dropdown>
      {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    </div>;
    return <Space size={[8, 8]} wrap>
      <Button disabled={!record.id} onClick={openHistory}>{t('host.attemptHistory')}</Button>
      {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    </Space>;
  }

  const menuItems: MenuProps['items'] = [];
  if (tableLayout !== 'wide' && !deployAvailable && !takeoverPrimary) {
    menuItems.push({ key: 'inspect', label: t('host.inspectTarget'), disabled: !record.id || busy || !available });
  }
  if (tableLayout !== 'wide' && deployAvailable && !takeoverPrimary) {
    menuItems.push({ key: 'deploy', label: t('host.deploy'), disabled: !record.id || busy });
  }
  if (managedReviewAvailable) {
    menuItems.push(
      { key: 'reinstall', label: t('host.managedReinstall'), disabled: !record.id || busy },
      { key: 'uninstall', label: t('host.managedUninstall'), disabled: !record.id || busy, danger: true },
    );
  }
  if (takeoverAvailable && (tableLayout || !takeoverPrimary)) {
    menuItems.push({ key: 'takeover', label: t('host.takeoverExisting'), disabled: !record.id || busy, danger: true });
  }
  if (tableLayout) {
    menuItems.push(historyItem);
    if (onEditAppearance) menuItems.push({ key: 'appearance', label: t('inventoryAppearance.edit'), onClick: onEditAppearance });
  }
  if (menuItems.length) menuItems.push({ type: 'divider' });
  menuItems.push({ key: 'archive', label: t('host.archiveRecord'), disabled: !record.id || busy, danger: true });

  const onMenuClick: MenuProps['onClick'] = ({ key }) => {
    switch (key) {
      case 'inspect': void action('INSPECT'); break;
      case 'deploy': if (record.id) onDeploy(record.id); break;
      case 'reinstall': void action('REINSTALL'); break;
      case 'uninstall': void action('UNINSTALL'); break;
      case 'takeover': openTakeover(); break;
      case 'archive': confirmArchive(); break;
    }
  };

  const primary = takeoverPrimary
    ? <Button danger loading={busy} disabled={!record.id || busy} onClick={openTakeover}>{t('host.takeoverExisting')}</Button>
    : deployAvailable
      ? <Button type="primary" loading={busy} disabled={!record.id || busy} onClick={() => { if (record.id) onDeploy(record.id); }}>{t('host.deploy')}</Button>
      : <Tooltip title={!available ? t('host.eligibilityUnavailable') : undefined}>
        <Button loading={busy} disabled={!record.id || busy || !available} onClick={() => void action('INSPECT')}>{t('host.inspectTarget')}</Button>
      </Tooltip>;

  const dropdown = <Dropdown menu={{ items: menuItems, onClick: onMenuClick }} trigger={['click']}
    autoFocus={!!tableLayout} disabled={!record.id}>
    {tableLayout ? rowTrigger : <Button icon={<EllipsisOutlined />}>{t('common.actions')}</Button>}
  </Dropdown>;
  const shortcutLabel = t(deployAvailable ? 'host.deploy' : 'host.inspectTarget');

  return <>
    {tableLayout ? <div className="inventory-row-actions">
      {tableLayout === 'wide' && !takeoverPrimary && available && <Button type="text" size="small"
        className="inventory-row-shortcut" title={shortcutLabel} loading={busy} disabled={!record.id || busy}
        onClick={() => {
          if (!record.id) return;
          if (deployAvailable) onDeploy(record.id);
          else void action('INSPECT');
        }}>{shortcutLabel}</Button>}
      {dropdown}
    </div> : <Space size={[8, 8]} wrap>
      {primary}
      <Button disabled={!record.id} onClick={openHistory}>{t('host.attemptHistory')}</Button>
      {dropdown}
    </Space>}
    {error && <Alert type="warning" showIcon title={error} style={{ width: '100%' }} />}
    {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    <Modal open={managedReviewAvailable && !!confirmation} title={t('host.managedReview')} onCancel={() => { if (!busy) setConfirmation(null); }} onOk={() => void action('EXECUTE')} confirmLoading={busy}
      width="min(560px, calc(100vw - 24px))"
      okButtonProps={{ disabled: !confirmation || busy }}>
      {confirmation && <Descriptions column={1} items={Object.entries(confirmation).filter(([key]) => key !== 'id').map(([key, value]) => ({ key, label: key, children: String(value) }))} />}
    </Modal>
    <Modal open={takeoverAvailable && takeoverOpen} title={t('host.takeoverTitle')} onCancel={() => { if (!takeoverBusy) setTakeoverOpen(false); }}
      onOk={() => void submitTakeover()} confirmLoading={takeoverBusy}
      okText={t('host.takeoverExisting')} okButtonProps={{ danger: true, disabled: takeoverBusy || !takeoverConfirmed }}
      width="min(560px, calc(100vw - 24px))">
      <Alert type="warning" showIcon title={t('host.takeoverWarning')} style={{ marginBottom: 12 }} />
      {['EXISTING_INSTALLATION', 'BLOCKED_EXISTING_INSTALLATION'].includes(record.provisionStatus) && (
        <Alert type="info" showIcon title={t('host.existingInstallationHint')} style={{ marginBottom: 12 }} />
      )}
      <div style={{ marginBottom: 8 }}>{t('host.takeoverConfirmLabel', { ip: record.ip })}</div>
      <Input value={takeoverIp} onChange={event => setTakeoverIp(event.target.value)} placeholder={record.ip} autoComplete="off" />
      {takeoverError && <Alert type="error" showIcon title={takeoverError} style={{ marginTop: 12 }} />}
    </Modal>
  </>;
}
