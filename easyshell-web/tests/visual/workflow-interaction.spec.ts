import { expect, test, type Page } from '@playwright/test';
import { bootstrap, maskVolatile, waitStable } from './helpers';

test.beforeEach(async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
});

async function expectProjectTheme(page: Page, project: string) {
  await expect(page.locator('html')).toHaveAttribute('data-theme', project.startsWith('light') ? 'light' : 'dark');
}

/**
 * M1 editor smoke test: load the definition, render its nodes and edges, use the
 * palette, and confirm that the canvas and JSON view agree with zero page errors.
 *
 * Vitest covers adding, moving, connecting, cycle rejection, delete confirmation,
 * history, pasted key regeneration, alignment, layout, save debouncing, and
 * localStorage redaction. workflow-perf.spec.ts separately measures drag frame times.
 */

test('编辑器冒烟：画布按 definition 渲染，调色板与 JSON 视图就位', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/editor/2');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  await expect(page.getByTestId('workflow-canvas')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(8);
  await expect(page.locator('.react-flow__edge')).toHaveCount(8);
  await expect(page.locator('.react-flow__node[data-id="start"]')).toBeVisible();
  await expect(page.locator('.react-flow__node[data-id="end"]')).toBeVisible();
  await expect(page.locator('.wf-edge-pill--if')).toBeVisible();
  await expect(page.locator('.wf-edge-pill--else')).toBeVisible();
  await expect(page.getByTestId('palette-script-exec')).toBeVisible();
  await expect(page.getByTestId('palette-condition')).toBeVisible();
  await expect(page.getByTestId('save-draft')).toBeVisible();
  await expect(page.getByTestId('open-publish')).toBeVisible();
  await expect(page.getByTestId('open-trigger')).toBeVisible();

  // A condition node has one input and two outputs. Check for both source handles (option 3).
  await expect(page.locator('.react-flow__node[data-id="n2"] [data-handleid="true"]')).toBeVisible();
  await expect(page.locator('.react-flow__node[data-id="n2"] [data-handleid="false"]')).toBeVisible();

  // Open the read-only JSON dialog with {} to check that it reflects the canvas definition.
  await page.getByTestId('open-definition-json').click();
  await expect(page.getByTestId('definition-json')).toContainText('"nodes"');
  await expect(page.getByTestId('definition-json')).toContainText('n1');
  await page.keyboard.press('Escape');

  expect(pageErrors).toEqual([]);

  await expect(page).toHaveScreenshot('workflow-editor.png', { mask: maskVolatile(page) });
});


test('连线不再触发 React #185（选中态回环回归）', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/editor/2');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  const source = page.locator('.react-flow__node[data-id="n4"] .react-flow__handle.source');
  const target = page.locator('.react-flow__node[data-id="n6"] .react-flow__handle.target');
  await expect(source).toBeVisible();
  await expect(target).toBeVisible();

  const s = await source.boundingBox();
  const t = await target.boundingBox();
  if (!s || !t) throw new Error('handle/node bounding box missing');
  await page.mouse.move(s.x + s.width / 2, s.y + s.height / 2);
  await page.mouse.down();
  await page.mouse.move(t.x + t.width / 2, t.y + t.height / 2, { steps: 20 });
  await page.mouse.up();
  await page.waitForTimeout(500);

  expect(pageErrors).toEqual([]);
  await expect(page.locator('.react-flow__edge')).toHaveCount(9);
});

test('节点检查器 / 帮助 / 模板可以打开（信息架构冒烟）', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/editor/2');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  await page.locator('.react-flow__node[data-id="n1"]').click();
  await expect(page.getByTestId('node-inspector')).toBeVisible();
  await expect(page.getByTestId('node-inspector-tab-data')).toBeVisible();
  await page.getByTestId('node-inspector-tab-data').click();
  await expect(page.getByTestId('node-data-flow')).toBeVisible();
  await page.getByTestId('node-inspector-tab-docs').click();
  await expect(page.getByTestId('node-docs')).toBeVisible();

  await page.getByTestId('workflow-help').click();
  await expect(page.getByTestId('workflow-help-drawer')).toBeVisible();
  await page.keyboard.press('Escape');

  await page.getByTestId('workflow-templates').click();
  await expect(page.getByTestId('workflow-template-gallery')).toBeVisible();
  await expect(page.getByTestId('workflow-template-disk')).toBeVisible();
  await expect(page.getByTestId('workflow-template-restart')).toBeVisible();
  await expect(page.getByTestId('workflow-template-health')).toBeVisible();

  expect(pageErrors).toEqual([]);
});

