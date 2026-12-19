import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

test('workspace: jump across sessions, tools and hosts with a persistent pane width', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Desktop keyboard navigation');
  await bootstrap(page, 'dark');
  const session = { id: 's-1', title: 'API latency', workspaceClusterId: 71, messageCount: 0 };
  const queries: string[] = [];
  await page.route('**/ai/chat/sessions', route => route.fulfill({ json: { code: 200, data: [session] } }));
  await page.route('**/ai/chat/session-search?*', route => {
    const query = new URL(route.request().url()).searchParams.get('q')!;
    queries.push(query);
    return route.fulfill({ json: { code: 200, data: query === 'latency' ? [{ sessionId: session.id, title: session.title }] : [] } });
  });
  await page.goto('/host');
  const divider = page.locator('.es-pane-divider');
  const original = Number(await divider.getAttribute('aria-valuenow'));
  await divider.press('ArrowRight');
  await expect(divider).toHaveAttribute('aria-valuenow', String(original + 16));
  await page.keyboard.press('Control+k');
  const input = page.getByRole('combobox', { name: '搜索功能、主机或会话' });
  await expect(input).toBeFocused();
  expect(queries).toEqual([]);
  await input.fill('latency');
  await expect(page.getByRole('option', { name: /API latency/ })).toBeVisible();
  await input.press('Enter');
  await expect(page.locator('.workspace-conversation-title')).toHaveText(session.title);
  await expect(page).toHaveURL(/workspace=71/);
  await page.locator('.es-quick-tools').getByRole('button', { name: '文件' }).click();
  await expect(page).toHaveURL(/\/files$/);
  await page.locator('.es-resume button').click();
  await expect(page).toHaveURL(/session=s-1&workspace=71/);
  await expect(page.locator('.workspace-session-select[aria-current="page"]')).toContainText(session.title);
  await page.keyboard.press('Meta+k');
  await input.fill('10.0.1.11');
  await expect(page.getByRole('option', { name: /prod-web-01/ })).toBeVisible();
  await input.press('Enter');
  await expect(page).toHaveURL(/\/host\/demo-agent-001$/);
  await page.reload();
  await expect(divider).toHaveAttribute('aria-valuenow', String(original + 16));
});

test('workspace: resizing both panes preserves the composer and the wider display preference', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1920', 'Restore a wide desktop layout on a laptop');
  await bootstrap(page, 'dark');
  await page.goto('/ai/chat');
  await page.locator('.es-pane-divider').press('End');
  const toggle = page.locator('.workspace-header-panel-tools button').first();
  await toggle.click();
  const details = page.locator('.workspace-resize-handle');
  await details.press('End');
  const preferred = await details.getAttribute('aria-valuenow');
  await page.setViewportSize({ width: 1280, height: 800 });
  await expect(details).not.toHaveAttribute('aria-valuenow', preferred!);
  const input = page.locator('.workspace-input');
  await expect(input).toBeInViewport({ ratio: 1 });
  expect(await input.evaluate(node => node.scrollWidth <= node.clientWidth)).toBe(true);
  await page.setViewportSize({ width: 1101, height: 800 });
  await expect(page.locator('.workspace-rail-close')).toBeInViewport();
  await page.locator('.workspace-rail-close').click();
  await expect(page.locator('.workspace-right-dock')).not.toBeVisible();
  await page.setViewportSize({ width: 1920, height: 1080 });
  await toggle.click();
  await expect(details).toHaveAttribute('aria-valuenow', preferred!);
  const trigger = page.locator('.es-open-switcher');
  await trigger.click();
  const search = page.getByRole('combobox', { name: '搜索功能、主机或会话' });
  await expect(search).toBeFocused();
  await search.press('Escape');
  await expect(trigger).toBeFocused();
});

test('workspace: active operations and knowledge sections follow deep links and browser history', async ({ page }, info) => {
  test.skip(info.project.name !== 'light-1440', 'Desktop section navigation');
  await bootstrap(page, 'light');
  await page.goto('/ai/ops?tab=operations');
  const nav = page.locator('.workspace-menu');
  await expect(nav.locator('.es-destinations > .es-destination')).toHaveText(['计划', '日志', '监控', '安全', '定时']);
  await expect(nav.getByRole('button', { name: '日志' })).toHaveAttribute('aria-current', 'page');
  await nav.locator('.es-open-switcher').click();
  const search = page.getByRole('combobox', { name: '搜索功能、主机或会话' });
  for (const query of ['日志', '运维记录']) {
    await search.fill(query);
    await expect(page.getByRole('option', { name: /运维记录.*AI 运维/ })).toBeVisible();
  }
  await search.press('Escape');
  await nav.locator('.es-mode-knowledge').click();
  await nav.getByRole('button', { name: '经验', exact: true }).click();
  await expect(page.getByRole('tab', { name: '经验', exact: true })).toHaveAttribute('aria-selected', 'true');
  await page.getByRole('tab', { name: 'Skills' }).click();
  await expect(nav.getByRole('button', { name: 'Skills' })).toHaveAttribute('aria-current', 'page');
  await page.goBack();
  await expect(nav.locator('.es-destination[aria-current="page"]')).toHaveText('知识库');
});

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
  await expect(page.locator('.workspace-menu .workspace-sidebar')).toBeVisible();
  await page.getByRole('button', { name: '资源', exact: true }).click();
  await expect(page).toHaveURL(/\/overview$/);
  await expect(page.getByRole('button', { name: '仪表盘', exact: true })).toHaveAttribute('aria-current', 'page');
  await page.getByRole('button', { name: '主机管理', exact: true }).click();
  await expect(page).toHaveURL(/\/host$/);
  await expect(page.getByRole('button', { name: '主机管理', exact: true })).toHaveAttribute('aria-current', 'page');
  await expect(page.getByRole('link', { name: 'prod-web-01', exact: true })).toHaveAttribute('href', '/host/demo-agent-001');
  expect(errors).toEqual([]);
});

test('AI workspace has a readable desktop and mobile shell', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  await page.route('**/api/v1/cluster/chat-targets', route => route.fulfill({ json: { code: 200, data: [
    { id: 1, name: '生产集群', membershipRevision: 1, agentIds: [] },
    { id: 2, name: '预发集群', membershipRevision: 1, agentIds: [] },
  ] } }));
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
  await page.getByRole('button', { name: '打开菜单' }).click();
  await expect(page.getByRole('dialog')).toHaveCount(1);
  await expect(page.getByRole('button', { name: /新对话/ })).toBeVisible();
  await page.getByRole('button', { name: /新对话/ }).click();
  await page.getByRole('button', { name: '打开菜单' }).click();
  await page.getByRole('button', { name: '资源', exact: true }).click();
  await expect(page.getByRole('button', { name: '主机管理' })).toBeVisible();
  await page.getByRole('button', { name: '审核', exact: true }).click();
  await expect(page.getByRole('button', { name: '任务中心', exact: true })).toBeVisible();
  const audits = page.getByRole('button', { name: '审计日志' });
  await expect(page).toHaveURL(/\/ai\/chat$/);
  await audits.scrollIntoViewIfNeeded();
  await expect(audits).toBeInViewport();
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
