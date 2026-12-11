import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { idParam, pageParam, sizeParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const LOCAL_DATE_TIME = z.iso.datetime({ local: true });
const taskDateTime = z.string()
  .regex(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d{1,9})?)?$/, "Expected ISO local date-time without a time zone")
  .refine(value => LOCAL_DATE_TIME.safeParse(value).success, "Invalid calendar date or time");
const TASK_STATS_FIELDS = [
  "total", "pending", "running", "success", "partial", "failed", "cancelled", "pendingApproval",
  "unknown", "today", "successRate",
];
const TASK_RECEIPT_FIELDS = [
  "id", "name", "scriptId", "status", "source", "riskLevel", "approvalStatus",
  "totalCount", "successCount", "failedCount", "createdAt", "startedAt", "finishedAt",
];
const JOB_RECEIPT_FIELDS = [
  "id", "taskId", "agentId", "targetGeneration", "status", "exitCode", "startedAt", "finishedAt",
];
const CONFIRMATION_FIELDS = ["id", "status", "dispatchedTaskId", "expiresAt", "confirmable", "timeoutSeconds"];
const WORKFLOW_SOURCE_FIELDS = ["runId", "nodeKey", "attempt"];

export function registerTaskTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "get_task_detail",
    "Get a task and its job results. Set summaryOnly for status checks without script text, job output or raw confirmation data.",
    {
      taskId: idParam("The task ID, e.g. task_1a2b3c4d5e6f7890"),
      summaryOnly: z.boolean().optional().describe("Return only status, exit codes, timestamps and associated IDs. The default retains the full legacy response."),
    },
    readOnlyHints,
    ({ taskId, summaryOnly }) => {
      const path = `/api/v1/task/${taskId}`;
      if (!summaryOnly) return toolResult(client.get(path));
      return toolResult(client.get<{
        task: unknown; jobs: unknown[] | null; confirmation: unknown; workflowSource: unknown;
      }>(path).then(data => ({
        task: pickFields(data.task, TASK_RECEIPT_FIELDS),
        jobs: (data.jobs ?? []).map(job => pickFields(job, JOB_RECEIPT_FIELDS)),
        confirmation: data.confirmation == null ? null : pickFields(data.confirmation, CONFIRMATION_FIELDS),
        workflowSource: data.workflowSource == null ? null : pickFields(data.workflowSource, WORKFLOW_SOURCE_FIELDS),
      })));
    },
  );

  server.tool(
    "list_recent_tasks",
    "List recent tasks by status, name or ID, source, risk, and creation time.",
    {
      status: z
        .number()
        .optional()
        .describe("0=pending, 1=running, 2=success, 3=partial, 4=failed, 5=cancelled, 6=pending approval, 7=unknown"),
      q: z.string().optional().describe("Partial task name or ID"),
      source: z.string().optional().describe("Exact task source, e.g. ai, monitor, workflow, or user"),
      riskLevel: z.enum(["LOW", "MEDIUM", "HIGH", "BANNED"]).optional(),
      from: taskDateTime.optional().describe("Inclusive creation time, ISO local date-time, e.g. 2026-12-10T08:30:00"),
      to: taskDateTime.optional().describe("Exclusive creation time, ISO local date-time, e.g. 2026-12-11T00:00:00"),
      page: pageParam(),
      size: sizeParam(),
    },
    readOnlyHints,
    (params) => toolResult(client.get("/api/v1/task/page", apiQuery(params))),
  );

  server.tool(
    "get_task_stats",
    "Read task totals and counts by status, including pending approval and unknown outcomes.",
    {},
    readOnlyHints,
    () => toolResult(client.get("/api/v1/task/stats").then(data => pickFields(data, TASK_STATS_FIELDS))),
  );
}
