import { createContext, useContext } from 'react';
import { DEFAULT_ACCENT, DEFAULT_PRESET, type ThemeMode, type ThemePreset } from '../theme/appearance';

export interface ThemeContextType {
  isDark: boolean;
  toggleTheme: () => void;
  resetTheme: () => void;
  themeMode: ThemeMode;
  setThemeMode: (mode: ThemeMode) => void;
  themePreset: ThemePreset;
  setThemePreset: (preset: ThemePreset) => void;
  accentColor: string;
  setAccentColor: (color: string) => void;
}

const ThemeContext = createContext<ThemeContextType>({
  isDark: false,
  toggleTheme: () => {},
  resetTheme: () => {},
  themeMode: 'light',
  setThemeMode: () => {},
  themePreset: DEFAULT_PRESET,
  setThemePreset: () => {},
  accentColor: DEFAULT_ACCENT,
  setAccentColor: () => {},
});

export const useTheme = (): ThemeContextType => {
  const context = useContext(ThemeContext);
  return context;
};

export const useThemeContext = useTheme;

export default ThemeContext;
