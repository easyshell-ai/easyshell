import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { longIdParam, pageParam, sizeParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const SCANS = "/api/v1/security/scans";
const SCAN_FIELDS = [
  "id", "scanType", "status", "launchState", "coverage", "scheduledTaskId", "aiSessionId", "aiRunId",
  "findingCount", "reportState", "createdAt", "startedAt", "finishedAt", "updatedAt",
];
const SCAN_DETAIL_FIELDS = [
  ...SCAN_FIELDS, "occurrenceId", "observationCount", "notificationState", "inFlightTasks",
];
const TARGET_FIELDS = ["agentId", "generation", "generationCurrent", "state", "lastTaskId", "lastSeenAt"];
const REPORT_FIELDS = ["id", "scanId", "reportVersion", "status", "createdAt", "generatedAt", "downloadable"];

export function registerSecurityResultTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "list_security_scans",
    "List recorded security investigation states and report availability.",
    {
      status: z.enum(["PENDING", "RUNNING", "WAITING", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"]).optional(),
      active: z.boolean().optional().describe("If true and status is omitted, filter to pending, running and waiting scans"),
      page: pageParam(),
      size: sizeParam(),
    },
    readOnlyHints,
    (params) => toolResult(client.get<{ items: unknown[] }>(SCANS, apiQuery(params))
      .then(data => ({
        ...pickFields(data, ["page", "size", "total", "totalPages"]),
        items: data.items.map(item => pickFields(item, [...SCAN_FIELDS, "targetCount"])),
      }))),
  );

  server.tool(
    "get_security_scan",
    "Get a recorded security investigation's status, target generations, and linked receipt IDs.",
    { scanId: longIdParam("Scan ID from list_security_scans or list_schedule_occurrences") },
    readOnlyHints,
    ({ scanId }) => toolResult(client.get<{ targets: unknown[] }>(`${SCANS}/${scanId}`)
      .then(data => ({
        ...pickFields(data, SCAN_DETAIL_FIELDS),
        targets: data.targets.map(target => pickFields(target, TARGET_FIELDS)),
      }))),
  );

  server.tool(
    "list_security_scan_reports",
    "List the metadata and availability of existing reports for a security investigation.",
    { scanId: longIdParam("Scan ID from list_security_scans or list_schedule_occurrences") },
    readOnlyHints,
    ({ scanId }) => toolResult(client.get<unknown[]>(`${SCANS}/${scanId}/reports`)
      .then(data => data.map(report => pickFields(report, REPORT_FIELDS)))),
  );
}
