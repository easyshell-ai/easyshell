import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerScriptTools } from "../src/tools/script.js";

const request = vi.fn<(url: URL, init: RequestInit) => Promise<Response>>();
const backend = vi.fn<(url: URL, init: RequestInit) => Response>();
let server: McpServer;
let client: Client;

function ok(data: unknown) {
  return Response.json({ code: 200, message: "", data });
}

function textResult(data: unknown) {
  return { content: [{ type: "text", text: JSON.stringify(data, null, 2) }] };
}

function call(name: string, args: Record<string, unknown> = {}) {
  return client.callTool({ name, arguments: args });
}

beforeEach(async () => {
  backend.mockReset();
  request.mockReset().mockImplementation(async (url, init) => {
    if (url.pathname === "/api/v1/auth/login") {
      return ok({ accessToken: "test-token", refreshToken: "test-refresh" });
    }
    expect(new Headers(init.headers).get("Authorization")).toBe("Bearer test-token");
    return backend(url, init);
  });
  vi.stubGlobal("fetch", request);
  server = new McpServer({ name: "test-script", version: "1.0.0" });
  client = new Client({ name: "test-script-client", version: "1.0.0" });
  registerScriptTools(server, new EasyShellClient({
    url: "http://easyshell.test", username: "test-user", password: "test-password",
  }));
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  await server.connect(transport);
  await client.connect(peer);
});

afterEach(async () => {
  await client.close();
  await server.close();
  vi.unstubAllGlobals();
});

it("preserves unfiltered library lists, filters summaries, and reads content only on request", async () => {
  const scriptId = 3_000_000_001;
  const summary = { id: scriptId, name: "Capacity report", description: "Disk metrics", supportedOS: ["ubuntu"] };
  const scripts = [summary, { id: 6, name: "Disk report" }, { id: 7, name: "Status", supportedOS: ["ubuntu"] }];
  const content = ": {{ filesystem }}";
  backend.mockImplementation((url) => {
    switch (url.pathname) {
      case "/api/v1/script/user-scripts": return ok(scripts);
      case `/api/v1/script/${scriptId}`: return ok({ ...summary, content, createdBy: 3 });
      case `/api/v1/script/${scriptId}/parameters`: return ok(["filesystem"]);
      default: throw new Error(`Unexpected route: ${url.pathname}`);
    }
  });

  expect(await call("list_scripts")).toEqual(textResult(scripts));
  expect(await call("list_scripts", { os: "Ubuntu", q: " DISK " })).toEqual(textResult([summary]));
  expect(await call("get_script_detail", { scriptId })).toEqual(textResult(summary));
  expect(await call("get_script_detail", { scriptId, includeContent: true })).toEqual(textResult({ ...summary, content }));
  expect(await call("get_script_parameters", { scriptId })).toEqual(textResult(["filesystem"]));
  expect(backend.mock.calls.map(([url, init]) => [init.method, url.pathname + url.search])).toEqual([
    ["GET", "/api/v1/script/user-scripts"],
    ["GET", "/api/v1/script/user-scripts"],
    ["GET", `/api/v1/script/${scriptId}`],
    ["GET", `/api/v1/script/${scriptId}`],
    ["GET", `/api/v1/script/${scriptId}/parameters`],
  ]);
});

it("forwards only valid supportedOS labels when creating library scripts", async () => {
  backend.mockImplementation(() => ok({ id: 8 }));
  const script = { name: "Fixture", content: ":" };
  for (const supportedOS of [["_linux"], ["linux mint"], ["a".repeat(33)], Array(33).fill("linux")]) {
    expect(await call("create_script", { ...script, supportedOS })).toMatchObject({ isError: true });
  }
  expect(request).not.toHaveBeenCalled();

  expect(await call("create_script", script)).toEqual(textResult({ id: 8 }));
  expect(await call("create_script", { ...script, supportedOS: ["Ubuntu", "custom-os_2"] }))
    .toEqual(textResult({ id: 8 }));
  expect(backend.mock.calls.map(([url, init]) => [init.method, url.pathname, JSON.parse(String(init.body))]))
    .toEqual([
      ["POST", "/api/v1/script", { ...script, scriptType: "shell" }],
      ["POST", "/api/v1/script", { ...script, scriptType: "shell", supportedOS: ["Ubuntu", "custom-os_2"] }],
    ]);
});

