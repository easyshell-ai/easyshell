import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

test('文件工作区批量上传弹窗在 360px 德语文案下不横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await bootstrap(page, 'dark', {}, 'de-DE');
  await page.goto('/files?hosts=demo-agent-001,demo-agent-002');
  await waitStable(page);

  const trigger = page.getByRole('button', { name: /Massen-Upload/i });
  await expect(trigger).toBeVisible();
  await trigger.click();

  const dialog = page.getByRole('dialog');
  await expect(dialog).toBeVisible();
  await expect(dialog.getByText('Verzeichnis erstellen, falls nicht vorhanden')).toBeVisible();

  const overflow = await dialog.evaluate(element => element.scrollWidth - element.clientWidth);
  expect(overflow).toBeLessThanOrEqual(1);

  await dialog.locator('.ant-modal-footer').getByRole('button', { name: 'Schließen' }).click();

  const firstCard = page.getByTestId('host-workspace-card-demo-agent-001');
  await firstCard.getByRole('checkbox').nth(4).click();
  const cardOverflow = await firstCard.evaluate(element => element.scrollWidth - element.clientWidth);
  expect(cardOverflow).toBeLessThanOrEqual(1);
  await firstCard.getByRole('button', { name: /Übertragen/i }).click();

  const transferDialog = page.getByRole('dialog');
  await expect(transferDialog).toBeVisible();
  await expect(transferDialog.getByText('Zielverzeichnis')).toBeVisible();
  const transferOverflow = await transferDialog.evaluate(element => element.scrollWidth - element.clientWidth);
  expect(transferOverflow).toBeLessThanOrEqual(1);
});
