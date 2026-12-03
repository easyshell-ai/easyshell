import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';
test('host: one inventory shows registered Agents and setup records', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded typed-contract UI scenario');
  await bootstrap(page, 'dark');
  await page.route('**/api/v1/host/provision/list', route => route.fulfill({ json: { code: 200, data: [
    { id: 1, ip: '10.0.1.11', sshPort: 22, sshUsername: 'root', hostName: 'prod-web-01', agentId: 'demo-agent-001', provisionStatus: 'INSTALLED_VERIFIED', latestAttemptId: 'attempt-1', archived: false },
    { id: 2, ip: '10.0.1.13', sshPort: 22, sshUsername: 'root', hostName: 'Saved connection', agentId: null, provisionStatus: 'FRESH_INSTALL_ELIGIBLE', latestAttemptId: null, attemptSummary: null, archived: false, targetRevision: 1, eligibleRevision: 1, inspectedAt: '2026-11-12T00:00:00Z' },
    { id: 3, ip: '10.0.1.14', sshPort: 22, sshUsername: 'root', hostName: 'Unverified install', agentId: null, provisionStatus: 'INSTALLED_UNVERIFIED', latestAttemptId: 'attempt-3', attemptSummary: 'INSTALL_COMPLETED', archived: false },
  ] } }));
  await page.goto('/host');
  await expect(page.getByRole('tab', { name: '连接记录' })).toHaveCount(0);
  await expect(page.getByText('Saved connection')).toBeVisible();
  await expect(page.getByText('prod-web-01', { exact: true })).toHaveCount(1);
  await expect(page.getByRole('button', { name: /^部\s*署$/ })).toBeEnabled();
  await expect(page.getByRole('button', { name: '重装', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '重装 Agent', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '卸载 Agent', exact: true })).toHaveCount(0);
  await expect(page.getByText('Unverified install')).toBeVisible();
  await expect(page.getByText('结果未知', { exact: true })).toHaveCount(0);
  await waitStable(page);
  await expect(page).toHaveScreenshot('host-connection-cards.png');
  await page.getByText('表格', { exact: true }).click();
  await expect(page.getByText('Unverified install')).toBeVisible();
  await waitStable(page);
  await expect(page).toHaveScreenshot('host-connections.png');
});
