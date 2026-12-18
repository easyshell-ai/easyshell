import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { createToolServer } from "../src/server.js";

const inventory = [
  "ai_chat", "get_chat_submission", "get_chat_run", "get_chat_session_recovery", "list_chat_approval_history",
  "list_chat_shell_invocations", "query_audit_logs", "approve_task", "preview_cluster_classification",
  "get_cluster_rule", "list_cluster_rule_batches", "list_cluster_rule_batch_hosts", "list_cluster_rule_templates",
  "list_clusters", "get_cluster_detail", "list_host_clusters", "create_manual_cluster", "change_manual_cluster_membership",
  "list_hosts", "get_host_detail", "get_host_connectivity", "list_scheduled_tasks", "get_inspect_reports",
  "get_scheduled_task", "list_schedule_occurrences", "get_inspection_report", "trigger_inspection",
  "get_host_inventory_snapshot", "list_host_inventory_entries", "get_host_classification_facts",
  "list_operational_experience", "search_knowledge", "search_knowledge_base", "list_knowledge_bases",
  "list_knowledge_entries", "get_knowledge_entry", "get_operational_experience", "get_experience_generation",
  "get_monitor_summary", "list_monitor_probes", "list_monitor_probe_runs", "get_monitor_probe_series",
  "get_dashboard_stats", "get_host_metrics", "send_notification", "get_platform_version", "get_ai_readiness",
  "list_scripts", "get_script_detail", "get_script_parameters", "list_market_scripts", "get_market_script",
  "create_script", "execute_script", "list_security_scans", "get_security_scan", "list_security_scan_reports",
  "manage_tags", "get_task_detail", "list_recent_tasks", "get_task_stats", "list_workflows", "get_workflow",
  "get_workflow_version", "list_workflow_runs", "get_workflow_run", "list_workflow_approvals",
];

it("advertises the production inventory and routes record reads without invoking chat", async () => {
  const requests: string[] = [];
  vi.stubGlobal("fetch", async (url: URL, options: RequestInit) => {
    if (url.pathname === "/api/v1/auth/login") {
      return Response.json({ code: 200, message: "", data: { accessToken: "fixture", refreshToken: "refresh" } });
    }
    requests.push(`${options.method} ${url.pathname}${url.search}`);
    return Response.json({ code: 200, message: "", data: [] });
  });
  const api = new EasyShellClient({ url: "http://localhost:18080", username: "fixture", password: "fixture" });
  const server = createToolServer(api, "1.0.0");
  const client = new Client({ name: "inventory", version: "1.0.0" });
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  try {
    await server.connect(transport);
    await client.connect(peer);
    const { tools } = await client.listTools();
    expect(tools).toHaveLength(67);
    expect(tools.map(tool => tool.name).sort()).toEqual([...inventory].sort());
    expect(requests).toEqual([]);
    const cases: [string, Record<string, unknown>, string][] = [
      ["query_audit_logs", { userId: 42, page: 1, size: 8 }, "audit/list?userId=42&page=1&size=8"],
      ["list_clusters", {}, "cluster/list"],
      ["get_host_detail", { hostId: "h1" }, "host/h1"],
      ["get_dashboard_stats", {}, "host/dashboard/stats"],
      ["get_host_metrics", { hostId: "h1", range: "6h" }, "host/h1/metrics?range=6h"],
      ["manage_tags", { action: "list", agentId: "h1" }, "tag/agent/h1"],
    ];
    for (const [name, args, route] of cases) {
      const response = await client.callTool({ name, arguments: args });
      expect(response.isError, name).not.toBe(true);
      expect(requests.splice(0), name).toEqual([`GET /api/v1/${route}`]);
    }
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllGlobals();
  }
});
