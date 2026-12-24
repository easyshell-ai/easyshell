import request from './request';
import type { ApiResponse } from '../types';

export interface Extension {
  id: string;
  kind: 'SKILL' | 'MCP';
  name: string;
  sourceUrl: string | null;
  enabled: boolean;
  approvalMode: 'EACH_CALL' | 'AUTO';
  revision: number;
  definitionJson: string | null;
}

export interface SkillInput {
  name: string;
  description: string;
  sourceUrl?: string | null;
  content: string;
  files?: Record<string, string>;
  references?: string[];
  version?: string | null;
}

export interface SkillPreview extends Pick<SkillInput, 'name' | 'description' | 'content'> {
  files: Record<string, string>;
  version: string | null;
  source: string;
}

export interface SkillImportPreview {
  token: string | null;
  choices: { name: string; version: string | null }[];
  skill: SkillPreview | null;
}

export interface McpInput {
  name: string;
  sourceUrl: string;
  headers?: Record<string, string>;
}

export interface McpTool {
  name: string;
  description: string;
  inputSchema: string;
  digest: string;
  enabled: boolean;
  eligible: boolean;
}

export interface McpActivity {
  id: string | number;
  toolName: string;
  state: string;
  resultSummary: string | null;
  createdAt: string;
}

const root = '/v1/ai/extensions';
const extensionPath = (id: string) => `${root}/${encodeURIComponent(id)}`;

export function getExtensions(): Promise<ApiResponse<Extension[]>> {
  return request.get(root, { params: { summary: true } });
}

export function getChatMcpConnections(): Promise<ApiResponse<Pick<Extension, 'id' | 'name'>[]>> {
  return request.get(`${root}/chat-mcp`);
}

export function getChatSkills(): Promise<ApiResponse<Pick<Extension, 'id' | 'name'>[]>> {
  return request.get(`${root}/chat-skills`);
}

export function installSkill(input: SkillInput): Promise<ApiResponse<Extension>> {
  return request.post(`${root}/skills`, input);
}

export function prepareSkillDraft(memoryId: number): Promise<ApiResponse<SkillInput>> {
  return request.post(`${root}/skills/draft`, { memoryId });
}

export function previewSkillImport(url: string, selectedSkill: string | null): Promise<ApiResponse<SkillImportPreview>> {
  return request.post(`${root}/skills/import-preview`, { url, selectedSkill });
}

export function importSkill(token: string): Promise<ApiResponse<Extension>> {
  return request.post(`${root}/skills/import`, { token });
}

export function installMcp(input: McpInput): Promise<ApiResponse<Extension>> {
  return request.post(`${root}/mcp`, input);
}

export function setExtensionEnabled(id: string, enabled: boolean): Promise<ApiResponse<null>> {
  return request.patch(extensionPath(id), { enabled });
}

export function publishSkill(id: string): Promise<ApiResponse<null>> {
  return request.post(`${extensionPath(id)}/publish`);
}

export function getMcpTools(id: string): Promise<ApiResponse<McpTool[]>> {
  return request.get(`${extensionPath(id)}/tools`);
}

export function discoverMcpTools(id: string): Promise<ApiResponse<McpTool[]>> {
  return request.post(`${extensionPath(id)}/discover`);
}

export function setMcpToolEnabled(id: string, name: string, digest: string, enabled: boolean): Promise<ApiResponse<null>> {
  return request.put(`${extensionPath(id)}/tools/${encodeURIComponent(name)}`, { digest, enabled });
}

export function runMcpLookup(id: string, toolName: string, requestId: string): Promise<ApiResponse<McpActivity>> {
  return request.post(`${extensionPath(id)}/lookup`, { toolName, requestId });
}

export function recoverMcpLookup(id: string, toolName: string, requestId: string): Promise<ApiResponse<McpActivity | null>> {
  return request.get(`${extensionPath(id)}/lookup/${encodeURIComponent(requestId)}`, { params: { toolName } });
}

export function getMcpActivity(id: string): Promise<ApiResponse<McpActivity[]>> {
  return request.get(`${extensionPath(id)}/activity`);
}
