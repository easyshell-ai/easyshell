import { useCallback, useEffect, useState, useSyncExternalStore, type ReactNode } from 'react';
import ThemeContext from './themeContext';
import { applySemanticColors } from '../theme/semantics';
import { DEFAULT_PRESET, isThemePreset, normalizeAccent, THEME_PRESETS, type ThemeMode, type ThemePreset } from '../theme/appearance';

const THEME_MODE_KEY = 'easyshell-theme-mode';
const LEGACY_THEME_KEY = 'easyshell-theme';
const ACCENT_KEY = 'easyshell-accent-color';
const PRESET_KEY = 'easyshell-theme-preset';
const isMode = (mode: unknown): mode is ThemeMode => mode === 'light' || mode === 'dark' || mode === 'system';

function readPreference(key: string): string | null {
  try { return localStorage.getItem(key); } catch { return null; }
}
function savePreference(key: string, value: string): void {
  try { localStorage.setItem(key, value); } catch { /* Preferences remain usable without storage. */ }
}

/**
 * Preserve explicit choices and migrate the legacy key. Default to light for new users or invalid values.
 */
function migrateLegacyTheme(): void {
  const saved = readPreference(THEME_MODE_KEY);
  const legacy = readPreference(LEGACY_THEME_KEY);
  if (!isMode(saved) && (legacy === 'dark' || legacy === 'light')) {
    savePreference(THEME_MODE_KEY, legacy);
  }
  if (legacy !== null) {
    try { localStorage.removeItem(LEGACY_THEME_KEY); } catch { /* Storage may be unavailable. */ }
  }
}

export const ThemeProvider: React.FC<{ children: ReactNode }> = ({ children }) => {
  const [themeMode, updateThemeMode] = useState<ThemeMode>(() => {
    migrateLegacyTheme();
    const saved = readPreference(THEME_MODE_KEY);
    return isMode(saved) ? saved : 'light';
  });
  const [themePreset, updateThemePreset] = useState<ThemePreset>(() => {
    const saved = readPreference(PRESET_KEY);
    return isThemePreset(saved) ? saved : DEFAULT_PRESET;
  });
  const [accentColor, updateAccentColor] = useState<string>(() => {
    const saved = normalizeAccent(readPreference(ACCENT_KEY));
    // The previous release persisted teal on first render, even without a user choice.
    if (!saved || (saved === '#0f766e' && readPreference(PRESET_KEY) === null)) return THEME_PRESETS[themePreset].accent;
    return saved;
  });
  const subscribeSystem = useCallback((onChange: () => void) => {
    if (themeMode !== 'system' || typeof window.matchMedia !== 'function') return () => {};
    const media = window.matchMedia('(prefers-color-scheme: dark)');
    media.addEventListener('change', onChange);
    return () => media.removeEventListener('change', onChange);
  }, [themeMode]);
  const systemDark = useSyncExternalStore(subscribeSystem,
    () => typeof window.matchMedia === 'function' && window.matchMedia('(prefers-color-scheme: dark)').matches,
    () => false);
  const isDark = themeMode === 'system' ? systemDark : themeMode === 'dark';

  useEffect(() => { savePreference(THEME_MODE_KEY, themeMode); }, [themeMode]);
  useEffect(() => { savePreference(ACCENT_KEY, accentColor); }, [accentColor]);
  useEffect(() => { savePreference(PRESET_KEY, themePreset); }, [themePreset]);

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', isDark ? 'dark' : 'light');
    document.documentElement.style.colorScheme = isDark ? 'dark' : 'light';
    applySemanticColors(isDark ? 'dark' : 'light', accentColor, themePreset);
  }, [isDark, accentColor, themePreset]);

  const setThemeMode = (mode: ThemeMode) => { if (isMode(mode)) updateThemeMode(mode); };
  const setThemePreset = (preset: ThemePreset) => {
    if (!isThemePreset(preset)) return;
    updateThemePreset(preset);
    updateAccentColor(THEME_PRESETS[preset].accent);
  };
  const setAccentColor = (color: string) => {
    const normalized = normalizeAccent(color);
    if (normalized) updateAccentColor(normalized);
  };
  const toggleTheme = () => updateThemeMode(isDark ? 'light' : 'dark');
  const resetTheme = () => {
    setThemePreset(DEFAULT_PRESET);
    updateThemeMode('light');
  };

  return (
    <ThemeContext.Provider value={{ isDark, toggleTheme, resetTheme, themeMode, setThemeMode, themePreset, setThemePreset, accentColor, setAccentColor }}>
      {children}
    </ThemeContext.Provider>
  );
};
