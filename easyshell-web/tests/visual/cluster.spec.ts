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
  await expect(page.locator('.cluster-card-footer').getByRole('button', { name: '查看详情' })).toBeVisible();
  await waitStable(page);
  await expect(page).toHaveScreenshot(`cluster-cards-${mobile ? 'mobile' : 'desktop'}.png`);

  await page.locator('.cluster-card-footer').getByRole('button', { name: '查看详情' }).click();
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

test('cluster: long hostnames and German/Russian actions never overflow adjacent cells on row hover', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded hover/overflow contract');
  await bootstrap(page, 'dark', {}, 'ru-RU');
  const longHost = 'prod-k8s-worker-node-ap-northeast-very-long-hostname-0001';
  await page.route('**/api/v1/cluster/list', route => route.fulfill({
    json: {
      code: 200,
      data: [{
        id: 1,
        name: 'prod-ap-northeast-core-kubernetes-cluster-extremely-long-name-01',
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
        name: 'prod-ap-northeast-core-kubernetes-cluster-extremely-long-name-01',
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
  await page.locator('.ant-segmented-item').first().click();
  await waitStable(page);
  const clusterRow = page.locator('.ant-table-tbody > tr.ant-table-row').first();
  await clusterRow.hover();
  const clusterBleed = await clusterRow.evaluate((tr) => {
    const firstTd = tr.querySelectorAll(':scope > td')[0];
    const secondTd = tr.querySelectorAll(':scope > td')[1];
    const actionTd = tr.querySelectorAll(':scope > td')[6];
    const btnRect = firstTd.querySelector('button')!.getBoundingClientRect();
    const secondRect = secondTd.getBoundingClientRect();
    return {
      overlapsSecondCol: btnRect.right > secondRect.left + 1,
      actionOverflow: actionTd.scrollWidth - actionTd.clientWidth,
    };
  });
  expect(clusterBleed.overlapsSecondCol).toBe(false);
  expect(clusterBleed.actionOverflow).toBeLessThanOrEqual(1);

  await page.goto('/cluster/1');
  await waitStable(page);
  const memberRow = page.locator('.ant-table-tbody > tr.ant-table-row').first();
  await memberRow.hover();
  const memberBleed = await memberRow.evaluate((tr) => {
    const hostTd = tr.querySelectorAll(':scope > td')[1];
    const ipTd = tr.querySelectorAll(':scope > td')[2];
    const actionTd = tr.querySelectorAll(':scope > td')[7];
    const btnRect = hostTd.querySelector('button')!.getBoundingClientRect();
    const ipRect = ipTd.getBoundingClientRect();
    return {
      overlapsIpCol: btnRect.right > ipRect.left + 1,
      actionOverflow: actionTd.scrollWidth - actionTd.clientWidth,
    };
  });
  expect(memberBleed.overlapsIpCol).toBe(false);
  expect(memberBleed.actionOverflow).toBeLessThanOrEqual(1);
});
