import { expect, test, type Locator } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

async function contrast(tooltip: Locator) {
  return tooltip.evaluate(element => {
    const style = getComputedStyle(element);
    const luminance = (color: string) => {
      const values = color.match(/[\d.]+/g)!.slice(0, 3).map(Number).map(value => {
        const channel = value / 255;
        return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
      });
      return values[0] * 0.2126 + values[1] * 0.7152 + values[2] * 0.0722;
    };
    const a = luminance(style.color), b = luminance(style.backgroundColor);
    return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
  });
}

test('header: tooltip portal contrast, keyboard and open-theme transition', async ({ page }, info) => {
  test.skip(info.project.name === 'dark-1920', 'Focused header coverage uses 1440px and a separate 360px case');
  const dark = info.project.name !== 'light-1440';
  await bootstrap(page, dark ? 'dark' : 'light');
  await page.goto('/host');
  await waitStable(page);
  const button = page.getByTestId('theme-toggle');
  await button.focus();
  const tooltip = page.locator('.ant-tooltip-container:visible');
  await expect(tooltip).toBeVisible();
  const initialContrast = await contrast(tooltip);
  expect(initialContrast).toBeGreaterThanOrEqual(4.5);
  await expect(page.getByRole('banner')).toHaveScreenshot('header-tooltip.png');
  await expect(tooltip).toHaveScreenshot('tooltip-portal.png');
  await button.press('Enter');
  await expect(page.locator('html')).toHaveAttribute('data-theme', dark ? 'light' : 'dark');
  await expect(tooltip).toBeVisible();
  const switchedContrast = await contrast(tooltip);
  expect(switchedContrast).toBeGreaterThanOrEqual(4.5);
  await info.attach('computed-tooltip-contrast', { body: JSON.stringify({ initialTheme: dark ? 'dark' : 'light', initialContrast, switchedContrast }), contentType: 'application/json' });
  await button.blur();
  await button.hover();
  await expect(tooltip).toBeVisible();
  await page.getByRole('button', { name: '帮助', exact: true }).focus();
  await page.keyboard.press('Enter');
  const docs = page.getByRole('link', { name: /帮助文档.*外部链接/ });
  await expect(docs).toBeVisible();
  await expect(docs).toHaveAttribute('rel', 'noopener noreferrer');
  await page.keyboard.press('Escape');
  await expect(page.getByRole('button', { name: '帮助', exact: true })).toBeFocused();
  await page.getByRole('button', { name: 'Switch to English' }).click();
  await page.getByRole('menuitem', { name: /English · English/ }).click();
  await expect(page.getByRole('button', { name: 'Help', exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Collapse sidebar' }).press('Enter');
  await expect(page.getByRole('button', { name: 'Expand sidebar' })).toHaveAttribute('aria-expanded', 'false');
  await page.getByRole('button', { name: 'Expand sidebar' }).press('Enter');
  await expect(page.getByRole('button', { name: 'Collapse sidebar' })).toHaveAttribute('aria-expanded', 'true');
});

test('header: 360px menu, account language and native controls', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'One bounded mobile scenario');
  await page.setViewportSize({ width: 360, height: 780 });
  await bootstrap(page, 'dark');
  await page.goto('/host');
  await waitStable(page);
  await expect(page.getByRole('banner')).toHaveScreenshot('header-mobile.png');
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360);
  const menu = page.getByRole('button', { name: '打开菜单' });
  await menu.focus();
  await page.keyboard.press('Enter');
  const drawer = page.getByRole('dialog');
  await expect(drawer).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(drawer).not.toBeVisible();
  await expect(menu).toBeFocused();
  await menu.press('Enter');
  await expect(drawer).toBeVisible();
  await expect(drawer.getByText('基础设施', { exact: true })).toBeVisible();
  await drawer.getByRole('menuitem', { name: /集群管理/ }).click();
  await expect(page).toHaveURL(/\/cluster$/);
  await expect(drawer).not.toBeVisible();
  const account = page.getByTestId('user-menu');
  await account.focus();
  await page.keyboard.press('Enter');
  await expect(page.getByRole('menuitem', { name: 'Switch to English' })).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(account).toBeFocused();
  await page.keyboard.press('Enter');
  const languageItem = page.getByRole('menuitem', { name: 'Switch to English' });
  await expect(languageItem).toBeFocused();
  await languageItem.press('Enter');
  await expect(page.getByRole('button', { name: 'Open menu' })).toBeVisible();
  await account.press('Enter');
  await page.getByRole('menuitem', { name: 'Sign Out' }).focus();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/\/login$/);
});

test('header: English navigation and long account name fit desktop', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'One desktop overflow scenario');
  await bootstrap(page, 'dark');
  await page.route('**/api/v1/auth/me', route => route.fulfill({ json: { code: 200, data: { username: 'a-very-long-account-name-that-must-not-expand-the-header' } } }));
  await page.goto('/system/ai');
  await page.getByRole('button', { name: 'Switch to English' }).click();
  await page.getByRole('menuitem', { name: /English · English/ }).click();
  await waitStable(page);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(1440);
  const account = page.getByTestId('user-menu');
  await expect(account).toHaveAccessibleName(/a-very-long-account-name/);
  expect((await account.boundingBox())!.width).toBeLessThan(220);
});

test('version footer opens the upgrade guide and fits mobile portrait and landscape', async ({ page, context }, info) => {
  test.skip(info.project.name === 'dark-1920', 'Desktop and mobile coverage in the light and dark 1440 projects');
  const dark = info.project.name !== 'light-1440';
  await bootstrap(page, dark ? 'dark' : 'light');
  await page.route('**/api/v1/system/version', route => route.fulfill({
    json: { code: 200, data: { version: '2.0.5', agentVersion: '2.0.5' } },
  }));
  await page.route('**/api/v1/system/version/latest', route => route.fulfill({
    json: { code: 200, data: { version: '2.0.6' } },
  }));
  await context.route('https://docs.easyshell.ai/**', route => route.fulfill({ body: 'Upgrade guide' }));
  await page.goto('/host');
  const upgrade = page.getByRole('link', { name: '可升级至 v2.0.6，查看升级指南' });
  await expect(upgrade).toBeVisible();
  await expect(page.getByText('EasyShell v2.0.5')).toBeVisible();
  await page.getByRole('button', { name: '收起侧边栏' }).click();
  await expect(upgrade).toBeVisible();

  for (const size of [{ width: 360, height: 780 }, { width: 667, height: 320 }]) {
    await page.setViewportSize(size);
    const menu = page.getByRole('button', { name: '打开菜单' });
    await expect(menu).toHaveAccessibleDescription('可升级至 v2.0.6，查看升级指南');
    await menu.click();
    await expect(upgrade).toBeInViewport({ ratio: 1 });
    expect((await upgrade.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await expect(page.getByText('有新版 v2.0.6')).toBeVisible();
    const [guide] = await Promise.all([page.waitForEvent('popup'), upgrade.click()]);
    await expect(guide).toHaveURL('https://docs.easyshell.ai/zh-cn/getting-started/quick-start/#%E6%9B%B4%E6%96%B0');
    await guide.close();
    await page.keyboard.press('Escape');
    await expect(upgrade).not.toBeVisible();
  }
});
