import { Suspense, lazy, useMemo, useState } from 'react';
import { Modal, Spin } from 'antd';
import {
  ApiOutlined, ApartmentOutlined, BulbOutlined, DatabaseOutlined, FileProtectOutlined, FileTextOutlined,
  RobotOutlined, SafetyCertificateOutlined, TeamOutlined, ToolOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import './SettingsModal.css';

const AppearanceSettings = lazy(() => import('../pages/system/AppearanceSettings'));
const UsageSettings = lazy(() => import('../pages/system/UsageSettings'));
const SystemConfig = lazy(() => import('../pages/system/config'));
const AiConfig = lazy(() => import('../pages/system/ai'));
const BotConfig = lazy(() => import('../pages/system/bot'));
const RiskConfig = lazy(() => import('../pages/system/risk'));
const AgentConfig = lazy(() => import('../pages/system/agents'));
const MemoryManagement = lazy(() => import('../pages/system/memory'));
const SopManagement = lazy(() => import('../pages/system/sop'));
const Users = lazy(() => import('../pages/system/users'));

/** ChatGPT/OpenCode-style settings dialog: categories on the left, settings on the right. */
export default function SettingsModal({ open, onClose }: {
  open: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [active, setActive] = useState('appearance');
  const categories = useMemo(() => [
    { key: 'appearance', label: t('settingsDialog.appearance', { defaultValue: '外观' }), icon: <BulbOutlined /> },
    { key: 'usage', label: t('settingsDialog.usage', { defaultValue: '用量' }), icon: <FileTextOutlined /> },
    { key: 'config', label: t('settingsDialog.config', { defaultValue: '系统配置' }), icon: <ToolOutlined /> },
    { key: 'ai', label: t('settingsDialog.ai', { defaultValue: 'AI 模型' }), icon: <RobotOutlined /> },
    { key: 'bot', label: t('settingsDialog.bot', { defaultValue: '消息通知' }), icon: <ApiOutlined /> },
    { key: 'risk', label: t('settingsDialog.risk', { defaultValue: '风险策略' }), icon: <SafetyCertificateOutlined /> },
    { key: 'agents', label: t('settingsDialog.agents', { defaultValue: 'Agent 配置' }), icon: <ApartmentOutlined /> },
    { key: 'memory', label: t('settingsDialog.memory', { defaultValue: '记忆与知识' }), icon: <DatabaseOutlined /> },
    { key: 'sop', label: t('settingsDialog.sop', { defaultValue: 'SOP' }), icon: <FileProtectOutlined /> },
    { key: 'users', label: t('settingsDialog.users', { defaultValue: '用户与权限' }), icon: <TeamOutlined /> },
  ], [t]);
  const selected = categories.some(item => item.key === active) ? active : 'appearance';
  const content = selected === 'appearance' ? <AppearanceSettings />
    : selected === 'usage' ? <UsageSettings />
      : selected === 'config' ? <SystemConfig />
        : selected === 'ai' ? <AiConfig />
          : selected === 'bot' ? <BotConfig />
            : selected === 'risk' ? <RiskConfig />
              : selected === 'agents' ? <AgentConfig />
                : selected === 'memory' ? <MemoryManagement />
                  : selected === 'sop' ? <SopManagement />
                    : <Users />;

  return <Modal open={open} onCancel={onClose} footer={null} width="min(1080px, calc(100vw - 32px))"
    title={t('settingsDialog.title', { defaultValue: '设置' })} destroyOnHidden
    styles={{ body: { padding: 0, height: 'min(760px, calc(100vh - 168px))', overflow: 'hidden' } }}>
    <div className="settings-dialog-body">
      <nav className="settings-dialog-nav" aria-label={t('settingsDialog.categories', { defaultValue: '设置分类' })}>
        {categories.map(item => <button type="button" key={item.key} className="settings-dialog-nav-item"
          aria-current={selected === item.key ? 'page' : undefined}
          onClick={() => setActive(item.key)}>
          <span className="settings-dialog-nav-icon">{item.icon}</span>
          <span>{item.label}</span>
        </button>)}
      </nav>
      <section key={selected} className="settings-dialog-content" aria-label={categories.find(item => item.key === selected)?.label}>
        <Suspense fallback={<div className="settings-dialog-loading"><Spin /></div>}>
          {content}
        </Suspense>
      </section>
    </div>
  </Modal>;
}
