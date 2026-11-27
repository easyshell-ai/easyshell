import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

for (const mobile of [false, true]) test(`cluster: cards and searchable members ${mobile ? 'mobile' : 'desktop'}`, async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded infrastructure coverage');
  if (mobile) await page.setViewportSize({ width: 360, height: 780 });
  await bootstrap(page, 'dark');
  const agents = [{ id: 'a', hostname: 'Alpha', ip: '10.0.0.1', status: 1 }, { id: 'b', hostname: 'Beta', ip: '10.0.0.2', status: 0 }];
  await page.route('**/api/v1/cluster/list', route => route.fulfill({ json: { code: 200, data: [{ id: 1, name: 'Production', description: 'Logical host membership', agentCount: 2, onlineAgentCount: 1, avgCpuUsage: 20, avgMemUsage: 30, avgDiskUsage: 40, createdAt: '2026-01-01T00:00:00' }] } }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Production', description: 'Logical host membership', agents: [agents[0]] } } }));
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: agents } }));
  await page.goto('/cluster');
  await page.getByText('卡片', { exact: true }).click();
  await expect(page.locator('.cluster-card-footer').getByRole('button', { name: /主机成员/ })).toBeVisible();
  await waitStable(page);
  await expect(page).toHaveScreenshot(`cluster-cards-${mobile ? 'mobile' : 'desktop'}.png`);
  await page.getByRole('button', { name: 'Production', exact: true }).click();
  await page.getByRole('button', { name: /分配/ }).click();
  const dialog = page.getByRole('dialog').last();
  const search = dialog.getByRole('textbox');
  await search.fill('Beta');
  await dialog.getByRole('checkbox', { name: /Beta/ }).focus();
  await page.keyboard.press('Space');
  await search.fill('');
  await expect(dialog.getByRole('checkbox', { name: /Alpha/ })).toBeChecked();
  await expect(dialog.getByRole('checkbox', { name: /Beta/ })).toBeChecked();
  await expect(dialog).toHaveScreenshot(`cluster-members-${mobile ? 'mobile' : 'desktop'}.png`);
});
