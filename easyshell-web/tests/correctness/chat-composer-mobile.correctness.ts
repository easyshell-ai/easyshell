import { expect, test, type Locator, type Page } from '@playwright/test';
import { chatUrl, startChatFixture } from '../perf/chat-stream.fixture';
import { scenarios, sessionId } from '../perf/chat-stream.scenarios';

test.use({ isMobile: true, hasTouch: true });

async function expectInViewport(locator: Locator) {
  await expect(locator).toBeVisible();
  await expect.poll(() => locator.evaluate(node => {
    const rect = node.getBoundingClientRect();
    return rect.left >= -1 && rect.top >= -1 && rect.right <= window.innerWidth + 1
      && rect.bottom <= window.innerHeight + 1 && node.scrollWidth <= node.clientWidth + 1;
  })).toBe(true);
}

async function mockAgentSlots(page: Page, origin: string) {
  await page.route(`${origin}/api/agents/defaults`, route => route.fulfill({ json: { code: 200, data: {
    defaultAgentKey: 'expert',
    slots: [
      { key: 'expert', displayName: 'Assistant', canBePrimary: true },
      { key: 'operations', displayName: 'Operations assistant', canBePrimary: true },
      { key: 'security', displayName: 'Security assistant', canBePrimary: true },
    ],
  } } }));
}

