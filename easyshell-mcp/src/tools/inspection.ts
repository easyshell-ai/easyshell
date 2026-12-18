import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { chatRequestId, idNumberParam, longIdParam, sizeParam } from "./params.js";
import { type EasyShellClient, SCHEDULED_TASKS } from "../client.js";
import { EasyShellError } from "../errors.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const INSPECTION_REPORTS = "/api/v1/ai/inspect/reports";
const SCHEDULE_FIELDS = [
  "id", "name", "description", "taskType", "enabled", "cronExpression", "timeZone", "targetType",
  "lastRunAt", "nextRunAt", "createdBy", "executionUserId", "definitionVersion", "createdAt", "updatedAt",
];
const OCCURRENCE_FIELDS = [
  "id", "scheduledTaskId", "state", "reportId", "taskId", "scanId", "runId",
  "createdAt", "createdAtEpochMs", "scheduledFor", "definitionVersion",
];
const REPORT_FIELDS = [
  "id", "scheduledTaskId", "taskType", "taskName", "status", "postprocessState",
  "pendingTaskId", "executionTaskId", "createdBy", "createdAt",
];
const ANALYSIS_LIMIT = 4_000;

const nonBlank = z.string().refine(value => value.trim().length > 0);
const recorded = z.object({
  scheduledTaskId: z.number(),
  definitionVersion: z.number(),
  status: z.literal("RECORDED"),
  occurrenceId: nonBlank,
  state: nonBlank,
});

export function registerInspectionTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "list_scheduled_tasks",
    "List all scheduled inspection tasks with their cron expressions, status, and last run time.",
    {},
    readOnlyHints,
    () => toolResult(client.get(SCHEDULED_TASKS)),
  );

  server.tool(
    "trigger_inspection",
    "Run a saved script or security scan at the specified definition version. RECORDED confirms an occurrence, not completion. For UNKNOWN or a lost reply, use lookup with the original taskId, definitionVersion and requestId. Never run again for recovery.",
    {
      action: z.enum(["run", "lookup"]),
      taskId: longIdParam("Scheduled task ID"),
      definitionVersion: idNumberParam("Definition version from get_scheduled_task"),
      requestId: chatRequestId.unwrap().describe("Choose and retain a unique ID before running"),
    },
    {
      title: "Trigger inspection",
      readOnlyHint: false,
      destructiveHint: true,
      idempotentHint: false,
      openWorldHint: true,
    },
    request => toolResult(client.inspection(request).catch(error => {
      if (error instanceof EasyShellError && error.statusCode >= 400 && error.statusCode < 500
        && ![401, 408].includes(error.statusCode)) {
        throw new EasyShellError("Inspection request rejected.", error.statusCode, error.code);
      }
      return undefined;
    }).then(value => {
      const { taskId, definitionVersion, requestId } = request;
      const receipt = recorded.safeParse(value);
      if (receipt.success && receipt.data.scheduledTaskId === taskId && receipt.data.definitionVersion === definitionVersion) {
        return { requestId, ...receipt.data };
      }
      return { requestId, scheduledTaskId: taskId, definitionVersion, status: "UNKNOWN" };
    })),
  );

  server.tool(
    "get_inspect_reports",
    "Get AI-generated inspection reports with analysis results.",
    {
      page: z.number().int().min(0).max(2_147_483_647).default(0).optional(),
      size: sizeParam(20, 100),
    },
    readOnlyHints,
    (params) => toolResult(client.get(INSPECTION_REPORTS, apiQuery(params))),
  );

  server.tool(
    "get_scheduled_task",
    "Get a saved inspection schedule's metadata, timing and execution account.",
    { scheduledTaskId: longIdParam("Schedule ID from list_scheduled_tasks") },
    readOnlyHints,
    ({ scheduledTaskId }) => toolResult(client.get(`${SCHEDULED_TASKS}/${scheduledTaskId}`)
      .then(data => pickFields(data, SCHEDULE_FIELDS))),
  );

  server.tool(
    "list_schedule_occurrences",
    "List a schedule's latest execution receipts and linked report, task or security scan IDs. SENT means submitted, not completed.",
    {
      scheduledTaskId: longIdParam("Schedule ID from list_scheduled_tasks"),
      limit: sizeParam(20, 100).describe("Number of recent receipts, up to 100"),
    },
    readOnlyHints,
    ({ scheduledTaskId, limit }) => toolResult(client.get<unknown[]>(
      `${SCHEDULED_TASKS}/${scheduledTaskId}/occurrences`, apiQuery({ limit }),
    ).then(data => data.map(occurrence => pickFields(occurrence, OCCURRENCE_FIELDS)))),
  );

  server.tool(
    "get_inspection_report",
    "Get a saved AI inspection report's execution and postprocessing state, with optional saved analysis.",
    {
      reportId: longIdParam("Report ID from list_schedule_occurrences or get_inspect_reports"),
      includeAnalysis: z.boolean().default(false).optional().describe("Include up to 4000 characters of saved AI analysis"),
    },
    readOnlyHints,
    ({ reportId, includeAnalysis }) => toolResult(client.get<{ aiAnalysis?: string | null }>(
      `${INSPECTION_REPORTS}/${reportId}`,
    ).then(data => {
      const report = pickFields(data, REPORT_FIELDS);
      if (!includeAnalysis) return report;
      if (typeof data.aiAnalysis !== "string") return { ...report, aiAnalysis: null, analysisTruncated: false };
      // Each code point takes at most two code units; inspect only the needed prefix.
      const aiAnalysis = Array.from(data.aiAnalysis.slice(0, 2 * ANALYSIS_LIMIT))
        .slice(0, ANALYSIS_LIMIT).join("");
      return {
        ...report,
        aiAnalysis,
        analysisTruncated: aiAnalysis.length < data.aiAnalysis.length,
      };
    })),
  );
}
