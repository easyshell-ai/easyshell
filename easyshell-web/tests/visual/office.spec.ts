import { chromium, expect, firefox, test, webkit } from '@playwright/test';
import { bootstrap as bootstrapFixture, waitStable } from './helpers';
import type { Page } from '@playwright/test';

async function bootstrap(page: Page, mode: 'light' | 'dark') {
  await bootstrapFixture(page, mode);
  await page.route('**/src/api/**', route => route.continue());
  await page.route('**/api/v1/ai/chat/pending-approvals*', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.route('**/api/v1/security/overview', route =>
    route.fulfill({ json: { code: 200, data: { totalFindings: 0, unresolvedFindings: 0, activeScans: 0, bySeverity: {}, byDisposition: {} } } }),
  );
  await page.route('**/api/v1/host/*/metrics*', route => route.fulfill({ json: { code: 200, data: [] } }));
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
        for (const metric of ['92%', '55%', '40%']) await expect(fresh.locator('.office-meters')).toContainText(metric);
        const legacy = page.getByTestId('office-host-age-legacy');
        await expect(legacy).toHaveAttribute('data-state', 'online');
        await expect(legacy).toHaveAttribute('data-tone', 'unknown');
        await expect(legacy).toHaveAttribute('data-mood', 'puzzled');
        for (const metric of ['92%', '55%', '40%']) await expect(legacy.locator('.office-meters')).not.toContainText(metric);
        await expect(legacy.locator('.office-meters')).toContainText('未知');
      } finally {
        await browser.close();
      }
    });
  }
}

test('living 2D office floorplan renders boss office, lounge, restroom, patrolling supervisors and unique desks on desktop and mobile', async ({ page }, info) => {
  const fixtureTime = new Date('2026-11-15T02:26:29.000Z');
  await page.clock.setFixedTime(fixtureTime);
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  const now = fixtureTime.toISOString();
  const hosts = [
    { id: 'office-a', hostname: 'gateway-01', ip: '10.0.0.1', os: 'Ubuntu 24.04', cpuCores: 8, memTotal: 16 * 1024 ** 3, status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: now },
    { id: 'office-b', hostname: 'worker-02', ip: '10.0.0.2', os: 'Debian 12', cpuCores: 4, memTotal: 8 * 1024 ** 3, status: 1, cpuUsage: 22, memUsage: 30, diskUsage: 20, lastHeartbeat: now },
    { id: 'office-c', hostname: 'storage-03', ip: '10.0.0.3', os: 'Rocky 9', status: 0, lastHeartbeat: now },
  ];
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route =>
    route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Production', description: '核心业务集群', agentCount: 2 }, { id: 2, name: 'Standby', description: '灾备待命', agentCount: 0 }] } }),
  );
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Production', agents: hosts.slice(0, 2) } } }));
  await page.route('**/api/v1/cluster/2', route => route.fulfill({ json: { code: 200, data: { id: 2, name: 'Standby', agents: [] } } }));
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.goto('/overview');
  await waitStable(page);
  const expectOfficeFixture = async () => {
    await expect(page.locator('.office-map')).toHaveAttribute('aria-busy', 'false');
    await expect(page.getByTestId('boss-office')).toBeVisible();
    await expect(page.locator('.office-zone-header h2')).toHaveText(['Production', '自由工位区', 'Standby']);
    await expect(page.getByTestId('office-zone-1').locator('.studio-employee-desk')).toHaveCount(2);
    await expect(page.getByTestId('office-zone-ungrouped').locator('.studio-employee-desk')).toHaveCount(1);
    await expect(page.getByTestId('office-zone-2').locator('.studio-employee-desk')).toHaveCount(0);
    await expect(page.locator('.studio-employee-desk')).toHaveCount(3);
    const gateway = page.getByTestId('office-host-office-a');
    await expect(gateway).toHaveAttribute('data-state', 'online');
    await expect(gateway).toHaveAttribute('data-location', 'desk_hot');
    await expect(gateway.locator('.office-meters')).toContainText('92%');
    // Low-load host hangs out in Lounge & Pantry; offline host sneaks into Restroom (WC).
    await expect(page.getByTestId('office-host-office-b')).toHaveAttribute('data-location', 'lounge');
    await expect(page.locator('.floor-guest-lounge')).toContainText('worker-02');
    await expect(page.getByTestId('office-host-office-c')).toHaveAttribute('data-location', 'restroom');
    await expect(page.locator('.floor-guest-wc')).toContainText('storage-03');
  };
  await expectOfficeFixture();
  await expect(page).toHaveScreenshot('office-desktop.png', { animations: 'disabled' });
  await page.setViewportSize({ width: 360, height: 800 });
  await waitStable(page);
  await expectOfficeFixture();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await expect(page).toHaveScreenshot('office-mobile.png', { animations: 'disabled' });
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
  await page.getByRole('button', { name: 'Production · 部门主管详情' }).click();
  await expect(dialog).toContainText('Production');
  await expect(dialog.getByRole('link', { name: '查看详情' })).toHaveAttribute('href', '/cluster');
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
});

