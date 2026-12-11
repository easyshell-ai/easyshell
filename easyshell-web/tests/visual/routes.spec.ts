import { expect, test } from '@playwright/test';
import { bootstrap, maskVolatile, waitStable } from './helpers';

/**
 * W0 smoke baselines cover six core routes in dark-1440 (design §6).
 * The dark-1920 and light-1440 projects are configured but do not receive W0
 * baselines. When adding coverage for a route, remove its test skip and run
 * the visual snapshot update command for that route. Assert zero page errors
 * before capturing a screenshot so a broken page cannot become a baseline (C-4).
 */
const ROUTES: Array<{ name: string; path: string }> = [
  { name: 'login', path: '/login' },
  { name: 'host-list', path: '/host' },
  { name: 'task-list', path: '/task' },
  { name: 'terminal', path: '/terminal/demo-agent-001' },
  { name: 'ai-chat', path: '/ai/chat' },
  { name: 'settings', path: '/system/config' },
];

for (const route of ROUTES) {
  test(`路由:${route.name}`, async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'dark-1440', 'W0 只生成 dark-1440 冒烟基线');

    const pageErrors: Error[] = [];
    page.on('pageerror', (error) => pageErrors.push(error));

    await bootstrap(page, 'dark');
    if (route.path === '/ai/chat') {
      // Workspace consumes ClusterVO.name/agents, not the old list fixture shape.
      await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [
        { id: 71, name: '视觉测试集群', agents: [] },
      ] } }));
      await page.route('**/api/v1/cluster/71', route => route.fulfill({ json: { code: 200, data: { id: 71, name: '视觉测试集群', agents: [] } } }));
      await page.route('**/api/v1/ai/config', route => route.fulfill({ json: { code: 200, data: { defaultProvider: 'openai', providers: {} } } }));
      await page.route('**/api/agents/available-providers', route => route.fulfill({ json: { code: 200, data: [] } }));
      await page.route('**/api/v1/ai/config/models*', route => route.fulfill({ json: { code: 200, data: [] } }));
    }
    await page.goto(route.path);
    await waitStable(page);

    // Check route-specific fixture content before taking a screenshot so an empty or error page cannot pass.
    switch (route.path) {
      case '/login':
        await expect(page.getByRole('heading', { name: 'EasyShell' })).toBeVisible();
        await expect(page.getByText('EasyShell for AI. AI for Humans.', { exact: true })).toBeVisible();
        break;
      case '/host':
        await expect(page.getByRole('link', { name: 'prod-web-01', exact: true }))
          .toHaveAttribute('href', '/host/demo-agent-001');
        break;
      case '/task':
        await expect(page.getByText('Nginx 访问日志清理')).toBeVisible();
        break;
      case '/terminal/demo-agent-001':
        // routeWebSocket closes the connection deterministically, so the status pill shows Disconnected.
        await expect(page.getByText('已断开').first()).toBeVisible();
        break;
      case '/ai/chat':
        await expect(page.getByRole('textbox', { name: '消息输入' })).toBeVisible();
        await expect(page.locator('body')).not.toContainText('undefined');
        await expect(page.getByRole('button', { name: /旧版记录|团队会话/ })).toHaveCount(0);
        break;
      case '/system/config':
        await expect(page.getByRole('textbox', { name: '服务器公开访问地址', exact: true })).toBeVisible();
        break;
      default:
        await expect(page.getByRole('table').first()).toBeVisible();
        break;
    }

    expect(pageErrors).toEqual([]);

    await expect(page).toHaveScreenshot(`${route.name}.png`, { mask: maskVolatile(page) });
  });
}
