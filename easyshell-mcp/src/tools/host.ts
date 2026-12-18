import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { idParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { pickFields, readOnlyHints, toolResult } from "./result.js";

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function getHostStatusValue(host: unknown): number | undefined {
  if (!isRecord(host)) {
    return undefined;
  }

  const status = host["status"];
  return typeof status === "number" ? status : undefined;
}

export function registerHostTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "list_hosts",
    "List all managed hosts with their status, IP, OS, and resource usage. Use this to find target hosts for script execution.",
    {
      status: z
        .enum(["online", "offline", "all"])
        .optional()
        .describe("Filter by status"),
    },
    readOnlyHints,
    ({ status }) => toolResult(client.get("/api/v1/host/list").then(result => {
      if (!Array.isArray(result)) return [];
      if (!status || status === "all") return result;
      const expected = status === "online" ? 1 : 0;
      return result.filter(host => getHostStatusValue(host) === expected);
    })),
  );

  server.tool(
    "get_host_detail",
    "Read the registered host record, including system information, last heartbeat, reported resource usage and Agent runtime when available. Tags and historical metrics are separate tools.",
    {
      hostId: idParam("The agent/host ID"),
    },
    readOnlyHints,
    ({ hostId }) => toolResult(client.get(`/api/v1/host/${hostId}`)),
  );

  server.registerTool("get_host_connectivity", {
    description: "Read one host's current Agent connection flag, stored status, heartbeat and deployment address metadata without returning raw addresses. A reported or recommended server address does not prove the origin of the current connection.",
    inputSchema: { hostId: idParam("The agent/host ID") },
    annotations: readOnlyHints,
  }, ({ hostId }) => toolResult(
    client.get<{ runtime?: { serverUrl?: string | null } | null }>(`/api/v1/host/${hostId}`)
      .then(async host => {
        const serverInfo = await client.get("/api/v1/system/server-info");
        return {
          ...pickFields(host, [
            "id", "hostname", "status", "connected", "ipSource", "lastHeartbeat", "lastHeartbeatEpochMs",
            "lastHeartbeatAgeSeconds", "runtimeUpdatedAt", "authMode", "generation", "lifecyclePending", "lifecycleState",
          ]),
          agentServerUrlReported: Boolean(host.runtime?.serverUrl),
          deploymentAddress: pickFields(serverInfo, ["source", "effectiveUrlSecure", "localOnly"]),
        };
      }),
  ));
}
