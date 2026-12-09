import { useState } from 'react';
import { Button, Dropdown, Tooltip } from 'antd';
import type { MenuProps } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  CodeOutlined, DeleteOutlined, EllipsisOutlined, InfoCircleOutlined,
  PoweroffOutlined, RedoOutlined, ReloadOutlined, SettingOutlined, SwapOutlined, SyncOutlined,
} from '@ant-design/icons';
import {
  ACTION_LABEL_KEYS, getActionAvailability, type LifecycleAction, type LifecycleHost,
} from './actionAvailability';
import AgentConfigDrawer from './AgentConfigDrawer';
import DeleteHostModal from './DeleteHostModal';
import HostActionConfirmModal from './HostActionConfirmModal';
import ModeSwitchModal from './ModeSwitchModal';
import ReinstallModal from './ReinstallModal';

interface Props {
  host: LifecycleHost;
  compact?: boolean;
  hideViewActions?: boolean;
  showTerminal?: boolean;
  triggerLabel?: string;
  extraItems?: MenuProps['items'];
  onChanged?: () => void;
  onUninstallQueued?: (credentialId: number, attemptId: string) => void;
}

type MenuAction = Exclude<LifecycleAction, 'updateServerUrl'>;
type ModalName = 'config' | 'mode' | 'reinstall' | 'restart' | 'reboot' | 'shutdown' | 'delete';

const ICONS: Record<MenuAction, React.ReactNode> = {
  details: <InfoCircleOutlined />,
  terminal: <CodeOutlined />,
  reinstall: <ReloadOutlined />,
  restartAgent: <SyncOutlined />,
  rebootHost: <RedoOutlined />,
  shutdownHost: <PoweroffOutlined />,
  sendConfig: <SettingOutlined aria-hidden="true" />,
  switchMode: <SwapOutlined />,
  deleteHost: <DeleteOutlined />,
};

export default function HostLifecycleMenu({
  host, compact = false, hideViewActions = false, showTerminal = !hideViewActions, triggerLabel, extraItems,
  onChanged, onUninstallQueued,
}: Props) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [modal, setModal] = useState<ModalName | null>(null);

  const available = (action: MenuAction) => {
    // The unified entry must remain available to older Agents which can migrate but cannot edit runtime config.
    if (action === 'sendConfig' && getActionAvailability(host, 'updateServerUrl').enabled) return { enabled: true };
    return getActionAvailability(host, action);
  };

  const item = (action: MenuAction, danger = false): NonNullable<MenuProps['items']>[number] => {
    const availability = available(action);
    const reason = availability.enabled
      ? undefined
      : t(availability.reasonKey || 'hostLifecycle.reasons.offline', availability.reasonOptions);
    return {
      key: action,
      icon: ICONS[action],
      danger,
      disabled: !availability.enabled,
      label: <Tooltip title={reason}><span title={reason}>
        {t(action === 'sendConfig' ? 'inventoryBatchExperience.configure' : ACTION_LABEL_KEYS[action])}
      </span></Tooltip>,
    };
  };

  const items: MenuProps['items'] = [
    ...(!hideViewActions || showTerminal ? [{
      type: 'group' as const,
      key: 'view',
      label: t('hostLifecycle.groups.view'),
      children: [...(!hideViewActions ? [item('details')] : []), ...(showTerminal ? [item('terminal')] : [])],
    }] : []),
    {
      type: 'group',
      key: 'operate',
      label: t('hostLifecycle.groups.operate'),
      children: [item('reinstall'), item('restartAgent'), item('rebootHost'), item('shutdownHost', true)],
    },
    {
      type: 'group',
      key: 'configure',
      label: t('hostLifecycle.groups.configure'),
      children: [item('sendConfig'), item('switchMode')],
    },
    ...(extraItems?.length ? [{ type: 'divider' as const }, ...extraItems] : []),
    {
      type: 'group',
      key: 'danger',
      label: t('hostLifecycle.groups.danger'),
      children: [item('deleteHost', true)],
    },
  ];

  const onClick: MenuProps['onClick'] = ({ key }) => {
    if (!Object.hasOwn(ICONS, key)) return;
    const action = key as MenuAction;
    if (!available(action).enabled) return;
    const modals: Partial<Record<MenuAction, ModalName>> = {
      sendConfig: 'config',
      switchMode: 'mode',
      reinstall: 'reinstall',
      restartAgent: 'restart',
      rebootHost: 'reboot',
      shutdownHost: 'shutdown',
      deleteHost: 'delete',
    };
    if (action === 'details') {
      navigate(`/host/${host.agentId}`);
      return;
    }
    if (action === 'terminal') {
      navigate(`/terminal/${host.agentId}`);
      return;
    }
    const next = modals[action];
    if (next) setModal(next);
  };

  return <>
    <Dropdown trigger={['click']} autoFocus={compact} menu={{ items, onClick }}>
      {compact
        ? <Button type="text" size="small" aria-haspopup="menu"
            aria-label={triggerLabel ?? t('hostLifecycle.menuAria', { host: host.hostname })}
            icon={<EllipsisOutlined aria-hidden />} />
        : <Button icon={<EllipsisOutlined />}>{t('hostLifecycle.menu')}</Button>}
    </Dropdown>

    {modal === 'config' && <AgentConfigDrawer key={host.agentId} open host={host} onClose={() => setModal(null)} onChanged={onChanged} />}
    {modal === 'mode' && <ModeSwitchModal open host={host} onClose={() => setModal(null)} onChanged={onChanged} />}
    {modal === 'reinstall' && <ReinstallModal open host={host} onClose={() => setModal(null)} onChanged={onChanged} onQueued={onUninstallQueued} />}
    {modal === 'restart' && <HostActionConfirmModal open host={host} action="RESTART_AGENT" onClose={() => setModal(null)} onChanged={onChanged} />}
    {modal === 'reboot' && <HostActionConfirmModal open host={host} action="REBOOT_HOST" onClose={() => setModal(null)} onChanged={onChanged} />}
    {modal === 'shutdown' && <HostActionConfirmModal open host={host} action="SHUTDOWN_HOST" onClose={() => setModal(null)} onChanged={onChanged} />}
    {modal === 'delete' && <DeleteHostModal open host={host} onClose={() => setModal(null)} onChanged={onChanged} onUninstallQueued={onUninstallQueued} />}
  </>;
}
