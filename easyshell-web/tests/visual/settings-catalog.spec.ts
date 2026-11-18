import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';
test('settings catalog: only known generic keys are editable', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded catalog scenario');
  await bootstrap(page, 'dark');
  await page.route('**/api/v1/system/config/catalog', route => route.fulfill({ json: { code: 200, data: [
    { key: 'server.external-url', type: 'url', minimum: null, maximum: null, allowedValues: [], consumer: 'Server URL consumers', applicationTiming: 'NEXT_READ', supportStatus: 'SUPPORTED', writeSurfaces: ['GENERIC'], secret: false, applicability: null },
  ] } }));
  await page.goto('/system/config');
  await waitStable(page);
  const row = page.locator('.settings-row').filter({ hasText: 'server.external-url' });
  const input = row.getByRole('textbox', { name: '服务器公开访问地址', exact: true });
  await expect(input).toBeEnabled();
  await expect(row.getByRole('button', { name: '保存 服务器公开访问地址', exact: true })).toBeDisabled();
  await input.fill('https://fixture.example.test');
  await expect(row.getByRole('button', { name: '保存 服务器公开访问地址', exact: true })).toBeEnabled();
  // Catalog ownership is authoritative: keys without a definition are not rendered as editable rows.
  await expect(page.locator('.settings-row').filter({ hasText: 'task.log-retention-days' })).toHaveCount(0);
  await row.getByText('技术详情', { exact: true }).click();
  await expect(row.getByText('server.external-url', { exact: true })).toBeVisible();
  await expect(page).toHaveScreenshot('settings-catalog.png');
});
