import { useState, useEffect, useMemo, useSyncExternalStore, useRef } from 'react';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { Outlet, useNavigate, useLocation, Link } from 'react-router-dom';
import { Layout, Menu, Space, Breadcrumb, theme, Divider, Drawer, Button, Tooltip } from 'antd';
import { SettingOutlined } from '@ant-design/icons';
import { DashboardOutlined, DesktopOutlined, CodeOutlined, PlayCircleOutlined, ClusterOutlined, AuditOutlined, MenuFoldOutlined, MenuUnfoldOutlined, TeamOutlined, ToolOutlined, ThunderboltFilled, RobotOutlined, SafetyCertificateOutlined, MessageOutlined, ClockCircleOutlined, FileTextOutlined, CheckSquareOutlined, BulbOutlined, FileProtectOutlined, MenuOutlined, ApiOutlined, PartitionOutlined, FieldTimeOutlined, SafetyOutlined, SecurityScanOutlined, FolderOpenOutlined } from '@ant-design/icons';
import type { MenuProps } from 'antd';
import { useTheme } from '../contexts/themeContext';
import { useTranslation } from 'react-i18next';
import { getMe } from '../api/auth';
import { useResponsive } from '../hooks/useResponsive';
import { useVersion } from '../hooks/useVersion';
import { HEADER_HEIGHT, MOBILE_DRAWER_WIDTH, SIDEBAR_COLLAPSED_WIDTH, SIDEBAR_WIDTH } from './layoutConstants';
import { navigationSections, primaryNavigationDestinations, resolveNavigation, getNavigationBreadcrumbs } from './navigation';
import HeaderActions from './HeaderActions';
import SettingsModal from './SettingsModal';
import { OPEN_SETTINGS_EVENT } from '../utils/settingsNavigation';
import './MainLayout.css';

