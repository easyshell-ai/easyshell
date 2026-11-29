import { useState } from 'react';
import HelpTip from '../../components/HelpTip';
import { Button, Input, Select, Space, theme } from 'antd';
import { CheckOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../contexts/themeContext';
import { ACCENT_PRESETS, DEFAULT_ACCENT, normalizeAccent, type ThemeMode } from '../../theme/appearance';
import { themeByMode } from '../../theme/themeConfig';
import { loadLocale, normalizeLanguage, SUPPORTED_LANGUAGES, type SupportedLanguage } from '../../i18n/localeResources';

function ThemePreview({ dark, accent }: { dark: boolean; accent: string }) {
  const token = theme.getDesignToken(themeByMode(dark, accent));
  return <div aria-hidden="true" style={{ display: 'flex', height: 96, overflow: 'hidden', border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, background: token.colorBgLayout }}>
    <div style={{ width: '24%', padding: 10, background: token.colorFillSecondary }}>
      {[true, false, false].map((selected, i) => <div key={i} style={{ height: 6, marginBottom: 10, borderRadius: 3, background: selected ? token.colorPrimary : token.colorBorder }} />)}
    </div>
    <div style={{ flex: 1, padding: 14 }}>
      <div style={{ height: 7, width: '60%', background: token.colorText, borderRadius: 3 }} />
      <div style={{ height: 6, width: '85%', marginTop: 10, background: token.colorBorder, borderRadius: 3 }} />
      <div style={{ height: 18, width: 44, marginTop: 14, background: token.colorPrimary, borderRadius: token.borderRadiusSM }} />
    </div>
  </div>;
}

function AppearanceContent() {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const { themeMode, setThemeMode, isDark, accentColor, setAccentColor } = useTheme();
  const [draft, setDraft] = useState<string | null>(null);
  const value = draft ?? accentColor;
  const invalid = !normalizeAccent(value);
  const currentLanguage = normalizeLanguage(i18n.language);
  const modes: { mode: ThemeMode; label: string }[] = [
    { mode: 'light', label: t('appearance.light') },
    { mode: 'dark', label: t('appearance.dark') },
    { mode: 'system', label: t('appearance.system') },
  ];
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
    setAccentColor(DEFAULT_ACCENT);
    setThemeMode('light');
    setDraft(null);
  };
  const sectionStyle = { paddingBlock: token.paddingLG, borderBottom: `1px solid ${token.colorBorderSecondary}` };
  const sectionTitleStyle = { margin: '0 0 12px', fontSize: 15, fontWeight: 600, lineHeight: 1.45, color: token.colorText };

  return <main style={{ maxWidth: 760, margin: '0 auto', color: token.colorText }}>
    <h2 style={{ margin: '0 0 4px', fontSize: 18, fontWeight: 600, lineHeight: 1.4 }}>
      {t('appearance.title')}<HelpTip text={t('appearance.description')} />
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
      <h3 id="appearance-theme" style={sectionTitleStyle}>{t('appearance.theme')}</h3>
      <div role="group" aria-labelledby="appearance-theme" style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))', gap: token.marginSM }}>
        {modes.map(({ mode, label }) => <button key={mode} type="button" aria-pressed={themeMode === mode} onClick={() => setThemeMode(mode)} style={{ cursor: 'pointer', padding: token.paddingXS, textAlign: 'left', font: 'inherit', color: token.colorText, background: token.colorBgContainer, border: `2px solid ${themeMode === mode ? token.colorPrimary : token.colorBorder}`, borderRadius: token.borderRadiusLG }}>
          <ThemePreview dark={mode === 'system' ? isDark : mode === 'dark'} accent={accentColor} />
          <span style={{ display: 'block', marginTop: token.marginXS }}>{label}</span>
        </button>)}
      </div>
    </section>
    <section aria-labelledby="appearance-accent">
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap', marginTop: token.paddingLG }}>
        <h3 id="appearance-accent" style={sectionTitleStyle}>{t('appearance.accent')}</h3>
        <Button size="small" onClick={resetAppearance}>{t('header.reset_theme_default')}</Button>
      </div>
      <Space wrap role="group" aria-labelledby="appearance-accent" size={10}>
        {ACCENT_PRESETS.map(preset => {
          const active = accentColor === preset.color;
          return <Button key={preset.name} aria-label={t(`appearance.colors.${preset.name}`)} aria-pressed={active}
            onClick={() => { setAccentColor(preset.color); setDraft(null); }}
            style={{
              width: 32, height: 32, minWidth: 32, padding: 0, borderRadius: '50%',
              background: preset.color, border: '2px solid transparent',
              boxShadow: active ? `0 0 0 2px ${token.colorBgContainer}, 0 0 0 4px ${token.colorPrimary}` : 'none',
            }}>
            {active && <CheckOutlined style={{ color: '#ffffff', fontSize: 13 }} />}
          </Button>;
        })}
      </Space>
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
