import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

for (const mobile of [false, true]) test(`cluster: cards and searchable members ${mobile ? 'mobile' : 'desktop'}`, async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded infrastructure coverage');
  if (mobile) await page.setViewportSize({ width: 360, height: 780 });
  await bootstrap(page, 'dark');
  const agents = [
    { id: 'a', hostname: 'Alpha', ip: '10.0.0.1', status: 1, cpuUsage: 20, memUsage: 30, diskUsage: 40 },
    { id: 'b', hostname: 'Beta', ip: '10.0.0.2', status: 0 },
  ];
  await page.route('**/api/v1/cluster/list', route => route.fulfill({
    json: {
      code: 200,
      data: [{
        id: 1,
        name: 'Production',
        description: 'Logical host membership',
        agentCount: 1,
        onlineAgentCount: 1,
        avgCpuUsage: 20,
        avgMemUsage: 30,
        avgDiskUsage: 40,
        createdAt: '2026-01-01T00:00:00',
      }],
    },
  }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({
    json: {
      code: 200,
      data: {
        id: 1,
        name: 'Production',
        description: 'Logical host membership',
        createdBy: 1,
        createdAt: '2026-01-01T00:00:00',
        agents: [agents[0]],
        customFields: [],
        memberFieldValues: {},
      },
    },
  }));
  await page.route('**/api/v1/host/list', route => route.fulfill({ json: { code: 200, data: agents } }));
  await page.goto('/cluster');
  await page.getByText('卡片', { exact: true }).click();
  await expect(page.locator('.cluster-card-footer').getByText(/主机成员/)).toBeVisible();
  const clusterLink = page.getByRole('link', { name: 'Production', exact: true });
  await expect(clusterLink).toHaveAttribute('href', '/cluster/1');
  await waitStable(page);
  await expect(page).toHaveScreenshot(`cluster-cards-${mobile ? 'mobile' : 'desktop'}.png`);

  await clusterLink.click();
  await expect(page.getByText('Alpha')).toBeVisible();
  await page.getByRole('button', { name: /添加主机/ }).first().click();
  const dialog = page.getByRole('dialog').last();
  const search = dialog.getByRole('textbox');
  await search.fill('Beta');
  await dialog.getByRole('checkbox', { name: /Beta/ }).check();
  await expect(dialog.getByRole('checkbox', { name: /Beta/ })).toBeChecked();
  await waitStable(page);
  await expect(dialog).toHaveScreenshot(`cluster-members-${mobile ? 'mobile' : 'desktop'}.png`);
});

test('cluster: long names and Russian actions never overflow adjacent cells on row hover', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded hover/overflow contract');
  await bootstrap(page, 'dark', {}, 'ru-RU');
  const longCluster = 'prod-ap-northeast-core-kubernetes-cluster-extremely-long-name-01';
  const longHost = 'prod-k8s-worker-node-ap-northeast-very-long-hostname-0001';
  await page.route('**/api/v1/cluster/list', route => route.fulfill({
    json: {
      code: 200,
      data: [{
        id: 1,
        name: longCluster,
        description: 'Core production Kubernetes workload nodes',
        agentCount: 1,
        onlineAgentCount: 1,
        avgCpuUsage: 35,
        avgMemUsage: 50,
        avgDiskUsage: 40,
        createdAt: '2026-01-01T00:00:00',
      }],
    },
  }));
  await page.route('**/api/v1/cluster/1', route => route.fulfill({
    json: {
      code: 200,
      data: {
        id: 1,
        name: longCluster,
        description: 'Core production Kubernetes workload nodes',
        createdBy: 1,
        createdAt: '2026-01-01T00:00:00',
        agents: [{ id: 'a', hostname: longHost, ip: '10.240.128.101', status: 1, cpuUsage: 35, memUsage: 50, diskUsage: 40, agentVersion: '1.2.2', os: 'Ubuntu 24.04' }],
        customFields: [],
        memberFieldValues: {},
      },
    },
  }));

  await page.goto('/cluster');
  await page.getByText('Таблица', { exact: true }).click();
  await waitStable(page);
  const clusterName = page.getByRole('link', { name: longCluster, exact: true });
  const clusterRow = page.getByRole('row').filter({ has: clusterName });
  await clusterRow.hover();
  const clusterBleed = await clusterName.evaluate(link =>
    link.getBoundingClientRect().right - link.closest('td')!.getBoundingClientRect().right);
  expect(clusterBleed).toBeLessThanOrEqual(1);
  await expect.poll(() => clusterRow.getByRole('cell').last().evaluate(cell => cell.scrollWidth - cell.clientWidth))
    .toBeLessThanOrEqual(1);

  await page.goto('/cluster/1');
  await waitStable(page);
  const memberName = page.getByRole('button', { name: longHost, exact: true });
  const memberRow = page.getByRole('row').filter({ has: memberName });
  await memberRow.hover();
  const memberBleed = await memberName.evaluate(button =>
    button.getBoundingClientRect().right - button.closest('td')!.getBoundingClientRect().right);
  expect(memberBleed).toBeLessThanOrEqual(1);
  await expect.poll(() => memberRow.getByRole('cell').last().evaluate(cell => cell.scrollWidth - cell.clientWidth))
    .toBeLessThanOrEqual(1);
});
