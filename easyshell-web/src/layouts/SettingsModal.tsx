import { Suspense, lazy, useEffect, useMemo, useState } from 'react';
import { Input, Modal, Spin, Tabs, Typography } from 'antd';
import {
  ApiOutlined, ApartmentOutlined, BulbOutlined, DatabaseOutlined, FileTextOutlined, RobotOutlined,
  SafetyCertificateOutlined, SearchOutlined, TeamOutlined, ToolOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getSettingCatalog } from '../api/system';
import type { SettingDefinitionVO } from '../types';
import './SettingsModal.css';

const AppearanceSettings = lazy(() => import('../pages/system/AppearanceSettings'));
const UsageSettings = lazy(() => import('../pages/system/UsageSettings'));
const SystemConfig = lazy(() => import('../pages/system/config'));
const AiConfig = lazy(() => import('../pages/system/AiProviderSettings'));
const BotConfig = lazy(() => import('../pages/system/bot'));
const RiskConfig = lazy(() => import('../pages/system/risk'));
const AgentConfig = lazy(() => import('../pages/system/agents'));
const MemoryManagement = lazy(() => import('../pages/system/memory'));
const SopManagement = lazy(() => import('../pages/system/sop'));
const Users = lazy(() => import('../pages/system/users'));

const CATEGORY_KEYS = ['general', 'ai', 'agents', 'security', 'channels', 'system', 'advanced', 'memory', 'usage'] as const;
type CategoryKey = typeof CATEGORY_KEYS[number];

const LEGACY_CATEGORIES: Record<string, CategoryKey> = {
  appearance: 'general', config: 'advanced', risk: 'security', bot: 'channels',
  users: 'system', sop: 'memory', 'memory-management': 'memory',
};

function readCategory(): CategoryKey {
  try {
    const raw = new URLSearchParams(window.location.search).get('settings') || '';
    const mapped = LEGACY_CATEGORIES[raw] || raw;
    return CATEGORY_KEYS.includes(mapped as CategoryKey) ? mapped as CategoryKey : 'general';
  } catch {
    return 'general';
  }
}

function writeCategory(category: CategoryKey | null) {
  try {
    const url = new URL(window.location.href);
    if (category) url.searchParams.set('settings', category);
    else url.searchParams.delete('settings');
    window.history.replaceState(window.history.state, '', url.toString());
  } catch {
    // URL state is a convenience; settings still work when history is unavailable.
  }
}

function pageForOwner(owner?: string): CategoryKey {
  switch (owner) {
    case 'ai': return 'ai';
    case 'channels': return 'channels';
    case 'security': return 'security';
    case 'system': return 'system';
    case 'memory':
    case 'sop': return 'memory';
    default: return 'advanced';
  }
}

