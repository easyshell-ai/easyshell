import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { createToolServer } from "../src/server.js";

const requestId = "notice-original-123";
const send = { action: "send", channels: ["telegram"], message: "Maintenance reminder", requestId };
const receipt = { channels: [{ channel: "telegram", outcome: "DELIVERED", partial: true,
  targets: { "target-1": "DELIVERED", "target-2": "UNKNOWN" } }] };
const ok = (data: unknown) => Response.json({ code: 200, message: "", data });

it.each(["confirmed", "lost", "unauthorized", "mismatch", "partial", "empty", "interrupted"])("sends the literal notice once and recovers by key: %s", async scenario => {
  const calls: unknown[] = [];
  vi.stubGlobal("fetch", async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") return ok({ accessToken: "fixture", refreshToken: "fixture-refresh" });
    const headers = new Headers(init.headers);
    calls.push({ method: init.method, path: url.pathname + url.search, key: headers.get("Idempotency-Key"),
      relay: headers.get("X-EasyShell-Relay"), redirect: init.redirect, body: init.body && JSON.parse(String(init.body)) });
    if (init.method === "POST") {
      if (scenario === "lost") throw new TypeError("lost");
      if (scenario === "unauthorized") return new Response(null, { status: 401 });
      if (scenario === "interrupted") return Response.json({ code: 503, errorCode: "NOTIFICATION_DELIVERY_UNCERTAIN" }, { status: 503 });
      if (scenario === "empty") return ok({ channels: [{ ...receipt.channels[0], targets: {}, partial: false }] });
      if (scenario === "partial") return ok({ channels: [{ ...receipt.channels[0], partial: false }] });
      if (scenario === "mismatch") return ok({ channels: [{ ...receipt.channels[0], channel: "slack" }] });
    }
    return ok(receipt);
  });
  const api = new EasyShellClient({ url: "http://localhost:18080", username: "fixture", password: "fixture" });
  const server = createToolServer(api, "1.0.0");
  const client = new Client({ name: "notice", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  const invoke = (args: Record<string, unknown>) => client.callTool({ name: "send_notification", arguments: args });
  try {
    await server.connect(transport);
    await client.connect(peer);
    for (const invalid of [{ ...send, action: "lookup" }, { ...send, channels: [] }, { ...send, requestId: undefined },
      { message: send.message, requestId }]) {
      expect((await invoke(invalid)).isError).toBe(true);
    }
    expect(calls).toEqual([]);
    const submitted = await invoke(send);
    const expected = scenario === "confirmed" ? { requestId, ...receipt } : { requestId, status: "UNKNOWN" };
    expect(JSON.parse((submitted.content as {text: string}[])[0].text)).toEqual(expected);
    const lookup = await invoke({ action: "lookup", requestId });
    expect(JSON.parse((lookup.content as {text: string}[])[0].text)).toEqual({ requestId, ...receipt });
    const route = { path: "/api/v1/ai/notifications/deliveries", relay: null, key: requestId };
    expect(calls).toEqual([
      { ...route, method: "POST", redirect: "error", body: { message: send.message, channels: send.channels } },
      { ...route, method: "GET", redirect: "follow" },
    ]);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});
