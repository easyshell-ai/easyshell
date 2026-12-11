import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerPlatformTools } from "../src/tools/platform.js";

it("reports installed version, optional official release, and AI readiness without configuration reads", async () => {
  const installed = { version: "v2.0.7", agentVersion: "2.0.7" };
  const readiness = { aiEnabled: true, chatReady: false, embeddingReady: false, missing: ["ai.model-defaults.chat"] };
  const versionPath = "/api/v1/system/version";
  let latestAvailable = true;
  const request = vi.fn(async (url: URL, _init: RequestInit) => {
    switch (url.pathname) {
      case "/api/v1/auth/login":
        return Response.json({ code: 200, message: "", data: { accessToken: "token", refreshToken: "refresh" } });
      case versionPath:
        return Response.json({ code: 200, message: "", data: { ...installed, debug: true } });
      case `${versionPath}/latest`:
        return latestAvailable
          ? Response.json({ code: 200, message: "", data: { version: "2.0.8" } })
          : Response.json({ code: 503, message: "Stable release information is unavailable", data: null });
      case "/api/v1/ai/config/readiness":
        return Response.json({ code: 200, message: "", data: { ...readiness, internalConfig: { hidden: true } } });
      default:
        throw new Error(`Unexpected request: ${url.pathname}`);
    }
  });
  vi.stubGlobal("fetch", request);
  const server = new McpServer({ name: "test-platform", version: "1.0.0" });
  const client = new Client({ name: "test", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  registerPlatformTools(server, new EasyShellClient({
    url: "http://localhost:18080", username: "test-user", password: "test-password",
  }));

  try {
    await server.connect(transport);
    await client.connect(peer);
    const version = await client.callTool({ name: "get_platform_version", arguments: {} });
    expect(version).toMatchObject({ content: [{ text: JSON.stringify(installed, null, 2) }] });
    const latest = await client.callTool({ name: "get_platform_version", arguments: { includeLatest: true } });
    expect(latest).toMatchObject({ content: [{ text: JSON.stringify({
      ...installed, latest: { available: true, version: "2.0.8" },
    }, null, 2) }] });
    latestAvailable = false;
    const unavailable = await client.callTool({ name: "get_platform_version", arguments: { includeLatest: true } });
    expect(unavailable).toMatchObject({ content: [{ text: JSON.stringify({
      ...installed, latest: { available: false, errorCode: "SERVER_ERROR", statusCode: 503 },
    }, null, 2) }] });
    const ai = await client.callTool({ name: "get_ai_readiness", arguments: {} });
    expect(ai).toMatchObject({ content: [{ text: JSON.stringify(readiness, null, 2) }] });
    expect(request.mock.calls.map(([url, init]) => [init.method, url.pathname])).toEqual([
      ["POST", "/api/v1/auth/login"],
      ["GET", versionPath],
      ["GET", versionPath],
      ["GET", `${versionPath}/latest`],
      ["GET", versionPath],
      ["GET", `${versionPath}/latest`],
      ["GET", "/api/v1/ai/config/readiness"],
    ]);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});
