import { chromium, expect, firefox, test, webkit } from '@playwright/test';
import { bootstrap as bootstrapFixture, waitStable } from './helpers';
import type { Page } from '@playwright/test';

async function bootstrap(page: Page, mode: 'light' | 'dark') {
  await bootstrapFixture(page, mode);
  // Vite serves API client modules under /src/api; those are code, not fixture endpoints.
  await page.route('**/src/api/**', route => route.continue());
}

for (const [browserName, browserType] of Object.entries({ chromium, firefox, webkit })) {
  for (const timezoneId of ['UTC', 'Asia/Shanghai', 'Asia/Tokyo']) {
    test(`heartbeat age is timezone independent in ${browserName} ${timezoneId}`, async ({ browser: unusedBrowser }, info) => {
      void unusedBrowser;
      test.skip(info.project.name !== 'dark-1440', 'Browser and timezone matrix runs once');
      const browser = await browserType.launch();
      try {
        const context = await browser.newContext({ baseURL: info.project.use.baseURL, locale: 'zh-CN', timezoneId });
        const page = await context.newPage();
        await bootstrap(page, 'dark');
        const host = { hostname: 'age-host', status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: '2026-11-13T21:00:00' };
        const hosts = [
          { ...host, id: 'age-fresh', lastHeartbeatAgeSeconds: 5 },
          { ...host, id: 'age-legacy', hostname: 'legacy-host' },
        ];
        await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
        await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
        await page.goto('/overview');
        expect(await page.evaluate(() => Intl.DateTimeFormat().resolvedOptions().timeZone)).toBe(timezoneId);
        const fresh = page.getByTestId('office-host-age-fresh');
        await expect(fresh).toHaveAttribute('data-state', 'online');
        await expect(fresh.locator('.office-host-state')).toHaveText('在线');
        for (const metric of ['92%', '55%', '40%']) await expect(fresh.locator('.office-desk-metrics')).toContainText(metric);
        const legacy = page.getByTestId('office-host-age-legacy');
        await expect(legacy).toHaveAttribute('data-state', 'online');
        await expect(legacy).toHaveAttribute('data-tone', 'unknown');
        for (const metric of ['92%', '55%', '40%']) await expect(legacy.locator('.office-desk-metrics')).not.toContainText(metric);
        await expect(legacy.locator('.office-monitor')).toContainText('?');
      } finally {
        await browser.close();
      }
    });
  }
}

test('office scene exposes unique desks and scoped conversations on desktop and mobile', async ({ page }, info) => {
  // Keep heartbeat freshness and the displayed sync time independent of runner load.
  // setFixedTime leaves polling, rendering and animation timers running normally.
  const fixtureTime = new Date('2026-11-15T02:26:29.000Z');
  await page.clock.setFixedTime(fixtureTime);
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  const now = fixtureTime.toISOString();
  const hosts = [
    { id: 'office-a', hostname: 'gateway-01', ip: '10.0.0.1', status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: now },
    { id: 'office-b', hostname: 'worker-02', ip: '10.0.0.2', status: 1, cpuUsage: 22, memUsage: 30, diskUsage: 20, lastHeartbeat: now },
    { id: 'office-c', hostname: 'storage-03', ip: '10.0.0.3', status: 0, lastHeartbeat: now },
  ];
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Production', agentCount: 2 }, { id: 2, name: 'Standby', agentCount: 0 }] } }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Production', agents: hosts.slice(0, 2) } } }));
  await page.route('**/api/v1/cluster/2', route => route.fulfill({ json: { code: 200, data: { id: 2, name: 'Standby', agents: [] } } }));
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.goto('/overview');
  await waitStable(page);
  const expectOfficeFixture = async () => {
    await expect(page.locator('.office-map')).toHaveAttribute('aria-busy', 'false');
    // Occupied zones precede empty ones, including an occupied ungrouped zone.
    // Assert DOM order explicitly so an old build fails before pixel comparison.
    await expect(page.locator('.office-zone-header h2')).toHaveText(['Production', '未分组区域', 'Standby']);
    await expect(page.getByTestId('office-zone-1').locator('.office-workstation')).toHaveCount(2);
    await expect(page.getByTestId('office-zone-ungrouped').locator('.office-workstation')).toHaveCount(1);
    await expect(page.getByTestId('office-zone-2').locator('.office-workstation')).toHaveCount(0);
    await expect(page.locator('.office-workstation')).toHaveCount(3);
    const gateway = page.getByTestId('office-host-office-a');
    await expect(gateway).toHaveAttribute('data-state', 'online');
    await expect(gateway.locator('.office-desk-metrics')).toContainText('92%');
    await expect(page.getByTestId('office-host-office-b')).toHaveAttribute('data-state', 'online');
    await expect(page.getByTestId('office-host-office-c')).toHaveAttribute('data-state', 'offline');
  };
  await expectOfficeFixture();
  await expect(page).toHaveScreenshot('office-desktop.png');
  await page.setViewportSize({ width: 360, height: 800 });
  await waitStable(page);
  await expectOfficeFixture();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await expect(page).toHaveScreenshot('office-mobile.png');
  expect(errors).toEqual([]);
});

