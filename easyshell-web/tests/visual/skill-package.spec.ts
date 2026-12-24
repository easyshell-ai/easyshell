import { createHash } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { bootstrap } from './helpers';
import { mockWorkspaceRuntime } from './workspace-runtime.fixtures';

const skillId = `ext_${'1'.repeat(40)}`;
const name = 'capacity-report';
const script = 'scripts/report.py';
const source = `def main(input):
    limit = input["limit"]
    values = input["values"]
    return {"over_limit": [v for v in values if v > limit]}
`;
const files = {
  [script]: source,
  'config/limits.yaml': 'warning: 80\r\ncritical: 90\r\n',
  'assets/report.j2': 'Usage: {{ usage }}%',
  'references/thresholds.md': '# Thresholds',
};

test('review the requested revision, edit a script, and keep companion files intact', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('dark') ? 'dark' : 'light');
  const metadata = { description: '按阈值筛选监控数据并生成容量报告。', version: '1.2.0' };
  const item = { id: skillId, name, kind: 'SKILL', revision: 3, sourceUrl: null, enabled: true,
    approvalMode: 'AUTO', definitionJson: JSON.stringify(metadata) };
  const snapshots: string[] = [];
  const writes: unknown[] = [];
  const queries: string[] = [];
  await page.route('**/api/v1/ai/extensions**', route => {
    const url = new URL(route.request().url());
    queries.push(url.search);
    return route.fulfill({ json: { code: 200, data: [writes.length ? { ...item, revision: 4, enabled: false, approvalMode: 'EACH_CALL' } : item] } });
  });
  await page.route(`**/api/v1/ai/extensions/skills/${skillId}/revisions/3`, route => {
    snapshots.push(route.request().url());
    return route.fulfill({ json: { code: 200, data: { revision: { revision: 3 },
      definitionJson: JSON.stringify({ ...metadata, content: '## 容量报告\n使用配置中的阈值。', files }) } } });
  });
  await page.route(`**/api/v1/ai/extensions/skills/${skillId}/revisions`, route => {
    writes.push(route.request().postDataJSON());
    return route.fulfill({ json: { code: 200, data: { ...item, revision: 4, enabled: false } } });
  });
  await page.route(`**/api/v1/ai/extensions/skills/${skillId}/revisions/4`, route => route.fulfill({
    json: { code: 200, data: { revision: { revision: 4 }, definitionJson: JSON.stringify((writes[0] as { skill: unknown }).skill) } },
  }));
  await page.goto('/knowledge?section=skills');
  const view = page.getByRole('button', { name: '查看 Skill' });
  await expect(view).toBeVisible();
  expect(snapshots).toHaveLength(0);
  expect(queries).toContain('?summary=true');
  await view.click();
  const dialog = page.getByRole('dialog').first();
  await dialog.getByRole('button', { name: script, exact: true }).click();
  await expect(dialog.locator('.cm-content')).toContainText('over_limit');
  await expect(dialog.locator('.cm-content')).toHaveAttribute('contenteditable', 'false');
  expect(snapshots).toHaveLength(1);
  await dialog.getByRole('button', { name: '更新 Skill' }).click();
  await dialog.getByRole('button', { name: script, exact: true }).click();
  const code = dialog.locator('.cm-content');
  await expect(code).toHaveAttribute('contenteditable', 'true');
  await code.press('Control+End');
  await page.keyboard.insertText('# updated');
  await expect(code).toContainText('# updated');
  const chooser = page.waitForEvent('filechooser');
  await dialog.getByRole('button', { name: '上传文件' }).click();
  await (await chooser).setFiles({ name: 'check.sh', mimeType: 'text/plain', buffer: Buffer.from('echo test\r\n') });
  const path = page.getByRole('dialog', { name: '上传文件' }).getByRole('textbox');
  await path.fill('scripts/check.sh');
  await path.press('Enter');
  await expect(code).toContainText('echo test');
  await dialog.getByRole('button', { name: script, exact: true }).click();
  await expect(code).toContainText('# updated');
  await page.setViewportSize({ width: 375, height: 667 });
  const save = dialog.getByRole('button', { name: '保存草稿' });
  await expect(save).toBeInViewport();
  await expect(dialog.locator('.skill-tree [aria-current]')).toBeInViewport();
  expect(await dialog.locator('.ant-modal-body').evaluate(el => el.scrollWidth - el.clientWidth)).toBe(0);
  await save.click();
  await expect(dialog.getByText('修订 4', { exact: true })).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'scripts/check.sh', exact: true })).toBeVisible();
  expect(writes).toEqual([{ expectedRevision: 3, skill: { ...metadata, name, sourceUrl: null,
    content: '## 容量报告\n使用配置中的阈值。', files: { ...files, [script]: source + '# updated', 'scripts/check.sh': 'echo test\r\n' } } }]);
});

