import { mkdir } from 'node:fs/promises';
import { expect, test, type Page } from '@playwright/test';
import type { SendTeamMessageRequest, TeamMessage, TeamParticipant, TeamReception, TeamSession, TeamTopic, TeamWork } from '../../src/types/aiTeam';
import { bootstrap, waitStable } from './helpers';

// UI-only HTTP fixtures aligned with TeamController, TeamExecutionController and R.
// No model execution, platform cancellation, SSE, or backend integration is claimed.
const root = '/api/v1/ai/team';
const ids = { session: '81001', topic: '82001', user: '1', human: '83001', expert: '83002', left: '83003',
  message: '84001', sent: '84002', unknown: '85001', running: '85002', create: '86001', send: '86002' };
const base = `${root}/sessions/${ids.session}`;
const timestamp = '2026-11-14T02:00:00Z';
const session: TeamSession = {
  id: ids.session, title: '运维协作群', mode: 'GROUP', resourceAgentId: null, coordinatorParticipantId: ids.expert,
  revision: '9007199254740993', archivedAt: null,
  qualification: { historyReadable: true, messageStoreAvailable: true, conversationAvailable: true, executionAvailable: false, reason: 'MODEL_ONLY' },
};
const topic: TeamTopic = { id: ids.topic, sessionId: ids.session, title: '变更前检查', coordinatorParticipantId: ids.expert, state: 'OPEN', revision: '9007199254740993' };
const participants: TeamParticipant[] = [
  { id: ids.human, sessionId: ids.session, kind: 'USER', userId: ids.user, agentIdentityId: null, role: 'USER', state: 'ACTIVE', displayNameSnapshot: '值班用户', joinedAt: timestamp, leftAt: null, revision: '1' },
  { id: ids.expert, sessionId: ids.session, kind: 'AGENT', userId: null, agentIdentityId: '87001', role: 'COORDINATOR', state: 'ACTIVE', displayNameSnapshot: '分析助手', joinedAt: timestamp, leftAt: null, revision: '1' },
  { id: ids.left, sessionId: ids.session, kind: 'AGENT', userId: null, agentIdentityId: '87002', role: 'EXPERT', state: 'LEFT', displayNameSnapshot: '离开的专家', joinedAt: timestamp, leftAt: timestamp, revision: '2' },
];
const historyMessage: TeamMessage = {
  id: ids.message, sessionId: ids.session, messageSeq: '1', topicId: ids.topic,
  sender: { kind: 'USER', userId: ids.user, participantId: ids.human, agentIdentityId: null, producer: null, displayNameSnapshot: '值班用户' },
  kind: 'TEXT', content: '请先检查变更范围，保留未知结果等待查证。', mentions: [{ participantId: ids.expert, purpose: 'ADDRESS' }],
  replyToMessageId: null, createdAt: timestamp,
  provenance: { type: 'USER_SUBMISSION', receptionOperationId: '86000', eventId: null, producer: null, legacyMessageId: null, workItemId: null, runId: null, callId: null },
};
function work(id: string, state: TeamWork['state'], outcome: TeamWork['outcome']): TeamWork {
  return { id, sessionId: ids.session, topicId: ids.topic, state, outcome, revision: '9007199254740993',
    activeRunId: null, callsAdmitted: '1', reservedTokens: '0', consumedTokens: '120', createdAt: timestamp, deadlineAt: '2026-11-14T02:30:00Z' };
}
function reception(type: 'CREATE_SESSION' | 'SEND_MESSAGE'): TeamReception {
  return { receptionOperationId: type === 'CREATE_SESSION' ? ids.create : ids.send, sessionId: ids.session, requesterUserId: ids.user,
    operationType: type, status: 'APPLIED', createdAt: timestamp, updatedAt: timestamp, idempotencyExpiresAt: '2026-11-15T02:00:00Z',
    result: { sessionId: ids.session, messageId: type === 'SEND_MESSAGE' ? ids.sent : null, topicId: ids.topic, participantId: ids.human, workItemIds: type === 'SEND_MESSAGE' ? [ids.running] : [] }, error: null };
}

