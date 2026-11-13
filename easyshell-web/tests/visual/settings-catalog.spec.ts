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
  const row = page.getByRole('row').filter({ hasText: 'server.external-url' });
  await expect(row.getByRole('button', { name: /编辑/ })).toBeEnabled();
  const unknown = page.getByRole('row').filter({ hasText: 'task.log-retention-days' });
  await expect(unknown.getByRole('button', { name: /编辑/ })).toBeDisabled();
  await expect(page).toHaveScreenshot('settings-catalog.png');
});