test('review scripts and templates from a pinned GitHub preview before importing a draft', async ({ page }, info) => {
  await bootstrap(page, info.project.name.startsWith('dark') ? 'dark' : 'light');
  const version = 'a'.repeat(40);
  const url = `https://github.com/example/tools/tree/${version}/${name}`;
  const imports: unknown[] = [];
  await page.route('**/api/v1/ai/extensions?summary=true', route => route.fulfill({ json: { code: 200, data: [] } }));
  await page.route('**/api/v1/ai/extensions/skills/import-preview', route => {
    expect(route.request().postDataJSON()).toEqual({ url, selectedSkill: null });
    return route.fulfill({ json: { code: 200, data: { token: 'reviewed', choices: [],
      skill: { name, version, source: url, description: '容量报告', content: '## Report', files } } } });
  });
  await page.route('**/api/v1/ai/extensions/skills/import', route => {
    imports.push(route.request().postDataJSON());
    return route.fulfill({ json: { code: 200, data: { id: skillId } } });
  });
  await page.goto('/knowledge?section=skills');
  await page.getByRole('button', { name: '导入 Skill' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('textbox', { name: '来源 URL' }).fill(url);
  await dialog.getByRole('button', { name: '加载预览' }).click();
  for (const [path, content] of [[script, 'over_limit'], ['assets/report.j2', '{{ usage }}']]) {
    await dialog.getByRole('button', { name: path, exact: true }).click();
    await expect(dialog.locator('.cm-content')).toHaveAttribute('contenteditable', 'false');
    await expect(dialog.locator('.cm-content')).toContainText(content);
  }
  expect(imports).toEqual([]);
  await dialog.getByRole('button', { name: '导入为草稿' }).click();
  await expect(dialog).toBeHidden();
  expect(imports).toEqual([{ token: 'reviewed' }]);
});

test('sandbox approval shows the pinned script and sends only the decision once', async ({ page }, info) => {
  await mockWorkspaceRuntime(page, info.project.name.startsWith('dark') ? 'dark' : 'light');
  const question = {
    id: 'skill-approval', sessionId: 'global-contract', runId: 'run-contract', state: 'PENDING',
    requestType: 'SKILL_APPROVAL', question: script, options: ['APPROVE_SKILL'],
    multiple: false, allowText: false, allowSkip: false, version: 1,
    skillExecution: { skillId, name, revision: 3, path: script, language: 'python',
      digest: createHash('sha256').update(source).digest('hex'), inputJson: '{"limit":80,"values":[42,85,92]}' },
    createdAt: new Date().toISOString(), expiresAt: new Date(Date.now() + 60_000).toISOString(),
  };
  const answered = { ...question, skillExecution: null, state: 'ANSWERED', answerValues: question.options, version: 2 };
  const decisions: unknown[] = [];
  await page.route('**/api/v1/ai/chat/sessions/global-contract/snapshot**', route => route.fulfill({
    json: { code: 200, data: { approvals: [], questions: decisions.length ? [] : [question],
      history: decisions.length ? [answered] : [], workStates: [] } },
  }));
  await page.route(`**/api/v1/ai/extensions/skills/${skillId}/revisions/3`, route => route.fulfill({
    json: { code: 200, data: { revision: { revision: 3 }, definitionJson: JSON.stringify({ files }) } },
  }));
  await page.route('**/api/v1/ai/chat/questions/skill-approval/answer', route => {
    decisions.push(route.request().postDataJSON());
    return route.fulfill({ json: { code: 200, data: { question: answered } } });
  });
  await page.goto('/ai/chat?session=global-contract');
  const card = page.locator('.workspace-skill-approval');
  await expect(card).toContainText(question.skillExecution.inputJson);
  const allow = card.getByRole('button', { name: '仅允许本次运行' });
  await expect(allow).toBeDisabled();
  await card.getByText('查看此版本的脚本').click();
  await expect(card.locator('details pre')).toHaveText(source);
  expect(decisions).toEqual([]);
  await page.setViewportSize({ width: 375, height: 667 });
  await expect.poll(() => card.evaluate(el => el.getBoundingClientRect().width)).toBeGreaterThan(260);
  await card.scrollIntoViewIfNeeded();
  expect(await card.evaluate(el => el.scrollWidth - el.clientWidth)).toBe(0);
  await expect(allow).toBeInViewport();
  expect((await allow.boundingBox())!.height).toBeGreaterThanOrEqual(44);
  await allow.click();
  await expect(page.getByText('已批准本次运行')).toBeVisible();
  expect(decisions).toEqual([{ action: 'ANSWER', values: ['APPROVE_SKILL'], expectedVersion: 1 }]);
});
