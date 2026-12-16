import { useEffect, useMemo } from 'react';
import { RouterProvider } from 'react-router-dom';
import { ConfigProvider } from 'antd';
import antdZhCN from 'antd/locale/zh_CN';
import antdZhTW from 'antd/locale/zh_TW';
import antdEnUS from 'antd/locale/en_US';
import antdJaJP from 'antd/locale/ja_JP';
import antdKoKR from 'antd/locale/ko_KR';
import antdDeDE from 'antd/locale/de_DE';
import antdFrFR from 'antd/locale/fr_FR';
import antdEsES from 'antd/locale/es_ES';
import antdPtBR from 'antd/locale/pt_BR';
import antdRuRU from 'antd/locale/ru_RU';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import 'dayjs/locale/zh-tw';
import 'dayjs/locale/ja';
import 'dayjs/locale/ko';
import 'dayjs/locale/de';
import 'dayjs/locale/fr';
import 'dayjs/locale/es';
import 'dayjs/locale/pt-br';
import 'dayjs/locale/ru';
import { useTranslation } from 'react-i18next';
import { ThemeProvider } from './contexts/ThemeContext';
import { useTheme } from './contexts/themeContext';
import ErrorBoundary from './components/ErrorBoundary';
import router from './router';
import { themeByMode } from './theme/themeConfig';
import { normalizeLanguage, type SupportedLanguage } from './i18n/localeResources';
import './i18n';

const antdLocales = {
  'zh-CN': antdZhCN,
  'zh-TW': antdZhTW,
  'en-US': antdEnUS,
  'ja-JP': antdJaJP,
  'ko-KR': antdKoKR,
  'de-DE': antdDeDE,
  'fr-FR': antdFrFR,
  'es-ES': antdEsES,
  'pt-BR': antdPtBR,
  'ru-RU': antdRuRU,
} satisfies Record<SupportedLanguage, unknown>;

const dayjsLocales: Record<SupportedLanguage, string> = {
  'zh-CN': 'zh-cn',
  'zh-TW': 'zh-tw',
  'en-US': 'en',
  'ja-JP': 'ja',
  'ko-KR': 'ko',
  'de-DE': 'de',
  'fr-FR': 'fr',
  'es-ES': 'es',
  'pt-BR': 'pt-br',
  'ru-RU': 'ru',
};

const ThemedApp: React.FC = () => {
  const { isDark, accentColor, themePreset } = useTheme();
  const { i18n } = useTranslation();
  const language = normalizeLanguage(i18n.language);
  const antdLocale = antdLocales[language];
  const themeConfig = useMemo(() => themeByMode(isDark, accentColor, themePreset), [isDark, accentColor, themePreset]);

  useEffect(() => {
    dayjs.locale(dayjsLocales[language]);
    document.documentElement.lang = language;
  }, [language]);

  return (
    <ConfigProvider locale={antdLocale} theme={themeConfig}>
      <ErrorBoundary>
        <RouterProvider router={router} />
      </ErrorBoundary>
    </ConfigProvider>
  );
};

function App() {
  return (
    <ThemeProvider>
      <ThemedApp />
    </ThemeProvider>
  );
}

export default App;
