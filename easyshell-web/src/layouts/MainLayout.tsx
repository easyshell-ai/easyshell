import { lazy, Suspense, startTransition, useCallback, useOptimistic, useState, useEffect, useMemo, useSyncExternalStore, useRef } from 'react';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { Outlet, useNavigate, useLocation, Link } from 'react-router-dom';
import { Layout, Breadcrumb, Drawer, Button } from 'antd';
import { MenuFoldOutlined, MenuOutlined, MenuUnfoldOutlined } from '@ant-design/icons';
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
import { MOBILE_DRAWER_WIDTH, SIDEBAR_COLLAPSED_WIDTH } from './layoutConstants';
import { workspaceLocation, getNavigationBreadcrumbs } from './navigation';
import WorkspaceNavigation from './WorkspaceNavigation';
import { usePaneWidth } from './usePaneWidth';
import { WorkspaceSlots, type ChatResume } from './workspaceSlots';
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

const WorkspaceSearch = lazy(() => import('./WorkspaceSearch'));

type Identity = VerifiedSession & { username: string };

const MainLayout: React.FC = () => {
  const navigate = useNavigate();
  const { t } = useTranslation();
  const [verified, setVerified] = useState<Identity | null>(null);
  const [failedEpoch, setFailedEpoch] = useState<number | null>(null);
  const [attempt, setAttempt] = useState(0);
  const sessionEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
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

  if (!getToken()) return null;
  if (failedEpoch === sessionEpoch) return <main className="es-route-loading">
    <span role="alert">{t('common.requestFailed')}</span>
    <Button onClick={() => { setFailedEpoch(null); setAttempt(value => value + 1); }}>{t('common.retry')}</Button>
    <Button onClick={() => { clearSession(); navigate('/login'); }}>{t('header.logout')}</Button>
  </main>;
  if (!verified || verified.epoch !== sessionEpoch) return <RouteLoading />;
  return <VerifiedSessionContext.Provider value={verified}>
    <WorkspaceFrame key={verified.epoch} verified={verified} />
  </VerifiedSessionContext.Provider>;
};

