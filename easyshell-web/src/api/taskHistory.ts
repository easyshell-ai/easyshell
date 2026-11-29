import request from './request';
import type { ApiResponse, PageResponse } from '../types';
import type { WorkflowRunControlSummary } from '../pages/workflow/types';

/** Optional source for the unified history page; failure must not hide script history. */
export function getRecentWorkflowRuns(): Promise<ApiResponse<PageResponse<WorkflowRunControlSummary>>> {
  return request.get('/v1/workflow/runs', { params: { page: 0, size: 100 } });
}
