import { useEffect, useState, type ReactNode } from 'react';
import ThemeContext from './themeContext';
import { applySemanticColors } from '../theme/semantics';

const THEME_MODE_KEY = 'easyshell-theme-mode';
const LEGACY_THEME_KEY = 'easyshell-theme';

/**
 * 优先尊重新键中已保存的 dark/light，再迁移旧键中有效的显式选择。
 * 新用户及无效值默认 light；不跟随系统设置覆盖用户偏好。
 */
function migrateLegacyTheme(): void {
  const saved = localStorage.getItem(THEME_MODE_KEY);
  const legacy = localStorage.getItem(LEGACY_THEME_KEY);
  if (saved !== 'dark' && saved !== 'light' && (legacy === 'dark' || legacy === 'light')) {
    localStorage.setItem(THEME_MODE_KEY, legacy);
  }
  if (legacy !== null) {
    localStorage.removeItem(LEGACY_THEME_KEY);
  }
}

export const ThemeProvider: React.FC<{ children: ReactNode }> = ({ children }) => {
  const [isDark, setIsDark] = useState<boolean>(() => {
    migrateLegacyTheme();
    return localStorage.getItem(THEME_MODE_KEY) === 'dark';
  });

  useEffect(() => {
    localStorage.setItem(THEME_MODE_KEY, isDark ? 'dark' : 'light');
    document.documentElement.setAttribute('data-theme', isDark ? 'dark' : 'light');
    applySemanticColors(isDark ? 'dark' : 'light');
  }, [isDark]);

  const toggleTheme = () => setIsDark((prev) => !prev);
  const resetTheme = () => setIsDark(false);

  return (
    <ThemeContext.Provider value={{ isDark, toggleTheme, resetTheme }}>
      {children}
    </ThemeContext.Provider>
  );
};
