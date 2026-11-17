import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

test('AI workspace is the default entry and keeps manual resources accessible', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.goto('/');
  await expect(page).toHaveURL(/\/ai\/chat/);
  await expect(page.getByRole('textbox', { name: '消息输入' })).toBeVisible();
  const navigationToggle = page.getByRole('button', { name: /^(展开|收起)侧边栏$/ });
  if (await navigationToggle.getAttribute('aria-expanded') === 'false') {
    await navigationToggle.click();
  }
  await page.locator('.ant-menu-submenu-title').filter({ hasText: '基础设施' }).click();
  await page.getByRole('menuitem').filter({ hasText: '主机' }).click();
  await expect(page).toHaveURL(/\/host$/);
  await expect(page.locator('strong').filter({ hasText: 'prod-web-01' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('AI workspace has a readable desktop and mobile shell', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  await page.goto('/ai/chat');
  await waitStable(page);
  await expect(page.getByRole('textbox', { name: '消息输入' })).toBeVisible();
  await expect(page).toHaveScreenshot('ai-workspace.png');
  await page.setViewportSize({ width: 360, height: 800 });
  await page.waitForTimeout(400);
  await expect(page.getByRole('textbox', { name: '消息输入' })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  await expect(page).toHaveScreenshot('ai-workspace-mobile.png');
});

test('mobile navigation, conversations and a reduced viewport remain usable', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  await page.setViewportSize({ width: 360, height: 740 });
  await page.goto('/ai/chat');
  await page.getByRole('button', { name: '打开会话列表' }).click();
  await expect(page.getByRole('button', { name: /新对话/ })).toBeVisible();
  await page.getByRole('button', { name: /新对话/ }).click();
  await page.getByRole('button', { name: '打开菜单' }).click();
  await page.locator('.ant-menu-submenu-title').filter({ hasText: '基础设施' }).click();
  await expect(page.getByRole('menuitem').filter({ hasText: '主机' })).toBeVisible();
  await page.locator('.ant-menu-submenu-title').filter({ hasText: '设置' }).click();
  const models = page.getByRole('menuitem').filter({ hasText: '模型与供应商' });
  await models.scrollIntoViewIfNeeded();
  await expect(models).toBeInViewport();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).not.toBeVisible();
  await page.setViewportSize({ width: 360, height: 480 });
  const input = page.getByRole('textbox', { name: '消息输入' });
  await input.fill('检查服务器状态\n'.repeat(15));
  await expect(input).toBeVisible();
  const send = page.getByRole('button', { name: '发送消息' });
  await expect(send).toBeInViewport();
  const composer = page.locator('.workspace-input');
  const bounds = await composer.boundingBox();
  expect(bounds).not.toBeNull();
  expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(480);
  const textarea = await input.boundingBox();
  await info.attach('reduced-viewport-bounds', {
    body: JSON.stringify({ viewport: page.viewportSize(), composer: bounds, textarea }), contentType: 'application/json',
  });
  await info.attach('reduced-viewport', { body: await page.screenshot(), contentType: 'image/png' });
  expect(textarea!.height).toBeLessThanOrEqual(480 * 0.28 + 1);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});