it("restricts marketplace calls to the fixed GET routes and projects the release response", async () => {
  const item = { slug: "disk-report", name: "Disk report", supportedOS: ["ubuntu"] };
  const detail = { ...item, license: "MIT", supportedArchitectures: ["x86_64"] };
  const content = { content: ":", readme: "Fixture instructions" };
  const pagination = { page: 2, limit: 5, total: 8, totalPages: 2 };
  backend.mockImplementation((url) => url.pathname === "/api/v1/market/scripts"
    ? ok({ data: [{ ...item, ...content }], appliedOS: "ubuntu", pagination: { ...pagination, internal: 1 }, internal: true })
    : ok({ ...detail, ...content, internal: true }));

  for (const args of [{ page: 0 }, { limit: 49 }, { q: "a".repeat(101) },
    { category: "not-valid" }, { os: "not_valid" }, { sort: "unknown" }]) {
    expect(await call("list_market_scripts", args)).toMatchObject({ isError: true });
  }
  expect(await call("get_market_script", { slug: "../script/list" })).toMatchObject({ isError: true });
  expect(request).not.toHaveBeenCalled();

  const catalog = textResult({ data: [item], appliedOS: "ubuntu", pagination });
  expect(await call("list_market_scripts")).toEqual(catalog);
  expect(await call("list_market_scripts", {
    page: 2, limit: 5, q: " 磁盘 + ", category: "system_tools", os: " Ubuntu ", sort: "stars",
  })).toEqual(catalog);
  expect(await call("get_market_script", { slug: item.slug })).toEqual(textResult(detail));
  expect(await call("get_market_script", { slug: item.slug, includeContent: true }))
    .toEqual(textResult({
      ...detail, content: content.content, contentTruncated: false,
      readme: content.readme, readmeTruncated: false,
    }));
  expect(backend.mock.calls.map(([url, init]) => [init.method, url.pathname, Object.fromEntries(url.searchParams)]))
    .toEqual([
      ["GET", "/api/v1/market/scripts", { page: "1", limit: "24", sort: "downloads" }],
      ["GET", "/api/v1/market/scripts", {
        page: "2", limit: "5", q: "磁盘 +", category: "system_tools", os: "ubuntu", sort: "stars",
      }],
      ["GET", "/api/v1/market/scripts/disk-report", {}],
      ["GET", "/api/v1/market/scripts/disk-report", {}],
    ]);
});

it("bounds the marketplace projection and rejects non-scalar metadata", async () => {
  const slug = "capacity";
  const item = {
    slug, name: "Capacity report", description: "d".repeat(2_000),
    version: { data: "PRIVATE_DYNAMIC_VALUE" }, tags: [10, ...Array(40).fill("t".repeat(90))],
    content: "x".repeat(65_000), readme: "r".repeat(17_000),
  };
  backend.mockImplementation(url => url.pathname.endsWith("/scripts")
    ? ok({ data: [item, item, item], pagination: { page: 1, total: { nested: "PRIVATE_DYNAMIC_VALUE" } } })
    : ok(item));
  const catalog = await call("list_market_scripts", { limit: 2 });
  const projection = { slug, name: "Capacity report", description: "d".repeat(1_000), tags: Array(31).fill("t".repeat(80)) };
  expect(catalog).toEqual(textResult({ data: [projection, projection], pagination: { page: 1 } }));
  expect(await call("get_market_script", { slug, includeContent: true })).toEqual(textResult({
    ...projection, content: "x".repeat(64_000), contentTruncated: true,
    readme: "r".repeat(16_000), readmeTruncated: true,
  }));
  backend.mockImplementationOnce(() => ok({ data: [{ title: { invalid: true } }] }));
  expect(await call("list_market_scripts")).toMatchObject({
    isError: true, content: [{ text: expect.stringContaining("MARKET_INVALID_RESPONSE") }],
  });
});

it("sends raw string parameters only for explicitly scoped library tasks and hides them from results", async () => {
  const libraryTask = { name: "Fixture", agentIds: ["ag_fixture"], scriptId: 9 };
  const inlineTask = { name: "Fixture", agentIds: ["ag_fixture"], scriptContent: ":" };
  const value = "literal ${VALUE}";
  const parameters = { filesystem: value, ["__proto__"]: "literal value" };
  const receipt = { id: "task_fixture", status: 0, totalCount: 1 };
  const rendered = { ...receipt, scriptContent: `: ${value}`, parameters };
  backend.mockImplementationOnce(() => ok(rendered))
    .mockImplementationOnce(() => Response.json({ code: 449, message: value, data: null }))
    .mockImplementationOnce(() => Response.json({ errorCode: "APPROVAL_REQUIRED", message: value }, { status: 449 }))
    .mockImplementationOnce(() => Response.json({ errorCode: "INVALID_ARGUMENT", message: value }, { status: 400 }))
    .mockImplementationOnce(() => ok({ ...receipt, scriptContent: ":" }));

  for (const args of [
    { ...inlineTask, parameters },
    { ...libraryTask, parameters: { filesystem: 42 } },
    { ...libraryTask, parameters, scriptContent: ":" },
    { ...libraryTask, parameters, agentIds: [] },
    { ...libraryTask, parameters, clusterIds: [1] },
  ]) {
    expect(await call("execute_script", args)).toMatchObject({ isError: true });
  }
  expect(request).not.toHaveBeenCalled();

  const executeTool = (await client.listTools()).tools.find(tool => tool.name === "execute_script");
  expect(executeTool?.inputSchema.properties?.parameters)
    .toMatchObject({ type: "object", additionalProperties: { type: "string" } });
  expect(await call("execute_script", { ...libraryTask, parameters })).toEqual(textResult(receipt));
  const [url, init] = backend.mock.calls[0];
  expect([init.method, url.pathname]).toEqual(["POST", "/api/v1/task"]);
  expect(JSON.parse(String(init.body))).toEqual({ ...libraryTask, timeoutSeconds: 600, parameters });
  for (const identifier of ["449 / APPROVAL_REQUIRED", "449 / APPROVAL_REQUIRED", "INVALID_ARGUMENT"]) {
    const error = await call("execute_script", { ...libraryTask, parameters });
    expect(error).toMatchObject({ isError: true, content: [{ text: expect.stringContaining(identifier) }] });
    expect(JSON.stringify(error)).not.toContain(value);
  }
  expect(await call("execute_script", inlineTask)).toEqual(textResult({ ...receipt, scriptContent: ":" }));
});
