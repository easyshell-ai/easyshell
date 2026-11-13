import { useState, useEffect, useMemo, useSyncExternalStore, useRef } from 'react';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { Outlet, useNavigate, useLocation, Link } from 'react-router-dom';
import { Layout, Menu, Space, Breadcrumb, theme, Divider, Drawer, Button } from 'antd';
import { DashboardOutlined, DesktopOutlined, CodeOutlined, PlayCircleOutlined, ClusterOutlined, AuditOutlined, MenuFoldOutlined, MenuUnfoldOutlined, SettingOutlined, TeamOutlined, ToolOutlined, ThunderboltFilled, RobotOutlined, SafetyCertificateOutlined, MessageOutlined, ClockCircleOutlined, FileTextOutlined, CheckSquareOutlined, BulbOutlined, FileProtectOutlined, MenuOutlined, ApiOutlined, PartitionOutlined, FieldTimeOutlined, SafetyOutlined } from '@ant-design/icons';
import type { MenuProps } from 'antd';
import { useTheme } from '../contexts/themeContext';
import { useTranslation } from 'react-i18next';
import { getMe } from '../api/auth';
import { useResponsive } from '../hooks/useResponsive';
import { useVersion } from '../hooks/useVersion';
import { SIDEBAR_WIDTH, SIDEBAR_COLLAPSED_WIDTH, HEADER_HEIGHT, MOBILE_DRAWER_WIDTH } from './layoutConstants';
import { navigationSections, resolveNavigation, getNavigationOpenKeys, getNavigationBreadcrumbs } from './navigation';
import HeaderActions from './HeaderActions';
import './MainLayout.css';

