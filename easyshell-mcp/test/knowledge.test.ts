import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerKnowledgeTools } from "../src/tools/knowledge.js";

it("keeps the legacy lookup compatible and sends keyword search through the signed-in client", async () => {
  const hits = [{ entryId: "kbe_1", snippet: "Reviewed documentation" }];
  const request = vi.fn(async (url: URL) => {
    const data = url.pathname === "/api/v1/auth/login"
      ? { accessToken: "test-token", refreshToken: "test-refresh" }
      : url.pathname === "/api/v1/knowledge/search" ? hits : { content: [] };
    return Response.json({ code: 200, message: "", data });
  });
  vi.stubGlobal("fetch", request);
  const server = new McpServer({ name: "test-knowledge", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  registerKnowledgeTools(server, new EasyShellClient({
    url: "http://localhost:18080", username: "test-user", password: "test-password",
  }));
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    const args = { source: "all", category: "runbook", page: 2, size: 5 };
    const legacy = await client.callTool({ name: "search_knowledge", arguments: args });
    const list = await client.callTool({ name: "list_operational_experience", arguments: args });
    expect(legacy).toEqual(list);
    expect(legacy).toMatchObject({ content: [{ text: JSON.stringify({ sops: { content: [] }, memories: { content: [] } }, null, 2) }] });

    const result = await client.callTool({ name: "search_knowledge_base", arguments: {
      query: "  documentation  ", knowledgeBaseId: "kb_1", topK: 3,
    } });
    expect(result).toMatchObject({ content: [{ text: JSON.stringify(hits, null, 2) }] });
    expect(request.mock.calls.map(([url]) => url.pathname + url.search)).toEqual([
      "/api/v1/auth/login",
      "/api/sop?page=2&size=5&category=runbook", "/api/memory?page=2&size=5",
      "/api/sop?page=2&size=5&category=runbook", "/api/memory?page=2&size=5",
      "/api/v1/knowledge/search?query=documentation&knowledgeBaseId=kb_1&topK=3",
    ]);
    expect(request).toHaveBeenLastCalledWith(expect.any(URL), expect.objectContaining({
      method: "GET", headers: new Headers({ Authorization: "Bearer test-token", Accept: "application/json" }),
    }));
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});

it("reads library metadata and individual knowledge or experience records with source-specific routes", async () => {
  const base = { id: "kb_shared", scope: "SHARED", name: "Runbooks", enabled: true, readonly: false };
  const entry = { id: "kbe_1", knowledgeBaseId: base.id, title: "Checklist", enabled: false };
  const content = "Full reviewed knowledge entry";
  const memory = { id: 2_147_483_648, sessionId: "pin_key", originSessionId: "chat_origin", summary: "Private lesson" };
  const sop = { id: memory.id, title: "Global procedure", stepsJson: "[]" };
  const generation = { id: "job_1", state: "QUEUED", total: 0, saved: 0, skipped: 0, failed: 0 };
  const bases = "/api/v1/knowledge/bases";
  const entries = `${bases}/${base.id}/entries`;
  const request = vi.fn(async (url: URL, _init: RequestInit) => {
    const data = {
      "/api/v1/auth/login": { accessToken: "test-token", refreshToken: "test-refresh" },
      [bases]: [{ ...base, ownerUserId: 5 }],
      [entries]: { items: [{ ...entry, content }], page: 0, size: 2, total: 1, totalPages: 1 },
      [`${entries}/${entry.id}`]: { ...entry, content },
      [`/api/memory/${memory.id}`]: { ...memory, userId: 5, embeddingId: "internal" },
      [`/api/sop/${sop.id}`]: { ...sop, userId: null, embeddingId: "internal" },
      "/api/memory/generation": generation,
    }[url.pathname];
    return data === undefined
      ? Response.json({ code: 404, message: "Entry not found", errorCode: "KNOWLEDGE_ENTRY_NOT_FOUND", data: null })
      : Response.json({ code: 200, message: "", data });
  });
  vi.stubGlobal("fetch", request);
  const server = new McpServer({ name: "test-knowledge", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  registerKnowledgeTools(server, new EasyShellClient({
    url: "http://localhost:18080", username: "test-user", password: "test-password",
  }));
  const [peer, transport] = InMemoryTransport.createLinkedPair();

  async function call(name: string, args: Record<string, unknown> = {}) {
    const result = await client.callTool({ name, arguments: args });
    expect(result.isError).not.toBe(true);
    const [{ text }] = result.content as { text: string }[];
    return JSON.parse(text);
  }

  try {
    await server.connect(transport);
    await client.connect(peer);
    const invalidId = await client.callTool({
      name: "get_knowledge_entry", arguments: { baseId: "../kb_shared", entryId: entry.id },
    });
    const unsafeNumber = await client.callTool({
      name: "get_operational_experience", arguments: { source: "memory", id: Number.MAX_SAFE_INTEGER + 1 },
    });
    expect(invalidId.isError).toBe(true);
    expect(unsafeNumber.isError).toBe(true);
    expect(request).not.toHaveBeenCalled();

    expect(await call("list_knowledge_bases")).toEqual([base]);
    expect(await call("list_knowledge_entries", { baseId: base.id, size: 2, query: " Checklist " })).toEqual({
      items: [entry], page: 0, size: 2, total: 1, totalPages: 1,
    });
    expect(await call("get_knowledge_entry", { baseId: base.id, entryId: entry.id })).toEqual({
      ...entry, content, webPath: "/knowledge?base=kb_shared&entry=kbe_1",
    });
    const mismatchedEntry = await client.callTool({
      name: "get_knowledge_entry", arguments: { baseId: "kb_other", entryId: entry.id },
    });
    expect(mismatchedEntry).toMatchObject({ isError: true, content: [{ text: "[KNOWLEDGE_ENTRY_NOT_FOUND] Entry not found" }] });
    const experiencePath = "/knowledge?section=experience";
    expect(await call("get_operational_experience", { source: "memory", id: memory.id })).toEqual({
      ...memory, source: "memory", webPath: experiencePath,
    });
    expect(await call("get_operational_experience", { source: "sop", id: sop.id })).toEqual({
      ...sop, source: "sop", webPath: experiencePath,
    });
    expect(await call("get_experience_generation")).toEqual(generation);
    expect(request.mock.calls.map(([url, init]) => [init.method, url.pathname + url.search])).toEqual([
      ["POST", "/api/v1/auth/login"],
      ["GET", bases],
      ["GET", `${entries}?page=0&size=2&query=Checklist`],
      ["GET", `${entries}/${entry.id}`],
      ["GET", `${bases}/kb_other/entries/${entry.id}`],
      ["GET", `/api/memory/${memory.id}`],
      ["GET", `/api/sop/${sop.id}`],
      ["GET", "/api/memory/generation"],
    ]);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});
