import request from './request';
import type { ApiResponse } from '../types';
import type { Extension, SkillInput } from './extensions';

export interface SkillRevision {
  revision: number;
  version: string | null;
  digest: string;
  createdAt: string;
}

export interface SkillSnapshot {
  revision: SkillRevision;
  definitionJson: string;
}

interface UpdatePreview {
  token: string;
  skill: { name: string; description: string; body: string; files: Record<string, string>; version: string | null; source: string };
}

const root = (id: string) => `/v1/ai/extensions/skills/${encodeURIComponent(id)}`;

export function getSkillHistory(id: string, beforeRevision?: number): Promise<ApiResponse<SkillRevision[]>> {
  return request.get(`${root(id)}/revisions`, { params: { beforeRevision } });
}

export function getSkillSnapshot(id: string, revision: number): Promise<ApiResponse<SkillSnapshot>> {
  return request.get(`${root(id)}/revisions/${revision}`);
}

export function updateSkill(id: string, expectedRevision: number, skill: SkillInput): Promise<ApiResponse<Extension>> {
  return request.post(`${root(id)}/revisions`, { expectedRevision, skill });
}

export function previewSkillUpdate(id: string, expectedRevision: number, url: string): Promise<ApiResponse<UpdatePreview>> {
  return request.post(`${root(id)}/revisions/import-preview`, { expectedRevision, url });
}

export function confirmSkillUpdate(id: string, token: string): Promise<ApiResponse<Extension>> {
  return request.post(`${root(id)}/revisions/import`, { token });
}

export function rollbackSkill(id: string, expectedRevision: number, targetRevision: number): Promise<ApiResponse<Extension>> {
  return request.post(`${root(id)}/rollback`, { expectedRevision, targetRevision });
}

export function setSkillDiscovery(id: string, expectedRevision: number, enabled: boolean): Promise<ApiResponse<null>> {
  return request.put(`${root(id)}/discovery`, { expectedRevision, enabled });
}

export function setSkillPublication(id: string, expectedRevision: number, enabled: boolean): Promise<ApiResponse<null>> {
  return request.put(`${root(id)}/publication`, { expectedRevision, enabled });
}

export function uninstallSkill(id: string, expectedRevision: number): Promise<ApiResponse<null>> {
  return request.delete(root(id), { params: { expectedRevision } });
}
