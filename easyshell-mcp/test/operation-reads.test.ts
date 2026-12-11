import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { EasyShellClient } from "../src/client.js";
import { registerInspectionTools } from "../src/tools/inspection.js";
import { registerSecurityResultTools } from "../src/tools/security-results.js";
import { registerTaskTools } from "../src/tools/task.js";
import { registerWorkflowTools } from "../src/tools/workflow.js";

const replies = new Map<string, { data: unknown; code?: number; errorCode?: string }>();
const request = vi.fn(async (url: URL, options: RequestInit) => {
  if (url.pathname === "/api/v1/auth/login") {
    expect(options.method).toBe("POST");
    return Response.json({ code: 200, message: "", data: { accessToken: "test-token", refreshToken: "refresh" } });
  }
  expect(options.method).toBe("GET");
  expect(options.body).toBeUndefined();
  expect(new Headers(options.headers).get("Authorization")).toBe("Bearer test-token");
  const reply = replies.get(url.pathname + url.search);
  if (!reply) throw new Error(`Unexpected route: ${url.pathname}${url.search}`);
  const status = reply.code ?? 200;
  return Response.json({ code: status, message: "", ...reply }, { status });
});

let mcp: Client;
let server: McpServer;

beforeEach(async () => {
  request.mockClear();
  replies.clear();
  vi.stubGlobal("fetch", request);
  mcp = new Client({ name: "test", version: "1.0.0" });
  server = new McpServer({ name: "operations-test", version: "1.0.0" });
  const backend = new EasyShellClient({ url: "http://localhost:18080", username: "test", password: "password" });
  registerWorkflowTools(server, backend);
  registerTaskTools(server, backend);
  registerInspectionTools(server, backend);
  registerSecurityResultTools(server, backend);
  const [peer, transport] = InMemoryTransport.createLinkedPair();
  await server.connect(transport);
  await mcp.connect(peer);
});

afterEach(async () => {
  await mcp.close();
  await server.close();
  vi.unstubAllGlobals();
});

async function read(name: string, args: Record<string, unknown> = {}) {
  const result = await mcp.callTool({ name, arguments: args });
  expect(result.isError).not.toBe(true);
  expect(result).toMatchObject({ content: [{ type: "text", text: expect.any(String) }] });
  const content = result.content as [{ text: string }];
  return JSON.parse(content[0].text) as unknown;
}

it("advertises the workflow and receipt schemas as read-only tools", async () => {
  const expectedSchemas = {
    list_workflows: ["status", "keyword", "category", "page", "size"],
    get_workflow: ["workflowId"],
    get_workflow_version: ["workflowId", "versionId"],
    list_workflow_runs: ["workflowId", "status", "page", "size"],
    get_workflow_run: ["runId"],
    list_workflow_approvals: ["status"],
    get_task_detail: ["taskId", "summaryOnly"],
    list_recent_tasks: ["status", "q", "source", "riskLevel", "from", "to", "page", "size"],
    get_task_stats: [],
    get_scheduled_task: ["scheduledTaskId"],
    list_schedule_occurrences: ["scheduledTaskId", "limit"],
    get_inspection_report: ["reportId", "includeAnalysis"],
    list_security_scans: ["status", "active", "page", "size"],
    get_security_scan: ["scanId"],
    list_security_scan_reports: ["scanId"],
  };
  const { tools } = await mcp.listTools();
  for (const [name, properties] of Object.entries(expectedSchemas)) {
    const tool = tools.find(entry => entry.name === name);
    expect(tool?.annotations).toMatchObject({ readOnlyHint: true, idempotentHint: true });
    expect(Object.keys(tool?.inputSchema.properties ?? {})).toEqual(properties);
  }
  expect(tools.map(tool => tool.name)).toEqual(expect.arrayContaining([
    "list_scheduled_tasks", "trigger_inspection", "get_inspect_reports",
  ]));
  expect(tools).toHaveLength(Object.keys(expectedSchemas).length + 3);
  expect(request).not.toHaveBeenCalled();
});

