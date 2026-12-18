import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { idParam, pageParam, sizeParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { apiQuery, readOnlyHints, toolResult } from "./result.js";

export function registerAuditTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "query_audit_logs",
    "Query audit logs for compliance and operational history. Can filter by user, resource type, or action.",
    {
      userId: z.number().optional(),
      resourceType: z.string().optional(),
      action: z.string().optional(),
      page: pageParam(),
      size: sizeParam(),
    },
    readOnlyHints,
    params => toolResult(client.get("/api/v1/audit/list", apiQuery(params))),
  );

  server.tool(
    "approve_task",
    "Approve a high-risk task that is pending approval.",
    {
      taskId: idParam("Task ID to approve"),
    },
    {
      title: "Approve task",
      readOnlyHint: false,
      destructiveHint: true,
      idempotentHint: false,
      openWorldHint: true,
    },
    ({ taskId }) => toolResult(client.post(`/api/v1/ai/chat/approve/${taskId}`, { decision: "ONCE" })),
  );
}
