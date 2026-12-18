import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { createToolServer } from "../src/server.js";

const taskId = 3_000_000_001;
const definitionVersion = 7;
const requestId = "inspect:01.abc_D-9";
const run = { action: "run", taskId, definitionVersion, requestId };
const lookup = { ...run, action: "lookup" };
const scope = { scheduledTaskId: taskId, definitionVersion };
const unknown = { ...scope, status: "UNKNOWN" };
const recorded = { ...scope, status: "RECORDED", occurrenceId: "occurrence-1", state: "SENT" };
const path = `/api/v1/ai/scheduled-tasks/${taskId}/run`;
const post = { method: "POST", path, key: requestId, redirect: "error", body: { definitionVersion } };
const get = { method: "GET", path: `${path}?definitionVersion=${definitionVersion}`, key: requestId };
const ok = (data: unknown) => Response.json({ code: 200, message: "", data });
const reply = vi.fn<() => Promise<Response>>();
const calls: unknown[] = [];
const fetchMock = vi.fn(async (url: URL, init: RequestInit) => {
  if (url.pathname === "/api/v1/auth/login") return ok({ accessToken: "fixture", refreshToken: "refresh" });
  calls.push({ method: init.method, path: url.pathname + url.search, key: new Headers(init.headers).get("Idempotency-Key"),
    redirect: init.method === "POST" ? init.redirect : undefined, body: init.body && JSON.parse(String(init.body)) });
  return reply();
});

let client: Client;
let server: ReturnType<typeof createToolServer>;

beforeEach(async () => {
  calls.length = 0;
  reply.mockReset();
  vi.stubGlobal("fetch", fetchMock.mockClear());
  const api = new EasyShellClient({ url: "http://localhost:18080", username: "fixture", password: "fixture" });
  server = createToolServer(api, "1.0.0");
  client = new Client({ name: "inspection", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  await server.connect(transport);
  await client.connect(peer);
});

afterEach(async () => {
  await client.close();
  await server.close();
  vi.unstubAllGlobals();
});

function invoke(args: Record<string, unknown>) {
  return client.callTool({ name: "trigger_inspection", arguments: args });
}

async function receipt(args: Record<string, unknown>) {
  const response = await invoke(args);
  expect(response.isError).not.toBe(true);
  return JSON.parse((response.content as [{ text: string }])[0].text);
}

it("requires an explicit action, safe schedule ID, positive int32 version and chat-compatible key before login", async () => {
  for (const invalid of [
    { action: undefined }, { action: "send" }, { taskId: undefined }, { taskId: 0 }, { taskId: 1.5 },
    { taskId: Number.MAX_SAFE_INTEGER + 1 }, { definitionVersion: undefined }, { definitionVersion: 0 },
    { definitionVersion: 1.5 }, { definitionVersion: 2_147_483_648 }, { requestId: undefined },
    { requestId: "a".repeat(15) }, { requestId: "a".repeat(129) }, { requestId: `${requestId}/` },
    { requestId: `${requestId}é` }, { requestId: `${requestId}\n` },
  ]) {
    expect((await invoke({ ...run, ...invalid })).isError).toBe(true);
  }
  expect(fetchMock).not.toHaveBeenCalled();
});

it.each([
  { taskType: "SCRIPT", initial: recorded, final: recorded },
  { taskType: "SECURITY_SCAN", initial: unknown, final: { ...recorded, occurrenceId: "scan-occurrence", state: "CLAIMED" } },
])("binds $taskType runs to the saved version and reads only the exact occurrence", async ({ taskType, initial, final }) => {
  const schedule = { id: taskId, taskType, definitionVersion };
  reply.mockResolvedValueOnce(ok(schedule)).mockResolvedValueOnce(ok(initial)).mockResolvedValueOnce(ok(initial))
    .mockResolvedValueOnce(ok({ ...final, completed: true, requestId: "untrusted", scriptOutput: "private" }));
  const result = await client.callTool({ name: "get_scheduled_task", arguments: { scheduledTaskId: taskId } });
  expect(JSON.parse((result.content as [{ text: string }])[0].text)).toEqual(schedule);
  expect(calls.splice(0)).toEqual([{ method: "GET", path: `/api/v1/ai/scheduled-tasks/${taskId}`, key: null }]);
  expect(await receipt(run)).toEqual({ requestId, ...initial });
  expect(await receipt(lookup)).toEqual({ requestId, ...initial });
  expect(await receipt(lookup)).toEqual({ requestId, ...final });
  expect(calls).toEqual([post, get, get]);
});

it.each(["lost", 401, 408, 307, 503])("preserves the key without replay when the submission response is %s", async status => {
  if (typeof status === "string") reply.mockRejectedValueOnce(new TypeError("lost after acceptance"));
  else reply.mockResolvedValueOnce(Response.json({ code: status, message: "private", data: recorded }, { status }));
  reply.mockResolvedValueOnce(ok(recorded));
  expect(await receipt(run)).toEqual({ requestId, ...unknown });
  expect(calls).toEqual([post]);
  expect(await receipt(lookup)).toEqual({ requestId, ...recorded });
  expect(calls).toEqual([post, get]);
});

it("does not accept unscoped, contradictory or incomplete receipts on either route", async () => {
  for (const invalid of [
    null, { ...recorded, scheduledTaskId: taskId + 1 }, { ...recorded, definitionVersion: definitionVersion + 1 },
    { ...recorded, scheduledTaskId: String(taskId) }, { ...recorded, status: "UNKNOWN" }, { ...recorded, status: "SUCCESS" },
    { ...recorded, state: " " }, { ...recorded, state: undefined }, { ...recorded, occurrenceId: "" },
    { ...recorded, occurrenceId: 42 }, { ...recorded, occurrenceId: undefined },
  ]) {
    reply.mockResolvedValueOnce(ok(invalid)).mockResolvedValueOnce(ok(invalid));
    expect(await receipt(run)).toEqual({ requestId, ...unknown });
    expect(await receipt(lookup)).toEqual({ requestId, ...unknown });
    expect(calls.splice(0)).toEqual([post, get]);
  }
});

it("preserves a definitive version conflict code without forwarding backend messages", async () => {
  reply.mockResolvedValueOnce(Response.json({ code: 409, errorCode: "SCHEDULE_DEFINITION_CHANGED", message: "private", data: null }));
  const result = await invoke(run);
  expect(result).toMatchObject({ isError: true, content: [{ text: expect.stringContaining("SCHEDULE_DEFINITION_CHANGED") }] });
  expect(JSON.stringify(result)).not.toContain("private");
  expect(calls).toEqual([post]);
});
