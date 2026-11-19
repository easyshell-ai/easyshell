import { useState } from 'react';
import HelpTip from '../../components/HelpTip';
import { Button, ConfigProvider, Input, Space, Typography, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { useTheme } from '../../contexts/themeContext';
import { ACCENT_PRESETS, normalizeAccent, type ThemeMode } from '../../theme/appearance';
import { themeByMode } from '../../theme/themeConfig';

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
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const { themeMode, setThemeMode, isDark, accentColor, setAccentColor } = useTheme();
  const [draft, setDraft] = useState<string | null>(null);
  const value = draft ?? accentColor;
  const invalid = !normalizeAccent(value);
  const accentNames: Record<string, string> = { coral: 'Coral', blue: 'Blue', teal: 'Teal', violet: 'Violet', rose: 'Rose', amber: 'Amber', idea: 'Idea blue', vscode: 'VS Code blue' };
  const modes: { mode: ThemeMode; label: string }[] = [
    { mode: 'light', label: t('appearance.light', { defaultValue: 'Light' }) },
    { mode: 'dark', label: t('appearance.dark', { defaultValue: 'Dark' }) },
    { mode: 'system', label: t('appearance.system', { defaultValue: 'Follow system' }) },
  ];

  return <main style={{ maxWidth: 760, margin: '0 auto', color: token.colorText }}>
    <Typography.Title level={3}>{t('appearance.title', { defaultValue: 'Appearance' })}<HelpTip text={t('appearance.description', { defaultValue: 'Personal preferences are saved automatically in this browser.' })} /></Typography.Title>
    <section aria-labelledby="appearance-theme" style={{ paddingBlock: token.paddingLG, borderBottom: `1px solid ${token.colorBorderSecondary}` }}>
      <Typography.Title id="appearance-theme" level={5}>{t('appearance.theme', { defaultValue: 'Theme' })}</Typography.Title>
      <div role="group" aria-labelledby="appearance-theme" style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))', gap: token.marginSM }}>
        {modes.map(({ mode, label }) => <button key={mode} type="button" aria-pressed={themeMode === mode} onClick={() => setThemeMode(mode)} style={{ cursor: 'pointer', padding: token.paddingXS, textAlign: 'left', font: 'inherit', color: token.colorText, background: token.colorBgContainer, border: `2px solid ${themeMode === mode ? token.colorPrimary : token.colorBorder}`, borderRadius: token.borderRadiusLG }}>
          <ThemePreview dark={mode === 'system' ? isDark : mode === 'dark'} accent={accentColor} />
          <span style={{ display: 'block', marginTop: token.marginXS }}>{label}</span>
        </button>)}
      </div>
    </section>
    <section aria-labelledby="appearance-accent" style={{ paddingBlock: token.paddingLG }}>
      <Typography.Title id="appearance-accent" level={5}>{t('appearance.accent', { defaultValue: 'Accent color' })}</Typography.Title>
      <Space wrap role="group" aria-labelledby="appearance-accent">
        {ACCENT_PRESETS.map(preset => <Button key={preset.name} aria-label={t(`appearance.colors.${preset.name}`, { defaultValue: accentNames[preset.name] || preset.name })} aria-pressed={accentColor === preset.color} onClick={() => { setAccentColor(preset.color); setDraft(null); }} style={{ width: 40, height: 40, padding: 5, borderColor: accentColor === preset.color ? token.colorPrimary : token.colorBorder }}>
          <span aria-hidden="true" style={{ display: 'block', width: 26, height: 26, borderRadius: '50%', background: preset.color }} />
        </Button>)}
      </Space>
      <label htmlFor="appearance-custom" style={{ display: 'block', marginTop: token.marginLG, marginBottom: token.marginXS }}>{t('appearance.custom', { defaultValue: 'Custom color' })}</label>
      <Space wrap>
        <input type="color" aria-label={t('appearance.pickColor', { defaultValue: 'Pick a custom color' })} value={accentColor} onChange={event => { setAccentColor(event.target.value); setDraft(null); }} style={{ width: 40, height: 36, padding: 2, border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, background: token.colorBgContainer }} />
        <Input id="appearance-custom" value={value} placeholder="#2563eb" status={invalid ? 'error' : undefined} aria-invalid={invalid} aria-describedby="appearance-color-help" style={{ maxWidth: 160 }} onChange={event => { const next = event.target.value; setDraft(next); if (normalizeAccent(next)) setAccentColor(next); }} onBlur={() => { if (!invalid) setDraft(null); }} />
      </Space>
      <Typography.Paragraph id="appearance-color-help" type={invalid ? 'danger' : 'secondary'} style={{ marginTop: token.marginXS }}>
        {invalid ? t('appearance.invalidColor', { defaultValue: 'Enter a valid HEX color, such as #2563eb. Your previous color is still active.' }) : t('appearance.colorHelp', { defaultValue: 'Use a 3- or 6-digit HEX color. Interface shades adjust for readable contrast.' })}
      </Typography.Paragraph>
    </section>
  </main>;
}

export default function AppearanceSettings() {
  const { isDark, accentColor } = useTheme();
  return <ConfigProvider theme={themeByMode(isDark, accentColor)}><AppearanceContent /></ConfigProvider>;
}
