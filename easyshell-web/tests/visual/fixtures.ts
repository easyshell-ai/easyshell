/**
 * Fallback stubs mirror the endpoint response shapes (design §6.5, C-4).
 *
 * Use the return types in src/api and src/types/index.ts as the contract:
 * - For object ApiResponse<T>, use data: {}, for example getHostDetail returning Agent.
 * - For ApiResponse<T[]>, use data: [], for example getUnifiedHostList returning HostCredentialVO[].
 * - For paginated data, use data: { content: [], totalElements: 0, ... }, as in getTaskPage and getAuditLogList.
 *
 * Use only keys from the actual contract; records and total are not in that type.
 * Always return an array for array endpoints so callers such as entries.forEach
 * do not throw. Include a nonempty fixture for each route under tests/fixtures/api
 * so visual tests cover populated states. See tests/fixtures/README.md for response shapes.
 */

export type StubShape = 'object' | 'array' | 'page';

/** Order specific routes first: /v1/host/list must precede /v1/host/:id. */
const SHAPE_BY_PATH: Array<[RegExp, StubShape]> = [
  // Array responses: ApiResponse<T[]>
  [/\/v1\/host\/provision\/unified-list$/, 'array'], // getUnifiedHostList must return an array; an object can crash the page.
  [/\/v1\/host\/provision\/list$/, 'array'],
  [/\/v1\/host\/list$/, 'array'],
  [/\/v1\/host\/[^/]+\/tags$/, 'array'], // getAgentTags
  [/\/v1\/task\/agent\/[^/]+\/jobs$/, 'array'], // getAgentJobs
  [/\/v1\/host\/[^/]+\/metrics$/, 'array'], // getAgentMetrics
  [/\/v1\/hosts\/[^/]+\/(software|docker\/containers|inventory)$/, 'array'],
  [/\/v1\/agents\/[^/]+\/files$/, 'array'], // useFileManager：FileInfo[]
  [/\/v1\/task\/list$/, 'array'],
  [/\/v1\/cluster\/list$/, 'array'],
  [/\/v1\/cluster\/chat-targets$/, 'array'],
  [/\/v1\/script\/(list|templates|user-scripts)$/, 'array'],
  [/\/v1\/script\/[^/]+\/parameters$/, 'array'],
  [/\/v1\/tag\/list$/, 'array'],
  [/\/v1\/tag\/agent\/[^/]+$/, 'array'],
  [/\/v1\/user\/list$/, 'array'],
  [/\/v1\/system\/config$/, 'array'], // getSystemConfigList
  [/\/v1\/ai\/chat\/sessions$/, 'array'],
  [/\/v1\/ai\/chat\/sessions\/[^/]+\/messages$/, 'array'],
  [/\/v1\/ai\/chat\/pending-approvals$/, 'array'],
  [/\/v1\/ai\/scheduled-tasks$/, 'array'],
  [/\/v1\/ai\/scheduled-tasks\/templates$/, 'array'],
  [/\/v1\/ai\/copilot\/models$/, 'array'],
  [/\/v1\/ai\/config\/models$/, 'array'],
  [/^\/api\/agents\/available-(tools|providers)$/, 'array'],
  [/^\/api\/agents$/, 'array'], // listAgents（GET /api/agents）
  // Paginated responses: ApiResponse<PageResponse<T>>
  [/\/v1\/audit\/list$/, 'page'], // getAuditLogList
  [/\/v1\/task\/page$/, 'page'], // getTaskPage
  [/\/v1\/workflow\/page$/, 'page'], // getWorkflowPage
  [/\/v1\/workflow\/runs$/, 'page'], // getWorkflowRuns
  [/\/v1\/workflow\/approvals\/pending$/, 'array'], // getPendingWorkflowApprovals
  [/\/v1\/ai\/inspect\/reports$/, 'page'], // getInspectReports
  [/^\/api\/memory$/, 'page'], // getMemoryList
  [/^\/api\/sop$/, 'page'], // getSopList
  // Object responses: ApiResponse<T>
  [/\/v1\/host\/dashboard\/stats$/, 'object'], // getDashboardStats
  [/^\/api\/v1\/auth\/(login|refresh|me)$/, 'object'],
  [/^\/api\/v1\/ai\/config$/, 'object'], // getAiConfig
  [/^\/api\/v1\/ai\/risk\/rules$/, 'object'],
  [/\/v1\/system\/version$/, 'object'],
  [/\/v1\/host\/provision\/[^/]+$/, 'object'],
  [/\/v1\/host\/[^/]+$/, 'object'], // getHostDetail
  [/\/v1\/cluster\/[^/]+$/, 'object'], // getClusterDetail
  [/\/v1\/task\/[^/]+$/, 'object'], // getTaskDetail
  [/\/v1\/script\/[^/]+$/, 'object'], // getScript
  [/\/v1\/workflow\/runs\/[^/]+$/, 'object'], // getWorkflowRun
  [/\/v1\/workflow\/[^/]+\/versions\/[^/]+$/, 'object'], // getWorkflowVersion / getWorkflowDraft
  [/\/v1\/workflow\/[^/]+\/versions$/, 'array'], // getWorkflowVersions
  [/\/v1\/workflow\/[^/]+$/, 'object'], // getWorkflowDetail
  [/\/v1\/user\/[^/]+$/, 'object'], // getUserDetail
  [/^\/api\/agents\/[^/]+$/, 'object'], // getAgent also serves the toggle flow.
  [/^\/api\/memory\/[^/]+$/, 'object'], // getMemory
  [/^\/api\/sop\/[^/]+$/, 'object'], // getSop
];

const EMPTY_PAGE = { content: [], totalElements: 0, totalPages: 0, size: 20, number: 0 };

/**
 * Return data: null for unmatched routes. Object consumers generally use
 * res.data?.field or res.data || {}; array consumers use res.data || [].
 * Add a route to SHAPE_BY_PATH if a caller needs a different fallback.
 */
export function fallbackFor(pathname: string): Record<string, unknown> {
  const shape = SHAPE_BY_PATH.find(([re]) => re.test(pathname))?.[1];
  const ok = { code: 200, message: 'ok' };
  if (shape === 'array') return { ...ok, data: [] };
  if (shape === 'page') return { ...ok, data: { ...EMPTY_PAGE } };
  if (shape === 'object') return { ...ok, data: {} };
  return { ...ok, data: null };
}
