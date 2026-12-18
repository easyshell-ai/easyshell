import request from './request';
import type { ApiResponse, Task, TaskCreateRequest, TaskDetail, PageResponse, RiskAssessment } from '../types';

export function createTask(data: TaskCreateRequest): Promise<ApiResponse<Task | RiskAssessment>> {
  return request.post('/v1/task', data);
}

export function getTaskList(): Promise<ApiResponse<Task[]>> {
  return getTaskPage({ page: 0, size: 200 }).then((response) => ({
    ...response,
    data: response.code === 200 ? (response.data?.content || []) : [],
  }));
}

export interface TaskListParams {
  status?: number;
  q?: string;
  source?: string;
  riskLevel?: string;
  from?: string;
  to?: string;
  page?: number;
  size?: number;
}

export interface TaskStats {
  total: number;
  pending: number;
  running: number;
  success: number;
  partial: number;
  failed: number;
  cancelled: number;
  pendingApproval: number;
  unknown: number;
  today: number;
  successRate: number;
}

export function getTaskPage(params: TaskListParams): Promise<ApiResponse<PageResponse<Task>>> {
  return request.get('/v1/task/page', { params });
}

export function getTaskStats(): Promise<ApiResponse<TaskStats>> {
  return request.get('/v1/task/stats');
}

export function getTaskDetail(taskId: string, signal?: AbortSignal): Promise<ApiResponse<TaskDetail>> {
  return request.get(`/v1/task/${encodeURIComponent(taskId)}`, { signal });
}

export function submitTaskForApproval(data: TaskCreateRequest): Promise<ApiResponse<Task>> {
  return request.post('/v1/task/submit-approval', data);
}
