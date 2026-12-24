import { expect, test } from '@playwright/test';
import { bootstrap } from './helpers';

test('knowledge: load Markdown once, edit it and preview aligned panes', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('dark') ? 'dark' : 'light');
  const base = { id: 'kb_team', name: '运维手册', enabled: true, scope: 'SHARED', readonly: false, entryCount: 0, agentKeys: [] };
  await page.route('**/api/v1/knowledge/bases**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith('/documents')) {
      return route.fulfill({ json: { code: 200, data: { id: 'd1', knowledgeBaseId: base.id } } });
    }
    const data = path.endsWith('/bases') ? [base] : path.endsWith('/preview') ? {
      previewDigest: 'current', blockCount: 1,
      blocks: [{ title: 'Gateway', headingPath: ['Gateway'], content: 'Upstream', ordinal: 1, lines: [1, 2], complete: true }],
    } : { items: [], total: 0, page: 0, size: 50, totalPages: 0 };
    return route.fulfill({ json: { code: 200, data } });
  });
  await page.goto('/knowledge');
  await page.getByRole('button', { name: /新建知识库/ }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByRole('switch')).toBeChecked();
  const baseName = dialog.getByRole('textbox', { name: '名称' });
  await baseName.fill('Runbooks');
  await page.keyboard.press('Escape');
  const discard = page.getByRole('dialog').filter({ hasText: '放弃未保存的修改？' });
  await discard.getByRole('button', { name: /取\s*消/ }).click();
  await expect(discard).toBeHidden();
  await expect(baseName).toHaveValue('Runbooks');
  await baseName.clear();
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await page.getByRole('button', { name: /新建文档/ }).click();
  const source = dialog.getByRole('textbox', { name: 'Markdown 内容' });
  await expect(source).toBeVisible();
  await expect(dialog.locator('input[type=file]')).toBeHidden();
  const chooser = page.waitForEvent('filechooser');
  await dialog.getByRole('button', { name: '载入文件' }).click();
  await (await chooser).setFiles({ name: 'Nginx.md', mimeType: 'text/markdown',
    buffer: Buffer.from('## 网关排查\r\n\r\n1. 检查上游服务的运行状态。\r\n2. 查看最近的错误日志。\r\n\r\n```sh\r\nnginx -t\r\n```\r\n\r\n| 服务 | 端口 |\r\n| --- | --- |\r\n| nginx | 80 |') });
  await expect(dialog.getByRole('textbox', { name: '标题' })).toHaveValue('Nginx');
  await expect(dialog.getByRole('table')).toBeVisible();
  await expect(dialog.getByRole('button', { name: /保\s*存/ })).toBeEnabled();
  const left = dialog.locator('.knowledge-source');
  const right = dialog.locator('.knowledge-result');
  const bounds = await left.boundingBox();
  expect(await right.boundingBox()).toMatchObject({ height: bounds!.height, y: bounds!.y });
  await source.press('Control+End');
  await source.press('Enter');
  await source.press('Enter');
  await dialog.getByRole('button', { name: '加粗' }).click();
  await page.keyboard.type('Upstream');
  await expect(dialog.locator('article strong')).toHaveText('Upstream');
  await source.press('Control+End');
  await source.press('Enter');
  await source.press('Control+i');
  await page.keyboard.type('Health');
  await expect(dialog.locator('article em')).toHaveText('Health');
  await dialog.getByText('分块预览', { exact: true }).click();
  await expect(dialog.getByText('Gateway', { exact: true })).toBeVisible();
  expect(await right.boundingBox()).toMatchObject({ height: bounds!.height, y: bounds!.y });
  await page.setViewportSize({ width: 375, height: 667 });
  await expect(dialog.getByRole('button', { name: /保\s*存/ })).toBeInViewport();
  await left.scrollIntoViewIfNeeded();
  expect(await dialog.locator('.knowledge-document-scroll').evaluate(el => el.scrollWidth - el.clientWidth)).toBe(0);
  expect((await right.boundingBox())!.y).toBeGreaterThan((await left.boundingBox())!.y);
  const saved = page.waitForRequest(request => request.url().endsWith('/documents') && request.method() === 'POST');
  await dialog.getByRole('button', { name: /保\s*存/ }).click();
  expect((await saved).postDataJSON()).toMatchObject({
    title: 'Nginx', content: expect.stringContaining('**Upstream**\r\n_Health_'), previewDigest: 'current',
  });
});