it("keeps the legacy task detail available and offers a status-only receipt", async () => {
  const task = { id: "task_fixture", status: 3, failedCount: 1 };
  const job = { id: "job_fixture", agentId: "ag_fixture", status: 3, exitCode: 2 };
  const confirmation = { id: "task_pending", status: "approved", dispatchedTaskId: task.id };
  const workflowSource = { runId: "wfr_fixture", nodeKey: "review", attempt: 1 };
  const full = {
    task: { ...task, scriptContent: "RENDERED_BODY" },
    jobs: [{ ...job, output: "RAW_OUTPUT" }],
    confirmation: { ...confirmation, scriptPreview: "RENDERED_PREVIEW" },
    workflowSource,
  };
  replies.set("/api/v1/task/task_fixture", { data: full });
  expect(await read("get_task_detail", { taskId: task.id })).toEqual(full);
  expect(await read("get_task_detail", { taskId: task.id, summaryOnly: true })).toEqual({
    task, jobs: [job], confirmation, workflowSource,
  });
});

it("reads paged workflow metadata, version summaries, and input declarations without definitions or defaults", async () => {
  const workflowId = 3_000_000_001;
  const summary = { id: workflowId, name: "Maintenance", status: "published", currentVersionId: 42 };
  const page = { number: 1, size: 5, totalElements: 6, totalPages: 2, last: true, numberOfElements: 1 };
  const version = { id: 42, version: 2, isValid: true };
  const definition = {
    nodes: [{ config: { script: "PRIVATE_SCRIPT" } }],
    variables: {
      message: { type: "string", required: true, default: "PRIVATE_DEFAULT", description: "PRIVATE_DESCRIPTION" },
      count: { type: "number", required: false },
    },
  };
  replies.set("/api/v1/workflow/page?status=published&keyword=night+shift&category=ops&page=1&size=5", {
    data: { ...page, content: [{ ...summary, runningCount: 1, definition }], pageable: { sort: {} } },
  });
  replies.set(`/api/v1/workflow/${workflowId}`, {
    data: {
      workflow: { ...summary, unknown: "PRIVATE_VALUE" },
      versions: [{ ...version, definition, definitionSha256: "hash" }],
      draft: { id: 43, version: 3, isValid: false, definition },
    },
  });
  replies.set(`/api/v1/workflow/${workflowId}/versions/42`, { data: { ...version, definition } });
  replies.set("/api/v1/workflow/44", { data: { workflow: { id: 44 }, versions: [], draft: null } });

  expect(await read("list_workflows", {
    status: "published", keyword: " night shift ", category: "ops", page: 1, size: 5,
  })).toEqual({ ...page, content: [{ ...summary, runningCount: 1 }] });
  expect(await read("get_workflow", { workflowId })).toEqual({
    workflow: summary, versions: [version], draft: { id: 43, version: 3, isValid: false },
  });
  expect(await read("get_workflow_version", { workflowId, versionId: 42 })).toEqual({
    ...version,
    variables: [
      { name: "message", type: "string", required: true, hasDefault: true },
      { name: "count", type: "number", required: false, hasDefault: false },
    ],
  });
  expect(await read("get_workflow", { workflowId: 44 })).toEqual({
    workflow: { id: 44 }, versions: [], draft: null,
  });
});

