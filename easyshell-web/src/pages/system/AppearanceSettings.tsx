import { useState } from 'react';
import HelpTip from '../../components/common/HelpTip';
import { Button, Input, Select, Space, theme } from 'antd';
import { CheckOutlined, DesktopOutlined, MoonOutlined, SunOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../contexts/themeContext';
import { ACCENT_PRESETS, normalizeAccent, THEME_PRESETS, type ThemeMode, type ThemePreset } from '../../theme/appearance';
import { themeByMode } from '../../theme/themeConfig';
import { loadLocale, normalizeLanguage, SUPPORTED_LANGUAGES, type SupportedLanguage } from '../../i18n/localeResources';
import './AppearanceSettings.css';

const presets = Object.keys(THEME_PRESETS) as ThemePreset[];
const modes = [
  { mode: 'light', icon: <SunOutlined aria-hidden /> },
  { mode: 'dark', icon: <MoonOutlined aria-hidden /> },
  { mode: 'system', icon: <DesktopOutlined aria-hidden /> },
] satisfies { mode: ThemeMode; icon: React.ReactNode }[];

function ThemePreview({ dark, preset }: { dark: boolean; preset: ThemePreset }) {
  const token = themeByMode(dark, THEME_PRESETS[preset].accent, preset).token!;
  return <svg className="appearance-preview" aria-hidden="true" viewBox="0 0 164 84" fill={token.colorText}>
    <rect width="164" height="84" fill={token.colorBgLayout} />
    <rect x="17" width="39" height="84" fill={token.colorBgContainer} />
    <circle cx="8.5" cy="12" r="3.6" fill={token.colorPrimary} />
    {[26, 38, 50, 72].map(y => <rect key={y} x="6" y={y} width="5" height="5" rx="1.6" opacity=".52" />)}
    <rect x="22" y="10" width="23" height="4" rx="2" />
    <rect x="20" y="23" width="33" height="11" rx="3" fill={token.colorPrimaryBgHover} />
    <rect x="24" y="27" width="22" height="3" rx="1.5" fill={token.colorPrimaryText} />
    {[40, 51, 62].map(y => <rect key={y} x="24" y={y} width="19" height="3" rx="1.5" opacity=".28" />)}
    <rect x="68" y="13" width="48" height="5" rx="2.5" />
    <rect x="68" y="27" width="81" height="3" rx="1.5" opacity=".38" />
    <rect x="68" y="35" width="61" height="3" rx="1.5" opacity=".38" />
    <rect x="66" y="52" width="88" height="21" rx="6" fill={token.colorBgContainer} stroke={token.colorBorder} />
    <circle cx="143" cy="62.5" r="6.5" fill={token.colorPrimary} />
    <path d="M143 65.5v-6m-2.5 2.5 2.5-2.5 2.5 2.5" fill="none" stroke={token.colorTextLightSolid} strokeWidth="1.25" strokeLinecap="round" />
  </svg>;
}

function AppearanceContent() {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const { themeMode, setThemeMode, themePreset, setThemePreset, isDark, accentColor, setAccentColor, resetTheme } = useTheme();
  const [draft, setDraft] = useState<string | null>(null);
  const value = draft ?? accentColor;
  const invalid = !normalizeAccent(value);
  const currentLanguage = normalizeLanguage(i18n.language);
  const changeLanguage = (language: SupportedLanguage) => {
    if (language === currentLanguage) return;
    localStorage.setItem('locale', language);
    void (async () => {
      if (!i18n.hasResourceBundle(language, 'translation')) {
        i18n.addResourceBundle(language, 'translation', await loadLocale(language), true, true);
      }
      await i18n.changeLanguage(language);
    })();
  };
  const resetAppearance = () => {
    resetTheme();
    setDraft(null);
  };
  const sectionStyle = { paddingBlock: token.paddingLG, borderBottom: `1px solid ${token.colorBorderSecondary}` };
  const sectionTitleStyle = { margin: '0 0 12px', fontSize: 15, fontWeight: 600, lineHeight: 1.45, color: token.colorText };

  return <main className="appearance-settings" style={{ maxWidth: 760, margin: '0 auto', color: token.colorText }}>
    <h2 style={{ margin: '0 0 4px', fontSize: 18, fontWeight: 600, lineHeight: 1.4 }}>
      {t('appearance.title')}<HelpTip interactive title={t('appearance.description')} />
    </h2>
    <section aria-labelledby="appearance-language" style={sectionStyle}>
      <h3 id="appearance-language" style={sectionTitleStyle}>{t('header.language')}</h3>
      <Select
        aria-label={t('header.language')}
        value={currentLanguage}
        style={{ width: 280, maxWidth: '100%' }}
        options={SUPPORTED_LANGUAGES.map(item => ({ value: item.code, label: `${item.native} · ${item.label}` }))}
        onChange={value => changeLanguage(value as SupportedLanguage)}
      />
    </section>
    <section aria-labelledby="appearance-theme" style={sectionStyle}>
      <div className="appearance-heading">
        <h3 id="appearance-theme" style={{ ...sectionTitleStyle, margin: 0 }}>{t('appearance.theme')}</h3>
        <Button type="link" size="small" onClick={resetAppearance}>{t('header.reset_theme_default')}</Button>
      </div>
      <div className="appearance-modes" role="group" aria-label={t('appearance.mode')}>
        {modes.map(({ mode, icon }) => <button key={mode} type="button" aria-pressed={themeMode === mode} onClick={() => setThemeMode(mode)}>
          {icon}{t(`appearance.${mode}`)}
        </button>)}
      </div>
      <div className="appearance-presets" role="group" aria-labelledby="appearance-theme">
        {presets.map(preset => <button key={preset} type="button" aria-pressed={themePreset === preset}
          onClick={() => { setThemePreset(preset); setDraft(null); }}>
          <ThemePreview dark={isDark} preset={preset} />
          <span>{THEME_PRESETS[preset].name}</span>
          {themePreset === preset && <CheckOutlined aria-hidden />}
        </button>)}
      </div>
    </section>
    <section aria-labelledby="appearance-accent">
      <h3 id="appearance-accent" style={{ ...sectionTitleStyle, marginTop: token.paddingLG }}>{t('appearance.accent')}</h3>
      <div className="appearance-swatches" role="group" aria-labelledby="appearance-accent">
        {ACCENT_PRESETS.map(preset => {
          const active = accentColor === preset.color;
          const label = t(`appearance.colors.${preset.name}`);
          return <button key={preset.name} type="button" aria-label={label} title={label} aria-pressed={active}
            onClick={() => { setAccentColor(preset.color); setDraft(null); }}>
            <span style={{ background: preset.color }}>{active && <CheckOutlined aria-hidden />}</span>
          </button>;
        })}
      </div>
      <label htmlFor="appearance-custom" style={{ display: 'block', marginTop: token.marginLG, marginBottom: token.marginXS }}>{t('appearance.custom')}</label>
      <Space wrap>
        <input type="color" aria-label={t('appearance.pickColor')} value={accentColor} onChange={event => { setAccentColor(event.target.value); setDraft(null); }} style={{ width: 40, height: 36, padding: 2, border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, background: token.colorBgContainer }} />
        <Input id="appearance-custom" value={value} placeholder="#2563eb" status={invalid ? 'error' : undefined} aria-invalid={invalid} aria-describedby="appearance-color-help" style={{ maxWidth: 160 }} onChange={event => { const next = event.target.value; setDraft(next); if (normalizeAccent(next)) setAccentColor(next); }} onBlur={() => { if (!invalid) setDraft(null); }} />
      </Space>
      <p id="appearance-color-help" style={{ marginTop: token.marginXS, color: invalid ? token.colorError : token.colorTextSecondary }}>
        {invalid ? t('appearance.invalidColor') : t('appearance.colorHelp')}
      </p>
    </section>
  </main>;
}

export default function AppearanceSettings() {
  return <AppearanceContent />;
}