/** ChatGPT/OpenCode-style settings dialog: categories on the left, settings on the right. */
export default function SettingsModal({ open, onClose }: {
  open: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [active, setActive] = useState<CategoryKey>(() => readCategory());
  const [query, setQuery] = useState('');
  const [focusKey, setFocusKey] = useState<string>();
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const categories = useMemo(() => [
    { key: 'general', label: t('settingsDialog.general', { defaultValue: '通用与外观' }), icon: <BulbOutlined /> },
    { key: 'ai', label: t('settingsDialog.ai', { defaultValue: 'AI 供应商' }), icon: <RobotOutlined /> },
    { key: 'agents', label: t('settingsDialog.agents', { defaultValue: 'Agent' }), icon: <ApartmentOutlined /> },
    { key: 'security', label: t('settingsDialog.risk', { defaultValue: '执行安全' }), icon: <SafetyCertificateOutlined /> },
    { key: 'channels', label: t('settingsDialog.bot', { defaultValue: '消息渠道' }), icon: <ApiOutlined /> },
    { key: 'system', label: t('settingsDialog.system', { defaultValue: '系统与账号' }), icon: <TeamOutlined /> },
    { key: 'advanced', label: t('settingsDialog.advanced', { defaultValue: '高级设置' }), icon: <ToolOutlined /> },
    { key: 'memory', label: t('settingsDialog.memory', { defaultValue: '记忆与知识' }), icon: <DatabaseOutlined /> },
    { key: 'usage', label: t('settingsDialog.usage', { defaultValue: '用量与观察' }), icon: <FileTextOutlined /> },
  ], [t]);

  useEffect(() => {
    if (!open) return;
    setActive(readCategory());
    setQuery('');
    setFocusKey(undefined);
    getSettingCatalog().then(response => {
      if (response.code === 200 && Array.isArray(response.data)) setCatalog(response.data);
    }).catch(() => setCatalog([]));
  }, [open]);

  useEffect(() => {
    if (open) writeCategory(active);
  }, [active, open]);

  const selected = categories.some(item => item.key === active) ? active : 'general';
  const selectedLabel = categories.find(item => item.key === selected)?.label;

  const results = useMemo(() => {
    const term = query.trim().toLowerCase();
    if (!term) return [];
    return catalog.filter(definition => {
      const haystack = [definition.key, definition.ownerPage, definition.section, definition.labelKey,
        definition.descriptionKey, ...(definition.aliases || [])].filter(Boolean).join(' ').toLowerCase();
      return haystack.includes(term);
    }).slice(0, 8);
  }, [catalog, query]);

  const chooseDefinition = (definition: SettingDefinitionVO) => {
    setActive(pageForOwner(definition.ownerPage));
    setFocusKey(definition.key);
    setQuery('');
  };

  const close = () => {
    writeCategory(null);
    onClose();
  };

  const content = selected === 'general' ? <AppearanceSettings />
    : selected === 'ai' ? <AiConfig highlightKey={focusKey} />
      : selected === 'agents' ? <AgentConfig />
        : selected === 'security' ? <RiskConfig />
          : selected === 'channels' ? <BotConfig />
            : selected === 'system' ? <SystemAndAccount />
              : selected === 'advanced' ? <SystemConfig ownerPage="advanced" highlightKey={focusKey} />
                : selected === 'memory' ? <KnowledgeSettings />
                  : <UsageSettings />;

  return <Modal open={open} onCancel={close} footer={null} centered width="min(1120px, calc(100vw - 24px))"
    title={t('settingsDialog.title', { defaultValue: '设置' })} destroyOnHidden
    styles={{ body: { padding: 0, height: 'min(800px, calc(100vh - 140px))', overflow: 'hidden' } }}>
    <div className="settings-dialog-body">
      <nav className="settings-dialog-nav" aria-label={t('settingsDialog.categories', { defaultValue: '设置分类' })}>
        <div className="settings-dialog-search">
          <Input allowClear size="small" prefix={<SearchOutlined />} value={query}
            placeholder={t('settingsDialog.search', { defaultValue: '搜索设置' })}
            aria-label={t('settingsDialog.search', { defaultValue: '搜索设置' })}
            onChange={event => setQuery(event.target.value)} />
          {!!results.length && <div className="settings-dialog-results" role="listbox">
            {results.map(definition => <button type="button" role="option" aria-selected={false} key={definition.key}
              className="settings-dialog-result" onClick={() => chooseDefinition(definition)}>
              <span>{definition.labelKey || definition.key}</span>
              <small>{definition.key}</small>
            </button>)}
          </div>}
          {!!query.trim() && !results.length && <Typography.Text type="secondary" className="settings-dialog-noresult">
            {t('settingsDialog.noResults', { defaultValue: '没有匹配的设置' })}
          </Typography.Text>}
        </div>
        {categories.map(item => <button type="button" key={item.key} className="settings-dialog-nav-item"
          aria-current={selected === item.key ? 'page' : undefined}
          onClick={() => { setActive(item.key as CategoryKey); setFocusKey(undefined); }}>
          <span className="settings-dialog-nav-icon">{item.icon}</span>
          <span>{item.label}</span>
        </button>)}
      </nav>
      <section key={selected} className="settings-dialog-content" aria-label={selectedLabel}>
        <Suspense fallback={<div className="settings-dialog-loading"><Spin /></div>}>
          {content}
        </Suspense>
      </section>
    </div>
  </Modal>;
}

function SystemAndAccount() {
  const { t } = useTranslation();
  return <Tabs size="small" items={[
    { key: 'system', label: t('settingsDialog.systemSettings', { defaultValue: '站点与主机' }), children: <SystemConfig ownerPage="system" /> },
    { key: 'accounts', label: t('settingsDialog.accounts', { defaultValue: '账号管理' }), children: <Users /> },
  ]} />;
}

function KnowledgeSettings() {
  const { t } = useTranslation();
  return <Tabs size="small" items={[
    { key: 'memory', label: t('settingsDialog.memoryEntries', { defaultValue: '记忆条目' }), children: <MemoryManagement /> },
    { key: 'sop', label: t('settingsDialog.sop', { defaultValue: 'SOP' }), children: <SopManagement /> },
  ]} />;
}