it("preserves run and approval status, IDs and advisory flags without snapshots or comments", async () => {
  const run = { id: "wfr_fixture", status: "waiting", cancelRequested: false, workflowId: 21, versionId: 42 };
  const node = { id: "wfn_fixture", runId: run.id, nodeKey: "inspect", attempt: 2, status: "waiting", taskId: "task_fixture" };
  const approval = {
    id: 61, runId: run.id, workflowId: 21, nodeKey: "inspect", status: "pending",
    canApprove: false, canReject: true, approveUnavailableReason: "DISPATCH_INTENT_UNVERIFIABLE",
  };
  const restricted = { id: 62, status: "pending", expiresAt: "2026-12-11T12:00:00", canApprove: false, canReject: false };
  replies.set("/api/v1/workflow/runs?workflowId=21&status=waiting&page=0&size=10", {
    data: { content: [run], totalElements: 1, last: true },
  });
  replies.set(`/api/v1/workflow/runs/${run.id}`, {
    data: {
      run: { ...run, input: { private: "input" }, output: { private: "output" }, variables: { private: "variables" } },
      nodeRuns: [{ ...node, input: { private: "input" }, output: { private: "output" }, warningMessage: "raw warning" }],
    },
  });
  replies.set("/api/v1/workflow/approvals/pending", {
    data: [{ ...approval, title: "Rendered title", detail: { private: "detail" }, riskMatches: "match", reason: "comment" }, restricted],
  });
  replies.set("/api/v1/workflow/approvals?status=all", { data: [{ id: 60, status: "timeout", reason: "comment" }] });

  expect(await read("list_workflow_runs", { workflowId: 21, status: "waiting", size: 10 }))
    .toEqual({ content: [run], totalElements: 1, last: true });
  expect(await read("get_workflow_run", { runId: run.id })).toEqual({ run, nodeRuns: [node] });
  expect(await read("list_workflow_approvals")).toEqual([approval, restricted]);
  expect(await read("list_workflow_approvals", { status: "all" })).toEqual([{ id: 60, status: "timeout" }]);
});

it("sends inclusive/exclusive task date filters and preserves existing task responses", async () => {
  const page = {
    content: [{ id: "task_fixture", status: 7, scriptPreview: "existing preview" }],
    number: 2, size: 5, totalPages: 4, pageable: { offset: 10 },
  };
  const from = "2026-12-10T08:30:00.123456789";
  const to = "2026-12-11T00:00";
  const query = `/api/v1/task/page?status=7&q=night+shift&source=workflow&riskLevel=LOW&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}&page=2&size=5`;
  const legacyDetail = {
    task: { id: "task_fixture", status: 7 },
    jobs: [{ id: "job_fixture", agentId: "ag_fixture", targetGeneration: 3, output: "existing output" }],
  };
  replies.set(query, { data: page });
  replies.set("/api/v1/task/page?status=7&page=2&size=5", { data: page });
  replies.set("/api/v1/task/task_fixture", { data: legacyDetail });
  replies.set("/api/v1/task/stats", {
    data: { total: 5, unknown: 3, pendingApproval: 1, successRate: 100, internal: "ignore" },
  });

  const args = { status: 7, q: "night shift", source: "workflow", riskLevel: "LOW", from, to, page: 2, size: 5 };
  expect(await read("list_recent_tasks", args)).toEqual(page);
  expect(await read("list_recent_tasks", { status: 7, page: 2, size: 5 })).toEqual(page);
  expect(await read("get_task_detail", { taskId: "task_fixture" })).toEqual(legacyDetail);
  expect(await read("get_task_stats")).toEqual({ total: 5, unknown: 3, pendingApproval: 1, successRate: 100 });
});

it("links a schedule occurrence to the saved report and includes only explicitly requested, bounded analysis", async () => {
  const schedule = { id: 5, name: "Nightly", enabled: true, executionUserId: 4, definitionVersion: 2 };
  const occurrence = {
    id: "occurrence-id", scheduledTaskId: 5, state: "SENT", reportId: 6, taskId: "task_waiting", runId: null,
  };
  const report = {
    id: 6, scheduledTaskId: 5, pendingTaskId: "task_waiting", executionTaskId: null,
    status: "pending_confirmation", postprocessState: "notification_unknown",
  };
  const legacySchedule = { ...schedule, aiPrompt: "saved prompt", scriptTemplate: "existing template" };
  const legacyReports = { content: [{ ...report, scriptOutput: "saved output", aiAnalysis: "saved analysis" }], size: 100 };
  replies.set("/api/v1/ai/scheduled-tasks", { data: [legacySchedule] });
  replies.set("/api/v1/ai/scheduled-tasks/5", { data: legacySchedule });
  replies.set("/api/v1/ai/scheduled-tasks/5/occurrences?limit=20", {
    data: [{ ...occurrence, slotKey: "internal", definitionSnapshotJson: "raw", targetSnapshotJson: "raw", error: "raw" }],
  });
  replies.set("/api/v1/ai/inspect/reports/6", {
    data: { ...report, scriptOutput: "saved output", aiAnalysis: "🙂".repeat(4_001) },
  });
  replies.set("/api/v1/ai/inspect/reports?page=0&size=100", { data: legacyReports });

  expect(await read("get_scheduled_task", { scheduledTaskId: 5 })).toEqual(schedule);
  expect(await read("list_schedule_occurrences", { scheduledTaskId: 5 })).toEqual([occurrence]);
  expect(await read("get_inspection_report", { reportId: 6 })).toEqual(report);
  expect(await read("get_inspection_report", { reportId: 6, includeAnalysis: true })).toEqual({
    ...report, aiAnalysis: "🙂".repeat(4_000), analysisTruncated: true,
  });
  expect(await read("list_scheduled_tasks")).toEqual([legacySchedule]);
  expect(await read("get_inspect_reports", { page: 0, size: 100 })).toEqual(legacyReports);
});

