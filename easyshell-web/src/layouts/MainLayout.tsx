import { useState, useEffect, useMemo, useSyncExternalStore, useRef, useLayoutEffect, useCallback } from 'react';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { Outlet, useNavigate, useLocation, Link } from 'react-router-dom';
import { Layout, Menu, Space, Breadcrumb, theme, Divider, Drawer, Button, Tooltip } from 'antd';
import { ArrowUpOutlined, RadarChartOutlined, SettingOutlined } from '@ant-design/icons';
import { DashboardOutlined, DesktopOutlined, CodeOutlined, PlayCircleOutlined, ClusterOutlined, AuditOutlined, MenuFoldOutlined, MenuUnfoldOutlined, TeamOutlined, ToolOutlined, RobotOutlined, SafetyCertificateOutlined, MessageOutlined, ClockCircleOutlined, FileTextOutlined, CheckSquareOutlined, BulbOutlined, FileProtectOutlined, MenuOutlined, ApiOutlined, PartitionOutlined, FieldTimeOutlined, SafetyOutlined, SecurityScanOutlined, FolderOpenOutlined, ShopOutlined, BookOutlined } from '@ant-design/icons';
import type { MenuProps } from 'antd';
import { useTheme } from '../contexts/themeContext';
import { useTranslation } from 'react-i18next';
import { VerifiedSessionContext, type VerifiedSession } from '../contexts/verifiedSession';
import { getMe } from '../api/auth';
import { useResponsive } from '../hooks/useResponsive';
import { useVersion } from '../hooks/useVersion';
import { useReleaseUpdate } from '../hooks/useReleaseUpdate';
import { OPS_PLANS_PATH, opsPlansPath, readOpsPlansPage } from '../router/paths';
import { HEADER_HEIGHT, MOBILE_DRAWER_WIDTH, SIDEBAR_COLLAPSED_WIDTH, SIDEBAR_WIDTH } from './layoutConstants';
import { navigationSections, primaryNavigationDestinations, resolveNavigation, getNavigationBreadcrumbs } from './navigation';
import HeaderActions from './HeaderActions';
import SettingsModal from './SettingsModal';
import { OPEN_SETTINGS_EVENT } from '../utils/settingsNavigation';
import './MainLayout.css';

const { Header, Sider, Content } = Layout;
// Match the URL fragments of the published guides.
const upgradeDocs: Partial<Record<string, [locale: string, anchor: string]>> = {
  'zh-CN': ['zh-cn', '%E6%9B%B4%E6%96%B0'],
  'zh-TW': ['zh-tw', '%E6%9B%B4%E6%96%B0'],
  'ja-JP': ['ja', '%E3%82%A2%E3%83%83%E3%83%97%E3%83%87%E3%83%BC%E3%83%88'],
  'ko-KR': ['ko', '%EC%97%85%EB%8D%B0%EC%9D%B4%ED%8A%B8'],
  'ru-RU': ['ru', '%D0%BE%D0%B1%D0%BD%D0%BE%D0%B2%D0%BB%D0%B5%D0%BD%D0%B8%D0%B5'],
};

function upgradeGuideUrl(language: string) {
  const [locale, anchor] = upgradeDocs[language] ?? ['', 'update'];
  return `https://docs.easyshell.ai/${locale ? `${locale}/` : ''}getting-started/quick-start/#${anchor}`;
}

const icons: Record<string, React.ReactNode> = {
  '/system/usage': <FileTextOutlined />, '/system/appearance': <BulbOutlined />, '/overview': <DashboardOutlined />, '/host': <DesktopOutlined />, '/cluster': <ClusterOutlined />,
  '/script': <CodeOutlined />, '/market': <ShopOutlined />, '/task': <PlayCircleOutlined />, '/workflow': <PartitionOutlined />,
  '/workflow/run': <FieldTimeOutlined />, '/ai/scheduled': <ClockCircleOutlined />, '/ai/inspection': <FileProtectOutlined />,
  [OPS_PLANS_PATH]: <RadarChartOutlined />,
  '/ai/chat': <MessageOutlined />, '/ai/reports': <FileTextOutlined />, '/security': <SecurityScanOutlined />, '/knowledge': <BookOutlined />, '/monitor': <SafetyOutlined />, '/terminal': <CodeOutlined />, '/files': <FolderOpenOutlined />, '/system/agents': <RobotOutlined />,
  '/system/ai': <RobotOutlined />,
   '/approvals': <CheckSquareOutlined />, '/ai/approval': <CheckSquareOutlined />, '/workflow/approvals': <SafetyOutlined />, '/audit': <AuditOutlined />,
  '/system/users': <TeamOutlined />, '/system/config': <ToolOutlined />, '/system/bot': <ApiOutlined />, '/system/risk': <SafetyCertificateOutlined />,
};

