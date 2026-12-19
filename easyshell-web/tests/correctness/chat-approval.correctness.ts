import { expect, test } from '@playwright/test';
import type { ShellInvocation } from '../../src/api/shellInvocations';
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
    await page.route(url => url.origin === fixture.origin && url.pathname === `/api/v1/ai/chat/sessions/${sessionId}/snapshot`, route => {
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
            source: 'ai_auto', dispatchedTaskId: 'execution-1', confirmationStatus: 'approved',
            approvalStatus: 'approved', riskLevel: 'HIGH', createdAt: '2025-01-01T00:00:02.500Z',
          }]
          : [],
      },
    }));

    const approveRelease = gate();
    await page.route(`${fixture.origin}/api/v1/ai/chat/approve/risk-task-1`, async route => {
      expect(route.request().postDataJSON()).toEqual({ decision: 'ONCE' });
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
    await expect(inlineTool.locator('[data-dispatched-task-id="execution-1"]')).toHaveAttribute('href', '/task?taskId=execution-1');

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

test('rehydrates same-name Shell calls and their own receipts in the transcript and Shell panel', async ({ page, context }) => {
  const calls: ShellInvocation[] = [
    {
      invocationId: 'fixture-shell-first', originRunId: 'fixture-shell-run', assistantMessageId: 2,
      toolName: 'executeScript', command: 'echo first', approvalTaskId: 'approval-first',
      approvalStatus: 'approved', dispatchedTaskId: 'execution-first', executionStatus: 'UNKNOWN',
      receiptAvailable: false, createdAt: '2025-01-01T00:00:01Z',
    },
    {
      invocationId: 'fixture-shell-second', originRunId: 'fixture-shell-run', assistantMessageId: 2,
      toolName: 'executeScript', command: 'echo second', approvalTaskId: 'approval-second',
      approvalStatus: 'approved', dispatchedTaskId: 'execution-second', executionStatus: 'FAILED',
      receiptAvailable: true, createdAt: '2025-01-01T00:00:01Z',
    },
  ];
  const fixture = await startChatFixture(context, scenarios[0], {
    build: scenario => {
      const initial = buildFixture(scenario);
      return {
        ...initial,
        history: initial.history.map(message => message.id !== 2 ? message : {
          ...message,
          sourceSessionId: sessionId,
          segments: [
            { kind: 'text', text: message.content },
            ...calls.map(call => ({
              kind: 'tool' as const, toolCallId: call.invocationId, toolName: call.toolName,
              toolArgs: JSON.stringify({ scriptContent: call.command }), approvalTaskId: call.approvalTaskId,
              // The saved result predates the approval and does not contain either execution receipt.
              toolResult: '{"status":"WAITING_CONFIRMATION"}',
            })),
          ],
        }),
      };
    },
  });

  try {
    const sessionPath = `${fixture.origin}/api/v1/ai/chat/sessions/${sessionId}`;
    await page.route(`${sessionPath}/shell-invocations`, route => {
      if (route.request().method() !== 'GET') return route.fallback();
      // Projection order differs from the transcript's tool order.
      return route.fulfill({ json: { code: 200, data: [...calls].reverse() } });
    });
    await page.route(`${sessionPath}/trace`, route => {
      if (route.request().method() !== 'GET') return route.fallback();
      return route.fulfill({ json: { code: 200, data: calls.map((call, index) => ({
        id: index + 1, iteration: 1, role: 'tool_call', invocationId: call.invocationId,
        toolName: call.toolName, toolArgs: JSON.stringify({ scriptContent: call.command }),
      })) } });
    });

    const transcript = page.locator('.ai-chat-messages');
    const toolGroup = transcript.getByRole('button', { name: /工具执行.*executeScript/ });
    const toolStatus = (status: string) => transcript.getByRole('button', { name: new RegExp(`executeScript.*${status}`) });
    await page.goto(fixture.origin + chatUrl);
    await toolGroup.click();
    await expect(toolStatus('执行失败')).toBeVisible();
    await expect(toolStatus('状态未知')).toBeVisible();

    Object.assign(calls[0], { executionStatus: 'SUCCESS', receiptAvailable: true });
    await page.reload();
    await toolGroup.click();
    await expect(toolStatus('状态未知')).toHaveCount(0);
    for (const [index, status] of ['执行成功', '执行失败'].entries()) {
      const call = calls[index];
      const button = toolStatus(status);
      await expect(button).toBeVisible();
      await button.click();
      await expect(transcript.getByRole('link', { name: new RegExp(call.dispatchedTaskId!) }))
        .toHaveAttribute('href', `/task?taskId=${call.dispatchedTaskId}`);
      await expect(transcript.locator(`[data-approval-inline-task-id="${call.approvalTaskId}"]`)).toContainText(status);
    }

    await page.getByRole('button', { name: 'Shell 执行记录' }).click();
    const shell = page.getByRole('complementary', { name: 'Shell 执行记录' });
    await expect(shell.getByRole('tab', { name: '命令 2' })).toBeVisible();
    for (const [index, status] of ['执行成功', '执行失败'].entries()) {
      const call = calls[index];
      const row = shell.locator('.workspace-shell-item').filter({ hasText: call.command });
      await expect(row).toContainText(status);
      await expect(row.getByRole('link')).toHaveAttribute('href', `/task?taskId=${call.dispatchedTaskId}`);
    }
    await shell.getByRole('tab', { name: '审批 2' }).click();
    await expect(shell.getByRole('link', { name: 'execution-first' })).toBeVisible();
    await expect(shell.getByRole('link', { name: 'execution-second' })).toBeVisible();
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});
