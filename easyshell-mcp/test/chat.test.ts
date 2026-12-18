import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerAiChatTools } from "../src/tools/ai-chat.js";
import { registerAuditTools } from "../src/tools/audit.js";
import { registerNotificationTools } from "../src/tools/notification.js";

const config = { url: "http://localhost:18080", username: "test-user", password: "test-password" };
const chatRuns = "/api/v1/ai/chat/runs";
const login = { accessToken: "token", refreshToken: "refresh" };
const envelope = (data: unknown) => Response.json({ code: 200, message: "", data });

it("limits approve_task to a single decision even if a caller supplies a reusable grant", async () => {
  const decisions: unknown[] = [];
  vi.stubGlobal("fetch", async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    decisions.push({ method: init.method, path: url.pathname, body: JSON.parse(String(init.body)) });
    return envelope({ taskId: "task_1" });
  });
  const server = new McpServer({ name: "test-approval", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  registerAuditTools(server, new EasyShellClient(config));
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    const result = await client.callTool({
      name: "approve_task", arguments: { taskId: "task_1", decision: "ALWAYS" },
    });
    expect(result.isError).not.toBe(true);
    expect(decisions).toEqual([{ method: "POST", path: "/api/v1/ai/chat/approve/task_1", body: { decision: "ONCE" } }]);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});

it("preserves relay identity and waits for finalization even after a terminal-looking status", async () => {
  const submissions: { key: string | null; body: unknown }[] = [];
  const ids = { runId: "run_1", sessionId: "session_1" };
  const result = { ...ids, status: "WAITING_INPUT", finalized: true, content: "Please confirm in EasyShell." };
  const request = vi.fn(async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    if (url.pathname === `${chatRuns}/run_1`) return envelope(result);
    expect(url.pathname).toBe(chatRuns);
    expect(init.method).toBe("POST");
    expect(new Headers(init.headers).get("X-EasyShell-Relay")).toBe("mcp");
    submissions.push({
      key: new Headers(init.headers).get("Idempotency-Key"),
      body: JSON.parse(String(init.body)),
    });
    return envelope({ status: "ASSOCIATED", ...ids, run: { ...ids, status: "FAILED", finalized: false, content: "partial" } });
  });
  vi.stubGlobal("fetch", request);
  const server = new McpServer({ name: "test-chat", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  const api = new EasyShellClient(config);
  registerAiChatTools(server, api);
  registerNotificationTools(server, api);
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    const tools = await client.listTools();
    expect(Object.keys(tools.tools.find(tool => tool.name === "ai_chat")!.inputSchema.properties!).sort())
      .toEqual(["executionMode", "message", "requestId", "sessionId", "targetAgentIds"]);
    const chat = await client.callTool({ name: "ai_chat", arguments: { message: "Summarize status" } });
    const notice = await client.callTool({
      name: "send_notification",
      arguments: { message: "Maintenance reminder", requestId: "notice-original-123" },
    });
    expect(submissions).toEqual([
      { key: expect.stringMatching(/^[0-9a-f-]{36}$/), body: { message: "Summarize status", enableTools: true } },
      { key: "notice-original-123", body: { message: "Send notification: Maintenance reminder", enableTools: true } },
    ]);
    for (const [index, response] of [chat, notice].entries()) {
      expect(response).toMatchObject({ content: [{
        text: JSON.stringify({
          requestId: submissions[index].key, ...result, contentTruncated: false,
        }, null, 2),
      }] });
    }
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});

it("keeps the generated key after a 401 and recovers only through submission GET", async () => {
  const calls: unknown[] = [];
  const ids = { runId: "original_run", sessionId: "session_1" };
  const run = { ...ids, status: "COMPLETED", finalized: true };
  vi.stubGlobal("fetch", async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    calls.push([init.method, url.pathname, new Headers(init.headers).get("Idempotency-Key")]);
    if (url.pathname === chatRuns) return Response.json({ message: "raw error" }, { status: 401 });
    return envelope({ status: "ASSOCIATED", ...ids, run: { ...run, content: "Done" } });
  });
  const server = new McpServer({ name: "test-chat", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  registerAiChatTools(server, new EasyShellClient(config));
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    const first = await client.callTool({ name: "ai_chat", arguments: { message: "Summarize status" } });
    const [{ text }] = first.content as { text: string }[];
    const { requestId } = JSON.parse(text);
    expect(JSON.parse(text)).toEqual({
      requestId: expect.stringMatching(/^[0-9a-f-]{36}$/), status: "UNKNOWN", errorCode: "AUTH_EXPIRED",
    });
    const receipt = await client.callTool({ name: "get_chat_submission", arguments: { requestId } });
    expect(receipt).toMatchObject({ content: [{ text: JSON.stringify({
      requestId, status: "ASSOCIATED", ...ids, run, sessionPath: "/ai/chat?session=session_1",
    }, null, 2) }] });
    expect(calls).toEqual([["POST", chatRuns, requestId], ["GET", `${chatRuns}/submission`, requestId]]);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});
