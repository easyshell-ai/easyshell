import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

test('office scene exposes unique desks and scoped conversations on desktop and mobile', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  const now = new Date().toISOString();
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
  await expect(page.getByText('gateway-01', { exact: true })).toBeVisible();
  await expect(page).toHaveScreenshot('office-desktop.png');
  await page.setViewportSize({ width: 360, height: 800 });
  await page.waitForTimeout(300);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await expect(page).toHaveScreenshot('office-mobile.png');
  expect(errors).toEqual([]);
});
