import { expect, test } from '@playwright/test';
import { chatUrl, startChatFixture } from '../perf/chat-stream.fixture';
import { buildFixture, prompt, scenarios, sessionId } from '../perf/chat-stream.scenarios';

function gate() {
  let release!: () => void;
  const promise = new Promise<void>(resolve => { release = resolve; });
  return { promise, release };
}

test('anchors live AWAITING_INPUT risk confirmation to its tool row, deduplicates approve clicks, and never sends a synthetic prompt', async ({ page, context }) => {
  const afterAwait = gate();
  let snapshotMode: 'initial' | 'confirmable' | 'approved' = 'initial';
  const approvePosts: string[] = [];

  const fixture = await startChatFixture(context, scenarios[0], {
    build: scenario => {
      const initial = buildFixture(scenario);
      return {
        ...initial,
        frames: [
          { sequence: 1, event: { type: 'ITERATION_START', iteration: 1, maxIterations: 3 } },
          { sequence: 2, event: { type: 'TOOL_CALL', sessionId, callId: 'call-risk-1', toolName: 'executeScript', toolArgs: '{"cmd":"systemctl restart nginx"}' } },
          { sequence: 3, event: { type: 'AWAITING_INPUT', sessionId, waitKind: 'RISK_CONFIRMATION', waitRef: 'risk-task-1', callId: 'call-risk-1' } },
          { sequence: 4, event: { type: 'DONE', sessionId } },
        ],
      };
    },
    beforeFrame: async frame => {
      if (frame.sequence === 4) await afterAwait.promise;
    },
  });

  try {
    await page.route(`${fixture.origin}/api/v1/ai/chat/sessions/${sessionId}/snapshot`, route => {
      const approvals = snapshotMode === 'confirmable'
        ? [
          {
            id: 'risk-task-1', sessionId, name: 'Restart nginx on prod-1', riskLevel: 'HIGH',
            approvalStatus: 'pending', confirmationStatus: 'pending', canConfirm: true,
            createdAt: '2025-01-01T00:00:02.500Z',
          },
          {
            id: 'risk-task-2', sessionId, name: 'Reload haproxy on prod-2', riskLevel: 'MEDIUM',
            approvalStatus: 'pending', confirmationStatus: 'pending', canConfirm: true,
            createdAt: '2025-01-01T00:00:02.600Z',
          },
        ]
        : snapshotMode === 'approved'
          ? [
            {
              id: 'risk-task-2', sessionId, name: 'Reload haproxy on prod-2', riskLevel: 'MEDIUM',
              approvalStatus: 'pending', confirmationStatus: 'pending', canConfirm: true,
              createdAt: '2025-01-01T00:00:02.600Z',
            },
          ]
          : [];
      return route.fulfill({ json: { code: 200, data: { approvals, questions: [], history: [], workStates: [] } } });
    });

    await page.route(`${fixture.origin}/api/v1/ai/chat/sessions/${sessionId}/approval-history`, route => route.fulfill({
      json: {
        code: 200,
        data: snapshotMode === 'approved'
          ? [{
            taskId: 'risk-task-1', name: 'Restart nginx on prod-1', state: 'RUNNING',
            approvalStatus: 'approved', riskLevel: 'HIGH', createdAt: '2025-01-01T00:00:02.500Z',
          }]
          : [],
      },
    }));

    const approveRelease = gate();
    await page.route(`${fixture.origin}/api/v1/ai/chat/approve/risk-task-1`, async route => {
      approvePosts.push(route.request().url());
      snapshotMode = 'approved';
      await approveRelease.promise;
      await route.fulfill({ json: { code: 200, data: { suspended: true, resumedRunId: '' } } });
    });

    await page.goto(fixture.origin + chatUrl);
    await expect(page.getByText('Synthetic history row 2', { exact: true })).toBeVisible();

    snapshotMode = 'confirmable';
    await page.getByRole('textbox', { name: '消息输入' }).fill(prompt);
    await page.getByRole('button', { name: '发送消息' }).click();

    // AWAITING_INPUT triggers immediate snapshot refresh, populates the dock, and shows non-interactive status on the tool row.
    const dock = page.getByRole('region', { name: '待审批' });
    const card1 = dock.locator('[data-approval-task-id="risk-task-1"]');
    const card2 = dock.locator('[data-approval-task-id="risk-task-2"]');
    await expect(card1).toBeVisible();
    await expect(card2).toBeVisible();

    const inlineTool = page.locator('[data-approval-inline-task-id="risk-task-1"]');
    await expect(inlineTool).toBeVisible();
    await expect(inlineTool.getByRole('button', { name: /确认执行/ })).toHaveCount(0);

    // Double-clicking card 1 sends only one POST while card 2 stays independently clickable (not loading).
    const confirm1 = card1.getByRole('button', { name: /确认执行/ });
    const confirm2 = card2.getByRole('button', { name: /确认执行/ });
    await expect(confirm1).toBeEnabled();
    await confirm1.click();
    await confirm1.click({ force: true });
    await expect.poll(() => approvePosts.length).toBe(1);
    await expect(confirm2).toBeEnabled();

    approveRelease.release();
    await expect(card1).toHaveCount(0);
    await expect(card2).toBeVisible();
    // Approved risk-task-1 stays anchored directly under its executeScript tool row (no duplicate floating card)
    // and can be clicked to expand full approval details.
    await expect(page.locator('.ai-chat-messages [data-approval-task-id="risk-task-1"]')).toHaveCount(0);
    await expect(inlineTool).toBeVisible();
    await expect(inlineTool.locator('[data-approval-task-state="RUNNING"]')).toBeAttached();
    await inlineTool.locator('button.tool-call-header').click();
    await expect(inlineTool.locator('.workspace-approval-inline-body')).toContainText('risk-task-1');

    // Approving never spawns a synthetic POST /runs follow-up submission.
    expect(fixture.state().submissions).toBe(1);
    expect(approvePosts).toHaveLength(1);

    afterAwait.release();
    expect(fixture.unexpected).toEqual([]);
  } finally {
    afterAwait.release();
    await fixture.close();
  }
});
