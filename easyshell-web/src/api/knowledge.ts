import request from './request';
import type { ApiResponse } from '../types';
import type { KnowledgeEntry, KnowledgeEntryInput } from './customKnowledge';

export type KnowledgeKind = 'NOTE' | 'PLAN' | 'TODO';

export interface KnowledgeItem {
  id: string;
  workspaceClusterId: number;
  kind: KnowledgeKind;
  title: string;
  body?: string | null;
  planId?: string | null;
  completed: boolean;
  dependsOn: string[];
  ready: boolean;
  originSessionId?: string | null;
  linkedSessionId?: string | null;
  version: number;
  createdAt: string;
  updatedAt: string;
  createdAtEpochMs?: number | null;
  updatedAtEpochMs?: number | null;
}

/** Cluster-wide when the session has a cluster, otherwise only this session's entries. */
export async function getSessionProjectKnowledge(sessionId: string, signal?: AbortSignal): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/entries`, { signal });
}

export interface SourceContext {
  id: string;
  sessionId: string;
  kind: 'ISSUE' | 'ALERT' | 'DASHBOARD' | 'TASK_LOG' | 'URL' | 'NOTE';
  title: string;
  reference?: string | null;
  content?: string | null;
  contentDigest: string;
  version: number;
  createdAt: string;
  createdAtEpochMs?: number | null;
}

export function getSessionSources(sessionId: string): Promise<ApiResponse<SourceContext[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources`);
}

export function addSessionSource(sessionId: string, data: { kind: SourceContext['kind']; title: string; reference?: string; content?: string }): Promise<ApiResponse<SourceContext>> {
  return request.post(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources`, data);
}

export function deleteSessionSource(sessionId: string, sourceId: string): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources/${encodeURIComponent(sourceId)}`);
}

export function getSessionKnowledgePins(sessionId: string): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}`);
}

export function pinSessionKnowledge(sessionId: string, knowledgeId: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/pins`, { knowledgeId });
}

export function unpinSessionKnowledge(sessionId: string, knowledgeId: string): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/pins/${encodeURIComponent(knowledgeId)}`);
}

export interface SplitRule {
  mode: 'MARKDOWN' | 'LINE' | 'LITERAL' | 'NONE';
  headingLevel: number;
  delimiter: string | null;
}

export interface KnowledgeDocument extends SplitRule {
  entry: KnowledgeEntry;
  operatedBy?: number | null;
}

export type DocumentInput = KnowledgeEntryInput & SplitRule & (
  | { entryId: string; expectedVersion: number }
  | { entryId?: never; expectedVersion?: never }
);

export interface PreviewBlock {
  ordinal: number;
  title: string;
  headingPath: string[];
  lines: number[];
  content: string;
  complete: boolean;
}

export interface DocumentPreview {
  previewDigest: string;
  blockCount: number;
  blocks: PreviewBlock[];
  changes: Record<'added' | 'updated' | 'removed' | 'unchanged', number>;
}

const documents = (baseId: string) => `/v1/knowledge/bases/${encodeURIComponent(baseId)}/documents`;

export function getKnowledgeDocument(baseId: string, entryId: string, signal: AbortSignal): Promise<ApiResponse<KnowledgeDocument>> {
  return request.get(`${documents(baseId)}/${encodeURIComponent(entryId)}`, { signal });
}

export function previewKnowledgeDocument(baseId: string, draft: DocumentInput, signal: AbortSignal): Promise<ApiResponse<DocumentPreview>> {
  return request.post(`${documents(baseId)}/preview`, draft, { signal });
}

export function saveKnowledgeDocument(baseId: string, reviewed: DocumentInput & { previewDigest: string }): Promise<ApiResponse<KnowledgeEntry>> {
  return request.post(documents(baseId), reviewed);
}

export interface ExperienceFacts {
  experienceKind?: string;
  status?: string;
  verification?: string;
  hostId?: string;
  startedAt?: string;
  recoveredAt?: string;
  repairStatus?: string;
  investigationStatus?: string;
  incidentStatus?: string;
  verifiedHostIds?: string[];
  generation?: number;
  recommendationScopes?: string[];
  clusterIds?: number[];
  eventRef?: string;
  operatedBy?: number;
  receiptAt?: string;
  occurredAt?: string;
  createdAt?: string;
  verifiedAt?: string;
  invalidationReason?: string;
  sampleRunIds?: number[];
  scriptVersion?: number | string;
}

export interface KnowledgeHit extends ExperienceFacts {
  blockRef: string;
  source: string;
  revision: string | number;
  title: string;
  baseId?: string;
  baseName?: string;
  documentId?: string;
  ordinal?: number;
  offset?: number;
  fragment?: boolean;
  readable?: boolean;
  headingPath?: string[];
  lines?: number[];
  matched?: string[];
  snippet?: string;
  content?: string;
  complete?: boolean;
  hasPrevious?: boolean;
  hasNext?: boolean;
  nextCursor?: string | null;
}

export interface RetrievalResult {
  items: KnowledgeHit[];
  status: 'HIT' | 'NO_MATCH' | 'UNAVAILABLE';
  coverage: 'COMPLETE' | 'PARTIAL' | 'UNAVAILABLE';
  sources?: { source: string; status: string; coverage: string; reason?: string; elapsedMs?: number }[];
  elapsedMs?: number;
}

export type BlockDirection = 'CURRENT' | 'PREVIOUS' | 'NEXT';
export type BlockResult = KnowledgeHit | {
  status: 'UNAVAILABLE';
  reason?: string;
  baseId?: string;
  documentId?: string;
  latestRevision?: string;
};

export function retrieveKnowledge(query: string, baseId: string | undefined, signal: AbortSignal): Promise<ApiResponse<RetrievalResult>> {
  return request.post('/v1/knowledge/retrieve', { query, baseId, limit: 10 }, { signal });
}

export function readKnowledgeBlock(
  ref: string,
  params: { direction: BlockDirection; cursor?: string; baseId?: string },
  signal: AbortSignal,
): Promise<ApiResponse<BlockResult>> {
  return request.get(`/v1/knowledge/blocks/${encodeURIComponent(ref)}`, { params, signal });
}
