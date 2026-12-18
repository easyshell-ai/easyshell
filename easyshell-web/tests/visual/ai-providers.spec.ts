import { expect, test } from '@playwright/test';
import { bootstrap, maskVolatile, waitStable } from './helpers';

test('AI providers: connection list and default model', async ({ page }, info) => {
  test.skip(info.project.name !== 'dark-1440', 'Bounded AI provider settings scenario');
  await bootstrap(page, 'dark');
  const promptReads: string[] = [];
  await page.route('**/api/v1/ai/config/prompts/custom', route => {
    promptReads.push(`custom:${route.request().method()}`);
    return route.fulfill({ json: { code: 200, data: [
      { key: 'ai.prompt.task.old', scope: 'NOT_APPLIED', content: 'Saved task text' },
    ] } });
  });
  const instructions = 'Use the declared tools. <script>untrusted()</script>';
  const digest = 'bc'.repeat(32);
  await page.route('**/api/v1/ai/config/prompts', route => {
    promptReads.push(route.request().method());
    return route.fulfill({ json: { code: 200, data: [
      { module: 'core', id: 'assistant', version: 1, sha256: digest, content: instructions },
    ] } });
  });
  await page.route('**/api/v1/ai/config', route => route.fulfill({ json: {
    code: 200, data: { enabled: true, defaultProvider: 'openai', providers: {} },
  } }));
  await page.route('**/api/v1/ai/config/readiness', route => route.fulfill({ json: {
    code: 200, data: { aiEnabled: true, chatProvider: 'conn_demo', chatModel: 'model-a', chatReady: true,
      embeddingProvider: '', embeddingModel: '', embeddingReady: false, sopReady: false, missing: [] },
  } }));
  await page.route('**/api/v1/ai/providers*', route => route.fulfill({ json: { code: 200, data: [{
    id: 'conn_demo', displayName: 'Company gateway', preset: 'openai', protocol: 'OPENAI_CHAT_COMPATIBLE',
    authType: 'API_KEY', baseUrl: 'https://gateway.example.test/v1', credentialPresent: true,
    enabled: true, archived: false, revision: 3, discoveryStatus: 'SUCCESS', discoveryError: null,
    lastDiscoveryAt: null, createdAt: null, updatedAt: null,
  }] } }));
  await page.route('**/api/v1/ai/model-defaults', route => route.fulfill({ json: {
    code: 200, data: { chat: 'conn_demo|model-a', embedding: '' },
  } }));
  await page.route('**/api/v1/ai/providers/conn_demo/models*', route => route.fulfill({ json: { code: 200, data: [{
    id: 1, connectionId: 'conn_demo', modelId: 'model-a', displayName: 'Model A', source: 'PROVIDER',
    enabled: true, missing: false, capabilitiesJson: null, contextWindow: 128000,
    maxOutputTokens: null, paramsJson: null, firstSeenAt: null, lastSeenAt: null,
  }] } }));
  await page.goto('/ai/chat?settings=ai');
  await waitStable(page);
  await expect(page.getByText('额外模型连接', { exact: true })).toBeVisible();
  await expect(page.getByText('Company gateway', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '导入旧版供应商' })).toBeVisible();
  await expect(page).toHaveScreenshot('ai-providers.png', { mask: maskVolatile(page) });
  expect(promptReads).toEqual([]);
  const catalog = page.locator('.builtin-prompts');
  await catalog.getByRole('button').press('Enter');
  await catalog.locator('summary').filter({ hasText: 'assistant' }).press('Space');
  await expect(catalog.getByText(instructions, { exact: true })).toBeVisible();
  await expect(catalog.getByText(digest)).toBeVisible();
  await expect(catalog.locator('script,input,textarea')).toHaveCount(0);
  await page.setViewportSize({ width: 375, height: 812 });
  await expect(catalog.getByText(digest)).toBeVisible();
  expect(await catalog.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
  expect(promptReads).toEqual(['GET']);
  await catalog.locator('.saved-custom-prompts > summary').press('Enter');
  await catalog.locator('summary').filter({ hasText: 'ai.prompt.task.old' }).press('Space');
  await expect(catalog.getByText('Saved task text')).toBeVisible();
  expect(promptReads).toEqual(['GET', 'custom:GET']);
});