async function stubTeam(page: Page, disabled = false) {
  const messages: TeamMessage[] = [historyMessage];
  const works = [work(ids.unknown, 'FINISHED', 'UNKNOWN'), work(ids.running, 'RUNNING', null)];
  const writes: { path: string; key: string | undefined; body: unknown }[] = [];
  const lookups: unknown[] = [];
  const unexpected: string[] = [];
  const reads: string[] = [];
  let sendKey: string | undefined;
  let createKey: string | undefined;
  // Register after bootstrap: this specific route takes priority over its generic fallback.
  await page.route('**/api/v1/ai/team/**', async route => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const method = request.method();
    const body = method === 'POST' ? request.postDataJSON() : null;
    const ok = (data: unknown) => route.fulfill({ json: { code: 200, message: 'success', data } });
    if (method === 'POST' && path.endsWith('/reception-operations/by-idempotency-key')) {
      lookups.push(body);
      expect(request.headers()['idempotency-key']).toBeUndefined();
      expect(url.search).toBe('');
      if (path === `${root}/reception-operations/by-idempotency-key` && !disabled) {
        expect(body).toEqual({ idempotencyKey: createKey });
        return ok(reception('CREATE_SESSION'));
      }
      if (path === `${base}/reception-operations/by-idempotency-key`) {
        expect(body).toEqual({ operationType: 'SEND_MESSAGE', idempotencyKey: sendKey });
        return ok(reception('SEND_MESSAGE'));
      }
      return route.fulfill({ status: 503, json: { code: 503, message: 'TEAM_DISABLED', data: null } });
    }
    if (method === 'POST') writes.push({ path, key: request.headers()['idempotency-key'], body });
    if (method === 'POST' && path === `${root}/sessions`) {
      expect(body).toEqual({ title: '运维协作群', mode: 'GROUP', resourceAgentId: null });
      createKey = request.headers()['idempotency-key'];
      expect(createKey).toBeTruthy();
      if (disabled) return route.fulfill({ status: 503, json: { code: 503, message: 'TEAM_DISABLED', data: null } });
      return ok(reception('CREATE_SESSION'));
    }
    if (method === 'POST' && path === `${base}/messages`) {
      expect(body).toEqual({ topicId: ids.topic, content: '请分析风险，不执行主机命令。',
        mentions: [{ participantId: ids.expert, purpose: 'ADDRESS' }], replyToMessageId: ids.message, expectedTopicRevision: topic.revision });
      sendKey = request.headers()['idempotency-key'];
      expect(sendKey).toBeTruthy();
      const sent = body as SendTeamMessageRequest;
      messages.push({ ...historyMessage, id: ids.sent, messageSeq: '2', content: sent.content,
        mentions: sent.mentions ?? [], replyToMessageId: sent.replyToMessageId ?? null,
        provenance: { ...historyMessage.provenance, receptionOperationId: ids.send } });
      return ok(reception('SEND_MESSAGE'));
    }
    if (method === 'POST' && path === `${base}/work-items/${ids.running}/cancel`) {
      expect(body).toEqual({ expectedRevision: '9007199254740993' });
      expect(request.headers()['idempotency-key']).toBeUndefined();
      works[1] = { ...works[1], revision: '9007199254740994', state: 'CANCELLING' };
      return ok(works[1]);
    }
    if (method === 'GET') {
      reads.push(path);
      if (path === base) return ok(session);
      if (path === `${base}/participants`) return ok(participants);
      if (path === `${base}/topics`) return ok([topic]);
      if (path === `${base}/messages` || path === `${base}/work-items`) {
        expect(url.searchParams.get('topicId')).toBe(ids.topic);
        expect(url.searchParams.get('limit')).toBe('100');
        expect(url.searchParams.has('cursor')).toBe(false);
        if (path.endsWith('/messages')) return ok({ items: messages, nextCursor: null, hasMore: false, snapshotCursor: 'fixture-event-watermark-2' });
        return ok({ items: works, nextCursor: null, hasMore: false });
      }
      const detail = works.find(item => path === `${base}/work-items/${item.id}`);
      if (detail) return ok(detail);
    }
    unexpected.push(`${method} ${path}`);
    return route.fulfill({ status: 404, json: { code: 404, message: 'UNEXPECTED_TEAM_FIXTURE_ROUTE', data: null } });
  });
  return { writes, lookups, unexpected, reads };
}

