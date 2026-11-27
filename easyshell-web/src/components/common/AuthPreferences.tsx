import { Button, Dropdown, Space, Tooltip } from 'antd';
import { CheckOutlined, GlobalOutlined, MoonOutlined, SunOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../contexts/themeContext';
import { loadLocale, normalizeLanguage, SUPPORTED_LANGUAGES, type SupportedLanguage } from '../../i18n/localeResources';

/** Language and theme controls shared by the unauthenticated screens. */
export function AuthPreferences() {
  const { t, i18n } = useTranslation();
  const { isDark, toggleTheme } = useTheme();
  const currentLanguage = normalizeLanguage(i18n?.language);
  const current = SUPPORTED_LANGUAGES.find(item => item.code === currentLanguage);
  const label = `${t('header.language')}: ${current?.native ?? currentLanguage}`;
  const changeLanguage = (language: SupportedLanguage) => {
    if (language === currentLanguage) return;
    localStorage.setItem('locale', language);
    void (async () => {
      if (!i18n?.hasResourceBundle?.(language, 'translation')) {
        i18n?.addResourceBundle?.(language, 'translation', await loadLocale(language), true, true);
      }
      await i18n?.changeLanguage?.(language);
    })();
  };
  return <Space className="auth-preferences" size={2}>
    <Dropdown trigger={['click']} placement="bottomRight" menu={{
      items: SUPPORTED_LANGUAGES.map(item => ({
        key: item.code,
        label: `${item.native} · ${item.label}`,
        icon: item.code === currentLanguage ? <CheckOutlined /> : undefined,
        onClick: () => changeLanguage(item.code),
      })),
    }}>
      <Tooltip title={label}>
        <Button type="text" icon={<GlobalOutlined />} aria-label={label} />
      </Tooltip>
    </Dropdown>
    <Tooltip title={t(isDark ? 'header.theme_light' : 'header.theme_dark')}>
      <Button type="text" icon={isDark ? <SunOutlined /> : <MoonOutlined />} onClick={toggleTheme}
        aria-label={t(isDark ? 'header.theme_light' : 'header.theme_dark')} data-testid="theme-toggle" />
    </Tooltip>
  </Space>;
}

export function AuthBrand({ subtitle }: { subtitle?: string }) {
  return <div className="auth-brand">
    <div className="auth-brand-mark">
      <img src="/logo.png" alt="EasyShell" width={44} height={44} />
    </div>
    <h1>EasyShell</h1>
    {subtitle && <p>{subtitle}</p>}
  </div>;
}