test('mocked floorplan respects reduced motion for supervisor patrol and keeps offline hosts in restroom', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded motion coverage');
  await bootstrap(page, 'dark');
  const now = new Date().toISOString();
  const hosts = [
    { id: 'moving', hostname: 'moving-host', status: 1, cpuUsage: 25, memUsage: 30, diskUsage: 40, lastHeartbeat: now },
    { id: 'offline', hostname: 'offline-host', status: 0, lastHeartbeat: now },
  ];
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Ops', agentCount: 2 }] } }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Ops', agents: hosts } } }));
  await page.goto('/overview');
  const patrol = page.getByTestId('office-supervisor-1');
  await expect(patrol).toHaveAttribute('data-patrolling', 'true');
  await expect(page.locator('.floor-guest-lounge')).toContainText('moving-host');
  await expect(page.locator('.floor-guest-wc')).toContainText('offline-host');

  // Verify autonomous patrol actually moves over time AND clicking buttons/props NEVER resets supervisor position!
  const canvas = page.getByTestId('office-canvas');
  const startPos = await canvas.getAttribute('data-sup-pos');
  expect(startPos).toBeTruthy();
  await page.waitForTimeout(1400);
  const movedPos = await canvas.getAttribute('data-sup-pos');
  expect(movedPos).toBeTruthy();
  expect(movedPos).not.toBe(startPos);

  // Clicking interactive props and desks must preserve supervisor patrol coordinates (never snap back to startPos!).
  await page.getByTestId('office-prop-newspaper').click();
  await expect(page.getByTestId('prop-popover-newspaper')).toBeVisible();
  const afterPropClickPos = await canvas.getAttribute('data-sup-pos');
  expect(afterPropClickPos).not.toBe(startPos);

  await page.getByTestId('office-host-moving').click();
  await expect(page.getByTestId('prop-popover-host')).toBeVisible();
  const afterDeskClickPos = await canvas.getAttribute('data-sup-pos');
  expect(afterDeskClickPos).not.toBe(startPos);
  await page.keyboard.press('Escape');

  await page.emulateMedia({ reducedMotion: 'reduce' });
  await expect(patrol).toHaveAttribute('data-patrolling', 'false');
});

test('mocked mobile floorplan keeps state and metrics visible without horizontal overflow', async ({ page }, info) => {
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
  await expect(desk.locator('.office-meters')).toContainText('92%');
  await expect(desk.locator('.office-meters')).toContainText('55%');
  await expect(desk.locator('.office-meters')).toContainText('40%');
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
  await page.getByRole('button', { name: 'Empty cluster · 部门主管详情' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'AI 分析' }).click();
  await expect(page).toHaveURL(/\/ai\/chat\?targetCluster=7$/);
  expect(writes).toEqual([]);
});