const { Header, Sider, Content } = Layout;
const icons: Record<string, React.ReactNode> = {
  '/': <DashboardOutlined />, '/host': <DesktopOutlined />, '/cluster': <ClusterOutlined />,
  '/script': <CodeOutlined />, '/task': <PlayCircleOutlined />, '/workflow': <PartitionOutlined />,
  '/workflow/run': <FieldTimeOutlined />, '/ai/scheduled': <ClockCircleOutlined />,
  '/ai/chat': <MessageOutlined />, '/ai/reports': <FileTextOutlined />, '/system/agents': <RobotOutlined />,
  '/system/memory': <BulbOutlined />, '/system/sop': <FileProtectOutlined />, '/system/ai': <RobotOutlined />,
   '/approvals': <CheckSquareOutlined />, '/ai/approval': <CheckSquareOutlined />, '/workflow/approvals': <SafetyOutlined />, '/audit': <AuditOutlined />,
  '/system/users': <TeamOutlined />, '/system/config': <ToolOutlined />, '/system/bot': <ApiOutlined />, '/system/risk': <SafetyCertificateOutlined />,
};

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(false);
  const [drawerVisible, setDrawerVisible] = useState(false);
  const sidebarButtonRef = useRef<HTMLButtonElement>(null);
  const [verified, setVerified] = useState<{ epoch: number; username: string } | null>(null);
  const sessionEpoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
  const navigate = useNavigate();
  const location = useLocation();
  const [openKeys, setOpenKeys] = useState<string[]>(getNavigationOpenKeys(location.pathname));
  const [prevPathname, setPrevPathname] = useState(location.pathname);
  if (location.pathname !== prevPathname) {
    setPrevPathname(location.pathname);
    setOpenKeys(getNavigationOpenKeys(location.pathname));
  }
  const { isDark, toggleTheme, resetTheme } = useTheme();
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const versionInfo = useVersion();
  const resolvedPath = resolveNavigation(location.pathname).selected?.path;
  const selectedPath = resolvedPath === '/ai/approval' || resolvedPath === '/workflow/approvals' ? '/approvals' : resolvedPath === '/workflow/run' ? '/workflow' : resolvedPath;
  const menuItems: MenuProps['items'] = useMemo(() => navigationSections.map(section => {
    const children = section.destinations.filter(item => !item.hidden).map(item => ({ key: item.path, icon: icons[item.path], label: t(item.label) }));
    return section.collapsible
      ? { key: section.key, icon: section.key === 'settings' ? <SettingOutlined /> : <RobotOutlined />, label: t(section.label), children }
      : { type: 'group' as const, key: section.key, label: <span style={{ color: token.colorTextTertiary, fontSize: 11, fontWeight: 500 }}>{t(section.label)}</span>, children };
  }), [t, token.colorTextTertiary]);
  const breadcrumbItems = getNavigationBreadcrumbs(location.pathname).map((crumb, index) => ({
    key: `${index}-${crumb.label}`,
    title: crumb.path ? <Link to={crumb.path}>{t(crumb.label)}</Link> : t(crumb.label),
  }));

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

  const sidebarContent = <>
    <div className="sidebar-header" style={{ justifyContent: collapsed && !isMobile ? 'center' : 'flex-start', padding: collapsed && !isMobile ? 0 : '0 20px', gap: 10, borderBottom: `1px solid ${token.colorSplit}` }}>
      <div style={{ width: 24, height: 24, borderRadius: 6, background: token.colorPrimary, display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 }}>
        <ThunderboltFilled style={{ fontSize: 14, color: token.colorTextLightSolid }} />
      </div>
      {(isMobile || !collapsed) && <span style={{ fontSize: 15, fontWeight: 600, color: token.colorText }}>EasyShell</span>}
    </div>
    <div className="sidebar-menu-wrapper">
      <Menu theme={isDark ? 'dark' : 'light'} mode="inline" selectedKeys={selectedPath ? [selectedPath] : []}
        openKeys={collapsed && !isMobile ? [] : openKeys} onOpenChange={setOpenKeys} items={menuItems}
        onClick={({ key }) => { navigate(key); if (isMobile) setDrawerVisible(false); }}
        style={{ background: 'transparent', border: 'none', marginTop: 4, padding: '0 8px' }} />
    </div>
    {(isMobile || !collapsed) && <div className="sidebar-footer"><div style={{ padding: '8px 12px', borderRadius: 6, background: token.colorFillQuaternary, border: `1px solid ${token.colorBorderSecondary}`, fontSize: 11, color: token.colorTextTertiary, textAlign: 'center' }}>
      EasyShell {versionInfo ? `v${versionInfo.agentVersion}` : ''}
    </div></div>}
  </>;
  if (!verified || verified.epoch !== sessionEpoch || !getToken()) return null;
  const sidebarLabel = t(isMobile ? 'header.open_menu' : collapsed ? 'header.expand_sidebar' : 'header.collapse_sidebar');
  return <Layout style={{ minHeight: '100vh' }} data-testid="main-layout">
    <a href="#main-content" className="es-skip-link">{t('header.skip_to_content')}</a>
    {!isMobile && <Sider trigger={null} collapsible collapsed={collapsed} width={SIDEBAR_WIDTH} collapsedWidth={SIDEBAR_COLLAPSED_WIDTH} className="main-layout-sider" style={{ borderRight: `1px solid ${token.colorSplit}` }} aria-label={t('header.sidebar_navigation')}>{sidebarContent}</Sider>}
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
          {!isMobile && <><Divider type="vertical" style={{ height: 20, margin: 0 }} /><Breadcrumb items={breadcrumbItems} style={{ margin: 0 }} /></>}
        </Space>
        <HeaderActions username={verified.username} isMobile={isMobile} isDark={isDark} onToggleTheme={toggleTheme} onResetTheme={resetTheme}
          onLogout={() => { clearSession(); navigate('/login'); }} />
      </Header>
      <Content id="main-content" className="main-layout-content" role="main" aria-label={t('header.main_content')}>
        <div className="es-content"><Outlet /></div>
      </Content>
    </Layout>
  </Layout>;
};
export default MainLayout;
