import { expect, test, type Locator, type Page, type Route } from '@playwright/test';
import type { EvidenceItem } from '../../src/api/chatEvidence';
import { bootstrap } from '../visual/helpers';
import { mockWorkspaceRuntime } from '../visual/workspace-runtime.fixtures';

const base = {
  id: 'kb_gateway', name: 'Gateway runbooks', scope: 'SHARED', enabled: true, readonly: false,
  ownerUserId: null, description: null, agentKeys: [], entryCount: 0, version: 1, createdAt: null, updatedAt: null,
};
const block = {
  blockRef: 'local:guide:7:ab:1', revision: 7, baseId: base.id, documentId: 'guide',
  source: 'LOCAL', title: 'Gateway 502', ordinal: 1,
};
const markup = '<mark data-preview-probe>502</mark>';
const secret = 'synthetic-private-value';
const ok = (route: Route, data: unknown) => route.fulfill({ json: { code: 200, message: 'ok', data } });

async function expectFits(panel: Locator) {
  await expect(panel).toBeVisible();
  await expect.poll(() => panel.evaluate(node => {
    const rect = node.getBoundingClientRect();
    return rect.left >= -1 && rect.right <= window.innerWidth + 1 && node.scrollWidth <= node.clientWidth + 1;
  })).toBe(true);
}

async function escapeTo(dialog: Locator, opener: Locator) {
  // The drawer may reach its final bounds before Ant finishes opening it.
  await expect(dialog.page().locator('.ant-drawer-content-wrapper[class*="-motion-"]')).toHaveCount(0);
  await dialog.page().keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await expect(opener).toBeFocused();
}

async function openKnowledge(page: Page) {
  await bootstrap(page, 'dark');
  await page.route('**/api/v1/knowledge/bases', route => ok(route, [base]));
  await page.route(`**/api/v1/knowledge/bases/${base.id}/entries*`, route =>
    ok(route, { items: [], page: 0, size: 50, total: 0, totalPages: 0 }));
  await page.goto('/knowledge');
  await expect(page.locator('.knowledge-base-item-main[aria-pressed="true"]')).toContainText(base.name);
}

