import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';
test('task lifecycle: history first, explicit review and execute', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded lifecycle interaction');
  await bootstrap(page, 'dark');
  let writes = 0;
  await page.route('**/api/v1/task', route => { writes++; return route.fulfill({ json: { code: 200, data: { id: 'created-task' } } }); });
  await page.route('**/api/v1/script/1', route => route.fulfill({ json: { code: 200, data: { id: 1, name: 'Reviewed script', content: 'echo {{value}}', scriptType: 'bash', version: 1 } } }));
  await page.route('**/api/v1/script/1/parameters', route => route.fulfill({ json: { code: 200, data: ['value'] } }));
  await page.goto('/task');
  await waitStable(page);
  await expect(page.getByRole('search')).toBeVisible();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page).toHaveScreenshot('task-history.png');
  await page.goto('/task?compose=1&scriptId=1');
  await expect(page.getByText('Reviewed script · v1 · bash')).toBeVisible();
  expect(writes).toBe(0);
  await page.getByRole('button', { name: '下一步', exact: true }).click();
  await page.getByLabel('目标主机', { exact: true }).click();
  await page.getByTitle(/prod-web-01/).click();
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: '下一步', exact: true }).click();
  await page.getByRole('dialog').getByLabel('任务名称', { exact: true }).fill('Reviewed execution');
  await page.getByLabel('value', { exact: true }).fill('private-value');
  await page.getByRole('button', { name: '核对请求', exact: true }).click();
  await expect(page.getByText('••••••')).toBeVisible();
  expect(writes).toBe(0);
  await expect(page.getByRole('dialog')).toHaveScreenshot('task-review.png');
  await page.getByRole('button', { name: '执行任务', exact: true }).click();
  await expect.poll(() => writes).toBe(1);
});

test('task execution nodes fit the drawer with a long host ID and output', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Checks desktop and mobile geometry in one run');
  await bootstrap(page, 'dark');
  const agentId = 'long-host-id-'.repeat(16);
  const output = 'long-output-'.repeat(160);
  await page.route('**/api/v1/task/long-job', route => route.fulfill({
    json: { code: 200, data: {
      task: { id: 'long-job', name: 'Completed task', status: 2, successCount: 1, failedCount: 0, totalCount: 1 },
      jobs: [{
        id: 'job-1', agentId, output, status: 2, exitCode: 0,
        startedAt: '2026-12-14T10:00:00', finishedAt: '2026-12-14T10:00:01',
      }],
    } },
  }));

  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto('/task?taskId=long-job');
    const drawer = page.locator('.es-detail-body');
    const nodes = drawer.locator('.task-execution-nodes');
    await expect(nodes.getByText(agentId, { exact: true })).toBeVisible();
    if (width > 767) await nodes.locator('.ant-table-row-expand-icon').click();
    else await nodes.locator('summary').click();
    await expect(nodes.getByText(output, { exact: true })).toBeVisible();
    await expect(nodes.getByText('结束时间', { exact: true })).toBeVisible();
    await expect.poll(() => drawer.evaluate(element => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
    if (width > 767) {
      await expect.poll(() => nodes.locator('.ant-table-content')
        .evaluate(element => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
    }
  }
});
