import { Avatar, Button, Dropdown, Space, Tooltip } from 'antd';
import { useRef } from 'react';
import { Link } from 'react-router-dom';
import { GlobalOutlined, LogoutOutlined, MoonOutlined, QuestionCircleOutlined, ReloadOutlined, SettingOutlined, SunOutlined, UserOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { loadLocale, type SupportedLanguage } from '../i18n/localeResources';
import TaskCenter from '../components/task-center/TaskCenter';
import '../components/task-center/TaskCenter.css';

interface HeaderActionsProps {
  username: string;
  isMobile: boolean;
  isDark: boolean;
  onToggleTheme: () => void;
  onResetTheme: () => void;
  onLogout: () => void;
  onOpenSettings?: () => void;
}
export default function HeaderActions({ username, isMobile, isDark, onToggleTheme, onResetTheme, onLogout, onOpenSettings }: HeaderActionsProps) {
  const accountButtonRef = useRef<HTMLButtonElement>(null);
  const helpButtonRef = useRef<HTMLButtonElement>(null);
  const accountMenuRef = useRef<HTMLDivElement>(null);
  const helpMenuRef = useRef<HTMLDivElement>(null);
  const focusMenu = (open: boolean, menu: React.RefObject<HTMLDivElement | null>, button: React.RefObject<HTMLButtonElement | null>) => {
    if (open) requestAnimationFrame(() => menu.current?.querySelector<HTMLElement>('[role="menuitem"]')?.focus());
    else if (menu.current?.contains(document.activeElement)) button.current?.focus();
  };
  const { t, i18n } = useTranslation();
  const languageLabel = t(i18n.language === 'zh-CN' ? 'header.switch_to_en' : 'header.switch_to_zh');
  const switchLanguage = () => {
    const language: SupportedLanguage = i18n.language === 'zh-CN' ? 'en-US' : 'zh-CN';
    localStorage.setItem('locale', language);
    void (async () => {
      if (!i18n.hasResourceBundle(language, 'translation')) {
        i18n.addResourceBundle(language, 'translation', await loadLocale(language), true, true);
      }
      await i18n.changeLanguage(language);
    })();
  };
  const themeLabel = t(isDark ? 'header.theme_light' : 'header.theme_dark');
  const helpItems = [
    { key: 'ai-capabilities', label: <Link to="/ai-capabilities">{t('header.ai_capabilities', { defaultValue: 'AI 能力清单' })}</Link> },
    { key: 'docs', label: <a href="https://docs.easyshell.ai" target="_blank" rel="noopener noreferrer">{t('header.docs')} · {t('header.external_link')}</a> },
    { key: 'website', label: <a href="https://easyshell.ai" target="_blank" rel="noopener noreferrer">{t('header.website')} · {t('header.external_link')}</a> },
    { key: 'community', label: <a href="https://discord.gg/akQqRgNB6t" target="_blank" rel="noopener noreferrer">{t('header.discord')} · {t('header.external_link')}</a> },
  ];
  return <Space size={isMobile ? 4 : 8} className="es-header-actions">
    <Dropdown autoFocus popupRender={menu => <div ref={helpMenuRef}>{menu}</div>} onOpenChange={open => focusMenu(open, helpMenuRef, helpButtonRef)} menu={{ items: helpItems }} trigger={['click']} placement="bottomRight">
      <Button ref={helpButtonRef} className="es-header-control" icon={<QuestionCircleOutlined />} aria-label={t('header.help')}>{!isMobile && t('header.help')}</Button>
    </Dropdown>
    {!isMobile && <Tooltip title={languageLabel} trigger={['hover', 'focus']}>
      <Button className="es-header-control" icon={<GlobalOutlined />} aria-label={languageLabel} onClick={switchLanguage} />
    </Tooltip>}
    <TaskCenter />
    <Tooltip title={themeLabel} trigger={['hover', 'focus']}>
      <Button className="es-header-control" icon={isDark ? <SunOutlined /> : <MoonOutlined />} aria-label={themeLabel} onClick={onToggleTheme} data-testid="theme-toggle" />
    </Tooltip>
    <Dropdown autoFocus trigger={['click']} placement="bottomRight" popupRender={menu => <div ref={accountMenuRef}>{menu}</div>} onOpenChange={open => focusMenu(open, accountMenuRef, accountButtonRef)} menu={{ items: [
      ...(isMobile ? [{ key: 'language', label: languageLabel, icon: <GlobalOutlined />, onClick: switchLanguage }] : []),
      ...(onOpenSettings ? [{ key: 'settings', label: t('settingsDialog.title', { defaultValue: 'Settings' }), icon: <SettingOutlined />, onClick: onOpenSettings }] : []),
      { key: 'reset-theme', label: t('header.reset_theme_default'), icon: <ReloadOutlined />, onClick: onResetTheme },
      { key: 'logout', label: t('header.logout'), icon: <LogoutOutlined />, onClick: onLogout },
    ] }}>
      <Button ref={accountButtonRef} className="es-header-control es-header-account" aria-label={t('header.account_menu', { username })} data-testid="user-menu">
        <Avatar size={24} icon={<UserOutlined />} />{!isMobile && <span className="es-header-username">{username}</span>}
      </Button>
    </Dropdown>
  </Space>;
}
