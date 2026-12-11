import { expect, test } from '@playwright/test';
import { bootstrap, maskVolatile, waitStable } from './helpers';

/**
 * M1 visual baselines for the workflow list, editor, run list, run monitor,
 * and approval center. As in routes.spec.ts, assert populated fixture data and
 * zero page errors before capturing snapshots. Use dark-1440 for the baseline.
 */

const ROUTES: Array<{ name: string; path: string; anchor: (page: import('@playwright/test').Page) => Promise<void> }> = [
  {
    name: 'workflow-list',
    path: '/workflow',
    anchor: async (page) => {
      await expect(page.getByRole('table').first()).toBeVisible();
      await expect(page.getByText('Nginx 巡检').first()).toBeVisible();
    },
  },
  {
    name: 'workflow-editor',
    path: '/workflow/editor/2',
    anchor: async (page) => {
      await expect(page.getByTestId('workflow-canvas')).toBeVisible();
      // Workflow v2 includes Start, End, script, condition, approval, notify, wait, and transform.
      await expect(page.locator('.react-flow__node')).toHaveCount(8);
      await expect(page.locator('.react-flow__edge')).toHaveCount(8);
      await expect(page.locator('.react-flow__node[data-id="start"]')).toBeVisible();
      await expect(page.locator('.react-flow__node[data-id="end"]')).toBeVisible();
      await expect(page.locator('.wf-edge-pill--if')).toBeVisible();
      await expect(page.locator('.wf-edge-pill--else')).toBeVisible();
      await expect(page.getByTestId('palette-script-exec')).toBeVisible();
    },
  },
  {
    name: 'workflow-run-list',
    path: '/workflow/run',
    anchor: async (page) => {
      await expect(page.getByRole('table').first()).toBeVisible();
      await expect(page.getByText('run-demo-001')).toBeVisible();
    },
  },
  {
    name: 'workflow-monitor',
    path: '/workflow/run/run-demo-001',
    anchor: async (page) => {
      await expect(page.getByTestId('workflow-canvas')).toBeVisible();
      await expect(page.locator('.react-flow__node')).toHaveCount(8);
      // Color each node by nodeRun status, using the succeeded semantic color for success.
      await expect(page.locator('.wf-node[data-status="succeeded"]').first()).toBeVisible();
      await expect(page.getByTestId('run-log')).toBeVisible();
    },
  },
  {
    name: 'workflow-approvals',
    path: '/workflow/approvals',
    anchor: async (page) => {
      await expect(page.getByRole('table').first()).toBeVisible();
      await expect(page.getByText('确认清理 30 天前的访问日志')).toBeVisible();
    },
  },
];

for (const route of ROUTES) {
  test(`工作流:${route.name}`, async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'dark-1440', 'M1 只生成 dark-1440 基线');

    const pageErrors: Error[] = [];
    page.on('pageerror', (error) => pageErrors.push(error));

    await bootstrap(page, 'dark');
    await page.goto(route.path);
    await waitStable(page);
    await route.anchor(page);
    // Wait for the fitView transition before capturing a steady-state screenshot.
    await page.waitForTimeout(300);

    expect(pageErrors).toEqual([]);

    await expect(page).toHaveScreenshot(`${route.name}.png`, { mask: maskVolatile(page) });
  });
}