test('keeps a long model name and the reasoning controls inside a 320px viewport', async ({ page, context }) => {
  await page.setViewportSize({ width: 320, height: 640 });
  const fixture = await startChatFixture(context, scenarios[0]);
  const modelName = 'Atlas XL — Extended context / high-throughput reasoning';
  try {
    await mockAgentSlots(page, fixture.origin);
    await page.route(`${fixture.origin}/api/v1/ai/providers/catalog`, route => route.fulfill({ json: { code: 200, data: [
      { connection: { id: 'test-provider', displayName: 'OpenAI' }, models: [
        { enabled: true, modelId: 'atlas-long', displayName: modelName },
        { enabled: true, modelId: 'fast', displayName: 'Atlas Fast' },
      ] },
    ] } }));
    await page.goto(fixture.origin + chatUrl);
    await expect(page.getByRole('button', { name: 'Agent', exact: true })).toBeVisible();
    const trigger = page.getByRole('button', { name: '模型', exact: true });
    await expectInViewport(page.locator('.workspace-composer-toolbar'));
    const bounds = (await trigger.boundingBox())!;
    expect(bounds.height).toBeGreaterThanOrEqual(44);
    expect(bounds.width).toBeLessThan(128);
    await trigger.tap();
    const sheet = page.getByRole('dialog', { name: '模型' });
    await expectInViewport(sheet);
    expect((await sheet.boundingBox())!.height).toBeLessThanOrEqual(448);
    await sheet.getByRole('textbox', { name: '模型' }).fill('atlas-long');
    await expect(sheet.getByRole('button', { name: 'Atlas Fast' })).toHaveCount(0);
    const effort = sheet.getByRole('radiogroup').getByRole('radio').last();
    await effort.tap();
    await expect(effort).toHaveAttribute('aria-checked', 'true');
    await sheet.getByRole('button', { name: modelName }).tap();
    await expect(sheet).not.toBeVisible();
    await expect(trigger).toContainText(modelName);
    await expectInViewport(page.locator('.workspace-composer-toolbar'));
    await trigger.tap();
    await expect(sheet.getByRole('button', { name: modelName })).toHaveAttribute('aria-pressed', 'true');
    await sheet.getByRole('button', { name: '关闭' }).tap();
    await expect(sheet).not.toBeVisible();
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});

test('scrolls approval settings in a short viewport and keeps the server confirmation step', async ({ page, context }) => {
  await page.setViewportSize({ width: 844, height: 390 });
  const fixture = await startChatFixture(context, scenarios[0]);
  const policyWrites: unknown[] = [];
  try {
    await page.route(`${fixture.origin}/api/v1/ai/auto-approve?sessionId=${sessionId}`, route => {
      if (route.request().method() === 'PUT') {
        policyWrites.push(route.request().postDataJSON());
        return route.fulfill({ json: { code: 200, data: { mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'], version: 3 } } });
      }
      return route.fulfill({ json: { code: 200, data: { mode: 'OFF', levels: [], version: 2 } } });
    });
    await page.route(`${fixture.origin}/api/v1/ai/auto-approve/external-mcp?sessionId=${sessionId}`, route =>
      route.fulfill({ json: { code: 200, data: { enabled: false, version: 0 } } }));
    await page.goto(fixture.origin + chatUrl);
    await page.getByRole('button', { name: '自动审批', exact: true }).tap();
    const sheet = page.getByRole('dialog', { name: '自动审批', exact: true });
    await expectInViewport(sheet);
    const body = sheet.locator('.workspace-composer-sheet-body');
    await expect.poll(() => body.evaluate(node => node.scrollHeight - node.clientHeight)).toBeGreaterThan(0);
    await sheet.getByRole('button', { name: '风险规则设置' }).scrollIntoViewIfNeeded();
    await expectInViewport(sheet.getByRole('button', { name: '风险规则设置' }));
    await sheet.getByText('后台持续', { exact: true }).tap();
    const confirmation = page.getByRole('dialog', { name: '开启后台自动审批？' });
    await expectInViewport(confirmation);
    await confirmation.getByRole('button', { name: /取\s*消/ }).tap();
    await expect(confirmation).not.toBeVisible();
    expect(policyWrites).toEqual([]);
    await sheet.getByRole('switch', { name: '开启自动审批' }).tap();
    await expect(sheet.getByRole('switch', { name: '开启自动审批' })).toBeChecked();
    await expect.poll(() => policyWrites).toEqual([{ mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'], version: 2 }]);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});

test('keeps host selection, agent selection and adding context in the same mobile layout', async ({ page, context }) => {
  await page.setViewportSize({ width: 390, height: 620 });
  const fixture = await startChatFixture(context, scenarios[0]);
  try {
    await mockAgentSlots(page, fixture.origin);
    await page.route(`${fixture.origin}/api/v1/host/list`, route => route.fulfill({ json: { code: 200, data: [
      { id: 'one', hostname: 'fixture-one', ip: '192.0.2.1' },
      { id: 'two', hostname: 'fixture-two', ip: '192.0.2.2' },
    ] } }));
    await page.route(`${fixture.origin}/api/v1/knowledge/bases`, route =>
      route.fulfill({ json: { code: 200, data: [{ id: 'kb_runbooks', name: 'Runbooks', enabled: true }] } }));
    await page.goto(fixture.origin + chatUrl);
    await page.getByRole('button', { name: '选择主机' }).tap();
    const hosts = page.getByRole('dialog', { name: '选择主机' });
    await expectInViewport(hosts);
    await hosts.getByRole('checkbox', { name: /fixture-one/ }).tap();
    await hosts.getByRole('textbox', { name: '选择目标主机/集群' }).fill('fixture-two');
    await hosts.getByRole('checkbox', { name: /fixture-two/ }).tap();
    await expect(hosts.getByText('已选主机：2')).toBeVisible();
    await hosts.getByRole('button', { name: /确\s*定/ }).tap();
    await expect(hosts).not.toBeVisible();

    await page.getByRole('button', { name: 'Agent', exact: true }).tap();
    const agents = page.getByRole('dialog', { name: 'Agent', exact: true });
    await expectInViewport(agents);
    await agents.getByRole('button', { name: 'Operations assistant' }).tap();
    await expect(agents).not.toBeVisible();

    await page.getByRole('button', { name: '添加到消息' }).tap();
    const contextMenu = page.getByRole('dialog', { name: '添加到消息' });
    await expectInViewport(contextMenu);
    await contextMenu.getByRole('button', { name: '使用知识库' }).tap();
    const resources = page.getByRole('dialog', { name: '使用知识库' });
    await expectInViewport(resources);
    await resources.getByRole('button', { name: 'Runbooks' }).tap();
    await resources.getByRole('button', { name: /确\s*定/ }).tap();
    await expect(resources).not.toBeVisible();
    await expect(page.locator('.workspace-composer-resource-tags')).toContainText('Runbooks');
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});
