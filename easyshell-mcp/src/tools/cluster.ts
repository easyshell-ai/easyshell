import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { idParam, longIdParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { EasyShellError, toMcpError } from "../errors.js";
import { pickFields, readOnlyHints, toolResult } from "./result.js";

const clusterFields = ["id", "name", "agentCount", "createdAt", "updatedAt"];
const membershipChanges = { readOnlyHint: false, destructiveHint: true, idempotentHint: false, openWorldHint: false };
const generations = z.record(idParam("Agent ID"), longIdParam("Current Agent generation"))
  .refine(value => {
    const count = Object.keys(value).length;
    return count >= 1 && count <= 500;
  }, "Supply between 1 and 500 host generations");
const fieldValues = z.record(
  z.string().regex(/^[1-9][0-9]{0,18}$/),
  z.union([z.string().max(2000), z.array(z.string().max(128)).max(50)]),
).optional().describe("Only for ADD: custom field IDs mapped to text, one option, or a list of options");

export function registerClusterTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "list_clusters",
    "List all host clusters/groups.",
    {},
    async () => {
      try {
        const result = await client.get("/api/v1/cluster/list");
        return {
          content: [{ type: "text" as const, text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        return toMcpError(error);
      }
    }
  );

  server.tool(
    "get_cluster_detail",
    "Get cluster details including member hosts.",
    {
      clusterId: longIdParam("The cluster ID"),
    },
    async ({ clusterId }: { clusterId: number }) => {
      try {
        const result = await client.get(`/api/v1/cluster/${clusterId}`);
        return {
          content: [{ type: "text" as const, text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        return toMcpError(error);
      }
    }
  );

  server.registerTool("list_host_clusters", {
    description: "List manual and rule clusters that currently contain the specified host.",
    inputSchema: { hostId: idParam("The agent/host ID") },
    annotations: readOnlyHints,
  }, ({ hostId }) => toolResult(
    client.get<{ ruleSummary?: unknown }[]>(`/api/v1/cluster/by-agent/${hostId}`)
      .then(clusters => clusters.map(cluster => ({
        ...pickFields(cluster, ["id", "name"]),
        type: cluster.ruleSummary == null ? "MANUAL" : "RULE",
        ruleSummary: cluster.ruleSummary == null ? null : pickFields(cluster.ruleSummary, [
          "type", "status", "nextRefreshAt", "reason",
        ]),
      }))),
  ));

  server.registerTool("create_manual_cluster", {
    description: "Create an empty manual host cluster only when explicitly requested. This does not create a rule or add hosts.",
    inputSchema: z.strictObject({
      name: z.string().trim().min(1).max(128),
      description: z.string().max(512).optional(),
    }),
    annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: false, openWorldHint: false },
  }, (request) => toolResult(
    client.post("/api/v1/cluster", request).then(cluster => pickFields(cluster, clusterFields)),
  ));

  server.registerTool("change_manual_cluster_membership", {
    description: "Apply an explicitly requested ADD or REMOVE to a manual cluster. Supply the membershipRevision and agent generations read for the reviewed change. A conflict means the review is stale: read and review again before making another request. Removing members can remove their cluster field values and affect future cluster-targeted operations.",
    inputSchema: z.strictObject({
      clusterId: longIdParam("The manual cluster ID"),
      operation: z.enum(["ADD", "REMOVE"]),
      membershipRevision: longIdParam("Current revision from get_cluster_detail"),
      generations: generations.describe("Map of exactly the reviewed agent IDs to their current generation"),
      fieldValues,
    }),
    annotations: membershipChanges,
  }, ({ clusterId, ...request }) => toolResult(
    Promise.resolve().then(async () => {
      if (request.operation === "REMOVE" && request.fieldValues !== undefined) {
        throw new EasyShellError("fieldValues is only allowed for ADD.", 400, "INVALID_INPUT");
      }
      await client.post(`/api/v1/cluster/${clusterId}/membership-change`, request);
      return { clusterId, operation: request.operation, agentIds: Object.keys(request.generations) };
    }),
  ));
}
