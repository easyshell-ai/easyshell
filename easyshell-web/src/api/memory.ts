import request from './request';
import type { ApiResponse, PageResponse, AiSessionSummary } from '../types';

export function getMemoryList(page = 0, size = 10, grid?: Record<string, string>): Promise<ApiResponse<PageResponse<AiSessionSummary>>> {
  return request.get('/memory', { params: { page, size, ...grid } });
}

export function getMemory(id: number): Promise<ApiResponse<AiSessionSummary>> {
  return request.get(`/memory/${id}`);
}

export function deleteMemory(id: number): Promise<ApiResponse<null>> {
  return request.delete(`/memory/${id}`);
}

export function clearAllMemory(): Promise<ApiResponse<null>> {
  return request.delete('/memory');
}

export function triggerSummarization(): Promise<ApiResponse<string>> {
  return request.post('/memory/trigger-summarization');
}

export type ExperienceGenerationState = 'NO_ELIGIBLE' | 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'INTERRUPTED';

export interface ExperienceGeneration {
  id: string | null;
  state: ExperienceGenerationState;
  total: number;
  saved: number;
  skipped: number;
  failed: number;
}

export const isGeneratingExperience = (state?: string) => state === 'QUEUED' || state === 'RUNNING';

export function getExperienceGeneration(): Promise<ApiResponse<ExperienceGeneration | null>> {
  return request.get('/memory/generation');
}

export function startExperienceGeneration(): Promise<ApiResponse<ExperienceGeneration>> {
  return request.post('/memory/generation');
}

export function setExperiencePinned(id: number, pinned: boolean): Promise<ApiResponse<AiSessionSummary>> {
  return request.put(`/memory/${id}/pin`, { pinned });
}

export function rebuildMemoryIndex(): Promise<ApiResponse<null>> {
  return request.post('/memory/rebuild-index');
}
