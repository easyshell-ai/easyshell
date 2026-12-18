import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { idParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { readOnlyHints, toolResult } from "./result.js";

export function registerMonitoringTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "get_dashboard_stats",
    "Get platform-wide dashboard statistics: host counts, online rates, average resource usage, task success rates, and recent tasks.",
    {},
    readOnlyHints,
    () => toolResult(client.get("/api/v1/host/dashboard/stats")),
  );

  server.tool(
    "get_host_metrics",
    "Get historical CPU, memory, and disk metrics for a specific host.",
    {
      hostId: idParam("The agent/host ID"),
      range: z.enum(["1h", "6h", "24h", "7d", "30d"]).default("1h").optional().describe("Time range"),
    },
    readOnlyHints,
    ({ hostId, range }) => toolResult(client.get(`/api/v1/host/${hostId}/metrics`, range ? { range } : undefined)),
  );
}
