import request from './request';
import type { ApiResponse } from '../types';

/** USER remains readable for clients connected to a server before the shared-library migration. */
export type KnowledgeBaseScope = 'SYSTEM' | 'USER' | 'SHARED';

export interface KnowledgeBase {
  id: string;
  scope: KnowledgeBaseScope;
  ownerUserId: number | null;
  name: string;
  description: string | null;
  enabled: boolean;
  readonly: boolean;
  /** Retained in the API type for wire compatibility; shared libraries ignore visibility assignments. */
  agentKeys: string[];
  entryCount: number;
  version: number;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface KnowledgeEntry {
  id: string;
  knowledgeBaseId: string;
  title: string;
  whenToUse: string | null;
  content: string;
  enabled: boolean;
  sortOrder: number;
  version: number;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface KnowledgeBaseInput {
  name: string;
  description?: string | null;
  enabled?: boolean;
  /** Retained in the API type for wire compatibility; shared libraries ignore visibility assignments. */
  agentKeys?: string[];
}

export interface KnowledgeEntryPage {
  items: KnowledgeEntry[];
  page: number;
  size: number;
  total: number;
  totalPages: number;
}

export interface KnowledgeEntryInput {
  title: string;
  whenToUse?: string | null;
  content: string;
  enabled?: boolean;
  sortOrder?: number;
}

export type KnowledgeBasePatch = Partial<KnowledgeBaseInput> & { expectedVersion?: number };
export type KnowledgeEntryPatch = Partial<KnowledgeEntryInput> & { expectedVersion?: number };

export interface KnowledgeImportInput {
  content: string;
  delimiter?: string;
  whenToUse?: string | null;
}

export function getKnowledgeBases(): Promise<ApiResponse<KnowledgeBase[]>> {
  return request.get('/v1/knowledge/bases');
}

export function createKnowledgeBase(data: KnowledgeBaseInput): Promise<ApiResponse<KnowledgeBase>> {
  return request.post('/v1/knowledge/bases', data);
}

export function updateKnowledgeBase(
  baseId: string,
  data: KnowledgeBasePatch,
): Promise<ApiResponse<KnowledgeBase>> {
  return request.patch(`/v1/knowledge/bases/${encodeURIComponent(baseId)}`, data);
}

export function deleteKnowledgeBase(baseId: string): Promise<ApiResponse<void>> {
  return request.delete(`/v1/knowledge/bases/${encodeURIComponent(baseId)}`);
}

export function getKnowledgeEntries(
  baseId: string,
  page = 0,
  size = 50,
  query?: string,
): Promise<ApiResponse<KnowledgeEntryPage>> {
  return request.get(`/v1/knowledge/bases/${encodeURIComponent(baseId)}/entries`, {
    params: { page, size, query },
  });
}

export function getKnowledgeEntry(baseId: string, entryId: string, signal?: AbortSignal): Promise<ApiResponse<KnowledgeEntry>> {
  return request.get(`/v1/knowledge/bases/${encodeURIComponent(baseId)}/entries/${encodeURIComponent(entryId)}`, { signal });
}

export function createKnowledgeEntry(
  baseId: string,
  data: KnowledgeEntryInput,
): Promise<ApiResponse<KnowledgeEntry>> {
  return request.post(`/v1/knowledge/bases/${encodeURIComponent(baseId)}/entries`, data);
}

export function updateKnowledgeEntry(
  baseId: string,
  entryId: string,
  data: KnowledgeEntryPatch,
): Promise<ApiResponse<KnowledgeEntry>> {
  return request.patch(
    `/v1/knowledge/bases/${encodeURIComponent(baseId)}/entries/${encodeURIComponent(entryId)}`,
    data,
  );
}

export function deleteKnowledgeEntry(
  baseId: string,
  entryId: string,
): Promise<ApiResponse<void>> {
  return request.delete(
    `/v1/knowledge/bases/${encodeURIComponent(baseId)}/entries/${encodeURIComponent(entryId)}`,
  );
}

export function importKnowledgeEntries(
  baseId: string,
  data: KnowledgeImportInput,
): Promise<ApiResponse<KnowledgeEntry[]>> {
  return request.post(`/v1/knowledge/bases/${encodeURIComponent(baseId)}/import`, data);
}

export function previewKnowledgeImport(
  baseId: string,
  data: KnowledgeImportInput,
): Promise<ApiResponse<Pick<KnowledgeEntry, 'title' | 'whenToUse' | 'content'>[]>> {
  return request.post(`/v1/knowledge/bases/${encodeURIComponent(baseId)}/import/preview`, data);
}
