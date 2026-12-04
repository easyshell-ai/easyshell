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
