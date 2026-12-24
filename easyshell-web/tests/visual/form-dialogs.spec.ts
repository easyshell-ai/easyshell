import { expect, test, type Locator } from '@playwright/test';
import { bootstrap } from './helpers';

async function checkFrame(dialog: Locator) {
  const body = dialog.locator('.ant-modal-body');
  await expect(dialog.locator('.ant-modal-header')).toBeInViewport({ ratio: 1 });
  await expect(dialog.locator('.ant-modal-footer')).toBeInViewport({ ratio: 1 });
  await expect.poll(() => body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
  await body.evaluate(el => { el.scrollTop = el.scrollHeight; });
  await expect(dialog.locator('.ant-modal-header')).toBeInViewport({ ratio: 1 });
}

test.beforeEach(async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('dark') ? 'dark' : 'light');
  if (info.project.name === 'dark-1440') await page.setViewportSize({ width: 1280, height: 720 });
});

test('SSH key form keeps the actions visible and protects unsaved input on Escape', async ({ page }) => {
  await page.goto('/host');
  await page.getByRole('button', { name: '添加服务器' }).first().click();
  const dialog = page.getByRole('dialog', { name: '添加服务器' });
  const address = dialog.getByLabel('IP 地址或主机名');
  await address.fill('192.0.2.5');
  await dialog.getByRole('radio', { name: 'SSH 私钥' }).check();
  await expect(dialog.getByRole('textbox', { name: 'SSH 私钥' })).toBeVisible();
  await checkFrame(dialog);
  await page.setViewportSize({ width: 375, height: 667 });
  await checkFrame(dialog);
  const save = dialog.getByRole('button', { name: '仅添加' });
  await expect.poll(async () => (await save.boundingBox())?.height).toBeGreaterThanOrEqual(44);
  await page.keyboard.press('Escape');
  const confirm = page.getByRole('dialog').filter({ hasText: '放弃未保存的修改？' });
  await expect(confirm).toBeVisible();
  await confirm.getByRole('button', { name: /取\s*消/ }).click();
  await expect(confirm).toBeHidden();
  await expect(address).toHaveValue('192.0.2.5');
  await page.keyboard.press('Escape');
  await confirm.getByRole('button', { name: '放弃并离开' }).click();
  await expect(dialog).toBeHidden();
});

test('user creation retains changes after a failed write and forbids closing in flight', async ({ page }) => {
  let release!: () => void;
  const response = new Promise<void>(resolve => { release = resolve; });
  let writes = 0;
  await page.route('**/api/v1/user', async route => {
    writes++;
    await response;
    await route.fulfill({ json: { code: 409, message: 'USER_EXISTS' } });
  });
  await page.goto('/system/users');
  await page.getByPlaceholder('请输入安装凭据').fill('fixture');
  await page.getByPlaceholder('请输入安装凭据').press('Enter');
  await page.getByRole('button', { name: '新增用户' }).click();
  const dialog = page.getByRole('dialog', { name: '新增用户' });
  // The panel scales from the opener, which can be far from the footer on wide screens.
  await expect(dialog).toHaveCSS('transform', 'none');
  const username = dialog.getByLabel('用户名');
  await username.fill('operator');
  await dialog.getByLabel('密码', { exact: true }).fill('Sample-1234');
  const create = dialog.getByRole('button', { name: /创\s*建/ });
  await create.click();
  try {
    await expect.poll(() => writes).toBe(1);
    await expect(username).toBeDisabled();
    await page.keyboard.press('Escape');
    await expect(dialog).toBeVisible();
    await expect(dialog.getByRole('button', { name: /取\s*消/ })).toBeDisabled();
  } finally {
    release();
  }
  await expect(username).toBeEnabled();
  await expect(username).toHaveValue('operator');
  await expect(create).toBeEnabled();
  expect(writes).toBe(1);
});

test('scheduled task validation returns to the first field and preserves a mobile draft', async ({ page }) => {
  await page.goto('/ai/scheduled');
  await page.getByRole('button', { name: '新建任务' }).first().click();
  const dialog = page.getByRole('dialog', { name: '新建任务' });
  await checkFrame(dialog);
  await page.setViewportSize({ width: 375, height: 667 });
  await checkFrame(dialog);
  await dialog.getByRole('button', { name: /创\s*建/ }).click();
  const name = dialog.getByRole('textbox', { name: '任务名称' });
  await expect(name).toBeFocused();
  await expect(name).toBeInViewport();
  await name.fill('Daily check');
  await page.keyboard.press('Escape');
  const confirm = page.getByRole('dialog').filter({ hasText: '放弃未保存的修改？' });
  await confirm.getByRole('button', { name: /取\s*消/ }).click();
  await expect(confirm).toBeHidden();
  await expect(name).toHaveValue('Daily check');
});

for (const [route, action, title] of [
  ['/cluster', '新建集群', '创建集群'],
  ['/workflow', '新建工作流', '新建工作流'],
] as const) {
  test(`${route} editor fits a short desktop and a narrow phone`, async ({ page }) => {
    await page.goto(route);
    await page.getByRole('button', { name: action }).first().click();
    const dialog = page.getByRole('dialog', { name: title });
    await checkFrame(dialog);
    await page.setViewportSize({ width: 375, height: 667 });
    await checkFrame(dialog);
    await page.keyboard.press('Escape');
    await expect(dialog).toBeHidden();
  });
}
