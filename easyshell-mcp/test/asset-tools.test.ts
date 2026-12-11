import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerClusterRuleTools } from "../src/tools/cluster-rules.js";
import { registerClusterTools } from "../src/tools/cluster.js";
import { registerHostTools } from "../src/tools/host.js";
import { registerInventoryTools } from "../src/tools/inventory.js";
import { registerMonitorProbeTools } from "../src/tools/monitor-probes.js";

const redacted = "test-sensitive-value";
const observedAt = "2026-12-10T09:00:00Z";

interface RequestLog {
  path: string;
  method: string | undefined;
  body?: unknown;
}

async function withTools(
  routes: Record<string, unknown>,
  use: (client: Client, requestLog: RequestLog[]) => Promise<void>,
) {
  const requestLog: RequestLog[] = [];
  vi.stubGlobal("fetch", vi.fn(async (url: URL, init: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") {
      return Response.json({ code: 200, message: "", data: { accessToken: "test-token", refreshToken: "test-refresh" } });
    }
    expect(new Headers(init.headers).get("Authorization")).toBe("Bearer test-token");
    const path = url.pathname + url.search;
    requestLog.push({ path, method: init.method, body: init.body ? JSON.parse(String(init.body)) : undefined });
    if (!Object.hasOwn(routes, path)) {
      return Response.json({ code: 404, message: "Undeclared test route" }, { status: 404 });
    }
    const fixture = routes[path];
    return fixture instanceof Response ? fixture : Response.json({ code: 200, message: "", data: fixture });
  }));
  const server = new McpServer({ name: "asset-tools-test", version: "1.0.0" });
  const backend = new EasyShellClient({ url: "http://localhost:18080", username: "test", password: "test" });
  registerHostTools(server, backend);
  registerInventoryTools(server, backend);
  registerClusterTools(server, backend);
  registerClusterRuleTools(server, backend);
  registerMonitorProbeTools(server, backend);
  const client = new Client({ name: "test", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    await use(client, requestLog);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
}

async function read(client: Client, name: string, args: Record<string, unknown> = {}) {
  const result = await client.callTool({ name, arguments: args });
  expect(result.isError, JSON.stringify(result.content)).not.toBe(true);
  expect(result.content).toEqual([{ type: "text", text: expect.any(String) }]);
  const [{ text }] = result.content as { text: string }[];
  expect(text).not.toContain(redacted);
  return JSON.parse(text);
}

it("keeps host filters compatible and reports connectivity without forwarding IPs or URLs", async () => {
  const statusOne = {
    id: "ag_demo", status: 1, connected: false, reportedIp: redacted, connectionIp: redacted,
    runtime: { serverUrl: `https://user:${redacted}@example.test/path` },
    generation: 3, lastHeartbeat: observedAt, ipSource: "agent_report",
  };
  await withTools({
    "/api/v1/host/list": [{ id: "ag_demo", status: 1, connected: false }, { id: "ag_offline", status: 0 },
      { id: "ag_unstable", status: 2 }],
    "/api/v1/host/ag_demo": statusOne,
    "/api/v1/system/server-info": {
      source: "CONFIG", configuredUrl: redacted, effectiveUrl: redacted, effectiveUrlSecure: true, localOnly: false,
    },
  }, async (client, requests) => {
    expect(await read(client, "list_hosts", { status: "online" })).toEqual([
      { id: "ag_demo", status: 1, connected: false },
    ]);
    expect(await read(client, "list_hosts", { status: "offline" })).toEqual([{ id: "ag_offline", status: 0 }]);
    expect(await read(client, "get_host_connectivity", { hostId: "ag_demo" })).toEqual({
      id: "ag_demo", status: 1, connected: false, generation: 3, lastHeartbeat: observedAt, ipSource: "agent_report",
      agentServerUrlReported: true, deploymentAddress: { source: "CONFIG", effectiveUrlSecure: true, localOnly: false },
    });
    expect(requests.map(request => request.path)).toEqual([
      "/api/v1/host/list", "/api/v1/host/list", "/api/v1/host/ag_demo", "/api/v1/system/server-info",
    ]);
    expect(requests.every(request => request.method === "GET")).toBe(true);
  });
});

it("routes stored inventory, separate collection receipts, cursor pages and classification facts", async () => {
  const root = "/api/v1/hosts/ag_demo";
  await withTools({
    [`${root}/inventory/snapshot`]: { agentId: "ag_demo", generation: 4 },
    [`${root}/inventory/snapshot?taskId=task_new`]: {
      agentId: "ag_demo", generation: 4,
      snapshot: { taskId: "task_old", observedAt, sections: [
        { source: "OS", state: "COMPLETE", items: [{ name: "debian", detail: redacted }] },
        { source: "DPKG", state: "COMPLETE", items: [] },
        { source: "RPM", state: "UNSUPPORTED", items: [] },
      ] },
      run: { taskId: "task_new", status: "UNKNOWN", rawOutput: redacted },
    },
    [`${root}/inventory/entries?generation=4&afterId=previous%3A17&limit=2&query=foo%26bar&kind=SERVICE&source=PREVIOUS`]: {
      snapshotTaskId: "task_old", observedAt, nextCursor: "previous:23",
      entries: [],
      previousEntries: [{ id: "23", kind: "SERVICE", name: "example-service", ports: redacted, processId: redacted }],
      coverage: [{ source: "RPM", state: "UNSUPPORTED", itemCount: 0, output: redacted }],
    },
    [`${root}/inventory/entries?generation=4&limit=100`]: {
      entries: [{ id: "process:1", kind: "PROCESS", name: "example", detail: redacted, revision: 5,
        evidence: { sessionId: "session_demo", taskId: "task_old", output: redacted } }],
      previousEntries: [], coverage: [],
    },
    [`${root}/facts?runId=2147483648`]: {
      agentId: "ag_demo", generation: 4,
      latestRun: { runId: 2147483648, taskId: "task_facts", status: "UNKNOWN", output: redacted },
      sections: [{ code: "OS", state: "STALE", observedAt, facts: { distributionId: "debian", logs: redacted } },
        { code: "PACKAGES", state: "UNOBSERVED" }],
    },
  }, async (client, requests) => {
    expect(await read(client, "get_host_inventory_snapshot", { hostId: "ag_demo" })).toEqual({
      agentId: "ag_demo", generation: 4, snapshot: null, run: null,
    });
    const snapshot = await read(client, "get_host_inventory_snapshot", { hostId: "ag_demo", taskId: "task_new" });
    expect(snapshot).toEqual({
      agentId: "ag_demo", generation: 4,
      snapshot: { taskId: "task_old", observedAt, sections: [
        { source: "OS", state: "COMPLETE", itemCount: 1 },
        { source: "DPKG", state: "COMPLETE", itemCount: 0 },
        { source: "RPM", state: "UNSUPPORTED", itemCount: 0 },
      ] },
      run: { taskId: "task_new", status: "UNKNOWN" },
    });
    expect(await read(client, "list_host_inventory_entries", {
      hostId: "ag_demo", generation: 4, afterId: "previous:17", limit: 2,
      query: "foo&bar", kind: "SERVICE", source: "PREVIOUS",
    })).toEqual({
      entries: [], previousEntries: [{ id: "23", kind: "SERVICE", name: "example-service" }],
      coverage: [{ source: "RPM", state: "UNSUPPORTED", itemCount: 0 }],
      snapshotTaskId: "task_old", observedAt, nextCursor: "previous:23",
    });
    expect(await read(client, "list_host_inventory_entries", { hostId: "ag_demo", generation: 4 })).toEqual({
      snapshotTaskId: null, observedAt: null, nextCursor: null, previousEntries: [], coverage: [],
      entries: [{ id: "process:1", kind: "PROCESS", name: "example", revision: 5,
        evidence: { sessionId: "session_demo", taskId: "task_old" } }],
    });
    expect(await read(client, "get_host_classification_facts", { hostId: "ag_demo", runId: 2147483648 })).toEqual({
      agentId: "ag_demo", generation: 4,
      latestRun: { runId: 2147483648, taskId: "task_facts", status: "UNKNOWN" },
      sections: [{ code: "OS", state: "STALE", observedAt, facts: { distributionId: "debian" } },
        { code: "PACKAGES", state: "UNOBSERVED", facts: null }],
    });
    const invalid = await client.callTool({ name: "list_host_inventory_entries", arguments: { hostId: "ag_demo" } });
    expect(invalid.isError).toBe(true);
    expect(requests).toHaveLength(5);
    expect(requests.every(request => request.method === "GET")).toBe(true);
  });
});

it("allows the published rule reads, bounds one-based pages, and omits Shell content", async () => {
  const root = "/api/v1/cluster/2147483648";
  const templateId = "00000000-0000-0000-0000-000000000001";
  const rule = { operator: "ALL", conditions: [
    { type: "SHELL", shell: { script: redacted, expected: redacted } },
    { type: "CPU_CORES", fact: { comparison: "AT_LEAST", amount: 4, output: redacted } },
  ] };
  const batch = { id: 81, status: "SYNCING", ruleVersion: 4, evidenceJson: redacted };
  await withTools({
    [root]: { id: 2147483648, membershipRevision: 7, agents: [{ id: "ag_demo", generation: 4 }] },
    [`${root}/classification-preview?template=custom%3A${templateId}&page=1&size=20`]: {
      page: 1, size: 20, total: 1, counts: { match: 0, miss: 0, unknown: 1, members: 0 },
      items: [{ agentId: "ag_demo", decision: "UNKNOWN", reason: "EVIDENCE_STALE", observedAt, output: redacted }],
    },
    [`${root}/rule`]: {
      clusterId: 2147483648, ruleVersion: 4, rule, status: "ENABLED", schedule: { frequency: "DAILY", zone: "UTC" },
      activeBatch: batch, autoAddFieldValues: { 1: redacted },
    },
    [`${root}/rule/batches?page=2&size=3`]: { page: 2, size: 3, total: 5, items: [batch] },
    [`${root}/rule/batches/81/hosts?page=1&size=20`]: { page: 1, size: 20, total: 0, items: [] },
    "/api/v1/cluster/rules/templates": [{ id: templateId, name: "example", rule }],
    "/api/v1/cluster/by-agent/ag_demo": [
      { id: 4, name: "manual" },
      { id: 2147483648, name: "rule", ruleSummary: { status: "ENABLED", raw: redacted } },
    ],
  }, async (client, requests) => {
    expect(await read(client, "get_cluster_detail", { clusterId: 2147483648 })).toMatchObject({
      membershipRevision: 7, agents: [{ id: "ag_demo", generation: 4 }],
    });
    const overview = await read(client, "get_cluster_rule", { clusterId: 2147483648 });
    expect(overview.rule.conditions).toEqual([
      { type: "SHELL" }, { type: "CPU_CORES", fact: { comparison: "AT_LEAST", amount: 4 } },
    ]);
    expect(overview.activeBatch).toEqual({ id: 81, ruleVersion: 4, status: "SYNCING", counts: null });
    expect(overview.latestSuccessfulBatch).toBe(null);
    expect((await read(client, "list_cluster_rule_batches", { clusterId: 2147483648, page: 2, size: 3 })).items)
      .toEqual([overview.activeBatch]);
    expect(await read(client, "list_cluster_rule_batch_hosts", { clusterId: 2147483648, batchId: 81 }))
      .toEqual({ items: [], page: 1, size: 20, total: 0 });
    expect(await read(client, "list_cluster_rule_templates")).toEqual([{ id: templateId, name: "example", rule: overview.rule }]);
    expect(await read(client, "list_host_clusters", { hostId: "ag_demo" })).toEqual([
      { id: 4, name: "manual", type: "MANUAL", ruleSummary: null },
      { id: 2147483648, name: "rule", type: "RULE", ruleSummary: { status: "ENABLED" } },
    ]);
    const preview = await read(client, "preview_cluster_classification", {
      clusterId: 2147483648, template: `custom:${templateId}`,
    });
    expect(preview).toEqual({
      page: 1, size: 20, total: 1, counts: { match: 0, miss: 0, unknown: 1, members: 0 },
      items: [{ agentId: "ag_demo", decision: "UNKNOWN", reason: "EVIDENCE_STALE", observedAt }],
    });
    const { tools } = await client.listTools();
    expect(tools.find(tool => tool.name === "list_cluster_rule_batches")).toMatchObject({
      annotations: { readOnlyHint: true },
      inputSchema: { properties: { page: { minimum: 1, default: 1 }, size: { maximum: 100, default: 20 } } },
    });
    const invalid = await client.callTool({
      name: "preview_cluster_classification", arguments: { clusterId: 4, template: "UBUNTU", page: 0 },
    });
    expect(invalid.isError).toBe(true);
    expect(requests).toHaveLength(7);
    expect(requests.every(request => request.method === "GET")).toBe(true);
  });
});

it("creates only manual clusters and forwards a membership conflict without rediscovery or retry", async () => {
  const membershipPath = "/api/v1/cluster/7/membership-change";
  const root = "/api/v1/cluster";
  await withTools({
    [root]: { id: 7, name: "example", agentCount: 0, customFields: [{ value: redacted }] },
    [membershipPath]: Response.json({
      code: 409, errorCode: "CLUSTER_CANDIDATE_CHANGED", message: "The reviewed membership or host identity changed",
    }, { status: 409 }),
    [`${root}/8/membership-change`]: null,
  }, async (client, requests) => {
    expect(await read(client, "create_manual_cluster", { name: "example", description: "fixture" }))
      .toEqual({ id: 7, name: "example", agentCount: 0 });
    expect(await read(client, "change_manual_cluster_membership", {
      clusterId: 8, operation: "ADD", membershipRevision: 3, generations: { ag_demo: 4 }, fieldValues: { 77: ["yes"] },
    })).toEqual({ clusterId: 8, operation: "ADD", agentIds: ["ag_demo"] });
    const remove = { clusterId: 7, operation: "REMOVE", membershipRevision: 13, generations: { ag_demo: 21 } };
    const conflict = await client.callTool({ name: "change_manual_cluster_membership", arguments: remove });
    expect(conflict).toMatchObject({ isError: true, content: [{ text: expect.stringContaining("[CLUSTER_CANDIDATE_CHANGED]") }] });
    for (const args of [{ ...remove, fieldValues: { 77: "invalid" } }, { ...remove, generations: {} },
      { ...remove, generations: { ag_demo: 0 } }, { ...remove, generations: { "ag/demo": 7 } }]) {
      const invalid = await client.callTool({ name: "change_manual_cluster_membership", arguments: args });
      expect(invalid.isError).toBe(true);
    }
    expect(requests).toEqual([
      { path: root, method: "POST", body: { name: "example", description: "fixture" } },
      { path: `${root}/8/membership-change`, method: "POST", body: {
        operation: "ADD", membershipRevision: 3, generations: { ag_demo: 4 }, fieldValues: { 77: ["yes"] },
      } },
      { path: membershipPath, method: "POST", body: {
        operation: "REMOVE", membershipRevision: 13, generations: { ag_demo: 21 },
      } },
    ]);
  });
});

it("exposes only safe fields from monitor reads and validates time windows before requesting data", async () => {
  const root = "/api/v1/monitor";
  const from = "2026-12-10T08:00:00";
  const to = "2026-12-10T09:00:00";
  await withTools({
    [`${root}/summary`]: { total: 2, enabled: 0, failing: 0, debug: redacted },
    [`${root}/probes`]: [
      { id: 8, name: "disabled shell probe", kind: "SHELL", enabled: false, targetAgentId: "ag_demo",
        target: redacted, targetGeneration: 3, scriptContent: redacted, configJson: redacted, alertJson: redacted },
      { id: 9, name: "http", kind: "HTTP", lastStatus: "UNKNOWN", intervalSeconds: 60 },
    ],
    [`${root}/probes/8/runs?limit=50`]: [{
      id: 3, status: "UNKNOWN", errorCode: "NOT_RECORDED", message: redacted, resultJson: redacted,
    }],
    [`${root}/probes/8/series?metric=latency_ms&from=2026-12-10T08%3A00%3A00&to=2026-12-10T09%3A00%3A00`]: [
      { runId: 3, metricKey: "latency_ms", value: 7, text: redacted, unit: "ms", recordedAt: to },
    ],
    [`${root}/probes/9/series`]: Array.from({ length: 5000 }, () => ({
      runId: 3, metricKey: "latency_ms", value: 7, text: redacted,
    })),
  }, async (client, requests) => {
    expect(await read(client, "get_monitor_summary")).toEqual({ total: 2, enabled: 0, failing: 0 });
    expect(await read(client, "list_monitor_probes")).toEqual([
      { id: 8, name: "disabled shell probe", kind: "SHELL", enabled: false, targetAgentId: "ag_demo",
        targetGeneration: 3, lastStatus: null },
      { id: 9, name: "http", kind: "HTTP", lastStatus: "UNKNOWN", intervalSeconds: 60 },
    ]);
    expect(await read(client, "list_monitor_probe_runs", { probeId: 8 })).toEqual([
      { id: 3, status: "UNKNOWN", errorCode: "NOT_RECORDED" },
    ]);
    expect(await read(client, "get_monitor_probe_series", { probeId: 8, metric: "latency_ms", from, to })).toEqual({
      limitReached: false, points: [{ runId: 3, metricKey: "latency_ms", value: 7, unit: "ms", recordedAt: to }],
    });
    const capped = await read(client, "get_monitor_probe_series", { probeId: 9 });
    expect(capped.limitReached).toBe(true);
    expect(capped.points).toHaveLength(5000);
    for (const args of [{ probeId: 8, from: to, to: from }, { probeId: 8, from: `${from}Z` },
      { probeId: 8, from: "2026-02-30T08:00:00" }]) {
      const invalid = await client.callTool({ name: "get_monitor_probe_series", arguments: args });
      expect(invalid.isError).toBe(true);
    }
    expect(requests).toHaveLength(5);
    expect(requests.every(request => request.method === "GET")).toBe(true);
  });
});
