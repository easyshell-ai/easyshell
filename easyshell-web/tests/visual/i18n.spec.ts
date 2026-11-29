import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

const LOCALES = ['zh-CN', 'zh-TW', 'en-US', 'ja-JP', 'ko-KR', 'de-DE', 'fr-FR', 'es-ES', 'pt-BR', 'ru-RU'];
const LONG_LOCALES = ['de-DE', 'ru-RU', 'fr-FR', 'pt-BR', 'es-ES'];
const ROUTES = ['/host', '/task', '/security', '/monitor', '/approvals', '/audit', '/ai/chat', '/script', '/cluster', '/workflow'];

async function assertNoHorizontalOverflow(page: import('@playwright/test').Page, label: string) {
  const result = await page.evaluate(() => {
    const root = document.documentElement;
    return {
      scrollWidth: root.scrollWidth,
      clientWidth: root.clientWidth,
      bodyScrollWidth: document.body.scrollWidth,
    };
  });
  expect(result.scrollWidth, `${label}: document scrollWidth`).toBeLessThanOrEqual(result.clientWidth + 1);
}

for (const locale of LOCALES) {
  test(`i18n overflow ${locale} @1440`, async ({ page }, info) => {
    test.skip(!['dark-1440', 'light-1440'].includes(info.project.name), 'Locale overflow matrix runs at 1440px');
    await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark', {}, locale);
    for (const route of ROUTES) {
      await page.goto(route);
      await waitStable(page);
      await assertNoHorizontalOverflow(page, `${locale} ${route} 1440`);
    }
  });
}

for (const locale of LONG_LOCALES) {
  for (const width of [360, 768]) {
    test(`i18n overflow ${locale} @${width}`, async ({ page }, info) => {
      test.skip(!['dark-1440', 'light-1440'].includes(info.project.name), 'Locale overflow matrix runs at mobile widths');
      await page.setViewportSize({ width, height: width === 360 ? 780 : 900 });
      await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark', {}, locale);
      for (const route of ['/host', '/task', '/security', '/ai/chat', '/approvals']) {
        await page.goto(route);
        await waitStable(page);
        await assertNoHorizontalOverflow(page, `${locale} ${route} ${width}`);
      }
    });
  }
}

for (const locale of LOCALES) {
  test(`i18n login overflow ${locale}`, async ({ page }, info) => {
    test.skip(!['dark-1440', 'light-1440'].includes(info.project.name), 'Login overflow matrix runs at 1440px');
    await page.addInitScript(({ value, theme }) => {
      sessionStorage.removeItem('token');
      localStorage.setItem('locale', value);
      localStorage.setItem('easyshell-theme-mode', theme);
    }, { value: locale, theme: info.project.name.startsWith('light') ? 'light' : 'dark' });
    await page.goto('/login');
    await waitStable(page);
    await assertNoHorizontalOverflow(page, `${locale} /login`);
  });
}