it("reads security scan status, target generation and report availability without evidence", async () => {
  const scan = { id: 2, status: "PARTIAL", scheduledTaskId: 5, aiRunId: "run_fixture", reportState: "READY" };
  const target = { agentId: "ag_fixture", generation: 3, generationCurrent: false, lastTaskId: "task_fixture" };
  const report = { id: 7, scanId: 2, reportVersion: 1, status: "READY", downloadable: true };
  replies.set("/api/v1/security/scans?status=PARTIAL&active=false&page=1&size=5", {
    data: { items: [{ ...scan, targetCount: 1, objective: "raw" }], page: 1, size: 5, total: 7, totalPages: 2 },
  });
  replies.set("/api/v1/security/scans/2", {
    data: { ...scan, requestSnapshot: "raw", aiSummary: "raw", targets: [{ ...target, ip: "hidden" }] },
  });
  replies.set("/api/v1/security/scans/2/reports", { data: [{ ...report, lastError: "raw", snapshotSha256: "hash" }] });

  expect(await read("list_security_scans", { status: "PARTIAL", active: false, page: 1, size: 5 })).toEqual({
    items: [{ ...scan, targetCount: 1 }], page: 1, size: 5, total: 7, totalPages: 2,
  });
  expect(await read("get_security_scan", { scanId: 2 })).toEqual({ ...scan, targets: [target] });
  expect(await read("list_security_scan_reports", { scanId: 2 })).toEqual([report]);
});

it("rejects invalid date, paging and ID values before contacting the API", async () => {
  const invalidCalls: [string, Record<string, unknown>][] = [
    ["list_recent_tasks", { from: "2026-12-10T08:30:00Z" }],
    ["list_recent_tasks", { from: "2026-12-10T08:30:00+08:00" }],
    ["list_recent_tasks", { to: "2026-02-29T00:00:00" }],
    ["get_inspect_reports", { page: -1 }],
    ["get_inspect_reports", { page: 1.5 }],
    ["get_inspect_reports", { size: 101 }],
    ["list_schedule_occurrences", { scheduledTaskId: 5, limit: 0 }],
    ["get_workflow", { workflowId: Number.MAX_SAFE_INTEGER + 1 }],
    ["get_workflow_version", { workflowId: 1, versionId: "42" }],
    ["get_workflow_run", { runId: "run/invalid" }],
  ];
  for (const [name, args] of invalidCalls) {
    expect(await mcp.callTool({ name, arguments: args })).toMatchObject({ isError: true });
  }
  expect(request).not.toHaveBeenCalled();
});

it("preserves backend authorization and not-found errors", async () => {
  replies.set("/api/v1/workflow/runs/wfr_fixture", { data: null, code: 403, errorCode: "WORKFLOW_ACCESS_DENIED" });
  replies.set("/api/v1/ai/inspect/reports/6", { data: null, code: 404, errorCode: "REPORT_NOT_FOUND" });

  expect(await mcp.callTool({ name: "get_workflow_run", arguments: { runId: "wfr_fixture" } })).toMatchObject({
    isError: true, content: [{ text: expect.stringContaining("WORKFLOW_ACCESS_DENIED") }],
  });
  expect(await mcp.callTool({ name: "get_inspection_report", arguments: { reportId: 6 } })).toMatchObject({
    isError: true, content: [{ text: expect.stringContaining("REPORT_NOT_FOUND") }],
  });
});
