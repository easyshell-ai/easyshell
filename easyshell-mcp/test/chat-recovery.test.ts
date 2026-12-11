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
    expect(submitted).toMatchObject({ content: [{ text: JSON.stringify({ requestId: key, status: "UNKNOWN" }, null, 2) }] });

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
      name: "get_chat_run", arguments: { runId: JSON.parse(recovered).run.runId, includeContent: true },
    });
    const [{ text: completedText }] = completed.content as { text: string }[];
    expect(JSON.parse(completedText)).toEqual({
      ...successor, status: "COMPLETED", finalized: true, content: answerPrefix, contentTruncated: true,
    });
  });

  expect(calls.filter(call => call.path.startsWith(chatPath))).toEqual([
    {
      path: `${chatPath}/runs`, method: "POST", key,
      body: JSON.stringify({ message: "Summarize readiness", skipPlanning: false, executionMode: "PLAN", enableTools: true }),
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
      return envelope({ ...ids, status: "ASSOCIATED", run: { status: "RUNNING" } });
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
      requestId: key, ...ids, status: "RUNNING",
    }, null, 2) }] });
    const reply = await client.callTool({
      name: "get_chat_run", arguments: { runId: ids.runId, includeContent: true },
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
    expect(absent).toMatchObject({ isError: true, content: [{ text: "[NOT_FOUND] Chat submission not found" }] });
    const expired = await client.callTool({ name: "get_chat_run", arguments: { runId: "run_expired" } });
    expect(expired).toMatchObject({ isError: true, content: [{ text: "[GONE] Run is unavailable" }] });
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
