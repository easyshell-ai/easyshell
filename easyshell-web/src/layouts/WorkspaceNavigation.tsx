import { useEffect, useRef, useState } from 'react';
import {
  AppstoreOutlined, ArrowLeftOutlined, ArrowUpOutlined, AuditOutlined, BookOutlined, CloseOutlined,
  CheckSquareOutlined, ClockCircleOutlined, ClusterOutlined, CodeOutlined, DashboardOutlined,
  DesktopOutlined, FileTextOutlined, FolderOpenOutlined, HistoryOutlined, LineChartOutlined,
  MessageOutlined, PartitionOutlined, PlayCircleOutlined, PlusOutlined, RadarChartOutlined,
  SearchOutlined, SecurityScanOutlined, SettingOutlined, ToolOutlined, ApiOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { preloadPage } from '../router/lazyPages';
import { KNOWLEDGE_EXPERIENCE_PATH, OPS_INCIDENTS_PATH, OPS_PLANS_PATH } from '../router/paths';
import PaneDivider from './PaneDivider';
import { workspaces, type Workspace } from './navigation';
import type { usePaneWidth } from './usePaneWidth';
import type { ChatResume } from './workspaceSlots';
import './WorkspaceNavigation.css';

const icons: Record<string, React.ReactNode> = {
  '/overview': <DashboardOutlined />, '/ai/chat': <MessageOutlined />, '/knowledge': <BookOutlined />,
  '/host': <DesktopOutlined />, '/cluster': <ClusterOutlined />, '/terminal': <CodeOutlined />,
  '/files': <FolderOpenOutlined />, '/monitor': <LineChartOutlined />, '/security': <SecurityScanOutlined />,
  [OPS_PLANS_PATH]: <RadarChartOutlined />, [OPS_INCIDENTS_PATH]: <HistoryOutlined />,
  '/ai/inspection': <ClockCircleOutlined />, '/script': <FileTextOutlined />, '/workflow': <PartitionOutlined />,
  '/task': <PlayCircleOutlined />, '/approvals': <CheckSquareOutlined />, '/audit': <AuditOutlined />,
  [KNOWLEDGE_EXPERIENCE_PATH]: <HistoryOutlined />, '/knowledge?section=skills': <ToolOutlined />,
  '/knowledge?section=mcp': <ApiOutlined />,
};

const modeIcons: Record<Workspace['key'], React.ReactNode> = {
  chat: icons['/ai/chat'], ops: icons[OPS_PLANS_PATH], resources: icons['/host'],
  automation: icons['/workflow'], knowledge: icons['/knowledge'], review: icons['/approvals'], settings: <SettingOutlined />,
};

interface Props {
  workspace: Workspace;
  selected?: string;
  mobile: boolean;
  collapsed: boolean;
  pane: ReturnType<typeof usePaneWidth>;
  resume: ChatResume | null;
  onNavigate: (path: string) => void;
  onToggle: () => void;
  onSettings: () => void;
  onSearch: () => void;
  sidebarRef: (node: HTMLDivElement | null) => void;
  installedVersion?: string;
  update?: { label: string; url: string; version: string };
}

export default function WorkspaceNavigation({
  workspace, selected, mobile, collapsed, pane, resume, onNavigate, onToggle,
  onSettings, onSearch, sidebarRef, installedVersion, update,
}: Props) {
  const { t, i18n } = useTranslation();
  const [preview, setPreview] = useState<Workspace | null>(null);
  const mode = preview ?? workspace;
  const nav = useRef<HTMLElement>(null);
  useEffect(() => {
    nav.current?.querySelector('.es-mode[aria-pressed="true"]')?.scrollIntoView?.({ block: 'nearest' });
    nav.current?.querySelector('.es-destination[aria-current="page"]')?.scrollIntoView?.({ block: 'nearest' });
  }, [mode, selected, collapsed, i18n.language]);

  const activate = (next: Workspace) => {
    if (next.key === 'settings') return onSettings();
    if (mobile && (next.key !== 'chat' || workspace.key === 'chat')) {
      setPreview(next);
      return;
    }
    if (next === workspace) return onToggle();
    if (collapsed) onToggle();
    onNavigate(next.key === 'chat' && resume ? resume.path : next.items[0].path);
  };
  const modeButton = (item: Workspace) => {
    const label = t(item.label);
    return <button key={item.key} type="button" className={`es-mode es-mode-${item.key}`} aria-label={label}
      title={label} aria-pressed={item === mode} onClick={() => activate(item)}
      onMouseEnter={() => preloadPage(item.items[0].path)}>
      {modeIcons[item.key]}
      <span aria-hidden="true" className="es-mode-label">{t(`nav.rail.compact.${item.key}`)}</span>
    </button>;
  };
  const upgradeLink = update && <a className="workspace-version-update" href={update.url} target="_blank"
    rel="noopener noreferrer" title={update.label} aria-label={update.label}>
    <ArrowUpOutlined aria-hidden />
    {!collapsed && <span>{t('header.version_update', { version: `v${update.version}` })}</span>}
  </a>;
  const searchButton = <button type="button" className={collapsed ? 'es-mode' : undefined}
    title={t('nav.rail.search')} aria-label={t('nav.rail.search')} onClick={onSearch}><SearchOutlined /></button>;
  return <nav ref={nav} className="workspace-menu" aria-label={t('header.sidebar_navigation')}>
    <div className="es-mode-rail">
      <div className="es-rail-logo"><img src="/logo.png" alt="EasyShell" width={28} height={28} /></div>
      <div className="es-mode-list">
        {workspaces.filter(item => item.key !== 'review' && item.key !== 'settings').map(modeButton)}
      </div>
      <div className="es-rail-bottom">
        {collapsed && <>
          {searchButton}
          {upgradeLink}
        </>}
        {workspaces.filter(item => item.key === 'review' || item.key === 'settings').map(modeButton)}
      </div>
    </div>
    <div className="es-workspace-pane" hidden={collapsed}>
      <div className="es-pane-title">
        <strong>{mode.key === 'chat' ? 'EasyShell' : t(mode.label)}</strong>
        {mobile
          ? <button type="button" aria-label={t('common.close')} onClick={onToggle}><CloseOutlined /></button>
          : mode.key !== 'chat' && searchButton}
      </div>
      <div ref={sidebarRef} className="es-chat-slot" hidden={mode.key !== 'chat'} />
      {mode.key !== 'chat' && <div className="es-destinations" key={mode.key}>
        <button type="button" className="es-create-chat" onClick={() => onNavigate('/ai/chat')}>
          <PlusOutlined />{t('ai.chat.new_chat')}
        </button>
        {mode.items.map(({ path, label }) => <button type="button" key={path} className="es-destination" aria-label={t(label)}
          aria-current={selected === path ? 'page' : undefined} onClick={() => onNavigate(path)}>
          {icons[path] ?? <SettingOutlined />}<span>{t(label)}</span>
        </button>)}
        {resume && <div className="es-resume">
          <div>{t('nav.rail.resume')}</div>
          <button type="button" className="es-destination" onClick={() => onNavigate(resume.path)}>
            <ArrowLeftOutlined /><span title={resume.title}>{resume.title}</span>
          </button>
        </div>}
      </div>}
      <div className="workspace-sidebar-footer">
        {mode.key === 'chat' && <div className="es-quick-tools" role="group" aria-label={t('nav.group.common_tools')}>
          <button type="button" aria-label={t('nav.terminal')} onClick={() => onNavigate('/terminal')}>
            <CodeOutlined />{t('nav.terminal')}
          </button>
          <button type="button" aria-label={t('nav.monitor')} onClick={() => onNavigate('/monitor')}>
            <LineChartOutlined />{t('nav.monitor')}
          </button>
        </div>}
        <button type="button" className="es-open-switcher" onClick={onSearch}>
          <AppstoreOutlined />{t('nav.rail.all')}
          {!mobile && <kbd>{/Mac|iPhone|iPad/.test(navigator.platform) ? '⌘ K' : 'Ctrl K'}</kbd>}
        </button>
        <div className="workspace-version">
          <span>EasyShell{installedVersion ? ` v${installedVersion.replace(/^v/i, '')}` : ''}</span>
          {!collapsed && upgradeLink}
        </div>
      </div>
    </div>
    {!mobile && !collapsed && <PaneDivider {...pane} />}
  </nav>;
}