test('mocked base supports pagination, search, status filtering and roster view', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  await bootstrap(page, 'dark');
  const hosts = Array.from({ length: 50 }, (_, index) => ({ id: `node-${index}`, hostname: `node-${index}`, status: index === 49 ? 0 : 1 }));
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.goto('/overview');
  await expect(page.locator('.studio-employee-desk')).toHaveCount(48);
  await page.getByRole('button', { name: /展开更多工位/ }).click();
  await expect(page.locator('.studio-employee-desk')).toHaveCount(50);
  await page.getByRole('searchbox', { name: '搜索员工主机、IP 或部门' }).fill('node-49');
  await expect(page.locator('.studio-employee-desk')).toHaveCount(1);
  await page.getByRole('searchbox', { name: '搜索员工主机、IP 或部门' }).fill('');
  await page.locator('.hud-chip[data-key="notOnline"]').click();
  await expect(page.locator('.studio-employee-desk')).toHaveCount(1);
  await expect(page.getByTestId('office-host-node-49')).toHaveAttribute('data-state', 'offline');
  await page.getByRole('button', { name: '花名册' }).click();
  await expect(page.locator('.office')).toHaveAttribute('data-view', 'list');
  await expect(page.locator('.floor-viewport')).toHaveCount(0);
  await expect(page.locator('.office-host-state')).toContainText('离线');
});

test('interactive office props open in-place popups and card board renders big-screen metrics', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded interaction coverage');
  const fixtureTime = new Date('2026-11-15T02:26:29.000Z');
  await page.clock.setFixedTime(fixtureTime);
  await bootstrap(page, 'dark');
  const now = fixtureTime.toISOString();
  const hosts = [
    { id: 'office-a', hostname: 'gateway-01', ip: '10.0.0.1', os: 'Ubuntu 24.04', cpuCores: 8, memTotal: 16 * 1024 ** 3, status: 1, cpuUsage: 92, memUsage: 55, diskUsage: 40, lastHeartbeat: now },
    { id: 'office-b', hostname: 'worker-02', ip: '10.0.0.2', os: 'Debian 12', cpuCores: 4, memTotal: 8 * 1024 ** 3, status: 1, cpuUsage: 22, memUsage: 30, diskUsage: 20, lastHeartbeat: now },
    { id: 'office-c', hostname: 'storage-03', ip: '10.0.0.3', os: 'Rocky 9', status: 0, lastHeartbeat: now },
  ];
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: hosts } }));
  await page.route('**/api/v1/cluster/list', route =>
    route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Production', description: '核心业务集群', agentCount: 2 }] } }),
  );
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Production', agents: hosts.slice(0, 2) } } }));
  await page.goto('/overview');
  await waitStable(page);

  // Click folded newspaper on lounge coffee table -> in-place Ops Daily popup appears nearby!
  await page.getByTestId('office-prop-newspaper').click();
  const paper = page.getByTestId('prop-popover-newspaper');
  await expect(paper).toBeVisible();
  await expect(paper).toContainText('《EasyShell 运维早报》');
  await expect(paper).toContainText('gateway-01');
  await page.keyboard.press('Escape');
  await expect(paper).toBeHidden();

  // Click coffee machine -> shows low-load lounge host list.
  await page.getByTestId('office-prop-coffee-machine').click();
  await expect(page.getByTestId('prop-popover-coffee-machine')).toContainText('worker-02');
  await page.keyboard.press('Escape');

  // Switch to Card Board big-screen dashboard and capture preview screenshot!
  await page.getByRole('button', { name: '卡片看板' }).click();
  await expect(page.getByTestId('card-board-view')).toBeVisible();
  await expect(page.getByTestId('card-board-view')).toContainText('gateway-01');
  await page.screenshot({ path: 'test-results/card-board-dark-1440.png' });
});
