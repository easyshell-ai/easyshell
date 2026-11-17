import { createContext, useContext } from 'react';
import { DEFAULT_ACCENT, type ThemeMode } from '../theme/appearance';

export interface ThemeContextType {
  isDark: boolean;
  toggleTheme: () => void;
  resetTheme: () => void;
  themeMode: ThemeMode;
  setThemeMode: (mode: ThemeMode) => void;
  accentColor: string;
  setAccentColor: (color: string) => void;
}

const ThemeContext = createContext<ThemeContextType>({
  isDark: true,
  toggleTheme: () => {},
  resetTheme: () => {},
  themeMode: 'light',
  setThemeMode: () => {},
  accentColor: DEFAULT_ACCENT,
  setAccentColor: () => {},
});

export const useTheme = (): ThemeContextType => {
  const context = useContext(ThemeContext);
  return context;
};

export const useThemeContext = useTheme;

export default ThemeContext;
