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

it("routes both MCP tools through durable chat and returns a pending run with its original key", async () => {
  const submissions: { key: string | null; body: unknown }[] = [];
  const result = { status: "WAITING_INPUT", content: "Please confirm in EasyShell." };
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
    return envelope({ status: "ASSOCIATED", runId: "run_1", sessionId: "session_1", run: { status: "RUNNING" } });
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
    const chat = await client.callTool({ name: "ai_chat", arguments: { message: "Summarize status" } });
    const notice = await client.callTool({
      name: "send_notification",
      arguments: { message: "Maintenance reminder", requestId: "notice-original-123" },
    });
    expect(submissions).toEqual([
      { key: expect.stringMatching(/^[0-9a-f-]{36}$/), body: { message: "Summarize status", enableTools: true, skipPlanning: false } },
      { key: "notice-original-123", body: { message: "Send notification: Maintenance reminder", enableTools: true } },
    ]);
    for (const [index, response] of [chat, notice].entries()) {
      expect(response).toMatchObject({ content: [{
        text: JSON.stringify({
          requestId: submissions[index].key, runId: "run_1", sessionId: "session_1",
          status: result.status, content: result.content,
        }, null, 2),
      }] });
    }
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});

it("returns the original key after a lost acknowledgement and lets the caller recover the same run", async () => {
  const keys: (string | null)[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return envelope(login);
    expect(url.pathname).toBe(chatRuns);
    keys.push(new Headers(init.headers).get("Idempotency-Key"));
    if (keys.length === 1) throw new TypeError("connection closed");
    return envelope({
      status: "ASSOCIATED", runId: "original_run", sessionId: "session_1",
      run: { status: "COMPLETED", content: "Done", presentationEvents: [{ workflowDraftResult: { draftId: 7 } }] },
    });
  }));
  try {
    const api = new EasyShellClient(config);
    const input = { message: "Summarize status" };
    const first = await api.chat(input);
    expect(first).toEqual({ requestId: keys[0], status: "UNKNOWN" });
    expect(keys).toHaveLength(1);
    expect(await api.chat(input, first.requestId)).toMatchObject({
      runId: "original_run", status: "COMPLETED", toolResults: [{ draftId: 7 }],
    });
    expect(keys).toEqual([first.requestId, first.requestId]);
  } finally {
    vi.unstubAllGlobals();
  }
});