test('运行监控：画布节点打开运行检查器，与表格切换并在刷新后保持一致', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/run/run-demo-001');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  const canvas = page.getByTestId('workflow-canvas');
  await expect(canvas).toBeVisible();
  await canvas.locator('.react-flow__node[data-id="n1"]').click({ force: true });
  const inspector = page.getByTestId('run-node-inspector');
  await expect(inspector).toBeVisible();
  await expect(inspector).toContainText('n1');
  await expect(inspector).toContainText('"usage": 91');

  await page.locator('.ant-drawer-close').click();
  await page.locator('.ant-table-tbody tr').filter({ hasText: 'n2' }).click();
  await expect(inspector).toContainText('n2');
  await expect(inspector).toContainText('"result": true');

  await page.locator('.ant-drawer-close').click();
  await expect(inspector).toBeHidden();
  await page.getByRole('button', { name: /刷新|Refresh/ }).click({ force: true });
  await page.locator('.ant-table-tbody tr').filter({ hasText: 'n2' }).click();
  await expect(inspector).toContainText('n2');
  await expect(inspector).toContainText('"result": true');
  expect(pageErrors).toEqual([]);
});

test('LLM 检查器：配置 / 说明各自滚动，footer 固定（工作流 2.1）', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/editor/2');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  // Add an LLM node by keyboard using the same placement logic as dragging, then open its extended form.
  await page.getByTestId('palette-llm').press('Enter');
  const llmNode = page.locator('.react-flow__node').filter({ hasText: 'LLM' }).first();
  await expect(llmNode).toBeVisible();
  await llmNode.dblclick();
  await expect(page.getByTestId('node-inspector')).toBeVisible();
  await expect(page.getByTestId('llm-fields')).toBeVisible();

  const content = page.locator('.wf-inspector-tabs .ant-tabs-content-active');
  const configMetrics = await content.evaluate((el) => ({
    overflowY: getComputedStyle(el).overflowY,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
    paddingBottom: getComputedStyle(el).paddingBottom,
  }));
  expect(configMetrics.overflowY).toBe('auto');
  expect(configMetrics.clientHeight).toBeGreaterThan(300);
  expect(configMetrics.paddingBottom).toBe('64px');
  expect(configMetrics.scrollHeight).toBeGreaterThan(configMetrics.clientHeight);

  await page.getByTestId('node-inspector-tab-docs').click();
  await expect(page.getByTestId('node-docs')).toBeVisible();
  const docsMetrics = await content.evaluate((el) => ({
    overflowY: getComputedStyle(el).overflowY,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
  }));
  expect(docsMetrics.overflowY).toBe('auto');
  expect(docsMetrics.scrollHeight).toBeGreaterThanOrEqual(docsMetrics.clientHeight);

  const footer = await page.locator('.wf-inspector-footer-bar').evaluate((el) => {
    const rect = el.getBoundingClientRect();
    return { bottom: rect.bottom, viewport: window.innerHeight };
  });
  expect(footer.bottom).toBeLessThanOrEqual(footer.viewport);
  expect(pageErrors).toEqual([]);
});

test('问题分类节点：每个 class + default 渲染独立带标签的出边把手', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  await page.goto('/workflow/editor/2');
  await waitStable(page);
  await expectProjectTheme(page, info.project.name);

  await page.getByTestId('palette-classifier').press('Enter');
  const node = page.locator('.react-flow__node').filter({ hasText: '问题分类' }).first();
  await expect(node).toBeVisible();
  await node.dblclick();
  await expect(page.getByTestId('classifier-fields')).toBeVisible();

  await page.getByLabel('输入模板').fill('${nodes.n1.output}');
  await page.getByRole('button', { name: /添加分类/ }).click();
  await page.getByLabel('分类名').fill('disk');
  await page.getByRole('button', { name: /添加分类/ }).click();
  await page.getByLabel('分类名').nth(1).fill('network');
  await page.getByTestId('node-inspector').getByRole('button', { name: /保存/ }).click();

  await expect(node.locator('[data-handleid="disk"]')).toBeVisible();
  await expect(node.locator('[data-handleid="network"]')).toBeVisible();
  await expect(node.locator('[data-handleid="default"]')).toBeVisible();
  await expect(node.locator('[data-handleid="disk"]')).toContainText('disk');
  await expect(node.locator('[data-handleid="default"]')).toContainText('default');
  expect(pageErrors).toEqual([]);
});