for (const width of [1440, 375]) {
  test.describe(`assistant evidence at ${width}px`, () => {
    test.use({ viewport: { width, height: width === 375 ? 812 : 900 } });

    async function openChatEvidence(page: Page) {
      const mock = await mockWorkspaceRuntime(page);
      const sessionId = 'global-contract';
      const session = `/api/v1/ai/chat/sessions/${sessionId}`;
      const messages = [
        { id: 41, sessionId, role: 'user', content: 'Check gateway errors', createdAt: '2026-12-14T01:00:00Z' },
        { id: 42, sessionId, role: 'assistant', content: 'Gateway report', createdAt: '2026-12-14T01:00:12Z' },
      ];
      const incident = { ref: 'ops:15', title: `Edge outage password=${secret}`, status: 'RECOVERED', startedAt: '2026-12-14T00:20:00Z' };
      const items: EvidenceItem[] = [
        { kind: 'SITE', value: {
          scope: 'SITE', domain: 'OPS_INCIDENT', basis: 'STARTED_IN_PERIOD', zone: 'Asia/Shanghai',
          from: '2026-12-13T16:00:00Z', toExclusive: '2026-12-14T16:00:00Z', asOf: '2026-12-15T01:00:00Z',
          coverage: 'COMPLETE', counts: { started: 17 }, items: [incident], hasMore: true,
        } },
        { kind: 'KNOWLEDGE', value: { items: [block], coverage: 'COMPLETE' } },
        { kind: 'TRACE', value: { iteration: 1, provided: ['findCapabilities', 'searchKnowledge'], called: ['searchKnowledge'] } },
      ];
      // Only the active context can bind a persisted answer to its evidence.
      await page.route(`**${session}/recovery*`, route => ok(route, { sessionId, recoveryScope: 'PERSISTENT', messages, run: null }));
      await page.route(`**/api/v1/ai/chat/context/${sessionId}`, route => ok(route, {
        sessionId, revision: 1, activeMessages: messages, revertedMessages: [], canRestore: false, externalOperationsReverted: false,
      }));
      await page.route(url => url.pathname === `${session}/evidence` && url.searchParams.get('messageId') === '42',
        route => ok(route, { items }));
      await page.route(`**/api/v1/ai/activity/records/${encodeURIComponent(incident.ref)}`, route => ok(route, {
        ...incident, repairAttempts: [{ id: 91, status: 'VERIFIED', operatedBy: 'Fixture operator' }],
      }));
      await page.route(`**/api/v1/knowledge/blocks/${encodeURIComponent(block.blockRef)}*`, route => {
        const params = new URL(route.request().url()).searchParams;
        expect(Object.fromEntries(params)).toEqual({ direction: 'CURRENT', baseId: base.id });
        return ok(route, { ...block, complete: true, content: `${markup}\napi_key=${secret}` });
      });

      await page.goto(`/ai/chat?session=${sessionId}`);
      const evidence = page.getByRole('article').filter({ hasText: 'Gateway report' }).locator('.chat-evidence');
      const toggle = evidence.getByRole('button', { expanded: false });
      await expect(toggle).toContainText('17');
      const composer = page.locator('.workspace-composer').getByRole('textbox');
      const draft = 'Unsent gateway follow-up';
      await composer.fill(draft);
      await toggle.click();
      await expect(evidence.locator('.chat-evidence-counts dd')).toHaveText('17');
      await evidence.locator('summary').click();
      await expect(evidence.locator('.chat-evidence-trace')).toContainText('findCapabilities');
      await expectFits(evidence);
      const record = evidence.getByRole('button', { name: /Edge outage/ });
      await expect(record).toContainText('password=***');
      await expect(evidence).not.toContainText(secret);
      return { mock, evidence, record, composer, draft };
    }

    test('restores incident opener focus on early Escape during opening motion', async ({ page }) => {
      const { record, composer, draft, mock } = await openChatEvidence(page);
      await record.focus();
      await record.evaluate(button => {
        // Check focus and send Escape in the same frame, before the drawer can finish opening.
        (button as HTMLButtonElement).click();
        return new Promise<void>((resolve, reject) => {
          const deadline = performance.now() + 2000;
          const check = () => {
            const panel = document.querySelector(
              '.ant-drawer-open:focus-within .ant-drawer-content-wrapper:is([class*="-appear-active"], [class*="-enter-active"])',
            );
            if (!panel) {
              if (performance.now() < deadline) requestAnimationFrame(check);
              else reject(new Error('Missed drawer opening motion'));
              return;
            }
            document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Escape', code: 'Escape', bubbles: true, cancelable: true,
            }));
            resolve();
          };
          requestAnimationFrame(check);
        });
      });
      await expect(page.getByRole('dialog')).toBeHidden();
      await expect(record).toBeFocused();
      await expect(composer).toHaveValue(draft);
      expect(mock.state.dispatches).toBe(0);
    });

    test('opens revalidated incident and knowledge sources without exposing secrets or sending the draft', async ({ page }) => {
      const { mock, evidence, record, composer, draft } = await openChatEvidence(page);
      await record.press('Enter');
      const drawer = page.getByRole('dialog');
      await expect(drawer).toContainText('Fixture operator');
      await expect(drawer).not.toContainText(secret);
      await expectFits(drawer);
      await expect(drawer.getByRole('textbox')).toHaveCount(0);
      await expect(page.locator('.workspace-composer')).toHaveCount(1);
      await expect(composer).toHaveValue(draft);
      await escapeTo(drawer, record);
      await expect(composer).toHaveValue(draft);

      const source = evidence.getByRole('button', { name: /Gateway 502/ });
      await source.press('Enter');
      await expect(drawer.locator('pre')).toHaveText(`${markup}\napi_key=***`);
      await expect(drawer.locator('[data-preview-probe]')).toHaveCount(0);
      await expect(drawer).not.toContainText(secret);
      await expectFits(drawer);
      await escapeTo(drawer, source);
      await expect(composer).toHaveValue(draft);
      expect(mock.state.dispatches).toBe(0);
    });

    test('previews the same unsaved source as blocks and Markdown without embedding HTML or images', async ({ page }) => {
      await openKnowledge(page);
      const content = `## ${block.title}\n\n${markup}\n\n![probe](/fixture-image.png)`;
      const documents = `/api/v1/knowledge/bases/${base.id}/documents`;
      const writes: string[] = [];
      await page.route(`**${documents}`, route => {
        writes.push(route.request().method());
        return ok(route, null);
      });
      await page.route(`**${documents}/preview`, route => {
        expect(route.request().postDataJSON()).toMatchObject({ title: 'Guide', content, mode: 'MARKDOWN', headingLevel: 2 });
        return ok(route, {
          previewDigest: 'fixture-digest', blockCount: 1, changes: { added: 1, updated: 0, removed: 0, unchanged: 0 },
          blocks: [{ ordinal: 1, headingPath: ['Guide', block.title], title: block.title, lines: [1, 5], complete: true, content }],
        });
      });
      const create = page.getByRole('button', { name: '新建文档', exact: true });
      await create.press('Enter');
      const editor = page.getByRole('dialog', { name: '新建文档' });
      await editor.getByRole('textbox', { name: '标题' }).fill('Guide');
      const source = editor.getByRole('textbox', { name: 'Markdown 内容' });
      await source.focus();
      await page.keyboard.insertText(content);
      const views = editor.getByRole('radiogroup', { name: '预览' });
      await views.getByText('分块预览', { exact: true }).click();
      const blocks = editor.getByRole('region', { name: '分块预览' });
      await expect(blocks).toContainText(`Guide / ${block.title}`);
      await expect(blocks.locator('pre')).toHaveText(content);
      await expect(blocks.locator('[data-preview-probe], img')).toHaveCount(0);
      await expectFits(blocks);
      await views.getByText('预览', { exact: true }).click();
      const preview = editor.getByRole('article');
      await expect(preview.getByRole('heading', { name: block.title })).toBeVisible();
      await expect(preview.locator('[data-preview-probe], img')).toHaveCount(0);
      await expectFits(preview);
      await expect(source.locator('.cm-line')).toHaveText(content.split('\n'));
      await page.keyboard.press('Escape');
      const discard = page.getByRole('dialog').filter({ hasText: '放弃未保存的修改？' });
      await discard.getByRole('button', { name: '放弃并离开' }).click();
      await expect(discard).toBeHidden();
      await expect(editor).toBeHidden();
      await expect(create).toBeFocused();
      expect(writes).toEqual([]);
    });

    test('returns from the block reader to the scoped search query and then its opener', async ({ page }) => {
      await openKnowledge(page);
      await page.route('**/api/v1/knowledge/retrieve', route => {
        expect(route.request().postDataJSON()).toMatchObject({ query: '502', baseId: base.id });
        return ok(route, { status: 'HIT', coverage: 'COMPLETE', items: [{ ...block, snippet: '502 excerpt', complete: false }] });
      });
      await page.route(`**/api/v1/knowledge/blocks/${encodeURIComponent(block.blockRef)}*`, route =>
        ok(route, { ...block, complete: true, content: `Full entry: ${markup}` }));
      const search = page.getByRole('button', { name: '试搜', exact: true });
      await search.press('Enter');
      const dialog = page.getByRole('dialog', { name: '试搜' });
      const query = dialog.getByRole('textbox');
      await expect(query).toBeFocused();
      await query.fill('502');
      const read = dialog.getByRole('button', { name: /Gateway 502/ });
      await expect(read).toBeVisible();
      await expectFits(dialog);
      await read.press('Enter');
      const reader = page.getByRole('dialog', { name: '阅读分块' });
      await expect(reader.locator('pre')).toHaveText(`Full entry: ${markup}`);
      await expect(reader.locator('[data-preview-probe]')).toHaveCount(0);
      await expectFits(reader);
      await escapeTo(reader, read);
      await expect(query).toHaveValue('502');
      await escapeTo(dialog, search);
    });
  });
}