type NavHighlightState = {
  id: number;
  top: number;
  left: number;
  width: number;
  height: number;
  group: string;
  phase: 'idle' | 'moving' | 'out' | 'in';
};

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(() => window.location.pathname === '/ai/chat');
  const [drawerVisible, setDrawerVisible] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(() => {
    try { return new URLSearchParams(window.location.search).has('settings'); } catch { return false; }
  });
  const sidebarButtonRef = useRef<HTMLButtonElement>(null);
  const menuSurfaceRef = useRef<HTMLDivElement>(null);
  const highlightTimerRef = useRef<number | null>(null);
  const highlightIdRef = useRef(0);
  const highlightGroupRef = useRef<string | null>(null);
  const navHighlightRef = useRef<NavHighlightState | null>(null);
  const [navHighlight, setNavHighlight] = useState<NavHighlightState | null>(null);
  const [outgoingHighlight, setOutgoingHighlight] = useState<NavHighlightState | null>(null);
  const [verified, setVerified] = useState<VerifiedSession & { username: string } | null>(null);
  const sessionEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const navigate = useNavigate();
  const location = useLocation();
  const isChat = location.pathname === '/ai/chat';
  const { isDark, toggleTheme } = useTheme();
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const { isMobile } = useResponsive();
  const installedVersion = useVersion()?.version;
  const newerVersion = useReleaseUpdate(verified?.epoch === sessionEpoch ? installedVersion : undefined, sessionEpoch);
  const updateLabel = newerVersion ? t('header.version_update_link', { version: `v${newerVersion}` }) : undefined;
  const resolvedPath = resolveNavigation(location.pathname).selected?.path;
  const selectedPath = resolvedPath === '/ai/approval' || resolvedPath === '/workflow/approvals' ? '/approvals' : resolvedPath === '/workflow/run' ? '/workflow' : resolvedPath;
  const menuItems: MenuProps['items'] = useMemo(() => [
    ...primaryNavigationDestinations.map(item => ({ key: item.path, icon: icons[item.path], label: t(item.label) })),
    ...navigationSections.filter(section => section.key !== 'settings').map(section => ({
      key: section.key,
      type: 'group' as const,
      label: <span>{t(section.label)}</span>,
      children: section.destinations
        .filter(item => !item.hidden)
        .map(item => ({ key: item.path, icon: icons[item.path], label: t(item.label) })),
    })),
  ], [t]);
  const breadcrumbItems = getNavigationBreadcrumbs(location.pathname).map((crumb, index) => {
    const path = crumb.path === OPS_PLANS_PATH
      ? opsPlansPath(readOpsPlansPage(new URLSearchParams(location.search))) : crumb.path;
    return {
      key: `${index}-${crumb.label}`,
      title: path ? <Link to={path}>{t(crumb.label)}</Link> : t(crumb.label),
    };
  });

  const updateNavHighlight = useCallback(() => {
    const surface = menuSurfaceRef.current;
    if (!surface) return;
    const selected = surface.querySelector<HTMLElement>('.ant-menu-item-selected');
    if (!selected) {
      setNavHighlight(null);
      highlightGroupRef.current = null;
      return;
    }
    const groupEl = selected.closest<HTMLElement>('.ant-menu-item-group');
    const group = groupEl?.dataset.navGroup ?? 'primary';
    const surfaceRect = surface.getBoundingClientRect();
    const itemRect = selected.getBoundingClientRect();
    const next = {
      top: itemRect.top - surfaceRect.top + surface.scrollTop,
      left: itemRect.left - surfaceRect.left,
      width: itemRect.width,
      height: itemRect.height,
    };
    highlightIdRef.current += 1;
    const id = highlightIdRef.current;
    const current = navHighlightRef.current;
    if (!highlightGroupRef.current) {
      const nextState = { ...next, id, group, phase: 'idle' as const };
      navHighlightRef.current = nextState;
      setOutgoingHighlight(null);
      setNavHighlight(nextState);
    } else if (highlightGroupRef.current === group) {
      // Preserve the incoming fade until its timer completes; a resize while
      // the fade is running must not cut the animation short.
      const phase = current?.phase === 'in' ? 'in' as const : 'moving' as const;
      const nextState = { ...next, id: current?.id ?? id, group, phase };
      navHighlightRef.current = nextState;
      setNavHighlight(nextState);
    } else {
      // Never translate a long distance across unrelated groups. Keep the old
      // highlight in an outgoing layer (fade out) and mount a new incoming
      // layer at the target position (fade in), with no positional animation.
      if (current) setOutgoingHighlight({ ...current, phase: 'out' });
      else setOutgoingHighlight(null);
      const nextState = { ...next, id, group, phase: 'in' as const };
      navHighlightRef.current = nextState;
      setNavHighlight(nextState);
      if (highlightTimerRef.current !== null) window.clearTimeout(highlightTimerRef.current);
      highlightTimerRef.current = window.setTimeout(() => {
        setOutgoingHighlight(null);
        if (navHighlightRef.current?.id === id) {
          const idleState = { ...navHighlightRef.current, phase: 'idle' as const };
          navHighlightRef.current = idleState;
          setNavHighlight(idleState);
        }
      }, 240);
    }
    highlightGroupRef.current = group;
  }, []);

  useLayoutEffect(() => {
    const surface = menuSurfaceRef.current;
    if (!surface) return undefined;

    // Give each menu group its own view-transition name. The primary
    // Chat/Dashboard rows are direct Menu children, so they get explicit names.
    const groupKeys = navigationSections.filter(section => section.key !== 'settings').map(section => section.key);
    surface.querySelectorAll<HTMLElement>('.ant-menu-item-group').forEach((element, index) => {
      const key = groupKeys[index] ?? `group-${index}`;
      element.dataset.navGroup = key;
      element.style.setProperty('view-transition-name', `es-nav-group-${key}`);
    });
    surface.querySelectorAll<HTMLElement>('.ant-menu-root > .ant-menu-item').forEach((element, index) => {
      element.dataset.navGroup = 'primary';
      element.style.setProperty('view-transition-name', index === 0 ? 'es-nav-primary-chat' : 'es-nav-primary-dashboard');
    });

    updateNavHighlight();
    const observer = new ResizeObserver(() => updateNavHighlight());
    observer.observe(surface);
    window.addEventListener('resize', updateNavHighlight);
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', updateNavHighlight);
      if (highlightTimerRef.current !== null) window.clearTimeout(highlightTimerRef.current);
    };
  }, [verified, drawerVisible, location.pathname, collapsed, isMobile, updateNavHighlight]);

  useEffect(() => {
    const openSettings = () => setSettingsOpen(true);
    window.addEventListener(OPEN_SETTINGS_EVENT, openSettings);
    return () => window.removeEventListener(OPEN_SETTINGS_EVENT, openSettings);
  }, []);

  // Keep the session verification boundary independent from theme, locale and navigation.
  useEffect(() => {
    const authToken = getToken();
    if (!authToken) {
      navigate('/login');
      return;
    }
    const epoch = sessionEpoch;
    let cancelled = false;
    getMe().then((res) => {
      if (!cancelled && epoch === getSessionEpoch() && res.code === 200 && res.data) {
        setVerified({ epoch, userId: res.data.id, username: res.data.username });
      }
    }).catch(() => {});
    return () => { cancelled = true; };
  }, [navigate, sessionEpoch]);

  const iconRail = collapsed && !isMobile;
  const sidebarBrand = <div className={`sidebar-brand${iconRail ? ' is-icon-rail' : ''}`}>
    <div className="sidebar-brand-mark">
      <img className="sidebar-brand-logo" src="/logo.png" alt={iconRail ? 'EasyShell' : ''} width={28} height={28} />
    </div>
    {!iconRail && <span className="sidebar-brand-name">EasyShell</span>}
  </div>;
  const sidebarContent = <>
    <nav className="sidebar-menu-wrapper workspace-menu" aria-label={t('header.sidebar_navigation')}>
      <div className="sidebar-menu-surface" ref={menuSurfaceRef}>
        {outgoingHighlight && (
          <span
            key={`nav-highlight-out-${outgoingHighlight.id}`}
            className="nav-selection-highlight"
            data-phase="out"
            style={{
              top: outgoingHighlight.top,
              left: outgoingHighlight.left,
              width: outgoingHighlight.width,
              height: outgoingHighlight.height,
            }}
            aria-hidden="true"
          />
        )}
        {navHighlight && (
          <span
            key={`nav-highlight-${navHighlight.id}`}
            className="nav-selection-highlight"
            data-phase={navHighlight.phase}
            style={{
              top: navHighlight.top,
              left: navHighlight.left,
              width: navHighlight.width,
              height: navHighlight.height,
            }}
            aria-hidden="true"
          />
        )}
        <Menu theme={isDark ? 'dark' : 'light'} mode="inline" inlineCollapsed={iconRail}
          selectedKeys={selectedPath ? [selectedPath] : []} items={menuItems}
          onClick={({ key }) => { navigate(key); setDrawerVisible(false); }} style={{ background: 'transparent', border: 'none' }} />
      </div>
    </nav>
    <div className={`sidebar-footer workspace-sidebar-footer${iconRail ? ' is-icon-rail' : ''}`} style={{ color: token.colorTextTertiary }}>
      {(!iconRail || newerVersion) && (
        <div className="workspace-version">
          {!iconRail && <span>EasyShell{installedVersion ? ` v${installedVersion.replace(/^v/i, '')}` : ''}</span>}
          {newerVersion && (
            <Tooltip placement="right" title={isMobile ? undefined : updateLabel}>
              <a
                className="workspace-version-update"
                href={upgradeGuideUrl(i18n.language)}
                target="_blank"
                rel="noopener noreferrer"
                aria-label={updateLabel}
              >
                <ArrowUpOutlined aria-hidden />
                {!iconRail && <span>{t('header.version_update', { version: `v${newerVersion}` })}</span>}
              </a>
            </Tooltip>
          )}
        </div>
      )}
      <Tooltip placement="right" title={t('settingsDialog.title')}>
        <Button type="text" className="workspace-settings-button" icon={<SettingOutlined />}
          aria-label={t('nav.system')} onClick={() => { setSettingsOpen(true); setDrawerVisible(false); }} />
      </Tooltip>
    </div>
  </>;
  if (!verified || verified.epoch !== sessionEpoch || !getToken()) return null;
  const sidebarLabel = t(isMobile ? 'header.open_menu' : collapsed ? 'header.expand_sidebar' : 'header.collapse_sidebar');
  return <Layout className="workspace-layout" style={{ minHeight: '100vh' }} data-testid="main-layout">
    <a href="#main-content" className="es-skip-link">{t('header.skip_to_content')}</a>
    {!isMobile && <Sider trigger={null} collapsible collapsed={collapsed} collapsedWidth={SIDEBAR_COLLAPSED_WIDTH} width={SIDEBAR_WIDTH} className="main-layout-sider workspace-sider" aria-label={t('header.sidebar_navigation')}>
      {sidebarBrand}
      {sidebarContent}
    </Sider>}
    {isMobile && <Drawer placement="left" open={drawerVisible} onClose={() => setDrawerVisible(false)} size={MOBILE_DRAWER_WIDTH}
      afterOpenChange={open => { if (!open) sidebarButtonRef.current?.focus(); }}
      title={sidebarBrand} closable={{ placement: 'end' }} className="mobile-nav-drawer">
      {sidebarContent}
    </Drawer>}
    <Layout style={{ background: token.colorBgLayout }}>
      <Header style={{ height: HEADER_HEIGHT, padding: isMobile ? '0 12px' : '0 20px', background: token.colorBgLayout, borderBottom: `1px solid ${token.colorSplit}`, display: 'flex', alignItems: 'center', justifyContent: 'space-between', position: 'sticky', top: 0, zIndex: 10 }} role="banner" aria-label={t('header.top_navigation')}>
        <Space size={isMobile ? 8 : 16} align="center">
          <Button ref={sidebarButtonRef} className={`es-header-control${isMobile && newerVersion ? ' workspace-menu-has-update' : ''}`} type="text"
            icon={isMobile ? <MenuOutlined /> : collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            aria-label={sidebarLabel} aria-description={isMobile ? updateLabel : undefined} aria-expanded={isMobile ? drawerVisible : !collapsed}
            onClick={() => isMobile ? setDrawerVisible(true) : setCollapsed(value => !value)} />
          {!isMobile && !isChat && <><Divider type="vertical" style={{ height: 20, margin: 0 }} /><Breadcrumb items={breadcrumbItems} style={{ margin: 0 }} /></>}
        </Space>
        <HeaderActions username={verified.username} isMobile={isMobile} isDark={isDark} onToggleTheme={toggleTheme}
          onLogout={() => { clearSession(); navigate('/login'); }} onOpenSettings={() => setSettingsOpen(true)} />
      </Header>
      <Content id="main-content" className={`main-layout-content${isChat ? ' workspace-chat-content' : ''}`} role="main" aria-label={t('header.main_content')}>
        <div className="es-content"><VerifiedSessionContext.Provider value={verified}><Outlet /></VerifiedSessionContext.Provider></div>
      </Content>
    </Layout>
    <SettingsModal open={settingsOpen} onClose={() => setSettingsOpen(false)} />
  </Layout>;
};
export default MainLayout;