test('mocked office resources remain usable with long names on mobile', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await page.setViewportSize({ width: 360, height: 800 });
  await bootstrap(page, 'dark');
  const hostname = `gateway-${'very-long-hostname-'.repeat(8)}01`;
  const host = { id: 'office-long', hostname, ip: '10.0.0.8', status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: new Date().toISOString() };
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: [host] } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Production', agentCount: 1 }] } }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Production', agents: [host] } } }));
  await page.goto('/overview');
  const desk = page.getByTestId('office-host-office-long');
  await expect(desk).toBeVisible();
  await expect(desk.locator('.office-hostname')).toHaveText(hostname);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await desk.click();
  const dialog = page.getByRole('dialog');
  await expect(dialog).toBeVisible();
  await expect(dialog).toContainText(hostname);
  await expect(dialog).toContainText('10.0.0.8');
  await expect(dialog.getByRole('link', { name: '查看详情' })).toHaveAttribute('href', '/host/office-long');
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await page.getByRole('button', { name: 'Production · 集群详情' }).click();
  await expect(dialog).toContainText('Production');
  await expect(dialog.getByRole('link', { name: '查看详情' })).toHaveAttribute('href', '/cluster');
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
});

test('mocked office respects reduced motion', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await bootstrap(page, 'dark');
  const host = { id: 'office-hot', hostname: 'hot-host', ip: '10.0.0.9', status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: new Date().toISOString() };
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: [host] } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.goto('/overview');
  const desk = page.getByTestId('office-host-office-hot');
  await expect(desk).toBeVisible();
  const monitor = desk.locator('.office-monitor');
  await expect(monitor).toHaveCSS('animation-name', 'none');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expect(monitor).toHaveCSS('animation-name', 'none');
  expect(await desk.evaluate(element => parseFloat(getComputedStyle(element).transitionDuration))).toBeLessThan(0.001);
});

test('mocked racks show real online and offline state without simulated activity', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded motion coverage');
  await bootstrap(page, 'dark');
  const now = new Date().toISOString();
  const hosts = [
    { id: 'moving', hostname: 'moving-host', status: 1, cpuUsage: 25, memUsage: 30, diskUsage: 40, lastHeartbeat: now },
    { id: 'offline', hostname: 'offline-host', status: 0, lastHeartbeat: now },
  ];
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.goto('/overview');
  const online = page.getByTestId('office-host-moving');
  const offline = page.getByTestId('office-host-offline');
  await expect(online).toHaveAttribute('data-state', 'online');
  await expect(offline).toHaveAttribute('data-state', 'offline');
  const worker = online.locator('.office-rack');
  await expect(worker).toBeVisible();
  const runningAnimations = (element: Element) => element.getAnimations({ subtree: true }).filter(animation => animation.playState === 'running').length;
  expect(await worker.evaluate(runningAnimations)).toBe(0);
  expect(await offline.locator('.office-rack').evaluate(runningAnimations)).toBe(0);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expect.poll(() => worker.evaluate(runningAnimations)).toBe(0);
});