for (const width of [360, 1440]) {
  test(`team GROUP fixture creation, structured addressing, UNKNOWN and cancel at ${width}`, async ({ page }, info) => {
    test.skip(info.project.name === 'dark-1920', 'This lane covers the requested 360/1440 light/dark matrix.');
    const theme = info.project.name.startsWith('light') ? 'light' : 'dark';
    await page.setViewportSize({ width, height: width === 360 ? 800 : 900 });
    await bootstrap(page, theme);
    const fixture = await stubTeam(page);
    const pageErrors: string[] = [];
    page.on('pageerror', error => pageErrors.push(error.message));
    await page.goto('/ai/team');
    await expect(page.getByRole('heading', { name: '团队对话', exact: true })).toBeVisible();
    expect(fixture.writes).toEqual([]);
    await page.getByLabel('会话标题').fill('运维协作群');
    await page.getByRole('button', { name: '创建群组会话', exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/ai/team\\?session=${ids.session}$`));
    await expect(page.getByText(historyMessage.content, { exact: true })).toBeVisible();
    await expect(page.getByLabel('话题', { exact: true })).toHaveValue(ids.topic);
    const unknown = page.locator('.team-chat-work li').filter({ hasText: ids.unknown });
    const running = page.locator('.team-chat-work li').filter({ hasText: ids.running });
    await expect(unknown).toContainText('结果未知，需查证');
    await expect(unknown.getByRole('button', { name: '请求取消', exact: true })).toHaveCount(0);
    await unknown.getByRole('button', { name: '查证状态', exact: true }).click();
    await expect.poll(() => fixture.reads.filter(path => path === `${base}/work-items/${ids.unknown}`).length).toBe(1);
    await expect(unknown).toContainText('结果未知，需查证');
    const composer = page.locator('.team-page-compose');
    await composer.getByRole('button', { name: '@ 指定接收人', exact: true }).click();
    const picker = page.getByLabel('可指定的参与者', { exact: true });
    await expect(picker.getByRole('button')).toHaveCount(2);
    await expect(picker.getByText('@离开的专家', { exact: true })).toHaveCount(0);
    await picker.getByRole('button', { name: '@分析助手', exact: true }).click();
    await expect(composer.locator('.team-page-chips')).toContainText('@分析助手');
    await page.locator('.team-chat-timeline li').filter({ hasText: historyMessage.content }).getByRole('button', { name: '回复', exact: true }).click();
    await composer.getByLabel('消息正文').fill('请分析风险，不执行主机命令。');
    await composer.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.getByText('请分析风险，不执行主机命令。', { exact: true })).toBeVisible();
    await expect(composer.getByLabel('消息正文')).toHaveValue('');
    expect(fixture.writes.filter(write => write.path === `${base}/messages`)).toHaveLength(1);
    expect(fixture.lookups).toContainEqual({ operationType: 'SEND_MESSAGE', idempotencyKey: fixture.writes.find(write => write.path === `${base}/messages`)?.key });
    await expect(page.locator('.team-chat-message[data-actor="AGENT"]')).toHaveCount(0);
    // executionAvailable=false still permits cancellation of existing work.
    await running.getByRole('button', { name: '请求取消', exact: true }).click();
    await expect(running).toContainText('已请求取消，等待确认');
    await expect(running).toContainText('取消请求不代表远端执行已经停止。');
    await expect(running.getByRole('button', { name: '请求取消', exact: true })).toHaveCount(0);
    await expect(unknown).toContainText('结果未知，需查证');
    expect(fixture.writes.filter(write => write.path.endsWith('/cancel'))).toHaveLength(1);
    await waitStable(page);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    // Evidence captures only: deliberately no toHaveScreenshot/baseline update.
    await mkdir('/tmp/opencode', { recursive: true });
    await page.screenshot({ path: `/tmp/opencode/team-chat-${theme}-${width}-retry${info.retry}.png`, fullPage: true, animations: 'disabled', caret: 'hide' });
    if (width === 360) {
      await page.setViewportSize({ width: 360, height: 480 });
      await composer.getByLabel('消息正文').fill('缩小视口后继续撰写\n第二行');
      await composer.getByRole('button', { name: '发送', exact: true }).scrollIntoViewIfNeeded();
      await expect(composer.getByRole('button', { name: '发送', exact: true })).toBeInViewport();
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
      await page.screenshot({ path: `/tmp/opencode/team-chat-${theme}-360-reduced-retry${info.retry}.png`, fullPage: true, animations: 'disabled', caret: 'hide' });
    }
    expect(fixture.unexpected).toEqual([]);
    expect(pageErrors).toEqual([]);
  });
}

test('team-disabled 503 is visible and never fabricates a GROUP session', async ({ page }, info) => {
  test.skip(info.project.name === 'dark-1920', 'Covered in light/dark 1440 projects.');
  await bootstrap(page, info.project.name.startsWith('light') ? 'light' : 'dark');
  const fixture = await stubTeam(page, true);
  await page.goto('/ai/team');
  await page.getByLabel('会话标题').fill('运维协作群');
  await page.getByRole('button', { name: '创建群组会话', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('团队会话尚未启用');
  await expect(page).toHaveURL(/\/ai\/team$/);
  await expect(page.locator('.team-chat')).toHaveCount(0);
  await expect(page.getByRole('button', { name: '创建群组会话', exact: true })).toBeDisabled();
  expect(fixture.writes).toHaveLength(1);
  expect(fixture.unexpected).toEqual([]);
});