function WorkspaceFrame({ verified }: { verified: Identity }) {
  const navigate = useNavigate();
  const location = useLocation();
  const { t, i18n } = useTranslation();
  const { isDark, toggleTheme } = useTheme();
  const { isMobile, isTablet, width = window.innerWidth } = useResponsive();
  const pane = usePaneWidth('left', width);
  const [folded, setFolded] = useState<boolean>();
  const collapsed = !isMobile && (folded ?? !!isTablet);
  const [drawerVisible, setDrawerVisible] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(() => new URLSearchParams(location.search).has('settings'));
  const [resume, remember] = useState<ChatResume | null>(null);
  const [sidebar, setSidebar] = useState<HTMLDivElement | null>(null);
  const [header, setHeader] = useState<HTMLDivElement | null>(null);
  const closeDrawer = useCallback(() => setDrawerVisible(false), []);
  const siderWidth = isMobile ? 0 : SIDEBAR_COLLAPSED_WIDTH + (collapsed ? 0 : pane.width);
  const contentWidth = width - siderWidth;
  const slots = useMemo(() => ({ sidebar, header, remember, closeDrawer, contentWidth }), [sidebar, header, closeDrawer, contentWidth]);
  const sidebarButtonRef = useRef<HTMLButtonElement>(null);
  const searchTrigger = useRef<HTMLElement | null>(null);
  const openSearch = useCallback(() => {
    searchTrigger.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    setSearchOpen(true);
  }, []);
  // The modal's focus trap must be unmounted before returning to the trigger.
  useEffect(() => {
    if (searchOpen) return;
    searchTrigger.current?.focus({ preventScroll: true });
    searchTrigger.current = null;
  }, [searchOpen]);
  const restoreMenuFocus = useRef(false);
  // A quick Escape can unmount the drawer before its opening animation completes.
  useEffect(() => {
    if (drawerVisible && isMobile) restoreMenuFocus.current = true;
    else if (restoreMenuFocus.current && (!isMobile || !sidebar)) {
      restoreMenuFocus.current = false;
      if (isMobile && !settingsOpen && !searchOpen) sidebarButtonRef.current?.focus({ preventScroll: true });
    }
  }, [isMobile, drawerVisible, sidebar, settingsOpen, searchOpen]);
  const installedVersion = useVersion()?.version;
  const newerVersion = useReleaseUpdate(installedVersion, verified.epoch);
  const update = newerVersion ? {
    version: newerVersion, url: upgradeGuideUrl(i18n.language),
    label: t('header.version_update_link', { version: `v${newerVersion}` }),
  } : undefined;
  const isChat = location.pathname === '/ai/chat';
  const route = location.pathname + location.search;
  const [destination, selectDestination] = useOptimistic(route);
  const switchingPage = destination !== route;
  const { workspace, selected } = workspaceLocation(destination);
  const openDestination = (path: string) => {
    searchTrigger.current = null;
    setDrawerVisible(false);
    setSearchOpen(false);
    preloadPage(path.split('?')[0]);
    // A cancelled draft-navigation guard restores the actual route and workspace.
    startTransition(() => {
      selectDestination(path);
      return navigate(path);
    });
  };
  const breadcrumbItems = getNavigationBreadcrumbs(location.pathname).map((crumb, index) => {
    const path = crumb.path === OPS_PLANS_PATH
      ? opsPlansPath(readOpsPlansPage(new URLSearchParams(location.search))) : crumb.path;
    return {
      key: `${index}-${crumb.label}`,
      title: path ? <Link to={path}>{t(crumb.label)}</Link> : t(crumb.label),
    };
  });
  useEffect(() => {
    const openSettings = () => setSettingsOpen(true);
    const shortcut = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing || event.altKey || event.shiftKey ||
        !(event.ctrlKey || event.metaKey) || event.key.toLowerCase() !== 'k') return;
      if (event.target instanceof Element && event.target.closest('.xterm, .monaco-editor, .cm-editor')) return;
      const dialogs = document.querySelectorAll('[role="dialog"]:not([aria-hidden="true"])');
      if (Array.from(dialogs).some(dialog => dialog.getClientRects().length && !dialog.closest('.mobile-nav-drawer'))) return;
      event.preventDefault();
      openSearch();
    };
    window.addEventListener(OPEN_SETTINGS_EVENT, openSettings);
    window.addEventListener('keydown', shortcut);
    return () => {
      window.removeEventListener(OPEN_SETTINGS_EVENT, openSettings);
      window.removeEventListener('keydown', shortcut);
    };
  }, [openSearch]);
  const togglePane = () => setFolded(!collapsed);
  const sidebarLabel = t(isMobile ? 'header.open_menu' : collapsed ? 'header.expand_sidebar' : 'header.collapse_sidebar');
  const navigation = <WorkspaceNavigation workspace={workspace} selected={selected} mobile={isMobile}
    collapsed={collapsed} pane={pane} resume={resume} onNavigate={openDestination}
    sidebarRef={setSidebar} installedVersion={installedVersion} update={update}
    onToggle={isMobile ? closeDrawer : togglePane} onSettings={() => { closeDrawer(); setSettingsOpen(true); }}
    onSearch={openSearch} />;
  return <Layout className="workspace-layout" style={{ minHeight: '100vh' }} data-testid="main-layout">
    <a href="#main-content" className="es-skip-link">{t('header.skip_to_content')}</a>
    {isMobile ? <Drawer placement="left" open={drawerVisible} onClose={closeDrawer} size={MOBILE_DRAWER_WIDTH}
      aria-label={t('header.sidebar_navigation')} closable={false} className="mobile-nav-drawer" destroyOnHidden>
      {navigation}
    </Drawer> : <Sider width={siderWidth}
      className="main-layout-sider workspace-sider">
      {navigation}
    </Sider>}
    <Layout>
      <Header className="main-layout-header" role="banner" aria-label={t('header.top_navigation')}>
        <div className="workspace-location">
          <Button ref={sidebarButtonRef} className={`es-header-control${isMobile && newerVersion ? ' workspace-menu-has-update' : ''}`} type="text"
            icon={isMobile ? <MenuOutlined /> : collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            aria-label={sidebarLabel} aria-description={isMobile ? update?.label : undefined} aria-expanded={isMobile ? drawerVisible : !collapsed}
            onClick={() => isMobile ? setDrawerVisible(true) : togglePane()} />
          {isChat && width >= 1100 && <div className="es-conversation-slot" hidden={switchingPage} ref={setHeader} />}
          {isMobile && (width < 352
            ? <img src="/logo.png" alt="EasyShell" width={26} height={26} />
            : <strong className="es-mobile-location">{isChat ? 'EasyShell' : t(workspace.label)}</strong>)}
          {!isMobile && !isChat && <Breadcrumb items={breadcrumbItems} />}
        </div>
        <HeaderActions username={verified.username} isMobile={isMobile} isDark={isDark} onToggleTheme={toggleTheme}
          onLogout={() => { clearSession(); navigate('/login'); }} onOpenSettings={() => setSettingsOpen(true)} />
      </Header>
      <Content id="main-content" className={`main-layout-content${isChat ? ' workspace-chat-content' : ''}`} role="main" aria-label={t('header.main_content')}>
        {switchingPage && <RouteLoading />}
        <div className="es-content" hidden={switchingPage} inert={switchingPage}>
          <WorkspaceSlots.Provider value={slots}><Outlet /></WorkspaceSlots.Provider>
        </div>
      </Content>
    </Layout>
    {searchOpen && <Suspense fallback={null}>
      <WorkspaceSearch onClose={() => setSearchOpen(false)} onNavigate={openDestination} resume={resume} />
    </Suspense>}
    <SettingsModal open={settingsOpen} onClose={() => setSettingsOpen(false)} />
  </Layout>;
}
export default MainLayout;