test('mocked mobile scene keeps state and metrics visible without horizontal overflow', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded mobile coverage');
  await page.setViewportSize({ width: 360, height: 800 });
  await bootstrap(page, 'dark');
  const host = { id: 'mobile', hostname: 'mobile-host', status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: new Date().toISOString() };
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: [host] } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.goto('/overview');
  const desk = page.getByTestId('office-host-mobile');
  await expect(desk).toBeVisible();
  await expect(desk.locator('.office-hostname')).toHaveText('mobile-host');
  await expect(desk.locator('.office-host-state')).toBeVisible();
  await expect(desk.locator('.office-desk-metrics')).toContainText('92%');
  await expect(desk.locator('.office-desk-metrics')).toContainText('55%');
  await expect(desk.locator('.office-desk-metrics')).toContainText('40%');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const box = await desk.boundingBox();
  expect(box).not.toBeNull();
  expect(box!.x).toBeGreaterThanOrEqual(0);
  expect(box!.x + box!.width).toBeLessThanOrEqual(360);
  await desk.click();
  await expect(page.getByRole('dialog')).toContainText('mobile-host');
});

test('mocked host AI entry only preselects its resource without creating a session or sending', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await bootstrap(page, 'dark');
  const host = { id: 'office-chat', hostname: 'chat-host', ip: '10.0.0.10', status: 1, lastHeartbeat: new Date().toISOString() };
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: [host] } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  const writes: string[] = [];
  page.on('request', request => { if (request.url().includes('/api/v1/ai/') && !['GET', 'HEAD'].includes(request.method())) writes.push(request.url()); });
  await page.goto('/overview');
  await page.getByTestId('office-host-office-chat').click();
  await expect(page.getByRole('button', { name: '创建资源协作群' })).toHaveCount(0);
  await page.getByRole('dialog').getByRole('button', { name: 'AI 分析' }).click();
  await expect(page).toHaveURL(/\/ai\/chat\?targetHost=office-chat$/);
  expect(writes).toEqual([]);
});

test('mocked cluster AI entry preselects the cluster and does not resolve an agent', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await bootstrap(page, 'dark');
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [{ id: 7, name: 'Empty cluster' }] } }));
  await page.route('**/api/v1/cluster/7', route => route.fulfill({ json: { code: 200, data: { id: 7, agents: [] } } }));
  const writes: string[] = [];
  page.on('request', request => { if (request.url().includes('/api/v1/ai/') && request.method() === 'POST') writes.push(request.url()); });
  await page.goto('/overview');
  await page.getByRole('button', { name: 'Empty cluster · 集群详情' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'AI 分析' }).click();
  await expect(page).toHaveURL(/\/ai\/chat\?targetCluster=7$/);
  expect(writes).toEqual([]);
});

test('mocked base supports pagination, search, status filtering and list view', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await bootstrap(page, 'dark');
  const hosts = Array.from({ length: 50 }, (_, index) => ({ id: `node-${index}`, hostname: `node-${index}`, status: index === 49 ? 0 : 1 }));
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.goto('/overview');
  await expect(page.locator('.office-workstation')).toHaveCount(48);
  await page.getByRole('button', { name: '显示更多' }).click();
  await expect(page.locator('.office-workstation')).toHaveCount(50);
  await page.getByRole('searchbox', { name: '搜索主机或集群' }).fill('node-49');
  await expect(page.locator('.office-workstation')).toHaveCount(1);
  await page.getByRole('searchbox', { name: '搜索主机或集群' }).fill('');
  await page.getByRole('combobox', { name: '筛选状态' }).click();
  await page.getByText('非在线', { exact: true }).last().click();
  await expect(page.locator('.office-workstation')).toHaveCount(1);
  await expect(page.getByTestId('office-host-node-49')).toHaveAttribute('data-state', 'offline');
  await page.getByRole('button', { name: '列表查看' }).click();
  await expect(page.locator('.office')).toHaveAttribute('data-view', 'list');
  await expect(page.locator('.office-desk-scene')).toBeHidden();
  await expect(page.locator('.office-host-state')).toContainText('离线');
});
