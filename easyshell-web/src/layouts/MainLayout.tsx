import { startTransition, useOptimistic, useState, useEffect, useMemo, useSyncExternalStore, useRef } from 'react';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { Outlet, useNavigate, useLocation, Link } from 'react-router-dom';
import { Layout, Menu, Breadcrumb, Drawer, Button, Tooltip } from 'antd';
import {
  ArrowUpOutlined, AuditOutlined, BookOutlined, CheckSquareOutlined, ClockCircleOutlined,
  ClusterOutlined, CodeOutlined, DashboardOutlined, DesktopOutlined, FileTextOutlined,
  FolderOpenOutlined, LineChartOutlined, MenuFoldOutlined, MenuOutlined, MenuUnfoldOutlined,
  MessageOutlined, PartitionOutlined, PlayCircleOutlined, RadarChartOutlined, SecurityScanOutlined,
  SettingOutlined,
} from '@ant-design/icons';
import type { MenuProps } from 'antd';
import { useTheme } from '../contexts/themeContext';
import { VerifiedSessionContext, type VerifiedSession } from '../contexts/verifiedSession';
import { useTranslation } from 'react-i18next';
import { getMe } from '../api/auth';
import { useResponsive } from '../hooks/useResponsive';
import { useVersion } from '../hooks/useVersion';
import { useReleaseUpdate } from '../hooks/useReleaseUpdate';
import { OPS_PLANS_PATH, opsPlansPath, readOpsPlansPage } from '../router/paths';
import { RouteLoading } from '../router/LazyLoad';
import { preloadPage } from '../router/lazyPages';
import { MOBILE_DRAWER_WIDTH, SIDEBAR_COLLAPSED_WIDTH, SIDEBAR_WIDTH } from './layoutConstants';
import { navigationSections, primaryNavigationDestinations, resolveNavigation, getNavigationBreadcrumbs, type NavigationDestination } from './navigation';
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
  '/overview': <DashboardOutlined />, '/ai/chat': <MessageOutlined />, '/knowledge': <BookOutlined />,
  '/host': <DesktopOutlined />, '/cluster': <ClusterOutlined />, '/terminal': <CodeOutlined />,
  '/files': <FolderOpenOutlined />, '/monitor': <LineChartOutlined />, '/security': <SecurityScanOutlined />,
  [OPS_PLANS_PATH]: <RadarChartOutlined />,
  '/ai/inspection': <ClockCircleOutlined />, '/script': <FileTextOutlined />, '/workflow': <PartitionOutlined />,
  '/task': <PlayCircleOutlined />, '/approvals': <CheckSquareOutlined />, '/audit': <AuditOutlined />,
};

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(() => window.location.pathname === '/ai/chat');
  const [drawerVisible, setDrawerVisible] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(() => {
    try { return new URLSearchParams(window.location.search).has('settings'); } catch { return false; }
  });
  const sidebarButtonRef = useRef<HTMLButtonElement>(null);
  const navigationRef = useRef<HTMLElement>(null);
  const [verified, setVerified] = useState<VerifiedSession & { username: string } | null>(null);
  const [failedEpoch, setFailedEpoch] = useState<number | null>(null);
  const [attempt, setAttempt] = useState(0);
  const sessionEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const navigate = useNavigate();
  const location = useLocation();
  const isChat = location.pathname === '/ai/chat';
  const { isDark, toggleTheme } = useTheme();
  const { t, i18n } = useTranslation();
  const { isMobile } = useResponsive();
  const installedVersion = useVersion()?.version;
  const newerVersion = useReleaseUpdate(verified?.epoch === sessionEpoch ? installedVersion : undefined, sessionEpoch);
  const updateLabel = newerVersion ? t('header.version_update_link', { version: `v${newerVersion}` }) : undefined;
  const { menuPath, section } = resolveNavigation(location.pathname);
  const [selectedPath, selectDestination] = useOptimistic(menuPath);
  const switchingPage = selectedPath !== menuPath;
  const openDestination = (path: string) => {
    setDrawerVisible(false);
    preloadPage(path);
    // A cancelled draft-navigation guard must restore the actual route selection.
    startTransition(() => {
      selectDestination(path);
      return navigate(path);
    });
  };
  const menuItems = useMemo<MenuProps['items']>(() => {
    const destination = ({ path, label }: NavigationDestination) => ({
      key: path, icon: icons[path], label: t(label), title: t(label),
      className: path === OPS_PLANS_PATH ? 'workspace-ops-entry' : undefined,
      onMouseEnter: path === OPS_PLANS_PATH ? () => preloadPage(path) : undefined,
      'aria-label': t(label), 'aria-current': selectedPath === path ? 'page' as const : undefined,
    });
    return [
      ...primaryNavigationDestinations.map(destination),
      ...navigationSections.filter(group => group.key !== 'settings').map(group => ({
        key: group.key, type: 'group' as const, label: t(group.label),
        children: group.destinations.filter(item => !item.hidden).map(destination),
      })),
    ];
  }, [selectedPath, t]);
  const breadcrumbItems = getNavigationBreadcrumbs(location.pathname).map((crumb, index) => {
    const path = crumb.path === OPS_PLANS_PATH
      ? opsPlansPath(readOpsPlansPage(new URLSearchParams(location.search))) : crumb.path;
    return {
      key: `${index}-${crumb.label}`,
      title: path ? <Link to={path}>{t(crumb.label)}</Link> : t(crumb.label),
    };
  });

  useEffect(() => {
    if (isMobile && !drawerVisible) return;
    navigationRef.current?.querySelector('[aria-current="page"]')?.scrollIntoView?.({ block: 'nearest' });
  }, [verified, selectedPath, drawerVisible, isMobile, collapsed, i18n.language]);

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
    const failed = () => {
      if (!cancelled && epoch === getSessionEpoch()) setFailedEpoch(epoch);
    };
    getMe().then((res) => {
      if (cancelled || epoch !== getSessionEpoch()) return;
      if (res.code === 200 && res.data) {
        setVerified({ epoch, userId: res.data.id, username: res.data.username });
      } else failed();
    }).catch(failed);
    return () => { cancelled = true; };
  }, [navigate, sessionEpoch, attempt]);

  const iconRail = collapsed && !isMobile;
  const sidebarBrand = <div className={`sidebar-brand${iconRail ? ' is-icon-rail' : ''}`}>
    <div className="sidebar-brand-mark">
      <img className="sidebar-brand-logo" src="/logo.png" alt={iconRail ? 'EasyShell' : ''} width={28} height={28} />
    </div>
    {!iconRail && <span className="sidebar-brand-name">EasyShell</span>}
  </div>;
  const sidebarContent = <>
    <nav className="sidebar-menu-wrapper workspace-menu" ref={navigationRef} aria-label={t('header.sidebar_navigation')}>
      <Menu theme={isDark ? 'dark' : 'light'} mode="inline" inlineCollapsed={iconRail}
        selectedKeys={selectedPath ? [selectedPath] : []} items={menuItems}
        onClick={({ key }) => openDestination(key)} style={{ background: 'transparent', border: 'none' }} />
    </nav>
    <div className={`sidebar-footer workspace-sidebar-footer${iconRail ? ' is-icon-rail' : ''}`}>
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
          aria-current={section?.key === 'settings' ? 'page' : undefined}
          aria-label={t('nav.system')} onClick={() => { setSettingsOpen(true); setDrawerVisible(false); }} />
      </Tooltip>
    </div>
  </>;
  if (!getToken()) return null;
  if (failedEpoch === sessionEpoch) return <main className="es-route-loading">
    <span role="alert">{t('common.requestFailed')}</span>
    <Button onClick={() => { setFailedEpoch(null); setAttempt(value => value + 1); }}>{t('common.retry')}</Button>
    <Button onClick={() => { clearSession(); navigate('/login'); }}>{t('header.logout')}</Button>
  </main>;
  if (!verified || verified.epoch !== sessionEpoch) return <RouteLoading />;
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
    <Layout>
      <Header className="main-layout-header" role="banner" aria-label={t('header.top_navigation')}>
        <div className="workspace-location">
          <Button ref={sidebarButtonRef} className={`es-header-control${isMobile && newerVersion ? ' workspace-menu-has-update' : ''}`} type="text"
            icon={isMobile ? <MenuOutlined /> : collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            aria-label={sidebarLabel} aria-description={isMobile ? updateLabel : undefined} aria-expanded={isMobile ? drawerVisible : !collapsed}
            onClick={() => isMobile ? setDrawerVisible(true) : setCollapsed(value => !value)} />
          {!isMobile && !isChat && <Breadcrumb items={breadcrumbItems} />}
        </div>
        <HeaderActions username={verified.username} isMobile={isMobile} isDark={isDark} onToggleTheme={toggleTheme}
          onLogout={() => { clearSession(); navigate('/login'); }} onOpenSettings={() => setSettingsOpen(true)} />
      </Header>
      <Content id="main-content" className={`main-layout-content${isChat ? ' workspace-chat-content' : ''}`} role="main" aria-label={t('header.main_content')}>
        {switchingPage && <RouteLoading />}
        <div className="es-content" hidden={switchingPage} inert={switchingPage}>
          <VerifiedSessionContext.Provider value={verified}><Outlet /></VerifiedSessionContext.Provider>
        </div>
      </Content>
    </Layout>
    <SettingsModal open={settingsOpen} onClose={() => setSettingsOpen(false)} />
  </Layout>;
};
export default MainLayout;