const { Header, Sider, Content } = Layout;
const icons: Record<string, React.ReactNode> = {
  '/system/usage': <FileTextOutlined />, '/system/appearance': <BulbOutlined />, '/overview': <DashboardOutlined />, '/host': <DesktopOutlined />, '/cluster': <ClusterOutlined />,
  '/script': <CodeOutlined />, '/task': <PlayCircleOutlined />, '/workflow': <PartitionOutlined />,
  '/workflow/run': <FieldTimeOutlined />, '/ai/scheduled': <ClockCircleOutlined />, '/ai/inspection': <FileProtectOutlined />,
  '/ai/chat': <MessageOutlined />, '/ai/reports': <FileTextOutlined />, '/security': <SecurityScanOutlined />, '/monitor': <SafetyOutlined />, '/terminal': <CodeOutlined />, '/files': <FolderOpenOutlined />, '/system/agents': <RobotOutlined />,
  '/system/memory': <BulbOutlined />, '/system/sop': <FileProtectOutlined />, '/system/ai': <RobotOutlined />,
   '/approvals': <CheckSquareOutlined />, '/ai/approval': <CheckSquareOutlined />, '/workflow/approvals': <SafetyOutlined />, '/audit': <AuditOutlined />,
  '/system/users': <TeamOutlined />, '/system/config': <ToolOutlined />, '/system/bot': <ApiOutlined />, '/system/risk': <SafetyCertificateOutlined />,
};

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(() => window.location.pathname === '/ai/chat');
  const [drawerVisible, setDrawerVisible] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(() => {
    try { return new URLSearchParams(window.location.search).has('settings'); } catch { return false; }
  });
  const sidebarButtonRef = useRef<HTMLButtonElement>(null);
  const [verified, setVerified] = useState<{ epoch: number; username: string } | null>(null);
  const sessionEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const navigate = useNavigate();
  const location = useLocation();
  const isChat = location.pathname === '/ai/chat';
  const { isDark, toggleTheme } = useTheme();
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const versionInfo = useVersion();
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
  const breadcrumbItems = getNavigationBreadcrumbs(location.pathname).map((crumb, index) => ({
    key: `${index}-${crumb.label}`,
    title: crumb.path ? <Link to={crumb.path}>{t(crumb.label)}</Link> : t(crumb.label),
  }));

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
        setVerified({ epoch, username: res.data.username });
      }
    }).catch(() => {});
    return () => { cancelled = true; };
  }, [navigate, sessionEpoch]);

  const iconRail = collapsed && !isMobile;
  const sidebarContent = <>
    <div className={`sidebar-header${iconRail ? ' is-icon-rail' : ''}`}>
      <div className="sidebar-brand-mark">
        <ThunderboltFilled style={{ fontSize: 14, color: token.colorTextLightSolid }} />
      </div>
      {(isMobile || !collapsed) && <span className="sidebar-brand-name">EasyShell</span>}
    </div>
    <nav className="sidebar-menu-wrapper workspace-menu" aria-label={t('header.sidebar_navigation')}>
      <Menu theme={isDark ? 'dark' : 'light'} mode="inline" inlineCollapsed={iconRail}
        selectedKeys={selectedPath ? [selectedPath] : []} items={menuItems}
        onClick={({ key }) => { navigate(key); setDrawerVisible(false); }} style={{ background: 'transparent', border: 'none' }} />
    </nav>
    <div className={`sidebar-footer workspace-sidebar-footer${iconRail ? ' is-icon-rail' : ''}`} style={{ color: token.colorTextTertiary }}>
      {!iconRail && <span>EasyShell {versionInfo ? `v${versionInfo.agentVersion}` : ''}</span>}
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
    {!isMobile && <Sider trigger={null} collapsible collapsed={collapsed} collapsedWidth={SIDEBAR_COLLAPSED_WIDTH} width={SIDEBAR_WIDTH} className="main-layout-sider workspace-sider" aria-label={t('header.sidebar_navigation')}>{sidebarContent}</Sider>}
    {isMobile && <Drawer placement="left" open={drawerVisible} onClose={() => setDrawerVisible(false)} width={MOBILE_DRAWER_WIDTH}
      afterOpenChange={open => { if (!open) sidebarButtonRef.current?.focus(); }}
      title={t('header.sidebar_navigation')} className="mobile-nav-drawer" styles={{ body: { padding: 0 } }}>
      <div style={{ height: '100%', display: 'flex', flexDirection: 'column', background: token.colorBgLayout }}>{sidebarContent}</div>
    </Drawer>}
    <Layout style={{ background: token.colorBgLayout }}>
      <Header style={{ height: HEADER_HEIGHT, padding: isMobile ? '0 12px' : '0 20px', background: token.colorBgLayout, borderBottom: `1px solid ${token.colorSplit}`, display: 'flex', alignItems: 'center', justifyContent: 'space-between', position: 'sticky', top: 0, zIndex: 10 }} role="banner" aria-label={t('header.top_navigation')}>
        <Space size={isMobile ? 8 : 16} align="center">
          <Button ref={sidebarButtonRef} className="es-header-control" type="text" icon={isMobile ? <MenuOutlined /> : collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            aria-label={sidebarLabel} aria-expanded={isMobile ? drawerVisible : !collapsed}
            onClick={() => isMobile ? setDrawerVisible(true) : setCollapsed(value => !value)} />
          {!isMobile && !isChat && <><Divider type="vertical" style={{ height: 20, margin: 0 }} /><Breadcrumb items={breadcrumbItems} style={{ margin: 0 }} /></>}
        </Space>
        <HeaderActions username={verified.username} isMobile={isMobile} isDark={isDark} onToggleTheme={toggleTheme}
          onLogout={() => { clearSession(); navigate('/login'); }} onOpenSettings={() => setSettingsOpen(true)} />
      </Header>
      <Content id="main-content" className={`main-layout-content${isChat ? ' workspace-chat-content' : ''}`} role="main" aria-label={t('header.main_content')}>
        <div className="es-content"><Outlet /></div>
      </Content>
    </Layout>
    <SettingsModal open={settingsOpen} onClose={() => setSettingsOpen(false)} />
  </Layout>;
};
export default MainLayout;
