import { Suspense, lazy, useCallback, useEffect, useMemo, useState } from 'react';
import { Input, Modal, Spin, Tabs, Typography } from 'antd';
import {
  ApiOutlined, ApartmentOutlined, ArrowRightOutlined, BulbOutlined, DatabaseOutlined, FileTextOutlined, RobotOutlined,
  FolderOpenOutlined, SafetyCertificateOutlined, SearchOutlined, TeamOutlined, ToolOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { getSettingCatalog } from '../api/system';
import { normalizeLanguage } from '../i18n/localeResources';
import libraryLabels from '../i18n/attachmentLibrary.json';
import { KNOWLEDGE_EXPERIENCE_PATH } from '../router/paths';
import type { SettingDefinitionVO } from '../types';
import { OPEN_SETTINGS_EVENT, type SettingsCategory } from '../utils/settingsNavigation';
import './SettingsModal.css';

const AppearanceSettings = lazy(() => import('../pages/system/AppearanceSettings'));
const UsageSettings = lazy(() => import('../pages/system/UsageSettings'));
const AttachmentLibrary = lazy(() => import('../components/conversation/AttachmentLibrary'));
const SystemConfig = lazy(() => import('../pages/system/config'));
const AiConfig = lazy(() => import('../pages/system/AiProviderSettings'));
const BotConfig = lazy(() => import('../pages/system/bot'));
const RiskConfig = lazy(() => import('../pages/system/risk'));
const AgentConfig = lazy(() => import('../pages/system/agents'));
const Users = lazy(() => import('../pages/system/users'));

const CATEGORY_KEYS = ['general', 'ai', 'agents', 'security', 'channels', 'system', 'advanced', 'memory', 'usage', 'storage'] as const;
type CategoryKey = typeof CATEGORY_KEYS[number];

const MEMORY_SETTING_KEYS = [
  'ai.memory.enabled',
  'ai.memory.retrieval-top-k',
  'ai.memory.similarity-threshold',
  'ai.memory.token-budget-ratio',
  'ai.memory.vector-store-path',
];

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
    case 'memory': return 'memory';
    default: return 'advanced';
  }
}

