import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { idParam, longIdParam, pageParam, sizeParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const WORKFLOW = "/api/v1/workflow";
const PAGE_FIELDS = ["totalElements", "totalPages", "number", "size", "numberOfElements", "first", "last", "empty"];
const WORKFLOW_FIELDS = [
  "id", "name", "description", "category", "status", "visibility", "currentVersionId", "currentVersion",
  "createdBy", "createdAt", "updatedAt",
];
const WORKFLOW_LIST_FIELDS = [
  ...WORKFLOW_FIELDS, "runCount", "successCount", "failedCount", "cancelledCount", "timeoutCount",
  "runningCount", "unknownCount", "lastRunAt",
];
const VERSION_FIELDS = ["id", "version", "isValid", "estimatedRisk", "publishedAt", "publishedBy", "createdAt"];
const RUN_FIELDS = [
  "id", "workflowId", "versionId", "versionNo", "triggerType", "status", "cancelRequested", "startedBy",
  "createdAt", "startedAt", "finishedAt", "durationMs",
];
const NODE_RUN_FIELDS = [
  "id", "runId", "nodeKey", "nodeType", "attempt", "status", "taskId",
  "createdAt", "startedAt", "finishedAt", "durationMs",
];
const APPROVAL_FIELDS = [
  "id", "runId", "workflowId", "workflowName", "nodeKey", "nodeType", "riskLevel", "status",
  "canApprove", "canReject", "approveUnavailableReason", "rejectUnavailableReason",
  "decidedBy", "decidedAt", "expiresAt", "createdAt",
];

function projectPage(data: { content: unknown[] }, fields: readonly string[]) {
  return { ...pickFields(data, PAGE_FIELDS), content: data.content.map(item => pickFields(item, fields)) };
}

export function registerWorkflowTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "list_workflows",
    "Browse saved workflows and their run statistics. Use status=published for published workflows.",
    {
      status: z.enum(["active", "draft", "published", "archived"]).optional(),
      keyword: z.string().trim().min(1).optional().describe("Partial workflow name, case-insensitive"),
      category: z.string().trim().min(1).optional().describe("Exact category"),
      page: pageParam(),
      size: sizeParam(),
    },
    readOnlyHints,
    (params) => toolResult(client.get<{ content: unknown[] }>(`${WORKFLOW}/page`, apiQuery(params))
      .then(data => projectPage(data, WORKFLOW_LIST_FIELDS))),
  );

  server.tool(
    "get_workflow",
    "Get workflow metadata, version summaries, and the current draft summary if present.",
    { workflowId: longIdParam("Workflow ID from list_workflows") },
    readOnlyHints,
    ({ workflowId }) => toolResult(client.get<{
      workflow: unknown; versions: unknown[]; draft: unknown;
    }>(`${WORKFLOW}/${workflowId}`).then(data => ({
      workflow: pickFields(data.workflow, WORKFLOW_FIELDS),
      versions: data.versions.map(version => pickFields(version, VERSION_FIELDS)),
      draft: data.draft == null ? null : pickFields(data.draft, VERSION_FIELDS),
    }))),
  );

  server.tool(
    "get_workflow_version",
    "Get a workflow version's metadata and declared input names and types.",
    {
      workflowId: longIdParam("Workflow ID"),
      versionId: longIdParam("Version ID from get_workflow, not the displayed version number"),
    },
    readOnlyHints,
    ({ workflowId, versionId }) => toolResult(client.get<{
      definition?: { variables?: Record<string, unknown> | null } | null;
    }>(`${WORKFLOW}/${workflowId}/versions/${versionId}`).then(data => ({
      ...pickFields(data, VERSION_FIELDS),
      variables: Object.entries(data.definition?.variables ?? {}).map(([name, spec]) => ({
        name,
        ...pickFields(spec, ["type", "required"]),
        hasDefault: pickFields(spec, ["default"]).default != null,
      })),
    }))),
  );

  server.tool(
    "list_workflow_runs",
    "List recorded workflow runs. A queued or waiting run has not completed.",
    {
      workflowId: longIdParam("Filter by workflow ID").optional(),
      status: z.enum([
        "pending", "queued", "running", "waiting", "succeeded", "failed", "cancelled", "timeout", "interrupted",
      ]).optional(),
      page: pageParam(),
      size: sizeParam(),
    },
    readOnlyHints,
    (params) => toolResult(client.get<{ content: unknown[] }>(`${WORKFLOW}/runs`, apiQuery(params))
      .then(data => projectPage(data, RUN_FIELDS))),
  );

  server.tool(
    "get_workflow_run",
    "Get a run receipt and its node attempts, including task IDs for checking dispatched tasks.",
    { runId: idParam("Workflow run ID from list_workflow_runs") },
    readOnlyHints,
    ({ runId }) => toolResult(client.get<{
      run: unknown; nodeRuns: unknown[];
    }>(`${WORKFLOW}/runs/${runId}`).then(data => ({
      run: pickFields(data.run, RUN_FIELDS),
      nodeRuns: data.nodeRuns.map(node => pickFields(node, NODE_RUN_FIELDS)),
    }))),
  );

  server.tool(
    "list_workflow_approvals",
    "List workflow approval receipts. Pending shows unexpired requests; other filters return up to 100 records. Review or decide in the Web UI.",
    {
      status: z.enum(["pending", "approved", "rejected", "timeout", "cancelled", "all"]).default("pending").optional(),
    },
    readOnlyHints,
    ({ status = "pending" }) => toolResult(
      (status === "pending"
        ? client.get<unknown[]>(`${WORKFLOW}/approvals/pending`)
        : client.get<unknown[]>(`${WORKFLOW}/approvals`, { status }))
        .then(approvals => approvals.map(approval => pickFields(approval, APPROVAL_FIELDS))),
    ),
  );
}
