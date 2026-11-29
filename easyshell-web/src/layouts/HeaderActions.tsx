import { Avatar, Button, Dropdown, Space, Tooltip } from 'antd';
import { useRef } from 'react';
import { Link } from 'react-router-dom';
import { CheckOutlined, GlobalOutlined, LogoutOutlined, MoonOutlined, QuestionCircleOutlined, SettingOutlined, SunOutlined, UserOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { loadLocale, normalizeLanguage, SUPPORTED_LANGUAGES, type SupportedLanguage } from '../i18n/localeResources';
import TaskCenter from '../components/task-center/TaskCenter';
import TransportSecurityNotice from './TransportSecurityNotice';
import '../components/task-center/TaskCenter.css';

interface HeaderActionsProps {
  username: string;
  isMobile: boolean;
  isDark: boolean;
  onToggleTheme: () => void;
  onLogout: () => void;
  onOpenSettings?: () => void;
}
export default function HeaderActions({ username, isMobile, isDark, onToggleTheme, onLogout, onOpenSettings }: HeaderActionsProps) {
  const accountButtonRef = useRef<HTMLButtonElement>(null);
  const helpButtonRef = useRef<HTMLButtonElement>(null);
  const accountMenuRef = useRef<HTMLDivElement>(null);
  const helpMenuRef = useRef<HTMLDivElement>(null);
  const focusMenu = (open: boolean, menu: React.RefObject<HTMLDivElement | null>, button: React.RefObject<HTMLButtonElement | null>) => {
    if (open) requestAnimationFrame(() => menu.current?.querySelector<HTMLElement>('[role="menuitem"]')?.focus());
    else if (menu.current?.contains(document.activeElement)) button.current?.focus();
  };
  const { t, i18n } = useTranslation();
  const currentLanguage = normalizeLanguage(i18n.language);
  const currentOption = SUPPORTED_LANGUAGES.find(item => item.code === currentLanguage);
  const languageLabel = `${t('header.language')}: ${currentOption?.native ?? currentLanguage}`;
  const switchLabel = t(currentLanguage === 'en-US' ? 'header.switch_to_zh' : 'header.switch_to_en');
  const switchLanguage = (language: SupportedLanguage) => {
    if (language === currentLanguage) return;
    localStorage.setItem('locale', language);
    void (async () => {
      if (!i18n.hasResourceBundle(language, 'translation')) {
        i18n.addResourceBundle(language, 'translation', await loadLocale(language), true, true);
      }
      await i18n.changeLanguage(language);
    })();
  };
  const languageItems = SUPPORTED_LANGUAGES.map(item => ({
    key: item.code,
    label: `${item.native} · ${item.label}`,
    icon: item.code === currentLanguage ? <CheckOutlined /> : undefined,
    onClick: () => switchLanguage(item.code),
  }));
  const themeLabel = t(isDark ? 'header.theme_light' : 'header.theme_dark');
  const helpItems = [
    { key: 'ai-capabilities', label: <Link to="/ai-capabilities">{t('header.ai_capabilities')}</Link> },
    { key: 'docs', label: <a href="https://docs.easyshell.ai" target="_blank" rel="noopener noreferrer">{t('header.docs')} · {t('header.external_link')}</a> },
    { key: 'website', label: <a href="https://easyshell.ai" target="_blank" rel="noopener noreferrer">{t('header.website')} · {t('header.external_link')}</a> },
    { key: 'community', label: <a href="https://discord.gg/akQqRgNB6t" target="_blank" rel="noopener noreferrer">{t('header.discord')} · {t('header.external_link')}</a> },
  ];
  return <Space size={isMobile ? 2 : 4} className="es-header-actions">
    <Dropdown autoFocus popupRender={menu => <div ref={helpMenuRef}>{menu}</div>} onOpenChange={open => focusMenu(open, helpMenuRef, helpButtonRef)} menu={{ items: helpItems }} trigger={['click']} placement="bottomRight">
      <Tooltip title={t('header.help')}>
        <Button ref={helpButtonRef} type="text" className="es-header-control" icon={<QuestionCircleOutlined />} aria-label={t('header.help')} />
      </Tooltip>
    </Dropdown>
    {!isMobile && <Dropdown menu={{ items: languageItems, selectedKeys: [currentLanguage] }} trigger={['click']} placement="bottomRight" autoFocus>
      <Tooltip title={languageLabel}>
        <Button type="text" className="es-header-control" icon={<GlobalOutlined />} aria-label={switchLabel} />
      </Tooltip>
    </Dropdown>}
    <TransportSecurityNotice />
    <TaskCenter />
    <Tooltip title={themeLabel} trigger={['hover', 'focus']}>
      <Button type="text" className="es-header-control" icon={isDark ? <SunOutlined /> : <MoonOutlined />} aria-label={themeLabel} onClick={onToggleTheme} data-testid="theme-toggle" />
    </Tooltip>
    <Dropdown autoFocus trigger={['click']} placement="bottomRight" popupRender={menu => <div ref={accountMenuRef}>{menu}</div>} onOpenChange={open => focusMenu(open, accountMenuRef, accountButtonRef)} menu={{ items: [
      ...(isMobile ? [{
        key: 'switch-language-quick',
        label: switchLabel,
        icon: <GlobalOutlined />,
        onClick: () => switchLanguage(currentLanguage === 'en-US' ? 'zh-CN' : 'en-US'),
      }] : []),
      ...(isMobile ? [{ key: 'language', label: t('header.language'), icon: <GlobalOutlined />, children: languageItems }] : []),
      ...(onOpenSettings ? [{ key: 'settings', label: t('settingsDialog.title'), icon: <SettingOutlined />, onClick: onOpenSettings }] : []),
      { type: 'divider' as const },
      { key: 'logout', label: t('header.logout'), icon: <LogoutOutlined />, onClick: onLogout },
    ] }}>
      <Button ref={accountButtonRef} type="text" className="es-header-control es-header-account" aria-label={t('header.account_menu', { username })} data-testid="user-menu">
        <Avatar size={24} icon={<UserOutlined />} />{!isMobile && <span className="es-header-username">{username}</span>}
      </Button>
    </Dropdown>
  </Space>;
}