export default function SettingsModal({ open, onClose }: {
  open: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const close = () => {
    writeCategory(null);
    onClose();
  };
  return <Modal open={open} onCancel={close} footer={null} centered width="var(--settings-dialog-width)"
    title={t('settingsDialog.title')} destroyOnHidden
    className="settings-dialog"
    classNames={{
      container: 'settings-dialog-panel',
      header: 'settings-dialog-header',
      body: 'settings-dialog-viewport',
      close: 'settings-dialog-close',
    }}
    styles={{
      container: { padding: 0, overflow: 'hidden', borderRadius: 16 },
      header: { marginBottom: 0 },
      body: { padding: 0 },
    }}>
    <SettingsContent open={open} close={close} />
  </Modal>;
}

function SettingsContent({ open, close }: { open: boolean; close: () => void }) {
  const { t, i18n } = useTranslation();
  const [active, setActive] = useState<CategoryKey>(() => readCategory());
  const [query, setQuery] = useState('');
  const [focusKey, setFocusKey] = useState<string>();
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const storage = libraryLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)].storage;
  const categories = useMemo(() => [
    { key: 'general', label: t('settingsDialog.general'), icon: <BulbOutlined /> },
    { key: 'ai', label: t('settingsDialog.ai'), icon: <RobotOutlined /> },
    { key: 'agents', label: t('settingsDialog.agents'), icon: <ApartmentOutlined /> },
    { key: 'security', label: t('settingsDialog.risk'), icon: <SafetyCertificateOutlined /> },
    { key: 'channels', label: t('settingsDialog.bot'), icon: <ApiOutlined /> },
    { key: 'advanced', label: t('settingsDialog.advanced'), icon: <ToolOutlined /> },
    { key: 'memory', label: t('settingsDialog.memory'), icon: <DatabaseOutlined /> },
    { key: 'storage', label: storage, icon: <FolderOpenOutlined /> },
    { key: 'usage', label: t('settingsDialog.usage'), icon: <FileTextOutlined /> },
    { key: 'system', label: t('settingsDialog.system'), icon: <TeamOutlined /> },
  ], [storage, t]);

  useEffect(() => {
    if (!open) return;
    const request = new AbortController();
    getSettingCatalog(request.signal).then(response => {
      if (!request.signal.aborted && response.code === 200 && Array.isArray(response.data)) setCatalog(response.data);
    }).catch(() => { if (!request.signal.aborted) setCatalog([]); });
    return () => request.abort();
  }, [open]);

  useEffect(() => {
    if (open) writeCategory(active);
  }, [active, open]);

  useEffect(() => {
    const selectCategory = (event: Event) => {
      setFocusKey(undefined);
      setQuery('');
      const category = (event as CustomEvent<{ category?: SettingsCategory }>).detail?.category;
      if (category && CATEGORY_KEYS.includes(category)) setActive(category);
      else setActive(readCategory());
    };
    window.addEventListener(OPEN_SETTINGS_EVENT, selectCategory);
    return () => window.removeEventListener(OPEN_SETTINGS_EVENT, selectCategory);
  }, []);

  const selected = categories.some(item => item.key === active) ? active : 'general';
  const selectedLabel = categories.find(item => item.key === selected)?.label;

  const labelFor = useCallback((definition: SettingDefinitionVO) => {
    const label = definition.labelKey && i18n.exists(definition.labelKey) ? t(definition.labelKey) : '';
    return label || (definition.descriptionKey && i18n.exists(definition.descriptionKey) ? t(definition.descriptionKey) : definition.key);
  }, [i18n, t]);

  const results = useMemo(() => {
    const term = query.trim().toLowerCase();
    if (!term) return [];
    const categoryLabel = (owner?: string) => categories.find(item => item.key === pageForOwner(owner))?.label ?? '';
    return catalog.filter(definition => {
      if (definition.supportStatus !== 'SUPPORTED' || definition.visibility === 'diagnostic') return false;
      if (definition.key.startsWith('ai.sop.') || definition.key.startsWith('ai.memory.embedding-')) return false;
      if (definition.ownerPage === 'memory' && !MEMORY_SETTING_KEYS.includes(definition.key)) return false;
      // Most settings use their short description as the visible label; only a few
      // have a dedicated label key. Never show a raw config.label.* key in results.
      const translated = (key?: string) => key && i18n.exists(key) ? t(key) : '';
      const label = labelFor(definition);
      const description = translated(definition.descriptionKey);
      const haystack = [definition.key, definition.ownerPage, definition.section, definition.labelKey,
        definition.descriptionKey, label, description, categoryLabel(definition.ownerPage),
        ...(definition.aliases || [])].filter(Boolean).join(' ').toLowerCase();
      return haystack.includes(term);
    }).slice(0, 8);
  }, [catalog, query, categories, t, i18n, labelFor]);

  const chooseDefinition = (definition: SettingDefinitionVO) => {
    setActive(pageForOwner(definition.ownerPage));
    setFocusKey(definition.key);
    setQuery('');
  };

  const content = selected === 'storage' ? <AttachmentLibrary />
    : selected === 'general' ? <AppearanceSettings />
    : selected === 'ai' ? <AiConfig highlightKey={focusKey} />
      : selected === 'agents' ? <AgentConfig />
        : selected === 'security' ? <RiskConfig />
          : selected === 'channels' ? <BotConfig />
            : selected === 'system' ? <SystemAndAccount focusKey={focusKey} />
              : selected === 'advanced' ? <SystemConfig ownerPage="advanced" highlightKey={focusKey} />
                 : selected === 'memory' ? <MemorySettings focusKey={focusKey} onNavigate={close} />
                  : <UsageSettings />;

  return <div className="settings-dialog-body">
      <div className="settings-dialog-side">
        <div className="settings-dialog-search">
          <Input allowClear size="small" prefix={<SearchOutlined />} value={query}
            placeholder={t('settingsDialog.search')}
            aria-label={t('settingsDialog.search')}
            onChange={event => setQuery(event.target.value)} />
          {!!results.length && <div className="settings-dialog-results" role="listbox">
            {results.map(definition => <button type="button" role="option" aria-selected={false} key={definition.key}
              className="settings-dialog-result" onClick={() => chooseDefinition(definition)}>
              <span>{labelFor(definition)}</span>
              <small>{categories.find(item => item.key === pageForOwner(definition.ownerPage))?.label}</small>
            </button>)}
          </div>}
          {!!query.trim() && !results.length && <Typography.Text type="secondary" className="settings-dialog-noresult">
            {t('settingsDialog.noResults')}
          </Typography.Text>}
        </div>
        <nav className="settings-dialog-nav" aria-label={t('settingsDialog.categories')}>
          {categories.map(item => <button type="button" key={item.key} className="settings-dialog-nav-item"
            aria-current={selected === item.key ? 'page' : undefined}
            onClick={() => { setActive(item.key as CategoryKey); setFocusKey(undefined); }}>
            <span className="settings-dialog-nav-icon">{item.icon}</span>
            <span>{item.label}</span>
          </button>)}
        </nav>
      </div>
      <section key={selected} className="settings-dialog-content" aria-label={selectedLabel}>
        <Suspense fallback={<div className="settings-dialog-loading"><Spin /></div>}>
          {content}
        </Suspense>
      </section>
    </div>;
}

function SystemAndAccount({ focusKey }: { focusKey?: string }) {
  const { t } = useTranslation();
  return <Tabs size="small" items={[
    { key: 'system', label: t('settingsDialog.systemSettings'), children: <SystemConfig ownerPage="system" highlightKey={focusKey} /> },
    { key: 'accounts', label: t('settingsDialog.accounts'), children: <Users /> },
  ]} />;
}

function MemorySettings({ focusKey, onNavigate }: { focusKey?: string; onNavigate: () => void }) {
  const { t } = useTranslation();
  return <>
    <div className="settings-inline-head">
      <h2 className="settings-section-title">{t('memory.parameters')}</h2>
      <Link to={KNOWLEDGE_EXPERIENCE_PATH} onClick={event => {
        if (event.button === 0 && !event.defaultPrevented && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey) onNavigate();
      }}>
        {t('knowledge.sectionExperience')} <ArrowRightOutlined aria-hidden="true" />
      </Link>
    </div>
    <SystemConfig compact highlightKey={focusKey} keys={MEMORY_SETTING_KEYS} />
  </>;
}
