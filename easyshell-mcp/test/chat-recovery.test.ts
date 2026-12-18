import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { afterEach, expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerAiChatTools } from "../src/tools/ai-chat.js";
import { registerNotificationTools } from "../src/tools/notification.js";

const chatPath = "/api/v1/ai/chat";
const key = "original-request:2026-12-11";
const login = { accessToken: "test-token", refreshToken: "test-refresh" };
const envelope = (data: unknown) => Response.json({ code: 200, message: "", data });
const ids = { runId: "run_exact", sessionId: "session_exact" };
const workflowDraftResult = {
  schemaVersion: 1, callId: "call_1", toolName: "readWorkflow",
  result: { status: "SUCCEEDED", code: "WORKFLOW_READ", resourceRef: { type: "workflow", id: "7" } },
};
const event = {
  type: "TOOL_RESULT", toolName: workflowDraftResult.toolName, callId: workflowDraftResult.callId,
  workflowDraftResult: { ...workflowDraftResult, error: "raw error" }, toolResult: "raw result",
};

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

async function withChat(run: (client: Client) => Promise<void>) {
  const server = new McpServer({ name: "test-chat-recovery", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  const api = new EasyShellClient({
    url: "http://localhost:18080", username: "test-user", password: "test-password",
  });
  registerAiChatTools(server, api);
  registerNotificationTools(server, api);
  try {
    await server.connect(transport);
    await client.connect(peer);
    await run(client);
  } finally {
    await client.close();
    await server.close();
  }
}

function stubRun(snapshot: unknown) {
  const request = vi.fn(async (url: URL, _init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    if (url.pathname === `${chatPath}/runs` || url.pathname === `${chatPath}/runs/submission`) {
      return envelope({ ...ids, status: "ASSOCIATED", run: snapshot });
    }
    if (url.pathname === `${chatPath}/sessions/${ids.sessionId}/recovery`) {
      return envelope({ sessionId: ids.sessionId, run: snapshot });
    }
    return envelope(snapshot);
  });
  vi.stubGlobal("fetch", request);
  return request;
}

it("projects the same bounded recorded reply and trusted workflow results on POST and exact GET", async () => {
  const prefix = "a".repeat(15_999);
  const metadata = { ...ids, status: "COMPLETED", finalized: true, assistantMessageId: 21 };
  const request = stubRun({
    ...metadata, content: `${prefix}🚀tail`, error: "raw error", messages: ["private"],
    presentationEvents: [event, { ...event, callId: "wrong" }, { ...event, type: "TOOL_CALL" },
      { ...event, workflowDraftResult: { draftId: 12 } }],
  });
  const expected = { ...metadata, content: prefix, contentTruncated: true, toolResults: [workflowDraftResult] };
  await withChat(async client => {
    const submitted = await client.callTool({ name: "ai_chat", arguments: {
      message: "Report status", sessionId: ids.sessionId, requestId: key,
    } });
    expect(JSON.parse((submitted.content as { text: string }[])[0].text)).toEqual({ requestId: key, ...expected });
    for (const [args, projection] of [
      [{ ...ids, includeContent: true }, expected],
      [ids, metadata],
      [{ runId: ids.runId, includeContent: true }, metadata],
    ] as const) {
      const reply = await client.callTool({ name: "get_chat_run", arguments: args });
      expect(JSON.parse((reply.content as { text: string }[])[0].text)).toEqual(projection);
    }
  });
  expect(request.mock.calls.map(([, init]) => init.method)).toEqual(["POST", "POST", "GET", "GET", "GET"]);
});

it.each([false, undefined, "true"])("withholds provisional failures with finalized=%s across chat and GETs", async finalized => {
  const budget = new AbortController();
  const timeout = AbortSignal.timeout.bind(AbortSignal);
  vi.spyOn(AbortSignal, "timeout").mockImplementation(ms => ms === 20_000 ? budget.signal : timeout(ms));
  const metadata = { ...ids, status: "FAILED", errorCode: "MODEL_REQUEST_FAILED" };
  const request = stubRun({ ...metadata, finalized, content: "partial", error: "raw error", presentationEvents: [event] });
  const expected = { ...metadata, finalized: false };
  await withChat(async client => {
    budget.abort();
    const initial = await client.callTool({ name: "ai_chat", arguments: { message: "Report status", requestId: key } });
    expect(JSON.parse((initial.content as { text: string }[])[0].text)).toEqual({ requestId: key, ...expected });
    const exact = await client.callTool({ name: "get_chat_run", arguments: { ...ids, includeContent: true } });
    expect(JSON.parse((exact.content as { text: string }[])[0].text)).toEqual(expected);
    const receipt = await client.callTool({ name: "get_chat_submission", arguments: { requestId: key } });
    const recovery = await client.callTool({ name: "get_chat_session_recovery", arguments: { sessionId: ids.sessionId } });
    for (const result of [receipt, recovery]) {
      expect(JSON.parse((result.content as { text: string }[])[0].text).run).toEqual(expected);
    }
  });
  expect(request.mock.calls.map(([, init]) => init.method)).toEqual(["POST", "POST", "GET", "GET", "GET"]);
});

it.each([{ runId: "other" }, { sessionId: "other" }, { sessionId: undefined }, { runId: undefined }])(
  "rejects finalized snapshots with a mismatched or missing identity: %j", async mismatch => {
    stubRun({ ...ids, ...mismatch, status: "COMPLETED", finalized: true, content: "private", presentationEvents: [event] });
    await withChat(async client => {
      const initial = await client.callTool({ name: "ai_chat", arguments: { message: "Report status", requestId: key } });
      expect(JSON.parse((initial.content as { text: string }[])[0].text)).toEqual({
        requestId: key, ...ids, status: "ASSOCIATED", finalized: false,
        statusReadFailed: true, statusReadErrorCode: "INVALID_RESPONSE",
      });
      const exact = await client.callTool({ name: "get_chat_run", arguments: { ...ids, includeContent: true } });
      const receipt = await client.callTool({ name: "get_chat_submission", arguments: { requestId: key } });
      for (const result of [exact, receipt]) {
        expect(result).toMatchObject({ isError: true, content: [{ text: "[INVALID_RESPONSE] Chat request failed." }] });
      }
    });
  },
);

it("recovers an unacknowledged PLAN from its original key and reads its successor without another Chat POST", async () => {
  const originalRun = {
    runId: "run_original", sessionId: "session_1", status: "WAITING_INPUT", finalized: true,
  };
  const successor = {
    runId: "run_successor", sessionId: "session_1", status: "RUNNING", finalized: false,
  };
  const answerPrefix = "a".repeat(15_999);
  const answer = `${answerPrefix}🚀 remainder`;
  const calls: { path: string; method: string | undefined; key: string | null; body: unknown }[] = [];
  const fetch = vi.fn(async (url: URL, init: RequestInit) => {
    const headers = new Headers(init.headers);
    calls.push({
      path: url.pathname + url.search, method: init.method, key: headers.get("Idempotency-Key"), body: init.body,
    });
    switch (url.pathname) {
      case "/api/v1/auth/login":
        return envelope(login);
      case "/api/v1/auth/refresh":
        return envelope({ ...login, accessToken: "refreshed" });
      case `${chatPath}/runs`:
        throw new TypeError("Acknowledgement lost");
      case `${chatPath}/runs/submission`:
        if (headers.get("Authorization") === "Bearer test-token") return new Response(null, { status: 401 });
        return envelope({
          status: "ASSOCIATED", runId: originalRun.runId, sessionId: originalRun.sessionId,
          run: { ...originalRun, content: "raw text", events: [{ type: "TOOL_CALL" }] },
        });
      case `${chatPath}/runs/run_original`:
        return envelope({ ...originalRun, content: "assistant text", presentationEvents: [{ content: "raw event" }] });
      case `${chatPath}/runs/run_successor`:
        return envelope({
          ...successor, status: "COMPLETED", finalized: true, content: answer, contentTruncated: false,
          events: [{ content: "raw event" }], presentationEvents: [{ command: "raw command" }], messages: ["raw message"],
        });
      case `${chatPath}/sessions/session_1/recovery`:
        return envelope({
          sessionId: "session_1", runtimeStatus: "RUNNING", recoveryScope: "PERSISTENT", responseSource: "RUN",
          run: { ...successor, error: "raw error" }, messages: [{ content: "raw message" }],
        });
      default:
        throw new Error(`Unexpected request: ${url.pathname}`);
    }
  });
  vi.stubGlobal("fetch", fetch);

  await withChat(async client => {
    const submitted = await client.callTool({ name: "ai_chat", arguments: {
      message: "Summarize readiness", executionMode: "PLAN", requestId: key,
    } });
    expect(submitted).toMatchObject({ content: [{ text: JSON.stringify({
      requestId: key, status: "UNKNOWN", errorCode: "NETWORK_ERROR",
    }, null, 2) }] });

    const submission = await client.callTool({ name: "get_chat_submission", arguments: { requestId: key } });
    expect(submission).toMatchObject({ content: [{ text: JSON.stringify({
      requestId: key, status: "ASSOCIATED", runId: "run_original", sessionId: "session_1",
      run: originalRun, sessionPath: "/ai/chat?session=session_1",
    }, null, 2) }] });
    const run = await client.callTool({ name: "get_chat_run", arguments: { runId: "run_original" } });
    expect(run).toMatchObject({ content: [{ text: JSON.stringify(originalRun, null, 2) }] });
    const recovery = await client.callTool({ name: "get_chat_session_recovery", arguments: { sessionId: "session_1" } });
    expect(recovery).toMatchObject({ content: [{ text: JSON.stringify({
      sessionId: "session_1", recoveryScope: "PERSISTENT", runtimeStatus: "RUNNING", responseSource: "RUN",
      run: successor, sessionPath: "/ai/chat?session=session_1",
    }, null, 2) }] });
    const [{ text: recovered }] = recovery.content as { text: string }[];
    const completed = await client.callTool({
      name: "get_chat_run", arguments: {
        runId: JSON.parse(recovered).run.runId, sessionId: JSON.parse(recovered).sessionId, includeContent: true,
      },
    });
    const [{ text: completedText }] = completed.content as { text: string }[];
    expect(JSON.parse(completedText)).toEqual({
      ...successor, status: "COMPLETED", finalized: true, content: answerPrefix, contentTruncated: true,
    });
  });

  expect(calls.filter(call => call.path.startsWith(chatPath))).toEqual([
    {
      path: `${chatPath}/runs`, method: "POST", key,
      body: JSON.stringify({ message: "Summarize readiness", executionMode: "PLAN", enableTools: true }),
    },
    { path: `${chatPath}/runs/submission`, method: "GET", key, body: undefined },
    { path: `${chatPath}/runs/submission`, method: "GET", key, body: undefined },
    { path: `${chatPath}/runs/run_original`, method: "GET", key: null, body: undefined },
    { path: `${chatPath}/sessions/session_1/recovery?messageLimit=1`, method: "GET", key: null, body: undefined },
    { path: `${chatPath}/runs/run_successor`, method: "GET", key: null, body: undefined },
  ]);
});

it.each(["ai_chat", "send_notification"])("recovers the assistant reply with GET after %s stops waiting", async tool => {
  const budget = new AbortController();
  const timeout = AbortSignal.timeout.bind(AbortSignal);
  vi.spyOn(AbortSignal, "timeout").mockImplementation(ms => ms === 20_000 ? budget.signal : timeout(ms));
  const ids = { runId: "run_after_timeout", sessionId: "session_1" };
  const contentTruncated = tool === "send_notification";
  const fetch = vi.fn(async (url: URL, _init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    if (url.pathname === `${chatPath}/runs`) {
      budget.abort();
      return envelope({ ...ids, status: "ASSOCIATED", run: {
        ...ids, status: "RUNNING", finalized: false, content: "partial", error: "raw error",
      } });
    }
    expect(url.pathname).toBe(`${chatPath}/runs/${ids.runId}`);
    return envelope({
      ...ids, status: "COMPLETED", finalized: true, content: "Recorded assistant reply", contentTruncated,
      presentationEvents: [{ content: "raw event" }],
    });
  });
  vi.stubGlobal("fetch", fetch);

  await withChat(async client => {
    const submitted = await client.callTool({ name: tool, arguments: { message: "Report status", requestId: key } });
    expect(submitted).toMatchObject({ content: [{ text: JSON.stringify({
      requestId: key, ...ids, status: "RUNNING", finalized: false,
    }, null, 2) }] });
    const reply = await client.callTool({
      name: "get_chat_run", arguments: { ...ids, includeContent: true },
    });
    const [{ text }] = reply.content as { text: string }[];
    expect(JSON.parse(text)).toEqual({
      ...ids, status: "COMPLETED", finalized: true, content: "Recorded assistant reply", contentTruncated,
    });
  });
  expect(fetch.mock.calls.map(([url, init]) => [init.method, url.pathname])).toEqual([
    ["POST", "/api/v1/auth/login"],
    ["POST", `${chatPath}/runs`],
    ["GET", `${chatPath}/runs/${ids.runId}`],
  ]);
});

it("keeps missing receipts, expired runs and uncertain submissions distinct without retrying them", async () => {
  const fetch = vi.fn(async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    if (new Headers(init.headers).get("Idempotency-Key") === key) {
      return envelope({ status: "UNKNOWN", runId: null, sessionId: null, run: null, canRetire: true });
    }
    if (url.pathname === `${chatPath}/runs/submission`) {
      return Response.json({ code: 404, message: "Chat submission not found", data: null }, { status: 404 });
    }
    return Response.json({ code: 410, message: "Run is unavailable", data: null }, { status: 410 });
  });
  vi.stubGlobal("fetch", fetch);

  await withChat(async client => {
    const invalidKey = await client.callTool({ name: "get_chat_submission", arguments: { requestId: "short" } });
    const invalidMode = await client.callTool({ name: "ai_chat", arguments: { message: "Summary", executionMode: "READ" } });
    expect(invalidKey.isError).toBe(true);
    expect(invalidMode.isError).toBe(true);
    expect(fetch).not.toHaveBeenCalled();

    const absent = await client.callTool({
      name: "get_chat_submission", arguments: { requestId: "absent-request-2026-12-11" },
    });
    expect(absent).toMatchObject({ isError: true, content: [{ text: "[NOT_FOUND] Chat request failed." }] });
    const expired = await client.callTool({ name: "get_chat_run", arguments: { runId: "run_expired" } });
    expect(expired).toMatchObject({ isError: true, content: [{ text: "[GONE] Chat request failed." }] });
    const unknown = await client.callTool({ name: "get_chat_submission", arguments: { requestId: key } });
    expect(unknown).toMatchObject({ content: [{ text: JSON.stringify({
      requestId: key, status: "UNKNOWN", runId: null, sessionId: null, canRetire: true, run: null,
    }, null, 2) }] });
  });

  expect(fetch.mock.calls.map(([url, init]) => [init.method, url.pathname])).toEqual([
    ["POST", "/api/v1/auth/login"],
    ["GET", `${chatPath}/runs/submission`],
    ["GET", `${chatPath}/runs/run_expired`],
    ["GET", `${chatPath}/runs/submission`],
  ]);
});

it("returns only approved receipt fields from the dedicated Shell and approval history routes", async () => {
  const approval = {
    taskId: "task_approval", runId: "run_original", toolCallId: "call_1",
    dispatchedTaskId: "task_execution", approvalStatus: "approved",
  };
  const invocation = {
    invocationId: "call_1", originRunId: "run_original", approvalTaskId: "task_approval",
    dispatchedTaskId: "task_execution", executionStatus: "SUCCESS", receiptAvailable: true,
  };
  const fetch = vi.fn(async (url: URL, _init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    if (url.pathname.endsWith("/approval-history")) {
      return envelope([{ ...approval, name: "sensitive label", detail: "approval detail" }]);
    }
    return envelope([{ ...invocation, command: "raw command", output: "raw output" }]);
  });
  vi.stubGlobal("fetch", fetch);

  await withChat(async client => {
    for (const [name, receipt] of [
      ["list_chat_approval_history", approval],
      ["list_chat_shell_invocations", invocation],
    ] as const) {
      const response = await client.callTool({ name, arguments: { sessionId: "session_1" } });
      expect(response).toMatchObject({ content: [{ text: expect.any(String) }] });
      const [{ text }] = response.content as { text: string }[];
      expect(JSON.parse(text)).toEqual([receipt]);
    }
  });

  expect(fetch.mock.calls.map(([url, init]) => [init.method, url.pathname])).toEqual([
    ["POST", "/api/v1/auth/login"],
    ["GET", `${chatPath}/sessions/session_1/approval-history`],
    ["GET", `${chatPath}/sessions/session_1/shell-invocations`],
  ]);
});
